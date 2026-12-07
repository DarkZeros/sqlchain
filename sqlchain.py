#!/usr/bin/env python3
"""SQLChain node manager: build PostgreSQL and the extensions, create and run local nodes.

    ./sqlchain.py build                         PostgreSQL (postgres/ → postgres_build/) + extensions
    ./sqlchain.py local [--followers 1]         a whole local network: producer, followers, miner
    ./sqlchain.py init  -n N [--role …] [--genesis FILE | --join URL]
    ./sqlchain.py start -n N | --all            PostgreSQL and the node daemon (API + network);
                                                --all also starts the miner of `local`
    ./sqlchain.py stop  -n N | --all
    ./sqlchain.py status
    ./sqlchain.py psql  -n N [-- psql args]
    ./sqlchain.py wipe  -n N                    delete a node's data (asks first)
    ./sqlchain.py genesis --name NAME           a new chain: genesis file and producer key
    ./sqlchain.py test  [pytest args]

Node N keeps its PostgreSQL data in postgres_data (N = 0) or postgres_data_N, listens on
127.0.0.1:5400+N, serves its API on 127.0.0.1:8400+N, and keeps its key, logs and pid files in
run/nodeN/. The port bases can be changed with SQLCHAIN_PG_PORT_BASE and SQLCHAIN_API_PORT_BASE,
and the API's address with SQLCHAIN_API_HOST (e.g. 0.0.0.0 to serve other machines).
Every node of a chain must run the same PostgreSQL build (docs/ARCHITECTURE.md §8).
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent
POSTGRES_SRC = ROOT / "postgres"
BUILD = ROOT / "postgres_build"
BIN = BUILD / "bin"
RUN = ROOT / "run"
GENESIS_DIR = ROOT / "genesis"
EXTENSIONS = [ROOT / "pg_ecdsa_verify", ROOT / "ext" / "sqlchain_exec"]
DB_NAME = "sqlchain"
PG_PORT = int(os.environ.get("SQLCHAIN_PG_PORT_BASE", 5400))
API_PORT = int(os.environ.get("SQLCHAIN_API_PORT_BASE", 8400))
API_HOST = os.environ.get("SQLCHAIN_API_HOST", "127.0.0.1")
MINER_KEY_INDEX = 6

sys.path.insert(0, str(ROOT))


def log(msg: str, level: str = "INFO") -> None:
    print(f"[{level}] {msg}", flush=True)


def run(cmd, cwd=None, check=True, capture=False, env=None, quiet=False):
    if not quiet:
        log("$ " + " ".join(map(str, cmd)))
    return subprocess.run([str(c) for c in cmd], cwd=cwd, check=check, text=True,
                          capture_output=capture, env=env)


def confirm(question: str, yes: bool) -> bool:
    if yes:
        return True
    if not sys.stdin.isatty():
        log(f"{question} — refusing without --yes (no terminal to ask)", "ERROR")
        return False
    return input(f"{question} [y/N] ").strip().lower() in ("y", "yes")


# nodes ----------------------------------------------------------------------------------------

class NodeDir:
    def __init__(self, n: int):
        self.n = n
        self.data = ROOT / ("postgres_data" if n == 0 else f"postgres_data_{n}")
        self.run = RUN / f"node{n}"
        self.pg_port = PG_PORT + n
        self.api_port = API_PORT + n
        local = "127.0.0.1" if API_HOST in ("0.0.0.0", "::", "") else API_HOST
        self.api_url = f"http://{local}:{self.api_port}"
        self.key_file = self.run / "node.key"
        self.pid_file = self.run / "sqlchaind.pid"

    def dsn(self, user: str = "root", db: str = DB_NAME) -> str:
        return f"postgresql://{user}@127.0.0.1:{self.pg_port}/{db}"

    def pg_running(self) -> bool:
        if not (self.data / "PG_VERSION").exists():
            return False
        return run([BIN / "pg_ctl", "-D", self.data, "status"], check=False, capture=True, quiet=True).returncode == 0

    def daemon_pid(self) -> int | None:
        try:
            pid = int(self.pid_file.read_text())
            os.kill(pid, 0)
            return pid
        except (OSError, ValueError):
            return None

    @classmethod
    def all(cls) -> list["NodeDir"]:
        nodes = [cls(0)] if (ROOT / "postgres_data").exists() else []
        for d in sorted(ROOT.glob("postgres_data_*")):
            if d.name.rsplit("_", 1)[1].isdigit():
                nodes.append(cls(int(d.name.rsplit("_", 1)[1])))
        return nodes


def node_role(nd: NodeDir) -> str | None:
    """producer or follower; None if the database is not a SQLChain node (or is down)."""
    import psycopg
    try:
        with psycopg.connect(nd.dsn(), connect_timeout=5) as c:
            if not c.execute("SELECT to_regclass('sqlchain.chain_state') IS NOT NULL").fetchone()[0]:
                return None
            return c.execute("SELECT sqlchain.node_setting('role', 'producer')").fetchone()[0]
    except psycopg.Error:
        return None


def is_chain_node(nd: NodeDir) -> bool:
    return node_role(nd) is not None


def pg_start(nd: NodeDir) -> None:
    if nd.pg_running():
        return
    nd.run.mkdir(parents=True, exist_ok=True)
    run([BIN / "pg_ctl", "-D", nd.data, "-l", nd.run / "postgres.log", "-w", "start"])


def pg_stop(nd: NodeDir) -> None:
    if nd.pg_running():
        run([BIN / "pg_ctl", "-D", nd.data, "-m", "fast", "-w", "stop"], check=False)


def daemon_start(nd: NodeDir) -> None:
    if nd.daemon_pid():
        log(f"node {nd.n}: daemon already running (pid {nd.daemon_pid()})")
        return
    cmd = [sys.executable, "-m", "sqlchaind", "node", "--db", nd.dsn("sqlchain_node"),
           "--listen", f"{API_HOST}:{nd.api_port}"]
    if nd.key_file.exists():
        cmd += ["--key-file", nd.key_file]
    out = open(nd.run / "sqlchaind.log", "a")
    p = subprocess.Popen([str(c) for c in cmd], cwd=ROOT, stdout=out, stderr=subprocess.STDOUT,
                         start_new_session=True)
    nd.pid_file.write_text(str(p.pid))
    import httpx
    for _ in range(50):
        try:
            if httpx.get(nd.api_url + "/status", timeout=1).status_code == 200:
                log(f"node {nd.n}: API on {nd.api_url} (log: {nd.run / 'sqlchaind.log'})")
                return
        except httpx.HTTPError:
            pass
        if p.poll() is not None:
            break
        time.sleep(0.2)
    log(f"node {nd.n}: the daemon did not come up; see {nd.run / 'sqlchaind.log'}", "ERROR")


def stop_pid(pid_file: Path) -> None:
    try:
        pid = int(pid_file.read_text())
        os.killpg(pid, signal.SIGTERM)
        for _ in range(50):
            os.kill(pid, 0)
            time.sleep(0.1)
    except (OSError, ValueError):
        pass
    pid_file.unlink(missing_ok=True)


# commands -------------------------------------------------------------------------------------

def cmd_build(args) -> None:
    if not (POSTGRES_SRC / "configure").exists():
        sys.exit("postgres/ is empty: git submodule update --init")
    if not args.extensions_only:
        BUILD.mkdir(exist_ok=True)
        if not (BUILD / "GNUmakefile").exists() or args.reconfigure:
            flags = [f"--prefix={BUILD}", "--with-zlib", "--with-openssl"]
            if args.no_readline:
                flags.append("--without-readline")
            if args.with_python:
                flags.append("--with-python")
            run([POSTGRES_SRC / "configure", *flags], cwd=BUILD)
        run(["make", f"-j{args.jobs}"], cwd=BUILD)
        run(["make", "install"], cwd=BUILD)
    pg_config = BIN / "pg_config"
    if shutil.which("cargo") is None:
        sys.exit("cargo not found: install Rust, then `cargo install cargo-pgrx --version 0.16.1 --locked`")
    pgrx_config = Path.home() / ".pgrx" / "config.toml"
    if str(pg_config) not in (pgrx_config.read_text() if pgrx_config.exists() else ""):
        run(["cargo", "pgrx", "init", "--pg18", pg_config])
    for ext in EXTENSIONS:
        if not (ext / "Cargo.toml").exists():
            sys.exit(f"{ext.relative_to(ROOT)} is missing (git submodule update --init?)")
        run(["cargo", "pgrx", "install", "--release", "-c", pg_config], cwd=ext)
    log("build complete", "OK")


def load_genesis(args) -> dict:
    if args.join:
        import httpx
        url = args.join.rstrip("/") + "/genesis"
        try:
            return httpx.get(url, timeout=10).raise_for_status().json()
        except (httpx.HTTPError, ValueError) as e:
            sys.exit(f"cannot fetch the genesis from {url}: {e}")
    with open(args.genesis or GENESIS_DIR / "local.json") as f:
        return json.load(f)


def node_key(args, nd: NodeDir, genesis: dict, role: str):
    """The node's key: signs blocks on the producer; receives query fees everywhere."""
    from sqlchaind.keys import Key
    if args.key_file:
        return Key.from_hex(Path(args.key_file).read_text().strip())
    if args.key_index is not None:
        return Key.from_mnemonic(index=args.key_index)
    if role == "producer":
        dev = Key.from_mnemonic(index=0)
        if dev.pub.hex() == genesis["config"]["producer_pub"]:
            log("using the public development key (mnemonic index 0) as producer key: local chains only", "WARN")
            return dev
        sys.exit("the producer needs the key of the genesis producer_pub: --key-file FILE")
    return Key.random()


def cmd_init(args, n: int | None = None, role: str | None = None, extra: dict | None = None) -> NodeDir:
    import psycopg

    nd = NodeDir(args.node if n is None else n)
    role = role or args.role
    if nd.data.exists():
        if not args.force:
            sys.exit(f"{nd.data.name} already exists; `init --force` (or `wipe -n {nd.n}`) deletes it first")
        if not wipe(nd, args.yes):
            sys.exit("not wiped")
    genesis = load_genesis(args)
    key = node_key(args, nd, genesis, role)
    nd.run.mkdir(parents=True, exist_ok=True)
    nd.key_file.write_text(key.priv.hex() + "\n")
    nd.key_file.chmod(0o600)

    run([BIN / "initdb", "-D", nd.data, "-U", "root", "--no-locale", "-E", "UTF8", "-A", "trust"], capture=True)
    with open(nd.data / "postgresql.conf", "a") as f:
        f.write(f"\n# SQLChain node {nd.n}\nport = {nd.pg_port}\nlisten_addresses = '127.0.0.1'\n"
                f"unix_socket_directories = ''\n")
    pg_start(nd)
    with psycopg.connect(nd.dsn(db="postgres"), autocommit=True) as c:
        c.execute(f"CREATE DATABASE {DB_NAME}")
    with psycopg.connect(nd.dsn()) as c:
        for sql in sorted((ROOT / "db").glob("*.sql")):
            c.execute(sql.read_text())
        chain_id = c.execute("SELECT sqlchain.init_genesis(%s)", [json.dumps(genesis)]).fetchone()[0]
        settings = {"role": role, "node_pub": key.pub.hex(), "public_url": args.public_url or nd.api_url,
                    "free_reads": "on" if args.free_reads else "off", **(extra or {})}
        if args.join:
            settings["upstream_url"] = args.join.rstrip("/")
        elif args.upstream:
            settings["upstream_url"] = args.upstream
        if args.seeds:
            settings["seeds"] = args.seeds
        if args.keep_blocks:
            settings["keep_blocks"] = str(args.keep_blocks)
        c.execute("SELECT sqlchain.configure_node(%s)", [json.dumps(settings)])
        c.commit()
    if args.join:
        import httpx
        theirs = httpx.get(args.join.rstrip("/") + "/status", timeout=10).json()["chain_id"]
        if theirs != chain_id:
            sys.exit(f"chain_id {chain_id} differs from {args.join}'s {theirs}: different PostgreSQL build?")
    log(f"node {nd.n}: {role} of chain {chain_id[:16]}…, PostgreSQL on 127.0.0.1:{nd.pg_port}, "
        f"node key {key.pub.hex()[:16]}… in {nd.key_file.relative_to(ROOT)}", "OK")
    return nd


def wipe(nd: NodeDir, yes: bool) -> bool:
    if not nd.data.exists() and not nd.run.exists():
        return True
    if not confirm(f"Delete node {nd.n}: {nd.data} and {nd.run} (its data and its key)?", yes):
        return False
    stop_pid(nd.pid_file)
    pg_stop(nd)
    shutil.rmtree(nd.data, ignore_errors=True)
    shutil.rmtree(nd.run, ignore_errors=True)
    log(f"node {nd.n} deleted")
    return True


def selected(args) -> list[NodeDir]:
    if getattr(args, "all", False):
        return NodeDir.all()
    return [NodeDir(args.node)]


def cmd_start(args) -> None:
    for nd in selected(args):
        if not (nd.data / "PG_VERSION").exists():
            sys.exit(f"node {nd.n} is not initialised: ./sqlchain.py init -n {nd.n}")
        pg_start(nd)
        if not args.no_daemon:
            daemon_start(nd)
    producer = NodeDir(0)
    if args.all and args.miner and not args.no_daemon and producer.data.exists() \
            and node_role(producer) == "producer":
        miner_start(producer, args.workers)


def miner_start(producer: NodeDir, workers: int) -> None:
    """The miner of a local network: key MINER_KEY_INDEX of the development mnemonic."""
    if _alive(RUN / "miner.pid"):
        return
    out = open(RUN / "miner.log", "a")
    p = subprocess.Popen([sys.executable, "-m", "sqlchaind", "miner", "--api", producer.api_url,
                          "--key-index", str(MINER_KEY_INDEX), "--workers", str(workers)],
                         cwd=ROOT, stdout=out, stderr=subprocess.STDOUT, start_new_session=True)
    (RUN / "miner.pid").write_text(str(p.pid))
    log(f"miner started (log: {RUN / 'miner.log'})")


def cmd_stop(args) -> None:
    if getattr(args, "all", False):
        stop_pid(RUN / "miner.pid")
    for nd in selected(args):
        stop_pid(nd.pid_file)
        pg_stop(nd)
        log(f"node {nd.n} stopped")


def cmd_status(args) -> None:
    import httpx
    nodes = NodeDir.all()
    if not nodes:
        log("no nodes; create a local network with ./sqlchain.py local")
    for nd in nodes:
        line = f"node {nd.n}: postgres {'up' if nd.pg_running() else 'down'} (:{nd.pg_port})"
        if nd.daemon_pid():
            try:
                s = httpx.get(nd.api_url + "/status", timeout=2).json()
                line += (f", {s['role']} at height {s['mined_height']}, {s['accounts']} accounts, "
                         f"pool {s['pool']}, peers {s['peers']} — {nd.api_url}")
                if s.get("sync_error"):
                    line += f"\n    SYNC ERROR: {s['sync_error']}"
            except (httpx.HTTPError, KeyError, ValueError):
                line += ", daemon not answering"
        else:
            line += ", daemon down"
        print(line)
    pid = RUN / "miner.pid"
    if _alive(pid):
        print(f"miner: pid {pid.read_text().strip()}, log {RUN / 'miner.log'}")


def cmd_local(args) -> None:
    """A producer (node 0) and followers (1…), all started, and a miner for the producer."""
    producer = NodeDir(0)
    args.public_url = None                    # each node announces its own local URL
    if producer.data.exists() and not args.force:
        pg_start(producer)
        if not is_chain_node(producer):
            sys.exit(f"{producer.data.name} holds a database that is not a SQLChain node (the old schema?).\n"
                     f"`./sqlchain.py local --force` replaces it (asks first); `./sqlchain.py stop` stops it.")
    if not producer.data.exists() or args.force:
        args.node, args.role, args.join, args.upstream, args.seeds = 0, "producer", None, None, None
        cmd_init(args, 0, "producer")
    for i in range(1, args.followers + 1):
        nd = NodeDir(i)
        if not nd.data.exists() or args.force:
            args.join, args.key_file, args.key_index = None, None, None
            args.upstream, args.seeds = producer.api_url, producer.api_url
            cmd_init(args, i, "follower")
    for nd in [producer] + [NodeDir(i) for i in range(1, args.followers + 1)]:
        pg_start(nd)
        daemon_start(nd)
    if args.miner:
        miner_start(producer, args.workers)
    print()
    cmd_status(args)
    print(f"\nTry: python -m sqlchaind wallet --api {NodeDir(min(1, args.followers)).api_url} "
          f"--key-index 1 exec \"CREATE TABLE notes(body text)\"")


def _alive(pid_file: Path) -> bool:
    try:
        os.kill(int(pid_file.read_text()), 0)
        return True
    except (OSError, ValueError):
        return False


def cmd_psql(args) -> None:
    nd = NodeDir(args.node)
    extra = args.psql_args[1:] if args.psql_args[:1] == ["--"] else args.psql_args
    os.execv(str(BIN / "psql"), [str(BIN / "psql"), nd.dsn(), *extra])


def cmd_genesis(args) -> None:
    """Write genesis/<name>.json for a new chain, with a fresh producer key unless one is given."""
    from sqlchaind.keys import Key
    out = GENESIS_DIR / f"{args.name}.json"
    if out.exists() and not args.force:
        sys.exit(f"{out} exists (--force to overwrite)")
    with open(GENESIS_DIR / "local.json") as f:
        base = json.load(f)
    if args.producer_key_file and Path(args.producer_key_file).exists():
        key = Key.from_hex(Path(args.producer_key_file).read_text().strip())
    else:
        key = Key.random()
        path = Path(args.producer_key_file or RUN / f"{args.name}-producer.key")
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(key.priv.hex() + "\n")
        path.chmod(0o600)
        log(f"new producer key in {path}: keep it secret and backed up", "WARN")
    allocations = []
    for a in args.alloc:
        pub, _, credits = a.partition(":")
        allocations.append({"pub": pub, "credits": int(credits)})
    doc = {"timestamp": int(time.time() * 1000),
           "config": {**base["config"], "producer_pub": key.pub.hex(),
                      "initial_difficulty": args.difficulty},
           "allocations": allocations}
    out.write_text(json.dumps(doc, indent=2) + "\n")
    log(f"wrote {out}", "OK")


def cmd_test(args) -> None:
    sys.exit(subprocess.call([sys.executable, "-m", "pytest", *args.pytest_args], cwd=ROOT))


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("build", help="build PostgreSQL and the extensions")
    p.add_argument("--jobs", "-j", type=int, default=os.cpu_count() or 4)
    p.add_argument("--extensions-only", action="store_true")
    p.add_argument("--reconfigure", action="store_true")
    p.add_argument("--no-readline", action="store_true", help="if libreadline-dev is missing")
    p.add_argument("--with-python", action="store_true", help="also build PL/Python")

    def init_args(p, single=True):
        if single:
            p.add_argument("-n", "--node", type=int, default=0)
            p.add_argument("--role", choices=["producer", "follower"], default="producer")
        p.add_argument("--genesis", help="genesis file (default genesis/local.json)")
        p.add_argument("--join", metavar="URL", help="follow this node's chain (fetches its genesis)")
        p.add_argument("--upstream", metavar="URL", help="follower: where to sync from and send transactions")
        p.add_argument("--seeds", help="comma-separated peer URLs")
        p.add_argument("--public-url", metavar="URL",
                       help="URL other nodes reach this node at (default: its local API URL)")
        p.add_argument("--key-file", help="node key (hex private key)")
        p.add_argument("--key-index", type=int, help="node key from the development mnemonic")
        p.add_argument("--free-reads", action=argparse.BooleanOptionalAction, default=True)
        p.add_argument("--keep-blocks", type=int, help="prune transaction bodies older than this")
        p.add_argument("--force", action="store_true", help="delete an existing node first")
        p.add_argument("--yes", "-y", action="store_true", help="do not ask before deleting")

    init_args(sub.add_parser("init", help="create a node"))
    p = sub.add_parser("local", help="init and start a local network")
    init_args(p, single=False)
    p.add_argument("--followers", type=int, default=1)
    p.add_argument("--miner", action=argparse.BooleanOptionalAction, default=True)
    p.add_argument("--workers", type=int, default=1, help="miner processes")

    for name in ("start", "stop"):
        p = sub.add_parser(name, help=f"{name} PostgreSQL and the node daemon")
        p.add_argument("-n", "--node", type=int, default=0)
        p.add_argument("--all", action="store_true")
        if name == "start":
            p.add_argument("--no-daemon", action="store_true", help="PostgreSQL only")
            p.add_argument("--miner", action=argparse.BooleanOptionalAction, default=True,
                           help="with --all: the local miner too (default)")
            p.add_argument("--workers", type=int, default=1, help="miner processes")
    sub.add_parser("status", help="all nodes")
    p = sub.add_parser("psql", help="psql as root on a node")
    p.add_argument("-n", "--node", type=int, default=0)
    p.add_argument("psql_args", nargs=argparse.REMAINDER)
    p = sub.add_parser("wipe", help="delete a node")
    p.add_argument("-n", "--node", type=int, required=True)
    p.add_argument("--yes", "-y", action="store_true")
    p = sub.add_parser("genesis", help="create a genesis file for a new chain")
    p.add_argument("--name", required=True)
    p.add_argument("--producer-key-file", help="existing key, or where to write a new one")
    p.add_argument("--alloc", action="append", default=[], metavar="PUB:CREDITS")
    p.add_argument("--difficulty", type=int, default=20, help="initial difficulty (bits)")
    p.add_argument("--force", action="store_true")
    p = sub.add_parser("test", help="run the test suite")
    p.add_argument("pytest_args", nargs=argparse.REMAINDER)

    args = ap.parse_args()
    if args.cmd not in ("build", "test", "genesis") and not (BIN / "pg_ctl").exists():
        sys.exit("PostgreSQL is not built yet: ./sqlchain.py build")
    try:
        {"build": cmd_build, "init": cmd_init, "local": cmd_local, "start": cmd_start, "stop": cmd_stop,
         "status": cmd_status, "psql": cmd_psql, "genesis": cmd_genesis, "test": cmd_test,
         "wipe": lambda a: wipe(NodeDir(a.node), a.yes)}[args.cmd](args)
    except subprocess.CalledProcessError as e:
        sys.exit(f"command failed ({e.returncode}): {' '.join(map(str, e.cmd))}\n{e.stderr or ''}")
    except KeyboardInterrupt:
        sys.exit(130)


if __name__ == "__main__":
    main()

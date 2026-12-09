#!/usr/bin/env python3
"""SQLChain node manager: build PostgreSQL and the extensions, create and run local nodes.

    ./sqlchain.py build                         PostgreSQL (postgres/ → postgres_build/) + extensions
    ./sqlchain.py local [--nodes 3] [--miners 1]  a whole local network: equal nodes and miners
    ./sqlchain.py init  -n N [--genesis FILE | --join URL] [--seeds URLS]
    ./sqlchain.py init  -n N --network main|test   a node of the public main or test network
    ./sqlchain.py start -n N | --all            PostgreSQL and the node daemon (API + network);
                                                --all also starts the miners of `local`
    ./sqlchain.py stop  -n N | --all
    ./sqlchain.py status
    ./sqlchain.py psql  -n N [-- psql args]
    ./sqlchain.py wipe  -n N                    delete a node's data (asks first)
    ./sqlchain.py genesis --name NAME           a genesis file for a new chain
    ./sqlchain.py test  [pytest args]

Node N keeps its PostgreSQL data in postgres_data (N = 0) or postgres_data_N, listens on
127.0.0.1:5400+N, serves its API on 127.0.0.1:8400+N, and keeps its key, logs and pid files in
run/nodeN/. Every node is equal: it builds blocks for the miners that use it (its key signs them
and earns its share of the fees), and follows the chain with the most work. The node daemon gets
a superuser connection to its cluster (--admin-db), for its checkpoint database and branch
switches. The port bases can be changed with SQLCHAIN_PG_PORT_BASE and SQLCHAIN_API_PORT_BASE,
and the API's address with SQLCHAIN_API_HOST (e.g. 0.0.0.0 to serve other machines).
Every node of a chain must run the same PostgreSQL build (docs/ARCHITECTURE.md §9).

A node of the main or test network (`init --network`, sqlchaind/networks.py) serves its API on
0.0.0.0:2009 (main) or 0.0.0.0:2010 (test), or --api-port, starts from genesis/<network>.json and
finds its peers from the network's seed, sqlchain.darkzeros.mooo.com. Its peers tell it the
address they see it at; --public-url names it instead. Those choices, and the faucet options
(--faucet-key-file, --faucet-amount, --faucet-per-minute, sqlchaind/faucet.py), are kept in
run/nodeN/node.json for `start`.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shlex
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
EXTENSION = ROOT / "ext" / "sqlchain_exec"
DB_NAME = "sqlchain"
PG_PORT = int(os.environ.get("SQLCHAIN_PG_PORT_BASE", 5400))
API_PORT = int(os.environ.get("SQLCHAIN_API_PORT_BASE", 8400))
API_HOST = os.environ.get("SQLCHAIN_API_HOST", "127.0.0.1")
MINER_KEY_INDEX = 6            # miner k of a local network: key 6 + k of the development mnemonic
# No fused multiply-add: the compiler may otherwise turn a * b + c into one instruction where the
# CPU has it (GCC does on ARM), which rounds once instead of twice, so float results would
# differ between x86 and ARM nodes.
PG_CFLAGS = "CFLAGS=-O2 -ffp-contract=off"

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
        self.key_file = self.run / "node.key"
        self.pid_file = self.run / "sqlchaind.pid"
        self.options_file = self.run / "node.json"
        self.options = self.load_options()
        self.api_port = int(self.options.get("api_port") or API_PORT + n)
        self.api_host = self.options.get("api_host") or API_HOST
        local = "127.0.0.1" if self.api_host in ("0.0.0.0", "::", "") else self.api_host
        self.api_url = f"http://{local}:{self.api_port}"

    def load_options(self) -> dict:
        """How the node is run (`init --network`, the faucet options): run/nodeN/node.json."""
        try:
            return json.loads(self.options_file.read_text())
        except (OSError, ValueError):
            return {}

    def save_options(self, options: dict) -> None:
        self.run.mkdir(parents=True, exist_ok=True)
        self.options_file.write_text(json.dumps(options, indent=2) + "\n")
        self.options = options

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


def is_chain_node(nd: NodeDir) -> bool:
    """Whether the node's database is a SQLChain node of this version (False if it is down)."""
    import psycopg
    try:
        with psycopg.connect(nd.dsn(), connect_timeout=5) as c:
            return c.execute("SELECT to_regclass('node.block_store') IS NOT NULL").fetchone()[0]
    except psycopg.Error:
        return False


def initdb(data: Path, *options) -> None:
    """A new PostgreSQL cluster in data. PostgreSQL refuses a data folder that others can open, and
    initdb would make the folder with mkdir, whose mode a Synology shared folder ignores: a new folder
    there takes its access from the share's ACL (shown as mode 777). chmod replaces that ACL with the
    mode it sets, and initdb takes the empty folder it finds."""
    data.mkdir(parents=True)
    data.chmod(0o700)
    r = run([BIN / "initdb", *options, "-D", data], check=False, capture=True)
    if r.returncode:
        sys.exit(f"initdb failed:\n{r.stdout}{r.stderr}")


def pg_start(nd: NodeDir) -> None:
    if nd.pg_running():
        return
    if nd.data.is_dir() and nd.data.stat().st_mode & 0o027:  # PostgreSQL would refuse it (see initdb):
        nd.data.chmod(0o700)              # e.g. DSM gave the share's permissions to its folders again
    nd.run.mkdir(parents=True, exist_ok=True)
    run([BIN / "pg_ctl", "-D", nd.data, "-l", nd.run / "postgres.log", "-w", "start"])


def pg_stop(nd: NodeDir) -> None:
    if nd.pg_running():
        run([BIN / "pg_ctl", "-D", nd.data, "-m", "fast", "-w", "stop"], check=False)


def daemon_start(nd: NodeDir) -> None:
    if nd.daemon_pid():
        log(f"node {nd.n}: daemon already running (pid {nd.daemon_pid()})")
        return
    host = f"[{nd.api_host}]" if ":" in nd.api_host else nd.api_host
    cmd = [sys.executable, "-m", "sqlchaind", "node", "--db", nd.dsn("sqlchain_node"),
           "--admin-db", nd.dsn("root", "postgres"), "--listen", f"{host}:{nd.api_port}"]
    if nd.key_file.exists():
        cmd += ["--key-file", nd.key_file]
    faucet = nd.options.get("faucet")
    if faucet:
        cmd += ["--faucet-key-file", faucet["key_file"], "--faucet-amount", faucet["amount"]]
        if faucet.get("per_minute"):
            cmd += ["--faucet-per-minute", faucet["per_minute"]]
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

def source_version() -> str:
    """The PostgreSQL release in postgres/."""
    m = re.search(r"^PACKAGE_VERSION='([^']*)'", (POSTGRES_SRC / "configure").read_text(), re.M)
    return m.group(1) if m else "?"


def configured() -> tuple[str, list[str]] | None:
    """The release postgres_build/ is configured for, and its configure options; None if it is not."""
    if not (BUILD / "GNUmakefile").exists():
        return None
    status = BUILD / "config.status"
    version = run([status, "--version"], capture=True, quiet=True).stdout.split("\n")[0].split()[-1]
    return version, shlex.split(run([status, "--config"], capture=True, quiet=True).stdout)


def cmd_build(args) -> None:
    if not (POSTGRES_SRC / "configure").exists():
        sys.exit("postgres/ is empty: git submodule update --init")
    stale = False
    if not args.extensions_only:
        BUILD.mkdir(exist_ok=True)
        flags = [f"--prefix={BUILD}", "--with-zlib", "--with-openssl", PG_CFLAGS]
        if args.no_readline:
            flags.append("--without-readline")
        if args.with_python:
            flags.append("--with-python")
        prev = configured()
        # The build does not follow header dependencies: another release, or other compiler
        # flags, needs every file compiled again. Unless --reconfigure, keep its other options.
        stale = prev is not None and (prev[0] != source_version() or PG_CFLAGS not in prev[1])
        if stale:
            log(f"postgres_build/ is PostgreSQL {prev[0]} configured with {' '.join(prev[1])}; "
                f"postgres/ is {source_version()}, to build with {PG_CFLAGS}: building again from clean")
            if not args.reconfigure:
                flags = [o for o in prev[1] if not o.startswith("CFLAGS=")] + [PG_CFLAGS]
            run(["make", "distclean"], cwd=BUILD)
        if prev is None or stale or args.reconfigure:
            run([POSTGRES_SRC / "configure", *flags], cwd=BUILD)
        run(["make", f"-j{args.jobs}"], cwd=BUILD)
        run(["make", "install"], cwd=BUILD)
    if shutil.which("cargo") is None:
        sys.exit("cargo not found: install Rust (https://rustup.rs)")
    pg_config = BIN / "pg_config"
    env = cargo_env(pg_config)
    if stale:   # pgrx makes its bindings again only when the path of pg_config changes
        run(["cargo", "clean", "-p", "pgrx-pg-sys"], cwd=EXTENSION, env=env)
    if not args.no_schema and cargo_pgrx():
        sql = extension_sql(EXTENSION, pg_config)
        if sql != extension_sql_file(EXTENSION).read_text():
            extension_sql_file(EXTENSION).write_text(sql)
            log(f"{extension_sql_file(EXTENSION).relative_to(ROOT)} changed: commit it with the Rust code")
    run(["cargo", "build", "--release", "--lib"], cwd=EXTENSION, env=env)
    install_extension(EXTENSION, pg_config)
    log("build complete", "OK")


# The extension -------------------------------------------------------------------------------
# A plain `cargo build` makes the library; its SQL (the CREATE FUNCTION statements of its
# #[pg_extern] functions) is in the repository, so that nodes need no cargo-pgrx, which takes
# long to build and builds the extension a second time to write the SQL. Where cargo-pgrx is
# installed, `build` writes that file again from the Rust code (tests/test_12_manager.py checks
# that it is current).

def cargo_env(pg_config: Path) -> dict:
    """pgrx finds PostgreSQL through PGRX_PG_CONFIG_PATH, without `cargo pgrx init`."""
    return {**os.environ, "PGRX_PG_CONFIG_PATH": str(pg_config)}


def cargo_field(path: Path, pattern: str) -> str:
    m = re.search(pattern, path.read_text(), re.M)
    if not m:
        sys.exit(f"{path}: no {pattern}")
    return m.group(1)


def pgrx_version(ext: Path) -> str:
    return cargo_field(ext / "Cargo.lock", r'^name = "pgrx"\nversion = "([^"]+)"')


def cargo_pgrx(ext: Path = EXTENSION) -> bool:
    """Is the cargo-pgrx of the extension's pgrx installed? Another release writes other SQL."""
    want = f"cargo-pgrx {pgrx_version(ext)}"
    r = subprocess.run(["cargo", "pgrx", "--version"], capture_output=True, text=True)
    if r.returncode:
        return False
    if r.stdout.strip() != want:
        log(f"{r.stdout.strip()} is installed, not {want}: keeping the extension's SQL as it is", "WARN")
        return False
    return True


def extension_sql_file(ext: Path) -> Path:
    return ext / f"{ext.name}.sql"


def extension_sql(ext: Path, pg_config: Path) -> str:
    """The extension's SQL as cargo-pgrx writes it from the Rust code, without the comments that
    name where each item is in the source, which change whenever lines move."""
    out = ext / "target" / "schema.sql" if "CARGO_TARGET_DIR" not in os.environ else \
        Path(os.environ["CARGO_TARGET_DIR"]) / "schema.sql"
    out.parent.mkdir(parents=True, exist_ok=True)
    run(["cargo", "pgrx", "schema", "-c", pg_config, "-o", out], cwd=ext, env=cargo_env(pg_config))
    lines = [l for l in out.read_text().splitlines() if not l.startswith("--")]
    return (f"-- {ext.name}'s functions: written by `./sqlchain.py build` with `cargo pgrx schema`, from\n"
            f"-- the Rust code. Do not edit.\n\n" + re.sub(r"\n{3,}", "\n\n", "\n".join(lines).strip()) + "\n")


def install_extension(ext: Path, pg_config: Path) -> None:
    """Install the library, control file and SQL as `cargo pgrx install` does. Each file is
    written beside its destination and renamed over it, so that running PostgreSQL processes
    keep the library they loaded and new ones see a whole file."""
    def config(opt):
        return Path(run([pg_config, opt], capture=True, quiet=True).stdout.strip())
    name, version = ext.name, cargo_field(ext / "Cargo.toml", r'^version = "([^"]+)"')
    meta = json.loads(run(["cargo", "metadata", "--format-version", "1", "--no-deps"], cwd=ext,
                          capture=True, quiet=True).stdout)
    suffix = ".dylib" if sys.platform == "darwin" else ".so"
    library = Path(meta["target_directory"]) / "release" / f"lib{name}{suffix}"
    control = (ext / f"{name}.control").read_text().replace("@CARGO_VERSION@", version)
    share = config("--sharedir") / "extension"
    for dst, data in [(config("--pkglibdir") / f"{name}{suffix}", library.read_bytes()),
                      (share / f"{name}--{version}.sql", extension_sql_file(ext).read_bytes()),
                      (share / f"{name}.control", control.encode())]:
        tmp = dst.with_name(f".{dst.name}.{os.getpid()}")
        tmp.write_bytes(data)
        tmp.chmod(0o755 if dst.suffix == suffix else 0o644)
        os.replace(tmp, dst)
        log(f"installed {dst}")


def load_genesis(args) -> dict:
    if getattr(args, "network", None):
        from sqlchaind import networks
        with open(networks.get(args.network).genesis_file) as f:
            return json.load(f)
    if args.join:
        import httpx
        url = args.join.rstrip("/") + "/genesis"
        try:
            return httpx.get(url, timeout=10).raise_for_status().json()
        except (httpx.HTTPError, ValueError) as e:
            sys.exit(f"cannot fetch the genesis from {url}: {e}")
    with open(args.genesis or GENESIS_DIR / "local.json") as f:
        return json.load(f)


def node_key(args):
    """The node's key: signs the blocks it builds, and receives their fee share and the fees of
    the queries it serves. A new random key unless one is given."""
    from sqlchaind.keys import Key
    if args.key_file:
        return Key.from_hex(Path(args.key_file).read_text().strip())
    if args.key_index is not None:
        return Key.from_mnemonic(index=args.key_index)
    return Key.random()


def cmd_init(args, n: int | None = None) -> NodeDir:
    import psycopg

    nd = NodeDir(args.node if n is None else n)
    network = getattr(args, "network", None)
    if network and (args.join or args.genesis):
        sys.exit("--network names the genesis: no --join or --genesis with it")
    if nd.data.exists():
        if not args.force:
            sys.exit(f"{nd.data.name} already exists; `init --force` (or `wipe -n {nd.n}`) deletes it first")
        if not wipe(nd, args.yes):
            sys.exit("not wiped")
    genesis = load_genesis(args)
    key = node_key(args)
    nd.run.mkdir(parents=True, exist_ok=True)
    nd.key_file.write_text(key.priv.hex() + "\n")
    nd.key_file.chmod(0o600)
    options = {}
    if network:
        from sqlchaind import networks
        net = networks.get(network)
        options = {"network": net.name, "api_host": getattr(args, "api_host", None) or "0.0.0.0",
                   "api_port": getattr(args, "api_port", None) or net.port}
    elif getattr(args, "api_port", None):
        options["api_port"] = args.api_port
    faucet = faucet_options(args, nd)
    if faucet:
        options["faucet"] = faucet
    nd.save_options(options)
    nd = NodeDir(nd.n)

    initdb(nd.data, "-U", "root", "--no-locale", "-E", "UTF8", "-A", "trust")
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
        settings = {"node_pub": key.pub.hex(), "free_reads": "on" if args.free_reads else "off"}
        if args.public_url or not network:      # a network node is announced where its peers see it
            settings["public_url"] = args.public_url or nd.api_url
        seeds = args.seeds or (args.join.rstrip("/") if args.join else None)
        if network:
            settings["network"] = network
            seeds = args.seeds or ",".join(networks.get(network).seeds)
        if seeds:
            settings["seeds"] = seeds
        if args.keep_blocks:
            settings["keep_blocks"] = str(args.keep_blocks)
        c.execute("SELECT sqlchain.configure_node(%s)", [json.dumps(settings)])
        c.commit()
    if args.join:
        import httpx
        theirs = httpx.get(args.join.rstrip("/") + "/status", timeout=10).json()["chain_id"]
        if theirs != chain_id:
            sys.exit(f"chain_id {chain_id} differs from {args.join}'s {theirs}: different PostgreSQL build?")
    log(f"node {nd.n}: chain {chain_id[:16]}…, PostgreSQL on 127.0.0.1:{nd.pg_port}, "
        f"node key {key.pub.hex()[:16]}… in {nd.key_file.relative_to(ROOT)}", "OK")
    if network:
        log(f"node {nd.n}: {network} network, API on {nd.api_host}:{nd.api_port}, seeds {seeds}")
    if faucet:
        log(f"node {nd.n}: faucet from {faucet['key_file']}; fund it by mining to that key: "
            f"python -m sqlchaind miner --api {nd.api_url} --key-file {faucet['key_file']}")
    return nd


def faucet_options(args, nd: NodeDir) -> dict | None:
    """The faucet the node runs (sqlchaind/faucet.py), from --faucet / --faucet-key-file /
    --faucet-amount / --faucet-per-minute; None without one. --faucet makes a key for it in
    run/nodeN/faucet.key."""
    key_file = getattr(args, "faucet_key_file", None)
    if getattr(args, "faucet", False) and not key_file:
        key_file = nd.run / "faucet.key"
        if not key_file.exists():
            from sqlchaind.keys import Key
            nd.run.mkdir(parents=True, exist_ok=True)
            key_file.write_text(Key.random().priv.hex() + "\n")
            key_file.chmod(0o600)
    if not key_file:
        return None
    key_file = Path(key_file).resolve()
    if not key_file.exists():
        sys.exit(f"no faucet key file {key_file}")
    out = {"key_file": str(key_file), "amount": getattr(args, "faucet_amount", None) or 10**9}
    if getattr(args, "faucet_per_minute", None):
        out["per_minute"] = args.faucet_per_minute
    return out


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
        options = dict(nd.options)
        if getattr(args, "no_faucet", False):
            options.pop("faucet", None)
        elif faucet := faucet_options(args, nd):
            options["faucet"] = faucet
        if options != nd.options:
            nd.save_options(options)
        pg_start(nd)
        if not args.no_daemon:
            daemon_start(nd)
    if args.all and args.miner and not args.no_daemon:
        miners_start(local_miners(), args.workers)


def local_miners() -> int:
    """How many miners `local` set up (run/miners)."""
    try:
        return int((RUN / "miners").read_text())
    except (OSError, ValueError):
        return 0


def miners_start(count: int, workers: int) -> None:
    """The miners of a local network: miner k mines on node k mod N with key MINER_KEY_INDEX + k
    of the development mnemonic."""
    nodes = [nd for nd in NodeDir.all() if nd.daemon_pid()]
    if not nodes:
        return
    for k in range(count):
        pid_file = RUN / f"miner{k}.pid"
        if _alive(pid_file):
            continue
        nd = nodes[k % len(nodes)]
        out = open(RUN / f"miner{k}.log", "a")
        p = subprocess.Popen([sys.executable, "-m", "sqlchaind", "miner", "--api", nd.api_url,
                              "--key-index", str(MINER_KEY_INDEX + k), "--workers", str(workers)],
                             cwd=ROOT, stdout=out, stderr=subprocess.STDOUT, start_new_session=True)
        pid_file.write_text(str(p.pid))
        log(f"miner {k} started on node {nd.n} (log: {RUN / f'miner{k}.log'})")


def cmd_stop(args) -> None:
    if getattr(args, "all", False):
        for pid_file in RUN.glob("miner*.pid"):
            stop_pid(pid_file)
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
                line += (f", height {s['height']} ({s['tip_hash'][:12]}…, final {s.get('final_height')}), "
                         f"difficulty {s.get('difficulty')} (next retarget at {s.get('next_retarget')}), "
                         f"{s['accounts']} accounts, pool {s['pool']}, peers {s['peers']} — {nd.api_url}")
                if s.get("sync_error"):
                    line += f"\n    SYNC ERROR: {s['sync_error']}"
            except (httpx.HTTPError, KeyError, ValueError):
                line += ", daemon not answering"
        else:
            line += ", daemon down"
        print(line)
    for pid in sorted(RUN.glob("miner*.pid")):
        if _alive(pid):
            print(f"{pid.stem}: pid {pid.read_text().strip()}, log {RUN / (pid.stem + '.log')}")


def cmd_local(args) -> None:
    """Equal nodes 0…N-1 on genesis/local.json (node 0 is everyone's seed), all started, and
    miners spread over them."""
    first = NodeDir(0)
    args.public_url = None                    # each node announces its own local URL
    args.key_file, args.key_index, args.join = None, None, None
    if first.data.exists() and not args.force:
        pg_start(first)
        if not is_chain_node(first):
            sys.exit(f"{first.data.name} holds a database that is not a SQLChain node of this version "
                     f"(an old schema?).\n`./sqlchain.py local --force` replaces it (asks first); "
                     f"`./sqlchain.py stop` stops it.")
    for i in range(args.nodes):
        nd = NodeDir(i)
        if not nd.data.exists() or args.force:
            args.seeds = None if i == 0 else first.api_url
            cmd_init(args, i)
    for i in range(args.nodes):
        pg_start(NodeDir(i))
        daemon_start(NodeDir(i))
    (RUN / "miners").write_text(str(args.miners))
    if args.miner:
        miners_start(args.miners, args.workers)
    print()
    cmd_status(args)
    print(f"\nTry: python -m sqlchaind wallet --api {NodeDir(args.nodes - 1).api_url} "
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
    """Write genesis/<name>.json for a new chain: the local chain's rules, a new timestamp, the
    given difficulty and allocations. Nodes join with `init --genesis FILE --seeds URL`."""
    out = GENESIS_DIR / f"{args.name}.json"
    if out.exists() and not args.force:
        sys.exit(f"{out} exists (--force to overwrite)")
    with open(GENESIS_DIR / "local.json") as f:
        base = json.load(f)
    allocations = []
    for a in args.alloc:
        pub, _, credits = a.partition(":")
        allocations.append({"pub": pub, "credits": int(credits)})
    doc = {"timestamp": int(time.time() * 1000),
           "config": {**base["config"], "initial_difficulty": args.difficulty},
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
    p.add_argument("--no-schema", action="store_true",
                   help="do not write the extension's SQL again with cargo-pgrx, if installed")

    def init_args(p, single=True):
        if single:
            p.add_argument("-n", "--node", type=int, default=0)
        p.add_argument("--genesis", help="genesis file (default genesis/local.json)")
        p.add_argument("--join", metavar="URL", help="join this node's chain (fetches its genesis; "
                                                     "it is the seed unless --seeds is given)")
        p.add_argument("--seeds", help="comma-separated peer URLs")
        p.add_argument("--public-url", metavar="URL",
                       help="URL other nodes reach this node at (default: its local API URL)")
        p.add_argument("--key-file", help="node key (hex private key)")
        p.add_argument("--key-index", type=int, help="node key from the development mnemonic")
        p.add_argument("--free-reads", action=argparse.BooleanOptionalAction, default=True)
        p.add_argument("--keep-blocks", type=int, help="prune transaction bodies older than this")
        p.add_argument("--force", action="store_true", help="delete an existing node first")
        p.add_argument("--yes", "-y", action="store_true", help="do not ask before deleting")
        if single:
            p.add_argument("--network", choices=["main", "test"],
                           help="join the public main network (port 2009) or test network (port 2010)")
            p.add_argument("--api-port", type=int, help="the API's port (default 8400+N, or the network's)")
            p.add_argument("--api-host", help="the API's address (default 0.0.0.0 on a network)")
            faucet_args(p)

    def faucet_args(p):
        p.add_argument("--faucet", action="store_true", help="run a faucet from a new key, run/nodeN/faucet.key")
        p.add_argument("--faucet-key-file", help="run a faucet that sends credits from this key")
        p.add_argument("--faucet-amount", type=int, help="credits per faucet request (default 10^9)")
        p.add_argument("--faucet-per-minute", type=int,
                       help="most credits the faucet sends per minute (default 10 requests' worth)")

    init_args(sub.add_parser("init", help="create a node"))
    p = sub.add_parser("local", help="init and start a local network")
    init_args(p, single=False)
    p.add_argument("--nodes", type=int, default=3, help="how many nodes (default 3)")
    p.add_argument("--miners", type=int, default=1, help="how many miners, spread over the nodes")
    p.add_argument("--miner", action=argparse.BooleanOptionalAction, default=True,
                   help="start the miners (default)")
    p.add_argument("--workers", type=int, default=1, help="processes per miner")

    for name in ("start", "stop"):
        p = sub.add_parser(name, help=f"{name} PostgreSQL and the node daemon")
        p.add_argument("-n", "--node", type=int, default=0)
        p.add_argument("--all", action="store_true")
        if name == "start":
            p.add_argument("--no-daemon", action="store_true", help="PostgreSQL only")
            faucet_args(p)
            p.add_argument("--no-faucet", action="store_true", help="stop running the node's faucet")
            p.add_argument("--miner", action=argparse.BooleanOptionalAction, default=True,
                           help="with --all: the miners of `local` too (default)")
            p.add_argument("--workers", type=int, default=1, help="processes per miner")
    sub.add_parser("status", help="all nodes")
    p = sub.add_parser("psql", help="psql as root on a node")
    p.add_argument("-n", "--node", type=int, default=0)
    p.add_argument("psql_args", nargs=argparse.REMAINDER)
    p = sub.add_parser("wipe", help="delete a node")
    p.add_argument("-n", "--node", type=int, required=True)
    p.add_argument("--yes", "-y", action="store_true")
    p = sub.add_parser("genesis", help="create a genesis file for a new chain")
    p.add_argument("--name", required=True)
    p.add_argument("--alloc", action="append", default=[], metavar="PUB:CREDITS")
    p.add_argument("--difficulty", type=int, default=1 << 22,
                   help="initial difficulty: expected hashes per block (default 2^22, about 8 s for "
                        "one miner process); it is retargeted every 60 blocks")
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

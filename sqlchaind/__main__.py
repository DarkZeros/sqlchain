"""sqlchaind command line.

    python -m sqlchaind api    --db DSN [--listen 127.0.0.1:8400] --key-file F    API daemon
    python -m sqlchaind net    --db DSN --admin-db DSN                          network daemon
    python -m sqlchaind node   --db DSN --admin-db DSN [--listen …] --key-file F  both in one process
                               [--faucet-key-file F --faucet-amount N --faucet-per-minute N]
    python -m sqlchaind miner  --api URL (--key-index N | --key-file F | --pub HEX) [--workers N]
                               [--rate 2M] [--cpu 50]                       miner
    python -m sqlchaind miner  --benchmark [--workers N]                     this machine's hash rate
    python -m sqlchaind wallet --api URL (--key-index N | --key-file F) <command> …

Keys: --key-file holds a hex private key; --key-index N derives key N from --mnemonic (by
default the public development mnemonic: for local chains only). The API's key is the node key:
it signs the blocks the node builds, and must match the node_pub setting.

--admin-db is a superuser connection to the node's cluster: the network daemon keeps a
checkpoint database with it and switches branches (sqlchaind/checkpoint.py). Without it a node
can only extend its chain.

--listen 0.0.0.0:2009 serves other machines. A node that listens on a public address and has no
public_url setting is announced to its peers at the address they see it at, on that port.

--faucet-key-file runs a faucet (sqlchaind/faucet.py): POST /faucet sends --faucet-amount
credits from that key to a new account, at most --faucet-per-minute credits a minute.
"""

from __future__ import annotations

import argparse
import json
import logging
import os
import signal
import sys
import threading

from .keys import DEFAULT_MNEMONIC, Key


def load_key(args, required: bool = True) -> Key | None:
    if getattr(args, "key_file", None):
        with open(args.key_file) as f:
            return Key.from_hex(f.read().strip())
    if getattr(args, "key_index", None) is not None:
        return Key.from_mnemonic(args.mnemonic or DEFAULT_MNEMONIC, index=args.key_index)
    if required:
        sys.exit("a key is needed: --key-file FILE or --key-index N")
    return None


def key_args(p: argparse.ArgumentParser) -> None:
    p.add_argument("--key-file", help="file with a hex private key")
    p.add_argument("--key-index", type=int, help="derive key N from --mnemonic")
    p.add_argument("--mnemonic", default=os.environ.get("SQLCHAIN_MNEMONIC"),
                   help="BIP39 mnemonic (default: the public development one)")


def db_arg(p: argparse.ArgumentParser) -> None:
    p.add_argument("--db", default=os.environ.get("SQLCHAIN_DB", "postgresql://sqlchain_node@127.0.0.1:5400/sqlchain"),
                   help="node database, as sqlchain_node (env SQLCHAIN_DB)")


def api_arg(p: argparse.ArgumentParser) -> None:
    p.add_argument("--api", default=os.environ.get("SQLCHAIN_API", "http://127.0.0.1:8400"),
                   help="node API URL (env SQLCHAIN_API)")


def admin_arg(p: argparse.ArgumentParser) -> None:
    p.add_argument("--admin-db", default=os.environ.get("SQLCHAIN_ADMIN_DB"),
                   help="superuser connection to the node's cluster, for checkpoints and "
                        "reorganisations (env SQLCHAIN_ADMIN_DB)")


def net_daemon(chain, args, wake: threading.Event | None = None):
    from .checkpoint import Databases, database_of
    from .net import NetDaemon

    dbs = None
    if args.admin_db:
        dbs = Databases(args.admin_db, database_of(args.db))
    else:
        logging.warning("no --admin-db: this node cannot switch to another branch of the chain")
    return NetDaemon(chain, dbs, interval=args.interval, wake=wake, announce_port=announce_port(args))


def announce_port(args) -> int | None:
    """The API's port, if it listens where other machines can reach it."""
    host, _, port = getattr(args, "listen", "").rpartition(":")
    host = host.strip("[]")
    if not port.isdigit() or host in ("", "127.0.0.1", "localhost", "::1") or host.startswith("127."):
        return None
    return int(port)


def faucet(chain, args):
    if not args.faucet_key_file:
        return None
    from .faucet import Faucet
    with open(args.faucet_key_file) as f:
        key = Key.from_hex(f.read().strip())
    per_minute = args.faucet_per_minute or 10 * args.faucet_amount
    logging.info("faucet %s: %d credits per request, at most %d a minute", key.pub.hex(),
                 args.faucet_amount, per_minute)
    return Faucet(chain, key, args.faucet_amount, per_minute)


def serve(args, with_net: bool) -> None:
    import uvicorn

    from .api import Node, create_app
    from .db import Chain

    chain = Chain(args.db)
    wake = threading.Event()
    node = Node(chain, load_key(args, required=False), on_block=wake.set, faucet=faucet(chain, args))
    node_pub = chain.status().get("node_pub")
    if node.key is None:
        logging.warning("no key: this node builds no blocks (miners cannot use it)")
    elif node_pub and node.key.pub.hex() != node_pub:
        sys.exit(f"the key {node.key.pub.hex()} is not this node's node_pub {node_pub}")
    stop = threading.Event()
    if with_net:
        threading.Thread(target=net_daemon(chain, args, wake).run, args=(stop,),
                         daemon=True, name="net").start()
    host, _, port = args.listen.rpartition(":")
    try:
        uvicorn.run(create_app(node), host=host or "127.0.0.1", port=int(port), log_level="info")
    finally:
        stop.set()


def main(argv=None) -> None:
    ap = argparse.ArgumentParser(prog="sqlchaind", description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("-v", "--verbose", action="store_true")
    sub = ap.add_subparsers(dest="cmd", required=True)

    for name in ("api", "node"):
        p = sub.add_parser(name, help="API daemon" + (" and network daemon" if name == "node" else ""))
        db_arg(p)
        key_args(p)
        p.add_argument("--listen", default="127.0.0.1:8400",
                       help="host:port (0.0.0.0:2009 for the main network, 0.0.0.0:2010 for the test network)")
        p.add_argument("--interval", type=float, default=0.5, help="network round, seconds")
        admin_arg(p)
        p.add_argument("--faucet-key-file", help="run a faucet that sends credits from this key")
        p.add_argument("--faucet-amount", type=int, default=10**9, help="credits per faucet request")
        p.add_argument("--faucet-per-minute", type=int,
                       help="most credits the faucet sends per minute (default 10 requests' worth)")

    p = sub.add_parser("net", help="network daemon")
    db_arg(p)
    admin_arg(p)
    p.add_argument("--interval", type=float, default=0.5)

    p = sub.add_parser("miner", help="mine blocks on a node's templates")
    api_arg(p)
    key_args(p)
    p.add_argument("--pub", help="miner public key (hex), instead of a key")
    p.add_argument("--workers", type=int, default=1, help="cores to mine on (default 1)")
    p.add_argument("--rate", type=hash_rate, metavar="H/S",
                   help="at most this many hashes per second over all workers (e.g. 500k, 2M)")
    p.add_argument("--cpu", type=float, metavar="PERCENT",
                   help="use at most this share of each worker's core (1-100)")
    p.add_argument("--python", action="store_true", help="hash in Python, not the compiled search")
    p.add_argument("--blocks", type=int, help="stop after N blocks")
    p.add_argument("--benchmark", action="store_true", help="print this machine's hash rate and exit")

    p = sub.add_parser("wallet", help="keys, balances and transactions")
    api_arg(p)
    key_args(p)
    p.add_argument("--fee", type=int, help="fee (default: the minimum)")
    p.add_argument("--no-wait", action="store_true",
                   help="exec, transfer: return once the node pooled it, not when a block includes it")
    w = p.add_subparsers(dest="wcmd", required=True)
    w.add_parser("keygen", help="print a new random private key")
    w.add_parser("address", help="print the public key")
    w.add_parser("status", help="node status")
    a = w.add_parser("account", help="account of this key, or of an id / public key")
    a.add_argument("ref", nargs="?")
    for name in ("exec", "query", "read"):
        x = w.add_parser(name, help={"exec": "run SQL (signed, paid, recorded)",
                                     "query": "read-only SQL (signed, paid to the node)",
                                     "read": "free read-only SQL, if the node allows it"}[name])
        x.add_argument("sql")
    t = w.add_parser("transfer", help="send credits")
    t.add_argument("to_pub")
    t.add_argument("amount", type=int)
    w.add_parser("faucet", help="credits for this key from the node's faucet (creates its account)")
    lg = w.add_parser("log", help="latest log entries")
    lg.add_argument("--limit", type=int, default=20)
    lg.add_argument("--mine", action="store_true", help="only this key's account")
    tx = w.add_parser("tx", help="where a transaction is")
    tx.add_argument("tx_hash")

    args = ap.parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    if not args.verbose:
        logging.getLogger("httpx").setLevel(logging.WARNING)

    if args.cmd in ("api", "node"):
        serve(args, with_net=args.cmd == "node")
    elif args.cmd == "net":
        from .db import Chain
        net_daemon(Chain(args.db), args).run()
    elif args.cmd == "miner":
        miner(args)
    else:
        wallet(args)


def hash_rate(v: str) -> float:
    """500, 500k, 2M, 1.5G (hashes per second)."""
    m = {"k": 1e3, "m": 1e6, "g": 1e9}
    v = v.strip().lower().removesuffix("h/s").removesuffix("/s")
    try:
        r = float(v[:-1]) * m[v[-1]] if v and v[-1] in m else float(v)
    except ValueError:
        raise argparse.ArgumentTypeError(f"not a hash rate: {v!r} (e.g. 500k, 2M)") from None
    if r <= 0:
        raise argparse.ArgumentTypeError("the hash rate must be positive")
    return r


def miner(args) -> None:
    from . import powsearch
    from .client import Client
    from .miner import Miner, Throttle, benchmark, describe_rate

    if args.cpu is not None and not 0 < args.cpu <= 100:
        sys.exit("--cpu is a percentage: 1 to 100")
    throttle = None
    if args.rate or args.cpu:
        throttle = Throttle(rate=args.rate, cpu=args.cpu / 100 if args.cpu else None)
    native = False if args.python else None
    engine = "Python" if args.python or powsearch.load() is None else "native"
    if args.benchmark:
        r = benchmark(3.0, args.workers, native, throttle)
        print(f"{describe_rate(r)} ({engine} search, {args.workers} worker{'s' * (args.workers > 1)})")
        return
    pub = bytes.fromhex(args.pub) if args.pub else load_key(args).pub
    logging.info("mining for %s at %s: %d worker%s, %s search%s", pub.hex(), args.api, args.workers,
                 "s" * (args.workers > 1), engine,
                 "" if throttle is None else ", limited to " + ", ".join(
                     ([describe_rate(args.rate)] if args.rate else []) + ([f"{args.cpu:g}% CPU"] if args.cpu else [])))
    signal.signal(signal.SIGTERM, _interrupt)      # stop the workers too (`sqlchain.py stop`)
    try:
        Miner(Client(args.api), pub, workers=args.workers, throttle=throttle, native=native).run(args.blocks)
    except KeyboardInterrupt:
        pass


def _interrupt(*_) -> None:
    raise KeyboardInterrupt


def wallet(args) -> None:
    from .client import ApiError, Client

    if args.wcmd == "keygen":
        k = Key.random()
        print(json.dumps({"private_key": k.priv.hex(), "pub": k.pub.hex()}, indent=2))
        return
    key = load_key(args, required=args.wcmd in ("address", "exec", "query", "transfer", "faucet"))
    if args.wcmd == "address":
        print(key.pub.hex())
        return
    c = Client(args.api, key)
    fee = {"fee": args.fee} if args.fee is not None else {}
    try:
        if args.wcmd == "status":
            out = c.status()
        elif args.wcmd == "account":
            out = c.account(args.ref or (key.pub if key else None))
            if out is None:
                sys.exit("no account (it is created when it first receives credits)")
        elif args.wcmd == "exec":
            out = c.exec(args.sql, wait=not args.no_wait, **fee)
        elif args.wcmd == "query":
            out = c.query(args.sql, **fee)
        elif args.wcmd == "read":
            out = c.read(args.sql)
        elif args.wcmd == "transfer":
            out = c.transfer(args.to_pub, args.amount, wait=not args.no_wait, **fee)
        elif args.wcmd == "faucet":
            out = c.faucet(wait=not args.no_wait)
        elif args.wcmd == "log":
            acc = c.account() if args.mine else None
            out = c.log(limit=args.limit, acc_id=acc["id"] if acc else None)
        else:
            out = c.tx_status(args.tx_hash)
    except ApiError as e:
        sys.exit(f"error: {e}")
    print(json.dumps(out, indent=2))


if __name__ == "__main__":
    main()

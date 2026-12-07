"""sqlchaind command line.

    python -m sqlchaind api    --db DSN [--listen 127.0.0.1:8400] [--key-file F]   API daemon
    python -m sqlchaind net    --db DSN [--interval 1]                            network daemon
    python -m sqlchaind node   --db DSN [--listen …] [--key-file F]               both in one process
    python -m sqlchaind miner  --api URL (--key-index N | --key-file F | --pub HEX) [--workers N]
    python -m sqlchaind wallet --api URL (--key-index N | --key-file F) <command> …

Keys: --key-file holds a hex private key; --key-index N derives key N from --mnemonic (by
default the public development mnemonic: for local chains only).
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


def serve(args, with_net: bool) -> None:
    import uvicorn

    from .api import Node, create_app
    from .db import Chain
    from .net import NetDaemon

    chain = Chain(args.db)
    node = Node(chain, load_key(args, required=False))
    st = chain.status()
    if node.role == "producer":
        if node.key is None:
            logging.warning("no key: this producer cannot sign blocks, so it cannot be mined")
        elif node.key.pub.hex() != st["config"]["producer_pub"]:
            sys.exit(f"the key {node.key.pub.hex()} is not this chain's producer_pub "
                     f"{st['config']['producer_pub']}")
    stop = threading.Event()
    if with_net:
        threading.Thread(target=NetDaemon(chain, interval=args.interval).run, args=(stop,),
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
        p.add_argument("--listen", default="127.0.0.1:8400", help="host:port")
        p.add_argument("--interval", type=float, default=1.0, help="network round, seconds")

    p = sub.add_parser("net", help="network daemon")
    db_arg(p)
    p.add_argument("--interval", type=float, default=1.0)

    p = sub.add_parser("miner", help="mine blocks for a producer")
    api_arg(p)
    key_args(p)
    p.add_argument("--pub", help="miner public key (hex), instead of a key")
    p.add_argument("--workers", type=int, default=max(1, (os.cpu_count() or 2) // 2))
    p.add_argument("--blocks", type=int, help="stop after N blocks")

    p = sub.add_parser("wallet", help="keys, balances and transactions")
    api_arg(p)
    key_args(p)
    p.add_argument("--fee", type=int, help="fee (default: the minimum)")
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
        from .net import NetDaemon
        NetDaemon(Chain(args.db), interval=args.interval).run()
    elif args.cmd == "miner":
        from .client import Client
        from .miner import Miner
        pub = bytes.fromhex(args.pub) if args.pub else load_key(args).pub
        logging.info("mining for %s with %d workers at %s", pub.hex(), args.workers, args.api)
        signal.signal(signal.SIGTERM, _interrupt)      # stop the workers too (`sqlchain.py stop`)
        try:
            Miner(Client(args.api), pub, workers=args.workers).run(args.blocks)
        except KeyboardInterrupt:
            pass
    else:
        wallet(args)


def _interrupt(*_) -> None:
    raise KeyboardInterrupt


def wallet(args) -> None:
    from .client import ApiError, Client

    if args.wcmd == "keygen":
        k = Key.random()
        print(json.dumps({"private_key": k.priv.hex(), "pub": k.pub.hex()}, indent=2))
        return
    key = load_key(args, required=args.wcmd in ("address", "exec", "query", "transfer"))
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
            out = c.exec(args.sql, **fee)
        elif args.wcmd == "query":
            out = c.query(args.sql, **fee)
        elif args.wcmd == "read":
            out = c.read(args.sql)
        elif args.wcmd == "transfer":
            out = c.transfer(args.to_pub, args.amount, **fee)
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

"""A throwaway network for the clients' live tests (android/e2e.sh): up to three nodes on
temporary clusters, a faucet on the first, a miner that mines whenever the first node's pool is
not empty, free reads on, and the development keys 1 and 2 funded (the Kotlin LiveNodeTest uses them). Runs
until interrupted, then deletes everything it made.

    python tests/live_network.py [--nodes 3] [--ready-file F]

Once the nodes serve, it prints their URLs and writes their API ports to F, separated by spaces.
It uses the PostgreSQL binaries the tests use (SQLCHAIN_PG_BIN, default postgres_build/bin), and
only temporary data directories.
"""

from __future__ import annotations

import argparse
import os
import shutil
import signal
import sys
import tempfile
import threading
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE.parent)]

import psycopg  # noqa: E402

import conftest as C  # noqa: E402
from sqlchaind.faucet import Faucet  # noqa: E402
from sqlchaind.keys import Key  # noqa: E402

FAUCET = Key.from_mnemonic(index=20)
NODE_KEYS = (C.SERVER, C.SERVER2, C.SERVER3)


def pristine(base: Path) -> Path:
    """A stopped cluster with the chain schema and no genesis (what the tests' fixture makes)."""
    d = base / "pristine"
    C.pg("initdb", "-D", d, "-U", "root", "--no-locale", "-E", "UTF8", "-A", "trust")
    port = C.free_port()
    C.pg("pg_ctl", "-D", d, "-l", base / "pristine.log", "-w", "start",
         "-o", f"-p {port} -c listen_addresses=127.0.0.1 -c unix_socket_directories=''")
    try:
        with psycopg.connect(host="127.0.0.1", port=port, user="root", dbname="postgres",
                             autocommit=True) as c:
            c.execute("CREATE DATABASE sqlchain")
        with psycopg.connect(host="127.0.0.1", port=port, user="root", dbname="sqlchain") as c:
            for f in sorted((C.ROOT / "db").glob("*.sql")):
                c.execute(f.read_text())
            c.commit()
    finally:
        C.pg("pg_ctl", "-D", d, "-m", "fast", "stop")
    return d


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    p.add_argument("--nodes", type=int, default=3, choices=range(1, len(NODE_KEYS) + 1))
    p.add_argument("--ready-file", type=Path, help="write the API ports here once the nodes serve")
    args = p.parse_args()
    if not (C.PG_BIN / "initdb").exists():
        sys.exit(f"no PostgreSQL binaries in {C.PG_BIN} (build them, or set SQLCHAIN_PG_BIN)")

    stop = threading.Event()
    for s in (signal.SIGINT, signal.SIGTERM):
        signal.signal(s, lambda *_: stop.set())
    base = Path(tempfile.mkdtemp(prefix="sqlchain-live-"))
    nodes, apis = [], []
    try:
        clean = pristine(base)
        doc = C.genesis(allocations=[(C.ALICE, 10**12), (C.BOB, 10**12), (FAUCET, 10**13)])
        for i, key in enumerate(NODE_KEYS[:args.nodes]):
            d = base / f"node{i}"
            shutil.copytree(clean, d)
            os.chmod(d, 0o700)
            n = C.Node(d, C.free_port())
            nodes.append(n)
            n.init(doc, node_key=key)
            a = C.Api(n, key)
            apis.append(a)
            # Free reads: the app reads others' posts, profiles and items with them (MESSAGING.md §3.4).
            a.configure(public_url=a.url, seeds=apis[0].url if i else "", free_reads="on")
            a.net(discover_every=5, pull_every=1)
        # 10^9 credits a request, at most 10 requests a minute.
        apis[0].api_node.faucet = Faucet(apis[0].chain, FAUCET, 10**9, 10**10)
        with C.running(*apis, interval=0.5), C.mining(apis[0]):
            print("serving:", " ".join(a.url for a in apis), "(faucet on the first)", flush=True)
            if args.ready_file:
                args.ready_file.write_text(" ".join(str(a.port) for a in apis) + "\n")
            while not stop.wait(1):
                pass
    finally:
        for a in apis:
            a.stop()
        for n in nodes:
            n.stop()
        shutil.rmtree(base, ignore_errors=True)
        print("stopped", flush=True)


if __name__ == "__main__":
    main()

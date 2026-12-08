"""Test fixtures: throwaway PostgreSQL nodes with the chain schema, keys, wallets, mining.

Every node is its own cluster (account roles are cluster-wide, and nodes make copies of their
database), listening on a free localhost port. The schema is applied once per session to a pristine cluster that is then copied for
each node, which keeps node creation well under a second.

PostgreSQL binaries come from $SQLCHAIN_PG_BIN or ../postgres_build/bin, and need the
pg_ecdsa_verify and sqlchain_exec extensions installed (`./sqlchain.py build`).
"""

from __future__ import annotations

import contextlib
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

import psycopg
import pytest

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from sqlchaind.keys import Key  # noqa: E402
from sqlchaind.db import ChainError  # noqa: E402  (.code: the SQLSTATE, SQ001…; .message)
from sqlchaind.tx import (Tx, entry_hash, header_hash, meets_difficulty, pow_hash,  # noqa: E402
                          seal_message, tx_root)

PG_BIN = Path(os.environ.get("SQLCHAIN_PG_BIN", ROOT / "postgres_build" / "bin"))

SERVER = Key.from_mnemonic(index=0)      # node key of test nodes: signs their blocks, gets fees
ALICE = Key.from_mnemonic(index=1)
BOB = Key.from_mnemonic(index=2)
CAROL = Key.from_mnemonic(index=3)
SERVER2 = Key.from_mnemonic(index=5)     # a second node's key
SERVER3 = Key.from_mnemonic(index=4)
MINER = Key.from_mnemonic(index=6)

TEST_CONFIG = dict(
    block_reward=10**12, server_fee_share_bp=5000, confirmations=3, block_rate_ms=10_000,
    initial_difficulty=256, min_difficulty=256, max_difficulty=256, retarget_blocks=60,
    max_future_ms=2000,
    min_fee_exec=1000, min_fee_query=100, min_fee_transfer=100, fee_per_byte=1,
    rent_per_kib_block=10, account_overhead_bytes=256, object_overhead_bytes=256,
    tx_timeout_ms=1000, max_payload_bytes=65536, max_result_rows=1000, query_window=100,
)
GENESIS_TS = 1_765_000_000_000


def genesis(allocations=None, **config) -> dict:
    if allocations is None:
        allocations = [(ALICE, 10**9), (BOB, 10**9)]
    return {"timestamp": GENESIS_TS, "config": {**TEST_CONFIG, **config},
            "allocations": [{"pub": k.pub.hex(), "credits": c} for k, c in allocations]}


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def pg(cmd: str, *args) -> None:
    subprocess.run([str(PG_BIN / cmd), *map(str, args)], check=True, capture_output=True, text=True)


class Node:
    """A running node: `su` is a superuser connection, `api` connects as sqlchain_node.
    `key` is its node key: it signs the blocks the node builds and receives their fee share."""

    def __init__(self, datadir: Path, port: int):
        self.datadir, self.port = datadir, port
        pg("pg_ctl", "-D", datadir, "-l", datadir / "server.log", "-w", "start",
           "-o", f"-p {port} -c listen_addresses=127.0.0.1 -c unix_socket_directories=''")
        self.su = self.connect("root")
        self.api = self.connect("sqlchain_node")
        self.key = SERVER
        self._engine = None

    def connect(self, user: str, db: str = "sqlchain") -> psycopg.Connection:
        return psycopg.connect(host="127.0.0.1", port=self.port, user=user, dbname=db, autocommit=True)

    def dsn(self, user: str = "sqlchain_node", db: str = "sqlchain") -> str:
        return f"postgresql://{user}@127.0.0.1:{self.port}/{db}"

    def reconnect(self) -> None:
        """New connections, after the node replaced its database (a checkpoint restore)."""
        for c in (self.su, self.api):
            c.close()
        self.su = self.connect("root")
        self.api = self.connect("sqlchain_node")

    def stop(self) -> None:
        if self._engine is not None:
            self._engine.chain.close()
        for c in (self.su, self.api):
            c.close()
        pg("pg_ctl", "-D", self.datadir, "-m", "immediate", "stop")

    # consensus --------------------------------------------------------------------------------

    def engine(self, admin: bool = True, **kw):
        """This node's consensus engine (fork choice; checkpoints if `admin`)."""
        if self._engine is None:
            from sqlchaind.checkpoint import Databases
            from sqlchaind.consensus import Consensus
            from sqlchaind.db import Chain
            dbs = Databases(self.dsn("root", "postgres")) if admin else None
            self._engine = Consensus(Chain(self.dsn(), max_size=2), dbs, **kw)
        return self._engine

    def receive(self, *blocks: dict, source: str = "test") -> list[dict]:
        """Blocks from elsewhere, stored for fork choice (header checks only)."""
        return [self.engine().add({"header": b["header"], "entries": b["entries"]}, source) for b in blocks]

    def step(self) -> dict:
        """One round of the consensus engine. After a reorganisation the database was replaced:
        the test connections are opened again."""
        out = self.engine().step()
        if "reorg" in out:
            self.reconnect()
        return out

    # chain calls ------------------------------------------------------------------------------

    def call(self, fn: str, *args, conn=None):
        """SELECT sqlchain.fn(args) as sqlchain_node; dict/list args are sent as JSON."""
        conn = conn or self.api
        args = [json.dumps(a) if isinstance(a, (dict, list)) else a for a in args]
        try:
            return conn.execute(f"SELECT sqlchain.{fn}({', '.join(['%s'] * len(args))})", args).fetchone()[0]
        except psycopg.Error as e:
            raise ChainError(e.diag.sqlstate or "", e.diag.message_primary or str(e)) from None

    def init(self, genesis_doc: dict, node_key: Key = SERVER, **settings) -> str:
        chain_id = self.call("init_genesis", genesis_doc, conn=self.su)
        self.call("configure_node", {"node_pub": node_key.pub.hex(), **settings}, conn=self.su)
        self.chain_id = bytes.fromhex(chain_id)
        self.key = node_key
        return chain_id

    def q(self, sql: str, *args):
        return self.su.execute(sql, args).fetchall()

    def q1(self, sql: str, *args):
        return self.su.execute(sql, args).fetchone()[0]

    def height(self) -> int:
        """The open block (the next one to be built)."""
        return self.q1("SELECT open_height FROM sqlchain.chain_state")

    def tip(self) -> int:
        return self.height() - 1

    def account(self, key: Key) -> dict | None:
        rows = self.su.execute(
            "SELECT id, credits, nonce, storage_bytes, rent_per_block, rent_paid_height, expires_at "
            "FROM sqlchain.ledger WHERE pub = %s", [key.pub]).fetchall()
        if not rows:
            return None
        cols = ("id", "credits", "nonce", "storage_bytes", "rent_per_block", "rent_paid_height", "expires_at")
        return dict(zip(cols, rows[0]))

    def credits(self, key: Key) -> int:
        a = self.account(key)
        return a["credits"] if a else 0

    def ledger(self):
        return self.q("SELECT id, pub, credits, nonce, storage_bytes, rent_per_block, rent_paid_height, "
                      "state_hash FROM sqlchain.ledger ORDER BY id")

    # blocks -----------------------------------------------------------------------------------

    def build(self, miner: Key = MINER, server: Key | None = None) -> dict:
        """A template from this node's pool (nothing is applied)."""
        return self.call("build_block", (server or self.key).pub.hex(), miner.pub.hex())

    def mine(self, miner: Key = MINER, server: Key | None = None, apply: bool = True) -> dict:
        """Build a block, sign it, find a nonce and (unless apply=False) import it here. Returns
        the block, with the template's "results" of its transactions."""
        b = complete(self.build(miner, server), server or self.key)
        if apply:
            self.import_block(b)
        return b

    def import_block(self, block: dict) -> dict:
        return self.call("import_block", {"header": block["header"], "entries": block["entries"]})

    def export(self, height: int):
        return self.call("block_export", height)

    def sync_from(self, other: "Node") -> int:
        """Import every block `other` has beyond this node's tip (same chain up to there)."""
        n = 0
        while (blk := other.export(self.height())) is not None:
            self.import_block(blk)
            n += 1
        return n


def reseal(block: dict, server: Key | None = None, **changes) -> dict:
    """The block with header changes, made consistent again: entry hashes and tx_root recomputed,
    re-hashed, signed (by `server`, default the block's own key) and mined."""
    entries = [dict(e) for e in block["entries"]]
    for e in entries:
        e["entry_hash"] = entry_hash(e["seq"], e["ts"], bytes.fromhex(e["tx_hash"]), e["status"] == "ok",
                                     e.get("fee_acc")).hex()
    h = {k: v for k, v in block["header"].items() if k not in ("server_sig", "nonce", "pow_hash")}
    h["tx_root"] = tx_root([bytes.fromhex(e["entry_hash"]) for e in entries]).hex()
    h["n_entries"] = len(entries)
    h.update(changes)
    h["block_hash"] = header_hash(h).hex()
    key = server or next(k for k in (SERVER, SERVER2, SERVER3, ALICE) if k.pub.hex() == h["server_pub"])
    return complete({"header": h, "entries": entries}, key)


def complete(template: dict, server: Key) -> dict:
    """Sign a template as its server and solve its proof of work."""
    h = dict(template["header"])
    bh = bytes.fromhex(h["block_hash"])
    h["server_sig"] = server.sign(seal_message(bh)).hex()
    h["nonce"] = next(n for n in range(1 << 40) if meets_difficulty(pow_hash(bh, n), h["difficulty"]))
    h["pow_hash"] = pow_hash(bh, h["nonce"]).hex()
    return {**template, "header": h}


class Wallet:
    """Signs and sends transactions for one key, tracking its nonce. With `mine` (the default),
    an exec or transfer is followed by a block that includes it, and returns like the old
    immediate execution did: {"status", "error", "result", "seq", "height", "tx_hash"}."""

    def __init__(self, node: Node, key: Key, mine: bool = True):
        self.node, self.key, self.auto_mine = node, key, mine
        acc = node.account(key)
        self.acc_id = acc["id"] if acc else None
        self.nonce = acc["nonce"] if acc else 0
        self._qnonce = 1 << 40

    def tx(self, kind: str, payload: str = "", fee: int | None = None, nonce: int | None = None, **kw) -> Tx:
        if fee is None:
            fee = TEST_CONFIG[f"min_fee_{kind}"] + len(payload.encode()) * TEST_CONFIG["fee_per_byte"]
        if nonce is None:
            if kind == "query":
                self._qnonce += 1
                nonce = self._qnonce
            else:
                nonce = self.nonce + 1
        if kind == "query":
            kw.setdefault("ref_height", self.node.height())
            kw.setdefault("fee_to", self.node.key.pub)
        return Tx(kind, self.acc_id, nonce, fee, payload, **kw).sign(self.key, self.node.chain_id)

    def submit(self, tx: Tx, node: Node | None = None) -> dict:
        """Send without mining: queries are served at once, the rest is pooled (and dry-run)."""
        n = node or self.node
        if tx.kind == "query":
            return n.call("serve_query", tx.to_json())
        r = n.call("submit_tx", tx.to_json())
        self.nonce = max(self.nonce, tx.nonce)
        return r

    def send(self, tx: Tx, node: Node | None = None) -> dict:
        n = node or self.node
        r = self.submit(tx, n)
        if tx.kind == "query" or not self.auto_mine:
            return r
        b = n.mine()
        h = r["tx_hash"]
        if h not in b["results"]:                    # not included (yet): see the dry run
            acc = n.account(self.key)
            self.nonce = acc["nonce"] if acc else 0
            return r
        seq, height = n.q("SELECT seq, height FROM sqlchain.tx_log WHERE tx_hash = %s", bytes.fromhex(h))[0]
        return {**b["results"][h], "tx_hash": h, "seq": seq, "height": height}

    def exec(self, sql: str, **kw) -> dict:
        return self.send(self.tx("exec", sql, **kw))

    def query(self, sql: str, **kw) -> dict:
        return self.send(self.tx("query", sql, **kw))

    def transfer(self, to: Key, amount: int, **kw) -> dict:
        return self.send(self.tx("transfer", to_pub=to.pub, amount=amount, **kw))

    def rows(self, sql: str) -> list:
        r = self.exec(sql)
        assert r["status"] == "ok", r
        return r["result"]["rows"]


class Api:
    """The API daemon of a node, served by uvicorn in a thread on a free port, and its network
    daemon (stepped by the tests)."""

    def __init__(self, node: Node, key: Key | None = None):
        import uvicorn

        from sqlchaind.api import Node as ApiNode, create_app
        from sqlchaind.db import Chain

        self.node = node
        self.dsn = f"postgresql://sqlchain_node@127.0.0.1:{node.port}/sqlchain"
        self.chain = Chain(self.dsn, max_size=4)
        self.api_node = ApiNode(self.chain, key)
        self._net = None
        self.port = free_port()
        self.url = f"http://127.0.0.1:{self.port}"
        self.server = uvicorn.Server(uvicorn.Config(create_app(self.api_node), host="127.0.0.1",
                                                    port=self.port, log_level="warning", lifespan="off"))
        self.thread = threading.Thread(target=self.server.run, daemon=True)
        self.thread.start()
        wait_for(lambda: self.server.started)

    def net(self, admin: bool = True, **kw):
        """The node's network daemon (one per API; discovery and pulls every round)."""
        if self._net is None:
            from sqlchaind.checkpoint import Databases
            from sqlchaind.net import NetDaemon
            dbs = Databases(self.node.dsn("root", "postgres")) if admin else None
            kw.setdefault("discover_every", 0)
            kw.setdefault("pull_every", 0)
            self._net = NetDaemon(self.chain, dbs, **kw)
        return self._net

    def step(self) -> dict:
        """A round of the network daemon; the test connections are reopened after a swap."""
        out = self.net().step()
        if out.get("reorg"):
            self.node.reconnect()
        return out

    def configure(self, **settings) -> None:
        self.node.call("configure_node", settings, conn=self.node.su)
        self.api_node._settings_at = 0

    def mine(self, blocks: int = 1) -> None:
        """Mine `blocks` blocks on this node's templates (MINER's key)."""
        from sqlchaind.client import Client
        from sqlchaind.miner import Miner
        with Client(self.url) as c:
            m = Miner(c, MINER.pub, poll=0.2)
            for _ in range(blocks):
                if not any(m.mine_one() for _ in range(5)):       # None: replaced or refused
                    raise AssertionError(f"{self.url} took no block (see the log)")

    def stop(self) -> None:
        if self.thread.is_alive():
            self.server.should_exit = True
            self.thread.join(5)
        self.chain.close()


@contextlib.contextmanager
def mining(api: Api, poll: float = 0.05):
    """A miner on `api` in a thread, for the duration of the block: it mines a block whenever
    the node's pool is not empty (transactions, or receipts of served queries)."""
    from sqlchaind.client import Client
    from sqlchaind.miner import Miner
    stop = threading.Event()

    def run():
        with Client(api.url) as c:
            m = Miner(c, MINER.pub, poll=0.2)
            while not stop.is_set():
                try:
                    if c.get("/mempool"):
                        m.mine_one()
                        continue
                except Exception:
                    pass
                stop.wait(poll)

    t = threading.Thread(target=run, daemon=True)
    t.start()
    try:
        yield
    finally:
        stop.set()
        t.join(10)


@contextlib.contextmanager
def running(*apis: Api, interval: float = 0.1):
    """The network daemons of `apis` running in threads, for the duration of the block."""
    stop = threading.Event()
    threads = []
    for a in apis:
        d = a.net()
        d.interval = interval
        threads.append(threading.Thread(target=d.run, args=(stop,), daemon=True))
        threads[-1].start()
    try:
        yield
    finally:
        stop.set()
        for a in apis:
            a.net().wake.set()
        for t in threads:
            t.join(10)


# fixtures -------------------------------------------------------------------------------------

@pytest.fixture(scope="session")
def pristine(tmp_path_factory) -> Path:
    """A stopped cluster with the chain schema applied and no genesis."""
    if not (PG_BIN / "initdb").exists():
        pytest.skip(f"PostgreSQL binaries not found in {PG_BIN}")
    d = tmp_path_factory.mktemp("pristine") / "data"
    pg("initdb", "-D", d, "-U", "root", "--no-locale", "-E", "UTF8", "-A", "trust")
    port = free_port()
    pg("pg_ctl", "-D", d, "-l", d.parent / "log", "-w", "start",
       "-o", f"-p {port} -c listen_addresses=127.0.0.1 -c unix_socket_directories=''")
    try:
        with psycopg.connect(host="127.0.0.1", port=port, user="root", dbname="postgres",
                             autocommit=True) as c:
            c.execute("CREATE DATABASE sqlchain")
        with psycopg.connect(host="127.0.0.1", port=port, user="root", dbname="sqlchain") as c:
            for f in sorted((ROOT / "db").glob("*.sql")):
                c.execute(f.read_text())
            c.commit()
    finally:
        pg("pg_ctl", "-D", d, "-m", "fast", "stop")
    return d


@pytest.fixture
def make_node(pristine):
    nodes = []
    base = Path(tempfile.mkdtemp(prefix="sqlchain-test-"))

    def make() -> Node:
        d = base / f"node{len(nodes)}"
        shutil.copytree(pristine, d)
        os.chmod(d, 0o700)
        node = Node(d, free_port())
        nodes.append(node)
        return node

    yield make
    for n in nodes:
        try:
            n.stop()
        except Exception:
            pass
    shutil.rmtree(base, ignore_errors=True)


@pytest.fixture
def make_api(make_node):
    apis = []

    def make(node: Node, key: Key | None = None) -> Api:
        a = Api(node, key)
        apis.append(a)
        return a

    yield make
    for a in apis:
        a.stop()


@pytest.fixture
def node(make_node) -> Node:
    """A node with the default test genesis (Alice and Bob funded)."""
    n = make_node()
    n.init(genesis())
    return n


@pytest.fixture
def alice(node) -> Wallet:
    return Wallet(node, ALICE)


@pytest.fixture
def bob(node) -> Wallet:
    return Wallet(node, BOB)


def wait_for(cond, timeout=10.0, interval=0.05):
    end = time.time() + timeout
    while time.time() < end:
        if (v := cond()):
            return v
        time.sleep(interval)
    raise AssertionError("condition not met in time")

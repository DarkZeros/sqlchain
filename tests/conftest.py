"""Test fixtures: throwaway PostgreSQL nodes with the chain schema, keys, wallets, mining.

Every node is its own cluster (account roles are cluster-wide), listening on a free localhost
port. The schema is applied once per session to a pristine cluster that is then copied for
each node, which keeps node creation well under a second.

PostgreSQL binaries come from $SQLCHAIN_PG_BIN or ../postgres_build/bin, and need the
pg_ecdsa_verify and sqlchain_exec extensions installed (`./sqlchain.py build`).
"""

from __future__ import annotations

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
from sqlchaind.tx import Tx, leading_zero_bits, pow_hash, seal_message  # noqa: E402

PG_BIN = Path(os.environ.get("SQLCHAIN_PG_BIN", ROOT / "postgres_build" / "bin"))

PRODUCER = Key.from_mnemonic(index=0)
ALICE = Key.from_mnemonic(index=1)
BOB = Key.from_mnemonic(index=2)
CAROL = Key.from_mnemonic(index=3)
FOLLOWER = Key.from_mnemonic(index=5)
MINER = Key.from_mnemonic(index=6)

TEST_CONFIG = dict(
    block_reward=10**12, producer_share_bp=100, block_rate_ms=10_000,
    initial_difficulty=8, min_difficulty=8, max_difficulty=8, retarget_window=10,
    min_fee_exec=1000, min_fee_query=100, min_fee_transfer=100, fee_per_byte=1,
    rent_per_kib_block=10, account_overhead_bytes=256, object_overhead_bytes=256,
    tx_timeout_ms=1000, max_payload_bytes=65536, max_result_rows=1000, query_window=100,
    producer_pub=PRODUCER.pub.hex(),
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


class ChainError(Exception):
    """A chain function raised an error: `.code` is the SQLSTATE (SQ001…), `.message` the text."""

    def __init__(self, code: str, message: str):
        super().__init__(f"{code}: {message}")
        self.code, self.message = code, message


class Node:
    """A running node: `su` is a superuser connection, `api` connects as sqlchain_node."""

    def __init__(self, datadir: Path, port: int):
        self.datadir, self.port = datadir, port
        pg("pg_ctl", "-D", datadir, "-l", datadir / "server.log", "-w", "start",
           "-o", f"-p {port} -c listen_addresses=127.0.0.1 -c unix_socket_directories=''")
        self.su = self.connect("root")
        self.api = self.connect("sqlchain_node")
        self.sealed_ledger: dict[int, list] = {}

    def connect(self, user: str) -> psycopg.Connection:
        return psycopg.connect(host="127.0.0.1", port=self.port, user=user, dbname="sqlchain",
                               autocommit=True)

    def stop(self) -> None:
        for c in (self.su, self.api):
            c.close()
        pg("pg_ctl", "-D", self.datadir, "-m", "immediate", "stop")

    # chain calls ------------------------------------------------------------------------------

    def call(self, fn: str, *args, conn=None):
        """SELECT sqlchain.fn(args) as sqlchain_node; dict/list args are sent as JSON."""
        conn = conn or self.api
        args = [json.dumps(a) if isinstance(a, (dict, list)) else a for a in args]
        try:
            return conn.execute(f"SELECT sqlchain.{fn}({', '.join(['%s'] * len(args))})", args).fetchone()[0]
        except psycopg.Error as e:
            raise ChainError(e.diag.sqlstate or "", e.diag.message_primary or str(e)) from None

    def init(self, genesis_doc: dict, role: str = "producer", node_key: Key = PRODUCER, **settings) -> str:
        chain_id = self.call("init_genesis", genesis_doc, conn=self.su)
        self.call("configure_node", {"role": role, "node_pub": node_key.pub.hex(), **settings},
                  conn=self.su)
        self.chain_id = bytes.fromhex(chain_id)
        return chain_id

    def q(self, sql: str, *args):
        return self.su.execute(sql, args).fetchall()

    def q1(self, sql: str, *args):
        return self.su.execute(sql, args).fetchone()[0]

    def height(self) -> int:
        return self.q1("SELECT open_height FROM sqlchain.chain_state")

    def account(self, key: Key) -> dict | None:
        rows = self.su.execute(
            "SELECT id, credits, nonce, storage_bytes, rent_per_block, rent_paid_height, expires_at "
            "FROM sqlchain.ledger WHERE pub = %s", [key.pub]).fetchall()
        if not rows:
            return None
        cols = ("id", "credits", "nonce", "storage_bytes", "rent_per_block", "rent_paid_height", "expires_at")
        return dict(zip(cols, rows[0]))

    def ledger(self):
        return self.q("SELECT id, pub, credits, nonce, storage_bytes, rent_per_block, rent_paid_height, "
                      "state_hash FROM sqlchain.ledger ORDER BY id")

    def template(self, signer: Key = PRODUCER) -> dict:
        """Seal the open block (or take the sealed one) and sign it, as the producer API does."""
        t = self.call("get_block_template")
        if "producer_sig" not in t:
            msg = seal_message(bytes.fromhex(t["block_hash"]), bytes.fromhex(t["ledger_hash"]))
            t = self.call("sign_block", t["height"], signer.sign(msg).hex())
        return t

    def mine(self, miner: Key = MINER) -> dict:
        """Seal and sign the open block (or take the sealed one), find a nonce, submit it."""
        t = self.template()
        # The ledger a follower has after importing this block (the coinbase of this block is
        # logged in the next one, at submit time).
        self.sealed_ledger[t["height"]] = self.ledger()
        bh, lh = bytes.fromhex(t["block_hash"]), bytes.fromhex(t["ledger_hash"])
        nonce = next(n for n in range(1 << 40)
                     if leading_zero_bits(pow_hash(bh, lh, miner.pub, n)) >= t["difficulty"])
        r = self.call("submit_block", t["height"], miner.pub.hex(), nonce)
        assert r["accepted"]
        return t

    def export(self, height: int):
        return self.call("block_export", height)

    def sync_from(self, producer: "Node") -> int:
        """Import every mined block the producer has and this node does not."""
        n = 0
        while (blk := producer.export(self.height())) is not None:
            self.call("import_block", blk)
            n += 1
        return n


class Wallet:
    """Signs and sends transactions for one key, tracking its nonce."""

    def __init__(self, node: Node, key: Key):
        self.node, self.key = node, key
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
        if kind == "query" and "ref_height" not in kw:
            kw["ref_height"] = self.node.height()
        return Tx(kind, self.acc_id, nonce, fee, payload, **kw).sign(self.key, self.node.chain_id)

    def send(self, tx: Tx, node: Node | None = None) -> dict:
        r = (node or self.node).call("submit_tx", tx.to_json())
        if tx.kind != "query":
            self.nonce = max(self.nonce, tx.nonce)
        return r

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
    """The API daemon of a node, served by uvicorn in a thread on a free port."""

    def __init__(self, node: Node, key: Key | None = None):
        import uvicorn

        from sqlchaind.api import Node as ApiNode, create_app
        from sqlchaind.db import Chain

        self.node = node
        self.dsn = f"postgresql://sqlchain_node@127.0.0.1:{node.port}/sqlchain"
        self.chain = Chain(self.dsn, max_size=4)
        self.api_node = ApiNode(self.chain, key)
        self.port = free_port()
        self.url = f"http://127.0.0.1:{self.port}"
        self.server = uvicorn.Server(uvicorn.Config(create_app(self.api_node), host="127.0.0.1",
                                                    port=self.port, log_level="warning", lifespan="off"))
        self.thread = threading.Thread(target=self.server.run, daemon=True)
        self.thread.start()
        wait_for(lambda: self.server.started)

    def net(self, **kw):
        from sqlchaind.net import NetDaemon
        return NetDaemon(self.chain, discover_every=kw.pop("discover_every", 0), **kw)

    def stop(self) -> None:
        if self.thread.is_alive():
            self.server.should_exit = True
            self.thread.join(5)
        self.chain.close()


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
    """A producer with the default test genesis (Alice and Bob funded)."""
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

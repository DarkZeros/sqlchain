"""The daemons over HTTP: API, miner, client and wallet on one node; then three equal nodes with
their network daemons (blocks and transactions spread, a partition heals, messages)."""

import json
import socket
import subprocess
import sys
import threading
import time

import httpx
import pytest

from conftest import (ALICE, BOB, CAROL, MINER, ROOT, SERVER, SERVER2, SERVER3, TEST_CONFIG, Wallet, genesis,
                      mining, reseal, running, wait_for)
from sqlchaind import events as live
from sqlchaind.client import ApiError, Client, parse_sse
from sqlchaind.keys import Key, valid_pub, verify
from sqlchaind.messaging import fetch_sql, install_sql, open_message, pooled_messages, seal, send_sql
from sqlchaind.miner import Miner, solve
from sqlchaind.tx import Tx, meets_difficulty, pow_hash, seal_message

GENESIS = genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 1000)])
REWARD = TEST_CONFIG["block_reward"]


def exec_fee(sql: str) -> int:
    return TEST_CONFIG["min_fee_exec"] + len(sql.encode()) * TEST_CONFIG["fee_per_byte"]


@pytest.fixture
def api(make_node, make_api):
    n = make_node()
    n.init(GENESIS)
    return make_api(n, SERVER)


def nodes(make_node, make_api, keys=(SERVER, SERVER2, SERVER3), connect=True):
    """Equal nodes on the same genesis, each with its own key. With `connect`, every node has
    the first as its seed (they find each other from there)."""
    apis = []
    for key in keys:
        n = make_node()
        n.init(GENESIS, node_key=key)
        a = make_api(n, key)
        a.configure(public_url=a.url, seeds=apis[0].url if apis and connect else "")
        apis.append(a)
    return apis


def settle(apis, rounds=8) -> str:
    """Network rounds on every node (three at least: discovery takes that many) until they have
    the same tip; returns its pow_hash."""
    for i in range(rounds):
        for a in apis:
            a.step()
        tips = {Client(a.url).status()["tip_hash"] for a in apis}
        if len(tips) == 1 and i >= 2:
            return tips.pop()
    raise AssertionError(f"tips differ: {[Client(a.url).status()['height'] for a in apis]}")


def isolate(a, others) -> None:
    """Cut `a` off from `others` (until it gets seeds again)."""
    a.configure(seeds="")
    a.node.su.execute("DELETE FROM node.peers")
    for o in others:
        o.node.su.execute("DELETE FROM node.peers WHERE url = %s", [a.url])


# API ------------------------------------------------------------------------------------------

def test_commands_start_without_eth_account():
    """The daemons, the miner and the wallet derive keys without eth_account: importing it (and the
    BLS pairing library it loads) took about 1 of the 1.3 s each of these commands took to start."""
    code = ("import sys, sqlchaind.__main__, sqlchaind.api, sqlchaind.net, sqlchaind.miner, sqlchaind.keys\n"
            "sqlchaind.keys.Key.from_mnemonic(index=1).pub\n"
            "print(sorted(m for m in sys.modules if m.split('.')[0] in ('eth_account', 'py_ecc')))")
    out = subprocess.run([sys.executable, "-c", code], cwd=ROOT, capture_output=True, text=True, check=True)
    assert out.stdout.strip() == "[]", out.stdout


def test_status_and_genesis(api):
    c = Client(api.url)
    st = c.status()
    assert st["chain_id"] == api.node.chain_id.hex() and st["signing"] is True
    assert st["node_pub"] == SERVER.pub.hex() and st["height"] == 0 and st["chain_work"] == 0
    assert c.get("/genesis") == GENESIS
    assert set(c.get("/")["endpoints"]) >= {"/tx", "/status", "/mining/template", "/mining/submit",
                                             "/p2p/block", "/p2p/tx", "/blocks/hash/{pow_hash}"}
    assert c.get("/headers")[0]["height"] == 0


def test_transactions_wait_in_the_pool_for_a_block(api):
    alice = Client(api.url, ALICE)
    r = alice.exec("CREATE TABLE t(x int); INSERT INTO t VALUES (1), (2) RETURNING x")
    assert r["status"] == "pending" and r["accepted"] is True
    assert r["dry_run"]["status"] == "ok" and r["dry_run"]["result"]["rows"] == [[1], [2]]
    st = alice.tx_status(r["tx_hash"])
    assert st["in"] == "pool" and st["nonce"] == 1
    assert alice.account()["next_nonce"] == 2
    # The dry run of the next one runs after the pooled one.
    r2 = alice.exec("SELECT count(*) FROM t")
    assert r2["dry_run"]["result"]["rows"] == [[2]]
    # What the pooled transactions will pay is not available to new ones (the app shows this).
    acc = alice.account()
    fees = alice.min_fee("exec", "CREATE TABLE t(x int); INSERT INTO t VALUES (1), (2) RETURNING x") \
        + alice.min_fee("exec", "SELECT count(*) FROM t")
    assert acc["pending"] == fees and acc["available"] == acc["spendable"] - fees

    api.mine()
    st = alice.tx_status(r["tx_hash"])
    assert st["in"] == "block" and st["height"] == 1 and st["confirmations"] == 1 and not st["final"]
    assert alice.tx_status(r2["tx_hash"])["entry"]["seq"] == st["entry"]["seq"] + 1
    q = alice.query("SELECT sum(x) FROM t")                 # served now, its receipt is pooled
    assert q["status"] == "ok" and q["result"]["rows"] == [[3]] and q["served_by"] == SERVER.pub.hex()

    with mining(api):
        t = alice.transfer(CAROL.pub, 500, wait=True, timeout=30)
        assert t["status"] == "ok" and t["height"] >= 2
        e = alice.exec("INSERT INTO t VALUES (3) RETURNING x", wait=True, timeout=30)
        assert e["status"] == "ok" and e["result"]["rows"] == [[3]] and e["height"] > t["height"]
        wait_for(lambda: Client(api.url).get("/mempool") == [])     # the query's receipt too
    acc = alice.account()
    assert acc["nonce"] == 4 and acc["next_nonce"] == 5
    assert alice.account(CAROL.pub)["credits"] == 1500
    assert sorted(e["kind"] for e in alice.log(acc_id=acc["id"])) == ["exec", "exec", "exec", "query", "transfer"]
    assert alice.tx_status(r["tx_hash"])["confirmations"] == Client(api.url).status()["height"]


def test_available_credits_leave_out_pooled_transfers(api):
    """GET /account: a transfer waiting in the pool has promised its amount and its fee, so they are
    not `available` (the app shows that figure: credits it shows can be spent)."""
    alice = Client(api.url, ALICE)
    before = alice.account()
    assert before["pending"] == 0 and before["available"] == before["spendable"]
    assert alice.transfer(CAROL.pub, 500)["status"] == "pending"
    acc = alice.account()
    assert acc["spendable"] == before["spendable"] and acc["pending"] == 500 + alice.min_fee("transfer")
    assert acc["available"] == acc["spendable"] - acc["pending"]


def test_pool_lists_signed_transactions_and_which_a_block_would_take(api):
    """GET /mempool?full=true: each signed transaction, its sender's key, and `ready`: whether a
    block built now would take it. The app shows messages from the pool before their block, so
    `ready` must be false for what a block would not take: a nonce after a gap, two transactions
    with one nonce (only one can be included), or more than the account's credits pay."""
    c = Client(api.url)
    alice, bob, carol = Client(api.url, ALICE), Client(api.url, BOB), Client(api.url, CAROL)
    a1 = alice.exec("SELECT 1")
    a3 = alice.send(alice.build("exec", "SELECT 3", nonce=3))           # nonce 2 is missing
    b1 = bob.send(bob.build("exec", "SELECT 'b'", nonce=1))
    b1x = bob.send(bob.build("exec", "SELECT 'b again'", nonce=1))      # the same nonce
    assert 600 <= carol.account()["spendable"] < 1200
    c1 = carol.transfer(ALICE.pub, 500)                                 # 600 with its fee
    c2 = carol.transfer(ALICE.pub, 500)                                 # each alone is paid for, not both
    q = alice.query("SELECT 2")                                         # a query's receipt
    ready = {e["tx_hash"]: e["ready"] for e in c.mempool(full=True)}
    assert ready == {a1["tx_hash"]: True, a3["tx_hash"]: False, b1["tx_hash"]: False, b1x["tx_hash"]: False,
                     c1["tx_hash"]: True, c2["tx_hash"]: False, q["tx_hash"]: None}

    e = c.mempool(full=True, acc_id=alice.account()["id"], kind="exec")[0]
    assert e["tx_hash"] == a1["tx_hash"] and e["pub"] == ALICE.pub.hex() and e["tx"]["payload"] == "SELECT 1"
    tx = Tx.from_json(e["tx"])
    assert tx.tx_hash(c.chain_id).hex() == e["tx_hash"] and verify(ALICE.pub, tx.message(c.chain_id), tx.signature)
    assert [x["tx_hash"] for x in c.mempool(kind="transfer")] == [c1["tx_hash"], c2["tx_hash"]]
    assert [x["tx_hash"] for x in c.mempool(contains="'b again'")] == [b1x["tx_hash"]]
    assert "tx" not in c.mempool()[0] and len(c.mempool(limit=2)) == 2     # the short form, as before
    with pytest.raises(ApiError):
        c.mempool(contains="x" * 257)

    a2 = alice.send(alice.build("exec", "SELECT 2", nonce=2))           # the gap is filled
    ready = {x["tx_hash"]: x["ready"] for x in c.mempool(full=True, kind="exec", acc_id=alice.account()["id"])}
    assert ready == {a1["tx_hash"]: True, a2["tx_hash"]: True, a3["tx_hash"]: True}

    api.mine()
    assert alice.tx_status(a3["tx_hash"])["in"] == "block"
    assert alice.tx_status(c1["tx_hash"])["in"] == "block" and carol.tx_status(c2["tx_hash"])["in"] == "pool"
    # What a block included is no longer ready, even before the pool is pruned.
    assert not any(x["ready"] for x in c.mempool(full=True) if x["kind"] != "query")


def test_accounts_by_id_or_key(api):
    """GET /account/{ref}: a key whose hex is all decimal digits is still a key, not an id. Such
    keys come up when someone picks them, as tests do (found by the Android LiveNodeTest)."""
    alice = Client(api.url, ALICE)
    me = alice.account()
    assert alice.account(str(me["id"]))["pub"] == me["pub"] == ALICE.pub.hex()
    digits = [b"\x02" + x.to_bytes(32, "big") for x in range(1, 10)]     # 02, then 64 decimal digits
    on_curve = next(p for p in digits if valid_pub(p))
    off_curve = next(p for p in digits if not valid_pub(p))               # still an address
    with mining(api):
        for p in (on_curve, off_curve):
            assert p.hex().isdigit() and alice.account(p.hex()) is None
            assert alice.transfer(p, 1000, wait=True, timeout=30)["status"] == "ok"
            assert alice.account(p.hex())["credits"] == 1000
    assert alice.account("9" * 19) is None

def test_dropped_transaction_is_reported(api):
    alice = Client(api.url, ALICE)
    r = alice.exec("SELECT count(*) FROM generate_series(1, 10000000000)")   # beyond tx_timeout_ms
    assert r["status"] == "pending" and r["dry_run"]["code"] == "SQ013"
    api.mine()
    with pytest.raises(ApiError) as e:
        alice.wait(r["tx_hash"], timeout=5)
    assert e.value.code == "dropped"


@pytest.mark.parametrize("change,status,code", [
    (lambda t: setattr(t, "payload", "SELECT 2"), 400, "SQ002"),
    (lambda t: setattr(t, "fee", 1), 402, "SQ006"),
    (lambda t: setattr(t, "acc_id", 77), 404, "SQ003"),
    (lambda t: setattr(t, "nonce", 0), 409, "SQ004"),
])
def test_error_mapping(api, change, status, code):
    c = Client(api.url, ALICE)
    tx = c.build("exec", "SELECT 1")
    change(tx)
    if code != "SQ002":
        tx.sign(ALICE, c.chain_id)
    with pytest.raises(ApiError) as e:
        c.send(tx)
    assert (e.value.status, e.value.code) == (status, code)


def test_request_limits(api):
    big = b"{" + b" " * (2 << 20) + b"}"
    headers = {"content-type": "application/json"}
    assert httpx.post(api.url + "/tx", content=big, headers=headers).status_code == 413
    r = httpx.post(api.url + "/p2p/block", content=big, headers=headers)      # blocks may be larger
    assert r.status_code == 422 and r.json()["error"]["code"] == "SQ011"
    assert httpx.post(api.url + "/peers", json={"url": "file:///etc/passwd"}).status_code == 400


def test_blocks_from_the_future_are_refused_for_now(api):
    blk = reseal(api.node.mine(apply=False), ts=int(time.time() * 1000) + 60_000)
    r = httpx.post(api.url + "/p2p/block", json={"header": blk["header"], "entries": blk["entries"]})
    assert r.status_code == 422 and r.json()["error"]["code"] == "SQ014"
    assert Client(api.url).status()["height"] == 0


def test_free_reads(api):
    c = Client(api.url)
    with pytest.raises(ApiError) as e:
        c.read("SELECT 1")
    assert e.value.status == 403
    api.configure(free_reads="on")
    assert c.read("SELECT count(*) FROM ledger")["rows"] == [[3]]


def test_nonce_ahead_waits_for_its_turn(api):
    alice = Client(api.url, ALICE)
    later = alice.send(alice.build("exec", "SELECT 2", nonce=2))
    assert later["status"] == "pending" and later["dry_run"]["code"] == "SQ005"
    assert alice.account()["next_nonce"] == 3
    api.mine()
    assert alice.tx_status(later["tx_hash"])["in"] == "pool"
    alice.exec("SELECT 1", nonce=1)
    api.mine()
    assert alice.account()["nonce"] == 2
    assert alice.tx_status(later["tx_hash"])["in"] == "block"


# mining ---------------------------------------------------------------------------------------

def test_miner_and_node_share_the_block(api):
    sql = "SELECT 1"
    Client(api.url, ALICE).exec(sql)
    r = Miner(Client(api.url), MINER.pub).mine_one()
    assert r["stored"] and r["imported"] and r["height"] == 1
    c = Client(api.url)
    b = c.block(1)
    assert b["header"]["server_pub"] == SERVER.pub.hex() and b["header"]["miner_pub"] == MINER.pub.hex()
    assert [e["kind"] for e in b["entries"]] == ["exec", "coinbase", "coinbase"]
    assert c.account(MINER.pub)["credits"] == REWARD
    assert c.account(SERVER.pub)["credits"] == exec_fee(sql) // 2       # the other half is burned
    assert c.get(f"/blocks/hash/{r['pow_hash']}") == b


def test_templates_are_signed_and_cached(api):
    c = Client(api.url)
    t1 = c.template(MINER.pub)
    bh = bytes.fromhex(t1["block_hash"])
    assert t1["server_pub"] == SERVER.pub.hex() and t1["height"] == 1 and t1["n_entries"] == 1
    assert verify(SERVER.pub, seal_message(bh), bytes.fromhex(t1["server_sig"]))
    assert c.template(MINER.pub) == t1                                  # same tip, same pool
    assert c.template(BOB.pub)["block_hash"] != t1["block_hash"]        # another miner's coinbase
    Client(api.url, ALICE).exec("SELECT 1")
    t2 = c.template(MINER.pub)
    assert t2["block_hash"] != t1["block_hash"] and t2["n_entries"] == 3


def test_mining_submit_errors(api):
    c = Client(api.url)
    with pytest.raises(ApiError) as e:
        c.submit_block("00" * 32, 1)
    assert (e.value.status, e.value.code) == (422, "SQ010")
    with pytest.raises(ApiError) as e:
        c.post("/mining/submit", {"nonce": 1})
    assert e.value.code == "SQ010"
    t = c.template(MINER.pub)
    bh = bytes.fromhex(t["block_hash"])
    bad = next(n for n in range(1000) if not meets_difficulty(pow_hash(bh, n), t["difficulty"]))
    with pytest.raises(ApiError) as e:
        c.submit_block(t["block_hash"], bad)
    assert e.value.code == "SQ011" and "proof of work" in e.value.message
    # A solution that comes after the tip moved: stored for fork choice, not imported.
    late = c.template(BOB.pub)
    api.mine()
    nonce = solve(bytes.fromhex(late["block_hash"]), late["difficulty"])
    r = c.submit_block(late["block_hash"], nonce)
    assert r["stored"] and not r.get("imported") and r["height"] == 1
    assert c.status()["height"] == 1 and c.block(1)["header"]["miner_pub"] == MINER.pub.hex()
    assert c.submit_block(late["block_hash"], nonce)["known"]


def test_node_without_key_hands_out_no_templates(make_node, make_api):
    n = make_node()
    n.init(GENESIS)
    with pytest.raises(ApiError) as e:
        Client(make_api(n, key=None).url).template(MINER.pub)
    assert (e.value.status, e.value.code) == (403, "SQ008")


def test_solver_inline_and_parallel():
    bh = bytes(range(32))
    for workers in (1, 3):
        nonce = solve(bh, 5000, workers=workers, is_stale=lambda: False, poll=0.2)
        assert meets_difficulty(pow_hash(bh, nonce), 5000)
    assert solve(bh, 1 << 60, workers=1, is_stale=lambda: True, poll=0.05) is None
    assert solve(bh, 1 << 60, workers=2, is_stale=lambda: True, poll=0.1) is None


def test_miner_starts_over_on_a_new_template(api):
    """A slow search on an old template ends when the node hands out another."""
    c = Client(api.url)
    t = c.template(MINER.pub)
    checks = []

    def stale():
        checks.append(1)
        if len(checks) == 2:
            Client(api.url, ALICE).exec("SELECT 1")             # the pool changes: a new template
        return c.template(MINER.pub)["block_hash"] != t["block_hash"]

    assert solve(bytes.fromhex(t["block_hash"]), 1 << 60, is_stale=stale, poll=0.05) is None
    assert len(checks) == 2


def wallet(api, *args):
    r = subprocess.run([sys.executable, "-m", "sqlchaind", "wallet", "--api", api.url, *args],
                       cwd=ROOT, capture_output=True, text=True, timeout=120)
    assert r.returncode == 0, r.stderr
    return json.loads(r.stdout) if r.stdout.lstrip().startswith(("{", "[")) else r.stdout.strip()


def test_wallet_cli(api):
    assert wallet(api, "--key-index", "1", "address") == ALICE.pub.hex()
    k = wallet(api, "keygen")
    assert Key.from_hex(k["private_key"]).pub.hex() == k["pub"]
    pending = wallet(api, "--key-index", "1", "--no-wait", "exec", "SELECT 40 + 2")
    assert pending["status"] == "pending" and pending["dry_run"]["result"]["rows"] == [[42]]
    with mining(api):
        assert wallet(api, "--key-index", "1", "exec", "SELECT 6 * 7")["result"]["rows"] == [[42]]
        assert wallet(api, "--key-index", "1", "transfer", k["pub"], "777")["status"] == "ok"
    assert wallet(api, "account", k["pub"])["credits"] == 777
    assert wallet(api, "--key-index", "1", "log", "--mine")[-1]["kind"] == "transfer"
    assert wallet(api, "tx", pending["tx_hash"])["in"] == "block"


# three nodes ----------------------------------------------------------------------------------

def test_nodes_find_each_other(make_node, make_api):
    a, b, c = nodes(make_node, make_api)
    settle([a, b, c])
    for x in (a, b, c):
        peers = Client(x.url).get("/peers")
        assert sorted(p["url"] for p in peers) == sorted(y.url for y in (a, b, c) if y is not x)
    assert {p["node_pub"] for p in Client(a.url).get("/peers")} == {SERVER2.pub.hex(), SERVER3.pub.hex()}
    assert Client(a.url).status()["peers"] == 2


def test_blocks_and_transactions_spread(make_node, make_api):
    a, b, c = nodes(make_node, make_api)
    settle([a, b, c])
    sql = "CREATE TABLE t(x int); INSERT INTO t VALUES (7)"
    r = Client(c.url, ALICE).exec(sql)
    assert c.step()["gossiped"] == 1
    assert Client(b.url).tx_status(r["tx_hash"])["in"] == "pool"
    b.mine()                                     # b builds the block (its key signs it)
    tip = settle([a, b, c])
    for x in (a, b, c):
        st = Client(x.url).tx_status(r["tx_hash"])
        assert st["in"] == "block" and st["height"] == 1
        assert Client(x.url).get("/mempool") == []
    assert Client(a.url).block(1)["header"]["server_pub"] == SERVER2.pub.hex()
    assert Client(a.url).account(SERVER2.pub)["credits"] == exec_fee(sql) // 2
    assert Client(c.url).status()["tip_hash"] == tip
    # Any node can build the next one, on the same chain.
    Client(a.url, BOB).transfer(CAROL.pub, 10)
    c.step()                                     # nothing to gossip from c …
    a.step()                                     # … a sends Bob's transfer to b and c
    c.mine()
    settle([a, b, c])
    assert Client(b.url).block(2)["header"]["server_pub"] == SERVER3.pub.hex()
    assert Client(b.url).account(CAROL.pub)["credits"] == 1010


def test_partition_heals_by_reorganisation(make_node, make_api):
    a, b, c = nodes(make_node, make_api)
    settle([a, b, c])
    Client(a.url, ALICE).exec("CREATE TABLE t(x int)")
    a.mine()
    settle([a, b, c])

    isolate(c, [a, b])
    bob = Client(c.url, BOB).transfer(CAROL.pub, 1000)        # only c sees it
    c.mine()                                                  # c: block 2
    Client(a.url, ALICE).exec("INSERT INTO t VALUES (1)")
    a.mine()
    a.step()                                                  # b follows a
    a.mine()                                                  # a, b: blocks 2 and 3: more work
    a.step()
    assert Client(b.url).status()["height"] == 3 and Client(c.url).status()["height"] == 2
    assert Client(c.url).account(CAROL.pub)["credits"] == 2000

    c.configure(seeds=a.url)
    out = c.step()                     # pulls a's branch, switches to it, gossips Bob's transfer
    assert out["reorg"] == {"fork": 1, "undone": 1, "imported": 2, "repooled": 1}
    assert out["gossiped"] == 1
    cc = Client(c.url)
    assert cc.status()["tip_hash"] == Client(a.url).status()["tip_hash"]
    assert cc.account(CAROL.pub)["credits"] == 1000
    assert cc.tx_status(bob["tx_hash"])["in"] == "pool"
    assert Client(a.url).tx_status(bob["tx_hash"])["in"] == "pool"
    a.mine()                                                  # back in a block, on the one chain
    settle([a, b, c])
    for x in (a, b, c):
        assert Client(x.url).tx_status(bob["tx_hash"])["height"] == 4
        assert Client(x.url).account(CAROL.pub)["credits"] == 2000
    assert c.node.q1("SELECT x FROM schema_1.t") == 1


def test_messages_across_three_nodes(make_node, make_api):
    a, b, c = nodes(make_node, make_api)
    settle([a, b, c])
    with running(a, b, c), mining(a):
        alice_a = Client(a.url, ALICE)
        assert alice_a.exec(install_sql(), wait=True, timeout=60)["status"] == "ok"
        alice_id = alice_a.account()["id"]
        body = seal(BOB, ALICE.pub, "hello from b", sent_ms=int(time.time() * 1000))
        sent = Client(b.url, BOB).exec(send_sql(alice_id, body), wait=True, timeout=60)   # via b, mined on a
        assert sent["status"] == "ok"
        alice_c = Client(c.url, ALICE)
        wait_for(lambda: alice_c.status()["height"] >= sent["height"], timeout=30)
        q = alice_c.query(fetch_sql())                        # read on c, paid to c
        assert q["served_by"] == SERVER3.pub.hex() and len(q["result"]["rows"]) == 1
        m = open_message(ALICE, bytes.fromhex(q["result"]["rows"][0][5][2:]))
        assert m.text == "hello from b" and m.sender_pub == BOB.pub
        fee = TEST_CONFIG["min_fee_query"] + len(fetch_sql().encode())
        # The receipt goes from c's pool to a's miner, and pays c.
        wait_for(lambda: (Client(b.url).account(SERVER3.pub) or {}).get("credits") == fee, timeout=30)


def test_messages_are_read_from_the_pool_before_their_block(api):
    """A recipient reads a message from the pool before a block includes it, as the app does
    (messaging.pooled_messages over GET /mempool), and the block then puts the same body in its
    inbox. Only what the sender's key both signed and wrote is shown: not another account's copy of
    the body (check 3), a payload that does more than send(), an entry with another key or a bad
    signature (a node cannot forge one), or a transaction a block would not take now."""
    c = Client(api.url)
    alice, bob, carol = Client(api.url, ALICE), Client(api.url, BOB), Client(api.url, CAROL)
    alice.exec(install_sql())
    bob.transfer(CAROL.pub, 10**6)
    api.mine()
    alice_id, bob_id, carol_id = (alice.account(k.pub)["id"] for k in (ALICE, BOB, CAROL))
    assert alice.query(f"SELECT * FROM schema_{alice_id}.inbox_info()")["status"] == "ok"

    body = seal(BOB, ALICE.pub, "before the block", sent_ms=1_796_000_000_000)
    sent = bob.exec(send_sql(alice_id, body))
    assert sent["dry_run"]["status"] == "ok"
    copy = carol.exec(send_sql(alice_id, body))                       # Bob wrote it, Carol sends it
    more = bob.exec(send_sql(alice_id, seal(BOB, ALICE.pub, "and more", sent_ms=2)) + "; SELECT 1")
    entries = c.mempool(full=True, kind="exec", contains=f"schema_{alice_id}.send(")
    assert {e["tx_hash"] for e in entries} == {sent["tx_hash"], copy["tx_hash"], more["tx_hash"]}

    got = pooled_messages(ALICE, alice_id, c.chain_id, entries)
    assert [(p.tx_hash, p.sender, p.sender_pub, p.message.text, p.body) for p in got] == \
        [(sent["tx_hash"], bob_id, BOB.pub, "before the block", body)]
    assert pooled_messages(CAROL, alice_id, c.chain_id, entries) == []          # not Carol's to read
    assert pooled_messages(ALICE, bob_id, c.chain_id, entries) == []            # nor sent to Bob's inbox

    e = next(x for x in entries if x["tx_hash"] == sent["tx_hash"])
    sig = bytes.fromhex(e["tx"]["signature"])
    forged = [
        dict(next(x for x in entries if x["tx_hash"] == copy["tx_hash"]), pub=BOB.pub.hex()),  # Carol's, as Bob's
        dict(e, tx=dict(e["tx"], signature=(sig[:-1] + bytes([sig[-1] ^ 1])).hex())),
        dict(e, tx=dict(e["tx"], nonce=e["tx"]["nonce"] + 1)),
        dict(e, acc_id=carol_id),
        dict(e, ready=False),
    ]
    assert pooled_messages(ALICE, alice_id, c.chain_id, forged) == []

    api.mine()
    rows = alice.query(fetch_sql())["result"]["rows"]
    assert sorted((r[1], bytes.fromhex(r[5][2:]) == body) for r in rows) == \
        sorted([(bob_id, True), (carol_id, True), (bob_id, False)])
    assert pooled_messages(ALICE, alice_id, c.chain_id,
                           c.mempool(full=True, kind="exec", contains=f"schema_{alice_id}.send(")) == []


# live changes (GET /events) -------------------------------------------------------------------

class Listening:
    """GET /events, read in a thread as Client.events does: what came, and when (monotonic).
    close() drops the connection, as a phone that goes off the network."""

    def __init__(self, url: str, **filters):
        self.got: list[tuple[str, dict, float]] = []
        self.error: Exception | None = None
        self.response: httpx.Response | None = None
        threading.Thread(target=self._read, args=(url, filters), daemon=True).start()
        assert wait_for(lambda: self.got or self.error) and not self.error, self.error

    def _read(self, url: str, filters: dict) -> None:
        try:
            with httpx.stream("GET", url + "/events", params=filters, timeout=30) as r:
                self.response = r
                for event, data in parse_sse(r.iter_lines()):
                    self.got.append((event, data, time.monotonic()))
        except Exception as e:                       # also when close() ends the connection
            self.error = e

    def of(self, event: str) -> list[dict]:
        return [d for e, d, _ in self.got if e == event]

    def close(self) -> None:
        self.response.extensions["network_stream"].get_extra_info("socket").shutdown(socket.SHUT_RDWR)


def test_events_tell_listeners_what_changes_at_once(api, monkeypatch):
    """A client is told as it happens that a transaction matching its filters came into the pool,
    and that the tip moved. What this process stores (a client's transaction, a peer's, a block)
    is told at once, not at the next periodic read; nothing is told twice. The hub reads the
    database only while someone listens."""
    monkeypatch.setattr(live, "PERIOD", 30.0)            # only the wake-ups can be quick here
    alice, bob = Client(api.url, ALICE), Client(api.url, BOB)
    alice.exec(install_sql())
    api.mine()
    alice_id, bob_id = alice.account()["id"], bob.account()["id"]
    status = Client(api.url).status()
    to_alice = Listening(api.url, kind="exec", contains=f"schema_{alice_id}.send(")
    everything = Listening(api.url)
    assert to_alice.got[0][:2] == ("hello", {"height": status["height"], "pow_hash": status["tip_hash"],
                                             "period": 30.0, "ping": live.PING})

    t0 = time.monotonic()
    sent = bob.exec(send_sql(alice_id, seal(BOB, ALICE.pub, "at once", sent_ms=1)))
    paid = bob.transfer(CAROL.pub, 5)
    gossiped = Wallet(api.node, CAROL).tx("transfer", to_pub=ALICE.pub, amount=1)
    Client(api.url).post("/p2p/tx", [gossiped.to_json()])          # as a peer sends it
    assert wait_for(lambda: len(everything.of("pool")) == 3, timeout=5)
    assert everything.got[-1][2] - t0 < 5
    assert [e["tx_hash"] for e in everything.of("pool")] == [sent["tx_hash"], paid["tx_hash"],
                                                             gossiped.tx_hash(api.node.chain_id).hex()]
    assert to_alice.of("pool") == [{"tx_hash": sent["tx_hash"], "kind": "exec", "acc_id": bob_id,
                                    "nonce": bob.account()["nonce"] + 1}]

    api.mine()
    tip = Client(api.url).status()
    for l in (to_alice, everything):
        assert wait_for(lambda: l.of("block"), timeout=5)
        assert l.of("block") == [{"height": tip["height"], "pow_hash": tip["tip_hash"]}]
    assert len(to_alice.of("pool")) == 1 and len(everything.of("pool")) == 3

    hub = api.api_node.events
    to_alice.close()
    everything.close()
    assert wait_for(lambda: not hub.listeners and hub._task is None, timeout=5)


def test_events_find_what_others_pool(api):
    """Rows pooled by another process (the network daemon, another API on the same database) are
    found by the periodic read, also one whose transaction commits a second after its
    `received_at`; none is told twice once it is out of the window read again."""
    listener = Listening(api.url)
    carol = Wallet(api.node, CAROL)
    t0 = time.monotonic()
    first = carol.tx("transfer", to_pub=ALICE.pub, amount=1)
    carol.submit(first)                                        # straight into the database
    assert wait_for(lambda: listener.of("pool"), timeout=5)
    assert listener.got[-1][2] - t0 < 3 * live.PERIOD + 1

    late = carol.tx("transfer", to_pub=ALICE.pub, amount=2)
    with api.node.connect("root") as conn, conn.transaction():
        conn.execute("INSERT INTO node.mempool (tx_hash, tx, kind, acc_id, nonce) VALUES (%s, %s, 'transfer', %s, %s)",
                     [late.tx_hash(api.node.chain_id), json.dumps(late.to_json()), late.acc_id, late.nonce])
        time.sleep(4 * live.PERIOD)                            # dated now, seen only at commit
    assert wait_for(lambda: len(listener.of("pool")) == 2, timeout=5)
    time.sleep(live.OVERLAP + 4 * live.PERIOD)
    assert [e["tx_hash"] for e in listener.of("pool")] == \
        [first.tx_hash(api.node.chain_id).hex(), late.tx_hash(api.node.chain_id).hex()]
    listener.close()


def test_events_ping_as_asked(api):
    """A client may ask for the keep-alive line less (or more) often than PING, within bounds: a
    phone in the background asks for fewer, as each line wakes its radio."""
    for bad in (live.MIN_PING - 1, live.MAX_PING + 1):
        assert httpx.get(api.url + "/events", params={"ping": bad}, timeout=10).status_code == 422
    lines: list[tuple[str, float]] = []

    def read():
        with httpx.stream("GET", api.url + "/events", params={"ping": live.MIN_PING}, timeout=30) as r:
            for line in r.iter_lines():
                lines.append((line, time.monotonic()))
                if line == ": ping":
                    return

    reader = threading.Thread(target=read, daemon=True)
    reader.start()
    reader.join(live.MIN_PING + 5)
    hello = next(json.loads(l[6:]) for l, _ in lines if l.startswith("data: "))
    assert hello["ping"] == live.MIN_PING
    pings = [t for l, t in lines if l == ": ping"]
    assert len(pings) == 1 and live.MIN_PING - 1 < pings[0] - lines[0][1] < live.MIN_PING + 2
    assert wait_for(lambda: not api.api_node.events.listeners, timeout=5)


def test_server_sent_events_are_parsed():
    lines = ["event: hello", 'data: {"height": 3}', "", ": ping", "", "event: pool\r", 'data: {"a":', "data: 1}",
             "id: 7", "", "data: {}", "", "event: cut"]
    assert list(parse_sse(lines)) == [("hello", {"height": 3}), ("pool", {"a": 1}), ("message", {})]


def test_events_listeners_are_limited(api, monkeypatch):
    """Past MAX_LISTENERS open streams a node answers 503 busy; a client that goes away frees its
    place."""
    monkeypatch.setattr(live, "MAX_LISTENERS", 1)
    first = Listening(api.url)
    with pytest.raises(ApiError) as e:
        next(Client(api.url).events())
    assert (e.value.status, e.value.code) == (503, "busy")
    first.close()
    assert wait_for(lambda: not api.api_node.events.listeners, timeout=5)
    events = Client(api.url).events(acc_id=1)
    assert next(events)[0] == "hello"
    events.close()
    assert wait_for(lambda: not api.api_node.events.listeners, timeout=5)


# bad peers ------------------------------------------------------------------------------------

def test_peer_on_another_chain_is_dropped(make_node, make_api):
    a, = nodes(make_node, make_api, keys=(SERVER,))
    other = make_node()
    other.init(genesis(allocations=[(ALICE, 5)]))
    o = make_api(other, SERVER2)
    a.configure(seeds=o.url)
    assert a.step()["peers"] == 0
    assert a.node.q1("SELECT failures FROM node.peers WHERE url = %s", o.url) == 99
    assert Client(a.url).get("/peers") == []


def test_refused_blocks_are_reported(make_node, make_api):
    a, b = nodes(make_node, make_api, keys=(SERVER, SERVER2))
    settle([a, b])
    Client(a.url, ALICE).exec("CREATE TABLE t(x int); INSERT INTO t VALUES (1)")
    a.mine()
    settle([a, b])
    b.node.su.execute("UPDATE schema_1.t SET x = 2")      # b's state no longer matches the chain
    # Sealing hashes the accounts a block changes (and others in turn): block 2 changes Alice's.
    Client(a.url, ALICE).exec("INSERT INTO t VALUES (3)")
    a.mine()
    a.step()                                              # pushed to b, refused there
    b.step()
    assert Client(b.url).status()["height"] == 1
    b.api_node._settings_at = 0
    err = Client(b.url).status()["sync_error"]
    assert "block 2" in err and "ledger_hash" in err


def test_events_follow_tables_and_several_places(api):
    """A client follows several places at once: pooled transactions that name any of them
    (`contains`, given several times), and tables (`tables`): each block imported here that wrote
    to one of those is told as `rows`, with the tables it wrote among those followed. A stream
    that only follows tables is told no pool events."""
    from sqlchaind import rooms as R
    alice, bob = Client(api.url, ALICE), Client(api.url, BOB)
    for c, kits in ((alice, ("posts", "rooms")), (bob, ("posts",))):
        for k in kits:
            c.exec(R.kit_sql(k))
    alice.exec(install_sql())
    api.mine()
    a, b = alice.account()["id"], bob.account()["id"]
    room, key = R.new_id(), R.new_room_key()
    wraps = {x: R.wrap_key(p, a, room, 1, x, key) for x, p in ((a, ALICE.pub), (b, BOB.pub))}
    alice.exec(R.create_sql(room, "direct", wraps))
    api.mine()
    follow = f"schema_{a}.room_log,schema_{b}.posts,schema_{a}.profile"
    both = Listening(api.url, tables=follow, contains=[f"schema_{a}.room_post(", f"schema_{a}.send("])
    only_tables = Listening(api.url, tables=follow)

    pid = R.new_id()
    post = bob.exec(R.post_sql(a, room, pid, R.seal_post(key, a, room, 1, b, pid, "hi", 1)))
    req = bob.exec(send_sql(a, seal(BOB, ALICE.pub, "hello", sent_ms=1)))
    bob.transfer(CAROL.pub, 5)                                   # names neither place
    assert wait_for(lambda: len(both.of("pool")) == 2, timeout=5)
    assert [e["tx_hash"] for e in both.of("pool")] == [post["tx_hash"], req["tx_hash"]]
    api.mine()
    tip = Client(api.url).status()
    for l in (both, only_tables):
        assert wait_for(lambda: l.of("rows") and l.of("block"), timeout=5)
        assert l.of("rows") == [{"height": tip["height"], "pow_hash": tip["tip_hash"],
                                 "tables": sorted([f"schema_{a}.room_log", f"schema_{b}.posts"])}]
    assert only_tables.of("pool") == []
    # A block that writes none of them: no rows event.
    bob.transfer(CAROL.pub, 5)
    api.mine()
    assert wait_for(lambda: len(both.of("block")) == 2, timeout=5)
    assert len(both.of("rows")) == 1
    both.close()
    only_tables.close()


@pytest.mark.parametrize("params", [
    {"tables": "schema_1.posts,public.t"}, {"tables": "schema_01.posts"}, {"tables": "schema_1.Posts"},
    {"tables": "schema_1"}, {"tables": ",".join(f"schema_{i}.t" for i in range(1, 300))},
    {"contains": [str(i) for i in range(100)]}, {"contains": ["x" * 257]},
])
def test_events_filters_are_checked(api, params):
    with pytest.raises(ApiError) as e:
        next(Client(api.url).events(**params))
    assert e.value.status == 400


def test_posts_are_read_from_the_pool_before_their_block(api):
    """A member reads a room's posts from the pool before a block includes them (rooms.pooled_posts
    over GET /mempool), and the block then adds the same post to the room. Only what a member
    signed with its own key, exactly as post_sql() writes it, and that opens as its post is shown:
    not an outsider's, not a body copied from another member, not a payload that does more, not an
    entry whose key or signature the node changed."""
    from sqlchaind import rooms as R
    c = Client(api.url)
    alice, bob, carol = Client(api.url, ALICE), Client(api.url, BOB), Client(api.url, CAROL)
    bob.transfer(CAROL.pub, 10**6)
    api.mine()
    for x, kits in ((alice, ("posts", "rooms")), (bob, ("posts",)), (carol, ("posts",))):
        for k in kits:
            x.exec(R.kit_sql(k))
    api.mine()
    a, b, cc = (alice.account(k.pub)["id"] for k in (ALICE, BOB, CAROL))
    room, key = R.new_id(), R.new_room_key()
    alice.exec(R.create_sql(room, "group", {x: R.wrap_key(p, a, room, 1, x, key)
                                           for x, p in ((a, ALICE.pub), (b, BOB.pub))}))
    api.mine()
    keys, members = {1: key}, {a: ALICE.pub, b: BOB.pub}

    def post(client, author, text, extra=""):
        pid = R.new_id()
        body = R.seal_post(key, a, room, 1, author, pid, text, 1)
        return pid, body, client.exec(R.post_sql(a, room, pid, body) + extra)

    pid, body, sent = post(bob, b, "before the block")
    _, _, outsider = post(carol, cc, "not a member")                    # refused by its block too
    _, _, more = post(bob, b, "and more", "; SELECT 1")
    copied = carol.exec(R.post_sql(a, room, pid, body))                 # Bob's body, Carol's post
    entries = c.mempool(full=True, kind="exec", contains=R.pool_filter(a, room))
    assert {e["tx_hash"] for e in entries} == {sent["tx_hash"], outsider["tx_hash"], more["tx_hash"],
                                               copied["tx_hash"]}
    got = R.pooled_posts(keys, a, room, members, c.chain_id, entries)
    assert [(p.tx_hash, p.author, p.post, p.message.text) for p in got] == [(sent["tx_hash"], b, pid, "before the block")]
    assert R.pooled_posts(keys, a, room + 1, members, c.chain_id, entries) == []      # another room
    assert R.pooled_posts({1: R.new_room_key()}, a, room, members, c.chain_id, entries) == []

    e = next(x for x in entries if x["tx_hash"] == sent["tx_hash"])
    sig = bytes.fromhex(e["tx"]["signature"])
    forged = [dict(e, tx=dict(e["tx"], signature=(sig[:-1] + bytes([sig[-1] ^ 1])).hex())),
              dict(e, pub=CAROL.pub.hex()),                             # the node's word for the key
              dict(e, acc_id=cc), dict(e, ready=False)]
    assert R.pooled_posts(keys, a, room, members, c.chain_id, forged) == []
    # A member's key that the node made up: signed with Carol's key, as Bob.
    t = Tx("exec", b, Client(api.url, BOB).account()["nonce"] + 5, 10**5, payload=R.post_sql(a, room, pid, body))
    t.sign(CAROL, c.chain_id)
    fake = dict(e, tx=t.to_json(), tx_hash=t.tx_hash(c.chain_id).hex(), pub=CAROL.pub.hex())
    assert R.pooled_posts(keys, a, room, members, c.chain_id, [fake]) == []

    api.mine()
    log = alice.query(R.read_sql(a, room))["result"]["rows"]
    assert [r[1] for r in log] == [b, b] and log[0][2] == pid            # Carol's were refused
    assert R.pooled_posts(keys, a, room, members, c.chain_id,
                          c.mempool(full=True, kind="exec", contains=R.pool_filter(a, room))) == []

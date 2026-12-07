"""The daemons over HTTP: API, network daemon, miner, client and wallet."""

import json
import subprocess
import sys

import httpx
import pytest

from conftest import (ALICE, BOB, CAROL, FOLLOWER, MINER, PRODUCER, ROOT, TEST_CONFIG, Wallet,
                      genesis)
from sqlchaind.client import ApiError, Client
from sqlchaind.keys import Key
from sqlchaind.miner import Miner, solve
from sqlchaind.tx import leading_zero_bits, pow_hash, seal_message

GENESIS = genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 1000)])


@pytest.fixture
def producer(make_node, make_api):
    n = make_node()
    n.init(GENESIS)
    return make_api(n, PRODUCER)


def follower(make_node, make_api, upstream=None, key=FOLLOWER, **settings):
    n = make_node()
    if upstream:
        settings["upstream_url"] = upstream.url
    n.init(GENESIS, role="follower", node_key=key, **settings)
    return make_api(n)


# API ------------------------------------------------------------------------------------------

def test_status_and_genesis(producer):
    c = Client(producer.url)
    st = c.status()
    assert st["chain_id"] == producer.node.chain_id.hex() and st["signing"] is True
    g = c.get("/genesis")
    assert g == GENESIS
    assert set(c.get("/")["endpoints"]) >= {"/tx", "/status", "/mining/template", "/p2p/tx"}


def test_transactions_through_the_api(producer):
    alice = Client(producer.url, ALICE)
    r = alice.exec("CREATE TABLE t(x int); INSERT INTO t VALUES (1), (2) RETURNING x")
    assert r["status"] == "ok" and r["result"]["rows"] == [[1], [2]]
    assert alice.exec("INSERT INTO t VALUES (3)")["status"] == "ok"      # nonce tracked
    q = alice.query("SELECT sum(x) FROM t")
    assert q["status"] == "ok" and q["result"]["rows"] == [[6]]
    assert alice.transfer(CAROL.pub, 500)["status"] == "ok"
    acc = alice.account()
    assert acc["nonce"] == 3 and acc["next_nonce"] == 4 and acc["spendable"] <= acc["credits"]
    assert alice.account(CAROL.pub)["credits"] == 1500
    found = alice.tx_status(r["tx_hash"])
    assert found["in"] == "log" and found["entry"]["seq"] == r["seq"]
    entries = alice.log(acc_id=acc["id"])
    assert [e["kind"] for e in entries] == ["exec", "exec", "query", "transfer"]
    assert alice.log(from_seq=1, limit=2)[0]["seq"] == 1


@pytest.mark.parametrize("change,status,code", [
    (lambda t: setattr(t, "payload", "SELECT 2"), 400, "SQ002"),
    (lambda t: setattr(t, "fee", 1), 402, "SQ006"),
    (lambda t: setattr(t, "acc_id", 77), 404, "SQ003"),
    (lambda t: setattr(t, "nonce", 0), 409, "SQ004"),
])
def test_error_mapping(producer, change, status, code):
    c = Client(producer.url, ALICE)
    tx = c.build("exec", "SELECT 1")
    change(tx)
    if code != "SQ002":
        tx.sign(ALICE, c.chain_id)
    with pytest.raises(ApiError) as e:
        c.send(tx)
    assert (e.value.status, e.value.code) == (status, code)


def test_request_limits(producer):
    r = httpx.post(producer.url + "/tx", content=b"{" + b" " * (2 << 20) + b"}",
                   headers={"content-type": "application/json"})
    assert r.status_code == 413
    assert httpx.post(producer.url + "/peers", json={"url": "file:///etc/passwd"}).status_code == 400


def test_free_reads(producer):
    c = Client(producer.url)
    with pytest.raises(ApiError) as e:
        c.read("SELECT 1")
    assert e.value.status == 403
    producer.node.call("configure_node", {"free_reads": "on"}, conn=producer.node.su)
    producer.api_node._settings_at = 0
    assert c.read("SELECT count(*) FROM ledger")["rows"] == [[3]]


def test_nonce_ahead_is_pooled_until_its_turn(producer):
    alice = Client(producer.url, ALICE)
    later = alice.build("exec", "SELECT 2", nonce=2)
    assert alice.post("/tx", later.to_json())["status"] == "pooled"
    assert alice.tx_status(later.tx_hash(alice.chain_id).hex())["in"] == "pool"
    assert alice.account()["next_nonce"] == 3
    alice.exec("SELECT 1", nonce=1)
    assert producer.net().step()["pool"]["executed"] == 1
    assert alice.account()["nonce"] == 2


# mining ---------------------------------------------------------------------------------------

def test_miner_mines_through_the_api(producer):
    Client(producer.url, ALICE).exec("SELECT 1")
    m = Miner(Client(producer.url), MINER.pub, workers=1)
    m.run(blocks=2)
    st = Client(producer.url).status()
    assert st["mined_height"] == 2
    b = Client(producer.url).block(1)
    assert b["header"]["miner_pub"] == MINER.pub.hex() and len(b["entries"]) == 1
    assert Client(producer.url).account(MINER.pub)["credits"] > 0


def test_producer_without_key_cannot_hand_out_templates(make_node, make_api):
    n = make_node()
    n.init(GENESIS)
    api = make_api(n, key=None)
    with pytest.raises(ApiError) as e:
        Client(api.url).template()
    assert e.value.code == "SQ008"


def test_parallel_solver():
    bh, lh = bytes(range(32)), bytes(32)
    nonce = solve(bh, lh, MINER.pub, 12, workers=3, is_stale=lambda: False, poll=0.2)
    assert leading_zero_bits(pow_hash(bh, lh, MINER.pub, nonce)) >= 12
    assert solve(bh, lh, MINER.pub, 60, workers=2, is_stale=lambda: True, poll=0.1) is None


# follower over HTTP ---------------------------------------------------------------------------

def test_follower_syncs_forwards_and_serves(producer, make_node, make_api):
    f = follower(make_node, make_api, upstream=producer)
    alice_p, alice_f = Client(producer.url, ALICE), Client(f.url, ALICE)
    alice_p.exec("CREATE TABLE t(x int); INSERT INTO t VALUES (42)")
    Miner(Client(producer.url), MINER.pub).run(blocks=1)
    assert f.net().step()["imported"] == 1

    # exec sent to the follower is forwarded to the producer and executed there.
    r = alice_f.exec("INSERT INTO t VALUES (43)")
    assert r["status"] == "ok" and r["height"] == 2
    # A paid query sent to the follower is served by it (fee_to = its node_pub, set by the client).
    q = alice_f.query("SELECT count(*) FROM t")
    assert q["status"] == "ok" and q["result"]["rows"] == [[1]] and q["served_by"] == FOLLOWER.pub.hex()
    assert Client(f.url).get("/mempool")[0]["kind"] == "query"
    # The receipt reaches the producer, is logged, and pays the follower.
    d = f.net()
    assert d.step()["forwarded"] == 1
    assert producer.net().step()["pool"]["executed"] == 1
    Miner(Client(producer.url), MINER.pub).run(blocks=1)
    assert d.step()["imported"] == 1
    fee = TEST_CONFIG["min_fee_query"] + len("SELECT count(*) FROM t")
    assert Client(f.url).account(FOLLOWER.pub)["credits"] == fee
    assert Client(f.url).get("/mempool") == []
    assert Client(f.url).status()["mined_height"] == 2


def test_follower_pools_while_upstream_is_down(producer, make_node, make_api):
    f = follower(make_node, make_api, upstream=producer)
    url = producer.url
    producer.stop()
    alice_f = Client(f.url, ALICE)
    r = alice_f.exec("CREATE TABLE t(x int)")
    assert r["status"] == "pooled"
    assert alice_f.exec("INSERT INTO t VALUES (1)")["status"] == "pooled"    # next nonce from the pool
    assert f.net().step()["forwarded"] == 0
    p2 = make_api(producer.node, PRODUCER)                                    # back, on another port
    f.node.su.execute("UPDATE node.settings SET value = %s WHERE key = 'upstream_url'", [p2.url])
    assert url != p2.url
    assert f.net().step()["forwarded"] == 2
    assert p2.net().step()["pool"]["executed"] == 2
    assert Wallet(producer.node, ALICE).rows("SELECT count(*) FROM t") == [[1]]


def test_peer_discovery(producer, make_node, make_api):
    p = producer
    p.node.call("configure_node", {"public_url": p.url}, conn=p.node.su)
    f1 = follower(make_node, make_api, seeds=p.url, key=FOLLOWER)
    f1.node.call("configure_node", {"public_url": f1.url}, conn=f1.node.su)
    f2 = follower(make_node, make_api, seeds=p.url, key=CAROL)
    assert f1.net().step()["peers"] == 1           # finds the producer, announces itself to it
    assert p.net().step()["peers"] == 1            # the producer checks the announced follower
    assert f2.net().step()["peers"] == 1           # learns f1 from the producer's list …
    assert f2.net().step()["peers"] == 2           # … and checks it the next round
    peers = {x["url"]: x["role"] for x in Client(f2.url).get("/peers")}
    assert peers == {p.url: "producer", f1.url: "follower"}
    # Without an upstream setting, f2 syncs from the producer it found.
    Miner(Client(p.url), MINER.pub).run(blocks=1)
    assert f2.net().step()["imported"] == 1


def test_bad_peer_is_skipped(producer, make_node, make_api):
    forger_node = make_node()
    forger_node.init(GENESIS)
    Wallet(forger_node, BOB).transfer(Key.from_mnemonic(index=9), 10**8)
    # The forger signs its block with its own key, writing straight to its database.
    t = forger_node.call("get_block_template")
    bh, lh = bytes.fromhex(t["block_hash"]), bytes.fromhex(t["ledger_hash"])
    forger_node.su.execute("UPDATE sqlchain.blocks SET producer_sig = %s WHERE height = 1",
                           [BOB.sign(seal_message(bh, lh))])
    nonce = next(n for n in range(10**7) if leading_zero_bits(pow_hash(bh, lh, MINER.pub, n)) >= 8)
    forger_node.call("submit_block", 1, MINER.pub.hex(), nonce)
    forger = make_api(forger_node)
    f = follower(make_node, make_api, upstream=forger, seeds=producer.url)
    d = f.net()
    d.step()                                       # forger refused and marked bad; producer has nothing yet
    assert f.node.q1("SELECT failures FROM node.peers WHERE url = %s", forger.url) == 99
    Miner(Client(producer.url), MINER.pub).run(blocks=1)
    assert d.step()["imported"] == 1
    assert "sync_error" not in Client(f.url).status()


def test_divergence_is_reported(producer, make_node, make_api):
    f = follower(make_node, make_api, upstream=producer)
    Client(producer.url, ALICE).exec("CREATE TABLE t(x int); INSERT INTO t VALUES (1)")
    Miner(Client(producer.url), MINER.pub).run(blocks=1)
    d = f.net()
    d.step()
    f.node.su.execute("UPDATE schema_1.t SET x = 2")
    Miner(Client(producer.url), MINER.pub).run(blocks=1)
    assert d.step()["imported"] == 0
    f.api_node._settings_at = 0
    assert "ledger differs" in Client(f.url).status()["sync_error"]


# wallet ---------------------------------------------------------------------------------------

def wallet(api, *args):
    r = subprocess.run([sys.executable, "-m", "sqlchaind", "wallet", "--api", api.url, *args],
                       cwd=ROOT, capture_output=True, text=True, timeout=60)
    assert r.returncode == 0, r.stderr
    return r.stdout


def test_wallet_cli(producer):
    assert wallet(producer, "--key-index", "1", "address").strip() == ALICE.pub.hex()
    k = json.loads(wallet(producer, "keygen"))
    assert Key.from_hex(k["private_key"]).pub.hex() == k["pub"]
    assert json.loads(wallet(producer, "--key-index", "1", "exec", "SELECT 40 + 2"))["result"]["rows"] == [[42]]
    assert json.loads(wallet(producer, "--key-index", "1", "transfer", k["pub"], "777"))["status"] == "ok"
    assert json.loads(wallet(producer, "account", k["pub"]))["credits"] == 777
    assert json.loads(wallet(producer, "--key-index", "1", "log", "--mine"))[-1]["kind"] == "transfer"

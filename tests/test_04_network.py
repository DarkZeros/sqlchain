"""T64: two nodes: a follower imports the producer's blocks, pools and forwards transactions,
serves paid queries, and refuses anything that does not match what it computes itself."""

import copy

import pytest

from conftest import (ALICE, BOB, CAROL, FOLLOWER, MINER, TEST_CONFIG, ChainError, Wallet,
                      genesis)
from sqlchaind.keys import Key
from sqlchaind.tx import leading_zero_bits, pow_hash, seal_message


def forward_pool(src, dst) -> int:
    """What the network daemon does: send the transactions src has not forwarded yet to dst."""
    rows = src.q("SELECT tx_hash, tx FROM node.mempool WHERE forwarded_at IS NULL ORDER BY acc_id, nonce")
    for h, tx in rows:
        dst.call("pool_add", tx)
        src.su.execute("UPDATE node.mempool SET forwarded_at = now() WHERE tx_hash = %s", [h])
    return len(rows)


def same_state(p, f):
    """f has imported everything p has mined: same headers, same log, same ledger."""
    h = f.height() - 1
    assert p.q1("SELECT max(height) FROM sqlchain.blocks WHERE pow_hash IS NOT NULL") == h
    if h in p.sealed_ledger:
        assert f.ledger() == p.sealed_ledger[h]
    cols = "height, prev_hash, tx_root, ledger_hash, ts, difficulty, n_entries, block_hash, miner_pub, nonce, pow_hash"
    mined = f"SELECT {cols} FROM sqlchain.blocks WHERE pow_hash IS NOT NULL ORDER BY height"
    assert p.q(mined) == f.q(mined)
    log = ("SELECT seq, height, kind::text, acc_id, status::text, entry_hash FROM sqlchain.tx_log "
           "WHERE height <= %s ORDER BY seq")
    assert p.q(log, h) == f.q(log, h)


@pytest.fixture
def pair(make_node):
    p, f = make_node(), make_node()
    p.init(genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 1000)]))
    f.init(genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 1000)]),
           role="follower", node_key=FOLLOWER)
    return p, f


def test_same_genesis_same_chain(pair):
    p, f = pair
    assert p.chain_id == f.chain_id
    assert p.ledger() == f.ledger()
    same_state(p, f)


def test_follower_replays_blocks(pair):
    p, f = pair
    alice, bob = Wallet(p, ALICE), Wallet(p, BOB)
    alice.exec("CREATE TABLE notes(id serial PRIMARY KEY, body text, at timestamptz DEFAULT now(), "
               "by_acc bigint DEFAULT sqlchain.tx_account()); "
               "CREATE FUNCTION add(t text) RETURNS int LANGUAGE plpgsql AS "
               "$$ DECLARE i int; BEGIN INSERT INTO notes(body) VALUES (t) RETURNING id INTO i; RETURN i; END $$; "
               f"GRANT USAGE ON SCHEMA schema_{alice.acc_id} TO PUBLIC; GRANT EXECUTE ON FUNCTION add TO PUBLIC; "
               "GRANT INSERT ON notes TO PUBLIC; GRANT USAGE ON SEQUENCE notes_id_seq TO PUBLIC")
    alice.exec("SELECT add('one'), add('two')")
    p.mine()
    bob.exec(f"INSERT INTO schema_{alice.acc_id}.notes(body) VALUES ('from bob')")
    bob.transfer(Key.from_mnemonic(index=9), 5000)              # creates an account
    alice.exec("CREATE TABLE gone(x int); INSERT INTO gone VALUES (1); SELECT 1/0")  # fails, still paid
    alice.query("SELECT count(*) FROM notes")
    p.mine()
    p.call("get_block_template")                     # block 3 sealed but not mined: not exported
    assert f.sync_from(p) == 2
    assert f.height() == 3 and p.export(3) is None
    notes = "SELECT id, body, at, by_acc FROM schema_1.notes ORDER BY id"
    assert f.q(notes) == p.q(notes) and len(f.q(notes)) == 3
    assert f.q1("SELECT count(*) FROM pg_tables WHERE tablename = 'gone'") == 0
    p.mine()
    assert f.sync_from(p) == 1
    same_state(p, f)


def test_follower_does_not_produce(pair):
    p, f = pair
    tx = Wallet(f, ALICE).tx("exec", "SELECT 1")
    for fn, args in [("submit_tx", [tx.to_json()]), ("get_block_template", []), ("process_pool", []),
                     ("submit_block", [1, MINER.pub.hex(), 0])]:
        with pytest.raises(ChainError) as e:
            f.call(fn, *args)
        assert e.value.code == "SQ008", fn
    with pytest.raises(ChainError) as e:
        p.call("import_block", p.export(0))
    assert e.value.code == "SQ008"


def test_pool_forwarding(pair):
    p, f = pair
    a = Wallet(f, ALICE)
    t1 = a.tx("exec", "CREATE TABLE t(x int)", nonce=1)
    t2 = a.tx("exec", "INSERT INTO t VALUES (2)", nonce=2)
    t3 = a.tx("transfer", to_pub=BOB.pub, amount=777, nonce=3)
    for t in (t3, t1, t2):                            # any order
        assert f.call("pool_add", t.to_json())["accepted"]
    assert f.call("pool_add", t1.to_json())["accepted"] is False
    with pytest.raises(ChainError) as e:              # validated before it is pooled
        f.call("pool_add", {**t1.to_json(), "payload": "SELECT 2"})
    assert e.value.code == "SQ002"
    assert forward_pool(f, p) == 3 and forward_pool(f, p) == 0
    assert p.call("process_pool") == {"executed": 3, "waiting": 0, "dropped": 0}
    p.mine()
    f.sync_from(p)
    assert f.q1("SELECT count(*) FROM node.mempool") == 0     # pruned once in a block
    assert f.account(ALICE)["nonce"] == 3 and f.q("SELECT x FROM schema_1.t") == [(2,)]
    same_state(p, f)


def test_query_served_by_follower_pays_follower(pair):
    p, f = pair
    alice = Wallet(p, ALICE)
    alice.exec("CREATE TABLE t(x int); INSERT INTO t VALUES (42)")
    p.mine()
    f.sync_from(p)
    fa = Wallet(f, ALICE)
    q = fa.tx("query", "SELECT x FROM t", fee_to=FOLLOWER.pub)
    r = f.call("serve_query", q.to_json())
    assert r["status"] == "ok" and r["result"]["rows"] == [[42]] and r["served_by"] == FOLLOWER.pub.hex()
    with pytest.raises(ChainError) as e:
        f.call("serve_query", q.to_json())
    assert e.value.code == "SQ009"
    with pytest.raises(ChainError) as e:
        f.call("serve_query", fa.tx("query", "SELECT 1").to_json())     # fee_to is not this node
    assert e.value.code == "SQ008"
    r = f.call("serve_query", fa.tx("query", "DELETE FROM t", fee_to=FOLLOWER.pub).to_json())
    assert r["status"] == "error" and f.q1("SELECT count(*) FROM schema_1.t") == 1
    # The receipts reach the producer, which logs them without running them and pays the follower.
    assert forward_pool(f, p) == 2
    assert p.call("process_pool")["executed"] == 2
    fee = TEST_CONFIG["min_fee_query"] + len("SELECT x FROM t") + TEST_CONFIG["min_fee_query"] + len("DELETE FROM t")
    assert p.account(FOLLOWER)["credits"] == fee
    p.mine()
    f.sync_from(p)
    assert f.account(FOLLOWER)["credits"] == fee
    same_state(p, f)


def test_follower_counts_pooled_spending(pair):
    p, f = pair
    carol = Wallet(f, CAROL)                          # 1000 credits, 997 spendable after rent
    # 800 pending (700 + fee 100): a 200 query would overspend, a 108 one does not.
    f.call("pool_add", carol.tx("transfer", to_pub=ALICE.pub, amount=700).to_json())
    with pytest.raises(ChainError) as e:
        f.call("serve_query", carol.tx("query", "SELECT 1", fee=200, fee_to=FOLLOWER.pub).to_json())
    assert e.value.code == "SQ007"
    assert f.call("serve_query", carol.tx("query", "SELECT 1", fee=100 + 8, fee_to=FOLLOWER.pub)
                  .to_json())["status"] == "ok"


# tampering and divergence ---------------------------------------------------------------------

def _entry(blk, kind):
    return next(e for e in blk["entries"] if e["kind"] == kind)


TAMPER = {
    "payload": lambda b: _entry(b, "exec").update(payload="SELECT 2"),
    "status": lambda b: _entry(b, "exec").update(status="error", error="x"),
    "amount": lambda b: _entry(b, "transfer").update(amount=1),
    "coinbase": lambda b: _entry(b, "coinbase").update(nonce=5),
    "entry_hash": lambda b: _entry(b, "exec").update(entry_hash="00" * 32),
    "drop_first": lambda b: b["entries"].pop(0),
    "drop_last": lambda b: b["entries"].pop(),
    "extra": lambda b: b["entries"].append({**b["entries"][-1], "seq": b["entries"][-1]["seq"] + 1}),
    "ts": lambda b: b["header"].update(ts=b["header"]["ts"] + 1),
    "difficulty": lambda b: b["header"].update(difficulty=b["header"]["difficulty"] + 1),
    "ledger_hash": lambda b: b["header"].update(ledger_hash="11" * 32),
    "tx_root": lambda b: b["header"].update(tx_root="11" * 32),
    "pow_nonce": lambda b: b["header"].update(nonce=b["header"]["nonce"] + 1),
    "miner": lambda b: b["header"].update(miner_pub=BOB.pub.hex()),
    "no_signature": lambda b: b["header"].pop("producer_sig"),
    "other_signer": lambda b: b["header"].update(producer_sig=BOB.sign(seal_message(
        bytes.fromhex(b["header"]["block_hash"]), bytes.fromhex(b["header"]["ledger_hash"]))).hex()),
    "height": lambda b: b["header"].update(height=7),
}


@pytest.mark.parametrize("how", TAMPER)
def test_tampered_blocks_are_rejected(pair, how):
    p, f = pair
    alice = Wallet(p, ALICE)
    p.mine()                                           # so block 2 has a coinbase entry
    f.sync_from(p)
    alice.exec("CREATE TABLE t(x int)")
    alice.transfer(BOB, 100)
    p.mine()
    good = p.export(2)
    bad = copy.deepcopy(good)
    TAMPER[how](bad)
    before = f.ledger()
    with pytest.raises(ChainError) as e:
        f.call("import_block", bad)
    assert e.value.code in ("SQ010", "SQ011"), e.value
    assert f.height() == 2 and f.ledger() == before    # nothing was applied
    assert f.q1("SELECT count(*) FROM pg_tables WHERE schemaname = 'schema_1'") == 0
    f.call("import_block", good)
    same_state(p, f)


def test_forged_chain_is_rejected(pair, make_node):
    """A node with the same genesis but without the producer key cannot make blocks that
    followers accept, even with valid proof of work and valid user transactions."""
    p, f = pair
    forger = make_node()
    forger.init(genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 1000)]))
    Wallet(forger, BOB).transfer(Key.from_mnemonic(index=9), 10**8)
    t = forger.call("get_block_template")
    # The forger signs with its own key, writing straight to its database (sign_block refuses).
    bh, lh = bytes.fromhex(t["block_hash"]), bytes.fromhex(t["ledger_hash"])
    forger.su.execute("UPDATE sqlchain.blocks SET producer_sig = %s WHERE height = %s",
                      [BOB.sign(seal_message(bh, lh)), t["height"]])
    nonce = next(n for n in range(10**7) if leading_zero_bits(pow_hash(bh, lh, MINER.pub, n)) >= 8)
    forger.call("submit_block", t["height"], MINER.pub.hex(), nonce)
    with pytest.raises(ChainError, match="not signed by the producer") as e:
        f.sync_from(forger)
    assert e.value.code == "SQ011"
    assert f.height() == 1
    p.mine()
    assert f.sync_from(p) == 1                         # the real producer's block is accepted


def test_diverged_state_is_detected(pair):
    p, f = pair
    alice = Wallet(p, ALICE)
    alice.exec("CREATE TABLE t(x int); INSERT INTO t VALUES (1)")
    p.mine()
    f.sync_from(p)
    f.su.execute("UPDATE schema_1.t SET x = 2")       # an operator edits the follower's copy
    p.mine()
    with pytest.raises(ChainError, match="ledger differs") as e:
        f.sync_from(p)
    assert e.value.code == "SQ011"


def test_chain_of_followers(pair, make_node):
    p, f = pair
    g = make_node()
    g.init(genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 1000)]),
           role="follower", node_key=CAROL)
    Wallet(p, ALICE).exec("CREATE TABLE t(x int); INSERT INTO t VALUES (1)")
    for _ in range(3):
        p.mine()
    f.sync_from(p)
    assert g.sync_from(f) == 3                         # a follower can feed another follower
    same_state(p, g)


def test_rent_and_expiry_replay(make_node):
    doc = genesis(allocations=[(ALICE, 10**9), (CAROL, 60_000)], rent_per_kib_block=102_400)
    p, f = make_node(), make_node()
    p.init(doc)
    f.init(doc, role="follower", node_key=FOLLOWER)
    Wallet(p, ALICE).exec("CREATE TABLE t(x text); INSERT INTO t SELECT repeat('a', 100) FROM generate_series(1, 50)")
    for _ in range(4):
        p.mine()
    assert p.account(CAROL) is None
    f.sync_from(p)
    assert f.account(CAROL) is None
    same_state(p, f)


def test_pruned_blocks_cannot_be_synced(pair, make_node):
    p, f = pair
    Wallet(p, ALICE).exec("SELECT 1")
    for _ in range(3):
        p.mine()
    f.sync_from(p)                                     # f is in sync before p prunes
    p.call("prune", 1)
    late = make_node()
    late.init(genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 1000)]),
              role="follower", node_key=CAROL)
    with pytest.raises(ChainError) as e:
        late.sync_from(p)
    assert e.value.code == "SQ008"
    assert late.sync_from(f) == 3                      # an archive node still has them
    p.mine()
    assert f.sync_from(p) == 1                         # new blocks are unaffected

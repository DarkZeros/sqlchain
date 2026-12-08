"""T64: several nodes: blocks pass between them, the node follows the chain with the most work,
and switches branches through its final checkpoint (sqlchaind/consensus.py, checkpoint.py)."""

import time

import pytest

from conftest import (ALICE, BOB, CAROL, SERVER, SERVER2, TEST_CONFIG, ChainError, Wallet, complete,
                      genesis, reseal)
from sqlchaind.keys import Key
from sqlchaind.tx import seal_message

DAVE = Key.from_mnemonic(index=8)


@pytest.fixture
def pair(make_node):
    """Two nodes of the same chain with different keys."""
    a, b = make_node(), make_node()
    a.init(genesis(), node_key=SERVER)
    b.init(genesis(), node_key=SERVER2)
    return a, b


def blocks(n, frm=0):
    return n.q(f"SELECT height, pow_hash, ledger_hash FROM sqlchain.blocks WHERE height >= {frm} ORDER BY height")


def same(a, b):
    assert blocks(a) == blocks(b)
    assert a.ledger() == b.ledger()


def child_of(parent: dict, server=SERVER2) -> dict:
    """A block on `parent` with a consistent header (its entries are never replayed)."""
    h = parent["header"]
    return reseal({"header": {**h, "height": h["height"] + 1, "prev_hash": h["pow_hash"],
                              "chain_work": h["chain_work"] + h["difficulty"],
                              "server_pub": server.pub.hex()}, "entries": []},
                  server=server)


# storing blocks --------------------------------------------------------------------------------

def test_headers_are_checked_before_storing(pair):
    a, b = pair
    blk = a.mine()
    assert b.receive(blk) == [{"stored": True, "orphan": False, "invalid": None, "height": 1,
                               "pow_hash": blk["header"]["pow_hash"]}]
    assert b.receive(blk)[0]["known"]
    h = blk["header"]
    bh = bytes.fromhex(h["block_hash"])

    def bad(block, match):
        with pytest.raises(ChainError, match=match) as e:
            b.engine().add(block, "test")
        assert e.value.code == "SQ011"

    bad({**blk, "header": {**h, "nonce": h["nonce"] + 1}}, "proof of work")
    bad({**blk, "header": {**h, "ts": h["ts"] + 1}}, "block_hash does not match")
    bad({**blk, "header": {**h, "server_sig": ALICE.sign(seal_message(bh)).hex()}}, "not signed")
    bad({**blk, "header": {**h, "extra": 1}}, "header fields")
    bad({**blk, "header": {**h, "pow_hash": h["pow_hash"].upper()}}, "lowercase hex")
    bad({**blk, "entries": blk["entries"][1:]}, "n_entries")
    bad(reseal(blk, difficulty=257, chain_work=257), "outside the chain's limits")
    bad({"header": h}, "a block is")
    # Consistent, but its claimed chain work is wrong: stored as invalid (and never imported).
    r = b.receive(reseal(blk, server=SERVER, chain_work=10**6, ts=h["ts"] + 5))[0]
    assert r["stored"] and "chain_work" in r["invalid"]
    assert b.step() == {"imported": 1}
    same(a, b)
    assert b.step() == {}


def test_blocks_from_the_future_are_not_stored_yet(pair):
    """Too far ahead of this node's clock: refused (SQ014) without storing it or marking it
    invalid, so the same block is taken when it is offered again later."""
    a, b = pair
    blk = a.mine()
    ahead = TEST_CONFIG["max_future_ms"]
    future = reseal(blk, server=SERVER, ts=int(time.time() * 1000) + ahead + 1000)
    with pytest.raises(ChainError, match="ahead of this node's clock") as e:
        b.receive(future)
    assert e.value.code == "SQ014"
    assert b.q("SELECT count(*) FROM node.block_store") == [(0,)] and b.height() == 1
    while time.time() * 1000 < future["header"]["ts"] - ahead:
        time.sleep(0.05)
    assert b.receive(future)[0]["stored"] and b.step() == {"imported": 1}
    assert b.q1("SELECT ts FROM sqlchain.blocks WHERE height = 1") == future["header"]["ts"]


def test_orphans_wait_for_their_parent(pair):
    a, b = pair
    bs = [a.mine() for _ in range(3)]
    assert [r["orphan"] for r in b.receive(*reversed(bs))] == [True, True, False]
    assert b.q("SELECT height, chain_work FROM node.block_store ORDER BY height") == \
        [(1, 256), (2, 512), (3, 768)]
    assert b.step()["imported"] == 3
    same(a, b)


def test_blocks_flow_both_ways(pair):
    a, b = pair
    Wallet(a, ALICE).exec("CREATE TABLE t(id serial, x int); INSERT INTO t(x) VALUES (1)")
    b.receive(*[a.export(1)])
    b.step()
    w = Wallet(b, ALICE)
    w.auto_mine = False
    w.exec("INSERT INTO t(x) VALUES (2)")
    b2 = complete(b.build(), SERVER2)
    b.receive(b2)
    a.receive(b2)
    assert b.step() == {"imported": 1} and a.step() == {"imported": 1}
    same(a, b)
    assert a.q("SELECT * FROM schema_1.t ORDER BY id") == [(1, 1), (2, 2)]
    assert a.credits(SERVER2) > 0                      # b's share of the fees, paid on a too


# fork choice -----------------------------------------------------------------------------------

def test_reorganisation_to_the_chain_with_more_work(pair):
    a, b = pair
    a.engine().step()                                  # creates the final checkpoint at genesis
    a.su.execute("INSERT INTO node.peers (url) VALUES ('http://peer.example')")
    # a: Alice's table and a new account (id 3, Carol), in two blocks.
    alice = Wallet(a, ALICE)
    alice.exec("CREATE TABLE t(id serial, x int); INSERT INTO t(x) VALUES (1)")
    alice.transfer(CAROL, 5000)
    alice.auto_mine = False
    alice.exec("INSERT INTO t(x) VALUES (2)")          # pending on a
    # b: three blocks; its account 3 is Dave (the role role_3 already exists in a's cluster).
    Wallet(b, BOB).transfer(DAVE, 7000)
    b.mine()
    b.mine()
    branch = [b.export(h) for h in (1, 2, 3)]
    a.receive(*branch)
    out = a.step()
    assert out["reorg"] == {"fork": 0, "undone": 2, "imported": 3, "repooled": 2}
    same(a, b)
    assert a.account(DAVE)["id"] == 3 and a.account(CAROL) is None
    assert a.q1("SELECT count(*) FROM pg_namespace WHERE nspname = 'schema_1'") == 1
    assert a.q1("SELECT count(*) FROM pg_tables WHERE schemaname = 'schema_1'") == 0
    # The node's own tables came along; Alice's transactions are back in the pool (the third
    # was there already).
    assert a.q1("SELECT value FROM node.settings WHERE key = 'node_pub'") == SERVER.pub.hex()
    assert a.q1("SELECT count(*) FROM node.peers") == 1
    assert a.q1("SELECT count(*) FROM node.mempool") == 3
    assert a.q1("SELECT count(*) FROM node.block_store") == 3
    # The next block of a includes them, and b follows.
    nxt = a.mine()
    assert len(nxt["results"]) == 3
    assert a.q("SELECT * FROM schema_1.t ORDER BY id") == [(1, 1), (2, 2)]
    b.receive(nxt)
    assert b.step() == {"imported": 1, "finalised": 1}       # b is at 4: its checkpoint at 1
    same(a, b)


def test_equal_work_keeps_the_current_chain(pair):
    a, b = pair
    a.mine()
    other = b.mine()
    a.receive(other)
    assert a.step() == {}
    assert blocks(a) != blocks(b)


def test_reorganisation_below_the_checkpoint_rebuilds_it(pair):
    a, b = pair
    for _ in range(6):
        a.mine()
    a.step()
    assert a.engine().final_height() == 3              # confirmations = 3
    for _ in range(7):
        b.mine()
    a.receive(*[b.export(h) for h in range(1, 8)])
    out = a.step()
    assert out["reorg"]["fork"] == 0 and out["reorg"]["imported"] == 7
    assert out["finalised"] == 4
    same(a, b)
    dbs = a.engine().dbs
    with dbs.connect(dbs.final) as c:
        tip = c.execute("SELECT height, pow_hash FROM sqlchain.blocks ORDER BY height DESC LIMIT 1").fetchone()
    assert tip == (4, b.q1("SELECT pow_hash FROM sqlchain.blocks WHERE height = 4"))


def test_restore_replays_the_blocks_after_the_checkpoint(pair):
    """A fork above the checkpoint: the copy of the checkpoint gets the live blocks up to the
    fork, then the branch."""
    a, b = pair
    alice = Wallet(a, ALICE)
    alice.exec("CREATE TABLE t(id serial, x int)")
    for i in range(5):
        alice.exec(f"INSERT INTO t(x) VALUES ({i})")
    b.receive(*[a.export(h) for h in range(1, 7)])
    b.step()                                           # b = a, final at 3
    a.receive(*[b.export(h) for h in range(1, 7)])     # (known)
    a.engine().step()
    assert a.engine().final_height() == 3
    Wallet(a, ALICE).exec("INSERT INTO t(x) VALUES (100)")        # a: block 7
    wb = Wallet(b, ALICE)
    wb.exec("INSERT INTO t(x) VALUES (200)")                      # b: blocks 7 and 8
    b.mine()
    a.receive(b.export(7), b.export(8))
    out = a.step()
    # Alice's transaction of the undone block used the nonce that her transaction on the new
    # branch uses: it does not come back (the "double spend" is gone).
    assert out["reorg"] == {"fork": 6, "undone": 1, "imported": 2, "repooled": 0}
    same(a, b)
    assert a.q("SELECT id, x FROM schema_1.t ORDER BY id") == [(i + 1, i) for i in range(5)] + [(6, 200)]
    w = Wallet(a, ALICE)
    assert w.exec("INSERT INTO t(x) VALUES (300) RETURNING id")["result"]["rows"] == [[7]]


def test_invalid_blocks_are_marked_with_their_descendants(pair):
    a, b = pair
    good = b.mine(apply=False)
    bad = reseal(good, ledger_hash="11" * 32)
    kid = child_of(bad)
    assert a.receive(kid)[0]["orphan"]
    assert a.receive(bad)[0]["orphan"] is False
    assert a.step() == {"imported": 0}
    rows = dict(a.q("SELECT height, invalid FROM node.block_store"))
    assert "state differs" in rows[1] and rows[2].startswith("ancestor")
    assert a.tip() == 0 and a.step() == {}
    # A block on an invalid one is invalid as soon as it arrives.
    late = child_of(bad, server=SERVER)
    assert a.receive(late)[0]["invalid"].startswith("ancestor")


def test_without_admin_access_a_node_only_extends(pair, make_node):
    a, b = pair
    a.engine(admin=False)
    a.mine()
    b.mine()
    b.mine()
    a.receive(b.export(1), b.export(2))
    assert a.step() == {"stuck": 0}
    assert a.tip() == 1


# checkpoints -----------------------------------------------------------------------------------

def test_final_checkpoint_follows_the_tip(pair):
    a, _ = pair
    a.step()
    for _ in range(5):
        a.mine()
    assert a.step() == {"finalised": 2}
    assert a.call("status")["final_height"] == 2
    dbs = a.engine().dbs
    with dbs.connect(dbs.final) as c:
        assert c.execute("SELECT ledger_hash FROM sqlchain.blocks WHERE height = 2").fetchone()[0] == \
            a.q1("SELECT ledger_hash FROM sqlchain.blocks WHERE height = 2")
    # Pruning keeps the blocks after the checkpoint (a restore replays them).
    assert a.call("prune", 0) == 0


def test_pruning_starts_over_after_a_reorganisation(pair):
    """The swapped-in copy comes from the checkpoint, which is never pruned: the next prune goes
    over the old blocks again instead of resuming where it stopped on the database it replaced."""
    a, b = pair
    Wallet(a, ALICE).exec("SELECT 'old'")              # block 1, on both chains
    for _ in range(5):
        a.mine()
    b.receive(*[a.export(h) for h in range(1, 7)])
    b.step()
    a.step()                                           # final at 3
    assert a.call("prune", 0) == 1                     # block 1's transaction
    assert a.call("prune", 0) == 0
    a.mine()                                           # a: block 7
    b.mine()
    b.mine()                                           # b: blocks 7 and 8, more work
    a.receive(b.export(7), b.export(8))
    assert a.step()["reorg"]["fork"] == 6
    assert a.q1("SELECT signature IS NULL FROM sqlchain.tx_log WHERE height = 1 AND kind = 'exec'") is False
    assert a.call("prune", 0) == 1


def test_an_interrupted_swap_is_finished(pair):
    a, _ = pair
    e = a.engine()
    a.step()
    a.mine()
    dbs = e.dbs
    dbs.clone(dbs.final, dbs.next)
    e.chain.close()
    for c in (a.su, a.api):
        c.close()
    with dbs.admin() as adm:                           # crash after renaming the live database
        dbs._close_others(adm, None, 5)
        dbs.rename(adm, dbs.live, dbs.old)
    dbs.recover()
    assert not dbs.exists(dbs.old) and not dbs.exists(dbs.next)
    a.reconnect()
    assert a.tip() == 0                                # the copy, at the checkpoint

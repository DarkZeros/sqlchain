"""T63: blocks: template, mining, submission, rewards, linkage, difficulty, rent, pruning."""

import time

import pytest

from conftest import ALICE, CAROL, MINER, PRODUCER, TEST_CONFIG, ChainError, Wallet, genesis
from sqlchaind.keys import verify
from sqlchaind.tx import block_hash, entry_hash, leading_zero_bits, pow_hash, seal_message, tx_root


def test_template_seals_once(node, alice):
    alice.exec("SELECT 1")
    t1 = node.call("get_block_template")
    assert t1["height"] == 1 and t1["n_entries"] == 1 and t1["difficulty"] == 8
    assert node.call("get_block_template") == t1          # same block until it is mined
    assert alice.exec("SELECT 2")["height"] == 2           # new entries go to the next block
    assert node.call("get_block_template") == t1


def test_mine_and_rewards(node, alice):
    alice.exec("SELECT 1")
    t = node.mine(MINER)
    b = node.q("SELECT miner_pub, pow_hash FROM sqlchain.blocks WHERE height = %s", t["height"])[0]
    assert bytes(b[0]) == MINER.pub and leading_zero_bits(bytes(b[1])) >= 8
    reward, share = TEST_CONFIG["block_reward"], TEST_CONFIG["block_reward"] // 100
    assert node.account(MINER)["credits"] == reward - share
    cb = node.q("SELECT height, ref_height, nonce, amount FROM sqlchain.tx_log WHERE kind = 'coinbase' "
                "ORDER BY seq")
    assert cb == [(2, 1, 0, reward - share), (2, 1, 1, share)]
    assert node.account(PRODUCER)["credits"] >= share


def test_empty_blocks(node):
    for _ in range(3):
        node.mine()
    assert node.q1("SELECT max(height) FROM sqlchain.blocks WHERE pow_hash IS NOT NULL") == 3
    assert node.q1("SELECT n_entries FROM sqlchain.blocks WHERE height = 1") == 0


def test_blocks_must_be_signed_by_the_producer(node):
    t = node.call("get_block_template")
    assert "producer_sig" not in t
    bh, lh = bytes.fromhex(t["block_hash"]), bytes.fromhex(t["ledger_hash"])
    good = next(n for n in range(10**7) if leading_zero_bits(pow_hash(bh, lh, MINER.pub, n)) >= 8)
    with pytest.raises(ChainError, match="not signed") as e:
        node.call("submit_block", t["height"], MINER.pub.hex(), good)
    assert e.value.code == "SQ010"
    for sig in [ALICE.sign(seal_message(bh, lh)).hex(),          # wrong key
                PRODUCER.sign(seal_message(lh, bh)).hex(),       # wrong message
                "zz", "00" * 64]:
        with pytest.raises(ChainError, match="not a signature") as e:
            node.call("sign_block", t["height"], sig)
        assert e.value.code == "SQ010"
    signed = node.call("sign_block", t["height"], PRODUCER.sign(seal_message(bh, lh)).hex())
    assert verify(PRODUCER.pub, seal_message(bh, lh), bytes.fromhex(signed["producer_sig"]))
    assert node.call("get_block_template") == signed
    with pytest.raises(ChainError, match="not sealed"):
        node.call("sign_block", 0, signed["producer_sig"])
    assert node.call("submit_block", t["height"], MINER.pub.hex(), good)["accepted"]


def test_bad_submissions(node):
    t = node.template()
    bh, lh = bytes.fromhex(t["block_hash"]), bytes.fromhex(t["ledger_hash"])
    bad = next(n for n in range(10**6) if leading_zero_bits(pow_hash(bh, lh, MINER.pub, n)) < 8)
    for args, msg in [((t["height"], MINER.pub.hex(), bad), "leading zero bits"),
                      ((t["height"] + 1, MINER.pub.hex(), 0), "not sealed"),
                      ((t["height"], "02" * 10, 0), "miner_pub"),
                      ((t["height"], "zz", 0), "miner_pub")]:
        with pytest.raises(ChainError, match=msg) as e:
            node.call("submit_block", *args)
        assert e.value.code == "SQ010"
    good = next(n for n in range(10**7) if leading_zero_bits(pow_hash(bh, lh, MINER.pub, n)) >= 8)
    # A proof found for one miner key does not work for another.
    if leading_zero_bits(pow_hash(bh, lh, ALICE.pub, good)) < 8:
        with pytest.raises(ChainError):
            node.call("submit_block", t["height"], ALICE.pub.hex(), good)
    node.call("submit_block", t["height"], MINER.pub.hex(), good)
    with pytest.raises(ChainError, match="already mined"):
        node.call("submit_block", t["height"], MINER.pub.hex(), good)


def test_headers_verify_independently(node, alice, bob):
    """Recompute every header field in Python from the log."""
    alice.exec("CREATE TABLE t(x int)")
    bob.transfer(CAROL, 1000)
    alice.query("SELECT 1")
    for _ in range(3):
        node.mine()
        alice.exec("INSERT INTO t VALUES (1)")
    prev_pow = None
    for h, prev, root, lh, ts, d, n, bh, sig, miner, nonce, pw in node.q(
            "SELECT height, prev_hash, tx_root, ledger_hash, ts, difficulty, n_entries, block_hash, "
            "producer_sig, miner_pub, nonce, pow_hash FROM sqlchain.blocks WHERE pow_hash IS NOT NULL "
            "ORDER BY height"):
        entries = node.q("SELECT seq, ts, tx_hash, status = 'ok', fee_acc, entry_hash FROM sqlchain.tx_log "
                         "WHERE height = %s ORDER BY seq", h)
        hashes = [entry_hash(s, t, bytes(x), ok, fa) for s, t, x, ok, fa, _ in entries]
        assert hashes == [bytes(e[5]) for e in entries]
        assert n == len(entries) and bytes(root) == tx_root(hashes)
        assert bytes(prev) == (prev_pow or bytes(32))
        assert bytes(bh) == block_hash(h, bytes(prev), bytes(root), ts, d)
        assert h == 0 or verify(PRODUCER.pub, seal_message(bytes(bh), bytes(lh)), bytes(sig))
        assert bytes(pw) == pow_hash(bytes(bh), bytes(lh), bytes(miner), nonce)
        assert leading_zero_bits(bytes(pw)) >= d
        prev_pow = bytes(pw)
    assert prev_pow.hex() != node.chain_id.hex()


def test_chain_id_is_pow_of_block_0(node):
    assert bytes(node.q1("SELECT pow_hash FROM sqlchain.blocks WHERE height = 0")) == node.chain_id


def test_difficulty_rises_when_blocks_are_fast(make_node):
    n = make_node()
    n.init(genesis(initial_difficulty=1, min_difficulty=1, max_difficulty=4, block_rate_ms=10**9,
                   retarget_window=3))
    for _ in range(6):
        n.mine()
    assert n.q("SELECT difficulty FROM sqlchain.blocks WHERE height > 0 ORDER BY height") == \
        [(1,), (2,), (3,), (4,), (4,), (4,)]


def test_difficulty_falls_when_blocks_are_slow(make_node):
    n = make_node()
    n.init(genesis(initial_difficulty=4, min_difficulty=2, max_difficulty=8, block_rate_ms=1,
                   retarget_window=3))
    for _ in range(4):
        n.mine()
        time.sleep(0.01)
    assert n.q("SELECT difficulty FROM sqlchain.blocks WHERE height > 0 ORDER BY height") == \
        [(4,), (3,), (2,), (2,)]


# storage and rent -----------------------------------------------------------------------------

def test_storage_is_measured_at_seal(node, alice):
    before = node.account(ALICE)
    alice.exec("CREATE TABLE big(x text); INSERT INTO big SELECT repeat('x', 1000) FROM generate_series(1, 20)")
    assert node.account(ALICE)["storage_bytes"] == before["storage_bytes"]   # not yet
    node.mine()
    after = node.account(ALICE)
    assert after["storage_bytes"] > before["storage_bytes"] + 20_000
    assert after["rent_per_block"] > before["rent_per_block"]
    assert after["rent_paid_height"] == 1


def test_state_hash_tracks_contents(node, alice):
    alice.exec("CREATE TABLE t(x int)")
    node.mine()
    h1 = node.q1("SELECT state_hash FROM sqlchain.ledger WHERE id = %s", alice.acc_id)
    alice.exec("INSERT INTO t VALUES (1)")
    node.mine()
    h2 = node.q1("SELECT state_hash FROM sqlchain.ledger WHERE id = %s", alice.acc_id)
    alice.exec("DELETE FROM t")
    node.mine()
    h3 = node.q1("SELECT state_hash FROM sqlchain.ledger WHERE id = %s", alice.acc_id)
    assert h1 != h2 and h3 == h1


def test_rent_is_charged_lazily(make_node):
    n = make_node()
    n.init(genesis(rent_per_kib_block=1024))  # 1 credit per byte per block
    a = Wallet(n, ALICE)
    start = n.account(ALICE)
    for _ in range(3):
        n.mine()
    assert n.account(ALICE)["credits"] == start["credits"]  # nothing written yet
    a.exec("SELECT 1", fee=5000)
    acc = n.account(ALICE)
    # Genesis accounts pay from block 0 (rent_paid_height -1) through the last sealed block, 3.
    assert start["rent_paid_height"] == -1
    assert acc["credits"] == start["credits"] - 5000 - 4 * start["rent_per_block"]
    assert acc["rent_paid_height"] == 3


def test_expired_accounts_are_deleted(make_node):
    n = make_node()
    n.init(genesis(rent_per_kib_block=102_400))   # 256 bytes → 25,600 credits per block
    a = Wallet(n, ALICE)
    a.transfer(CAROL, 30_000)
    carol = Wallet(n, CAROL)
    carol_id = carol.acc_id
    carol.exec("CREATE TABLE shared(x int); INSERT INTO shared VALUES (1); "
               f"GRANT USAGE ON SCHEMA schema_{carol_id} TO role_{a.acc_id}; GRANT SELECT ON shared TO role_{a.acc_id}",
               fee=2000)
    assert a.exec(f"CREATE VIEW mirror AS SELECT x FROM schema_{carol_id}.shared")["status"] == "ok"
    for _ in range(3):
        n.mine()
    assert n.account(CAROL) is None
    assert n.q1("SELECT count(*) FROM pg_roles WHERE rolname = %s", f"role_{carol_id}") == 0
    assert n.q1("SELECT count(*) FROM pg_namespace WHERE nspname = %s", f"schema_{carol_id}") == 0
    # Objects of other accounts that depended on Carol's are gone too.
    assert n.q1(f"SELECT count(*) FROM pg_views WHERE schemaname = 'schema_{a.acc_id}'") == 0
    # The same key can be funded again: it gets a new account id, so old signatures do not replay.
    a.transfer(CAROL, 10**6)
    assert n.account(CAROL)["id"] != carol_id


# pruning --------------------------------------------------------------------------------------

def test_pruning(node, alice):
    alice.exec("SELECT 'old'")
    node.mine()
    node.mine()
    assert node.export(1) is not None
    assert node.call("prune", 1) == 1
    assert node.q("SELECT payload, signature FROM sqlchain.tx_log WHERE height = 1 AND kind = 'exec'") == \
        [(None, None)]
    assert node.q1("SELECT count(*) FROM sqlchain.tx_log WHERE height = 1") == 1  # entry kept
    with pytest.raises(ChainError, match="pruned") as e:
        node.export(1)
    assert e.value.code == "SQ008"
    assert node.export(2) is not None

"""T63: blocks: templates, mining, import checks, rewards, linkage, difficulty, rent, pruning."""

import time

import pytest

from conftest import (ALICE, CAROL, MINER, SERVER, SERVER2, TEST_CONFIG, ChainError, Wallet, complete,
                      genesis)
from sqlchaind.keys import verify
from sqlchaind.tx import (block_hash, block_work, entry_hash, header_hash, leading_zero_bits, pow_hash,
                          seal_message, tx_root)


def test_template(node, alice):
    alice.submit(alice.tx("exec", "SELECT 1"))
    t = node.build()
    h = t["header"]
    assert h["height"] == 1 and h["prev_hash"] == node.chain_id.hex() and h["difficulty"] == 8
    assert h["server_pub"] == SERVER.pub.hex() and h["miner_pub"] == MINER.pub.hex()
    assert "server_sig" not in h and "nonce" not in h and "pow_hash" not in h
    assert bytes.fromhex(h["block_hash"]) == header_hash(h)
    assert h["chain_work"] == 1 + 2**8 and h["n_entries"] == 3          # exec + 2 coinbase outputs
    assert [e["seq"] for e in t["entries"]] == [4, 5, 6] and t["dropped"] == 0
    assert node.height() == 1                                             # nothing applied
    with pytest.raises(ChainError) as e:
        node.call("build_block", "02" * 10, MINER.pub.hex())
    assert e.value.code == "SQ010"


def test_mine_and_rewards(node, alice):
    alice.exec("SELECT 1")
    b = node.q("SELECT miner_pub, server_pub, pow_hash FROM sqlchain.blocks WHERE height = 1")[0]
    assert bytes(b[0]) == MINER.pub and bytes(b[1]) == SERVER.pub and leading_zero_bits(bytes(b[2])) >= 8
    reward = TEST_CONFIG["block_reward"]
    fee = TEST_CONFIG["min_fee_exec"] + len("SELECT 1")
    assert node.credits(MINER) == reward and node.credits(SERVER) == fee // 2
    cb = node.q("SELECT height, ref_height, nonce, amount FROM sqlchain.tx_log WHERE kind = 'coinbase' "
                "ORDER BY seq")
    assert cb == [(1, 1, 0, reward), (1, 1, 1, fee // 2)]


def test_empty_blocks(node):
    for _ in range(3):
        node.mine()
    assert node.q1("SELECT max(height) FROM sqlchain.blocks") == 3
    assert node.q1("SELECT n_entries FROM sqlchain.blocks WHERE height = 1") == 1     # the reward


def test_blocks_from_another_node(make_node, node, alice, bob):
    """A second node with the same genesis imports what the first built: same state, same log."""
    other = make_node()
    other.init(genesis(), node_key=SERVER2)
    alice.exec("CREATE TABLE t(id serial, x int); INSERT INTO t(x) VALUES (1)")
    alice.exec("SELECT 1/0")                                               # failed: logged, paid
    bob.transfer(CAROL, 5000)
    alice.query("SELECT 1")
    alice.exec("INSERT INTO t(x) VALUES (2)")      # (with the query's receipt)
    assert other.sync_from(node) == 4
    assert other.ledger() == node.ledger()
    assert other.q("SELECT * FROM sqlchain.blocks ORDER BY height") == \
        node.q("SELECT * FROM sqlchain.blocks ORDER BY height")
    assert other.q("SELECT * FROM schema_1.t") == node.q("SELECT * FROM schema_1.t") == [(1, 1), (2, 2)]
    # And the other way round: blocks of the second node, with its key, pay it.
    w = Wallet(other, ALICE)
    w.exec("INSERT INTO t(x) VALUES (3)")
    assert node.sync_from(other) == 1
    assert node.credits(SERVER2) == other.credits(SERVER2) > 0
    assert node.q("SELECT max(id) FROM schema_1.t") == [(3,)]
    assert node.call("status")["tip_hash"] == other.call("status")["tip_hash"]


def reseal(block: dict, server=None, **changes) -> dict:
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
    key = server or next(k for k in (SERVER, SERVER2, ALICE) if k.pub.hex() == h["server_pub"])
    return complete({"header": h, "entries": entries}, key)


def test_import_rejects_bad_blocks(node, alice, bob):
    alice.exec("CREATE TABLE t(id serial, x int)")
    alice.submit(alice.tx("exec", "INSERT INTO t(x) VALUES (1)"))
    bob.submit(bob.tx("transfer", to_pub=CAROL.pub, amount=10))
    good = node.mine(apply=False)
    before = (node.ledger(), node.q("SELECT * FROM sqlchain.chain_state"),
              node.q1("SELECT last_value FROM schema_1.t_id_seq"))
    gh = good["header"]

    def bad(block, match, code="SQ011"):
        with pytest.raises(ChainError, match=match) as e:
            node.import_block(block)
        assert e.value.code == code, e.value

    def with_header(**kw):
        return {**good, "header": {**gh, **kw}}

    nonce_bad = next(n for n in range(10**6)
                     if leading_zero_bits(pow_hash(bytes.fromhex(gh["block_hash"]), n)) < 8)
    bad(with_header(nonce=gh["nonce"] + 1), "proof of work")
    bad(with_header(nonce=nonce_bad, pow_hash=pow_hash(bytes.fromhex(gh["block_hash"]), nonce_bad).hex()),
        "proof of work")
    bad(with_header(ts=gh["ts"] + 1), "block_hash does not match")
    bad(with_header(server_sig=ALICE.sign(seal_message(bytes.fromhex(gh["block_hash"]))).hex()), "not signed")
    bad(with_header(server_sig=None), "not signed")
    bad(with_header(nonce=None), "incomplete")
    bad(with_header(chain_work=gh["chain_work"] * 2), "header differs")   # (fork choice uses it)
    bad(with_header(height=5), "does not extend", "SQ012")
    bad(with_header(prev_hash="00" * 32), "does not extend", "SQ012")
    bad(reseal(good, ledger_hash="11" * 32), "state differs")
    bad(reseal(good, difficulty=9), "difficulty 9 should be 8")
    # Another node cannot take this template's fee share: the coinbase pays the block's server.
    bad(reseal(good, server=SERVER2, server_pub=SERVER2.pub.hex()), "entry .* differs")
    # Entries: one left out, a transaction after the coinbase, an inflated reward, a lie about
    # an outcome.
    bad(reseal({**good, "entries": good["entries"][1:]}), "expected entry")
    e = good["entries"]
    swapped = [*e[:1], {**e[3], "seq": e[1]["seq"]}, {**e[1], "seq": e[2]["seq"]}, {**e[2], "seq": e[3]["seq"]},
               *e[4:]]
    bad(reseal({**good, "entries": swapped}), "after the coinbase|rejected|differs")
    more = [*e[:-2], {**e[-2], "amount": e[-2]["amount"] + 1}, e[-1]]
    bad(reseal({**good, "entries": more}), "differs")
    assert [x["kind"] for x in e] == ["exec", "transfer", "coinbase", "coinbase"]
    lie = [{**e[0], "status": "error", "error": "made up"}, *e[1:]]
    bad(reseal({**good, "entries": lie}), "failed in the block but succeeds here")
    lie = [e[0], {**e[1], "status": "error", "error": "made up"}, *e[2:]]
    bad(reseal({**good, "entries": lie}), "entry .* differs")
    bad({**good, "entries": good["entries"][:-1]}, "coinbase must be outputs")
    # Nothing was applied, and sequences are where they were.
    assert (node.ledger(), node.q("SELECT * FROM sqlchain.chain_state"),
            node.q1("SELECT last_value FROM schema_1.t_id_seq")) == before
    node.import_block(good)
    assert node.q("SELECT id, x FROM schema_1.t") == [(1, 1)]


def test_headers_verify_independently(node, alice, bob):
    """Recompute every header field in Python from the log."""
    alice.exec("CREATE TABLE t(x int)")
    bob.transfer(CAROL, 1000)
    alice.query("SELECT 1")
    for _ in range(3):
        node.mine(server=SERVER2)
        alice.exec("INSERT INTO t VALUES (1)")
    prev_pow, work = None, 0
    for h, prev, root, lh, ts, d, n, server, miner, bh, cw, sig, nonce, pw in node.q(
            "SELECT height, prev_hash, tx_root, ledger_hash, ts, difficulty, n_entries, server_pub, "
            "miner_pub, block_hash, chain_work, server_sig, nonce, pow_hash FROM sqlchain.blocks "
            "ORDER BY height"):
        entries = node.q("SELECT seq, ts, tx_hash, status = 'ok', fee_acc, entry_hash FROM sqlchain.tx_log "
                         "WHERE height = %s ORDER BY seq", h)
        hashes = [entry_hash(s, t, bytes(x), ok, fa) for s, t, x, ok, fa, _ in entries]
        assert hashes == [bytes(e[5]) for e in entries]
        assert n == len(entries) and bytes(root) == tx_root(hashes)
        assert bytes(prev) == (prev_pow or bytes(32))
        assert bytes(bh) == block_hash(h, bytes(prev), bytes(root), bytes(lh), ts, d, bytes(server), bytes(miner))
        assert h == 0 or verify(bytes(server), seal_message(bytes(bh)), bytes(sig))
        assert bytes(pw) == pow_hash(bytes(bh), nonce)
        assert leading_zero_bits(bytes(pw)) >= d
        work += block_work(d)
        assert cw == work
        prev_pow = bytes(pw)
    assert prev_pow.hex() != node.chain_id.hex()
    assert node.call("status")["chain_work"] == work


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
    alice.submit(alice.tx("exec", "CREATE TABLE big(x text); "
                                  "INSERT INTO big SELECT repeat('x', 1000) FROM generate_series(1, 20)"))
    node.mine()
    after = node.account(ALICE)
    assert after["storage_bytes"] > before["storage_bytes"] + 20_000
    assert after["rent_per_block"] > before["rent_per_block"]
    assert after["rent_paid_height"] == 1


def test_state_hash_tracks_contents(node, alice, bob):
    """The ledger hash (in every header) covers the accounts' contents: rows, definitions,
    privileges and sequence positions."""
    def state():
        return node.q1("SELECT state_hash FROM sqlchain.ledger WHERE id = %s", alice.acc_id)
    alice.exec("CREATE TABLE t(x int)")
    h1 = state()
    alice.exec("INSERT INTO t VALUES (1)")
    h2 = state()
    alice.exec("DELETE FROM t")
    assert h1 != h2 and state() == h1
    seen = {h1, h2}
    for sql in (f"GRANT USAGE ON SCHEMA schema_{alice.acc_id} TO PUBLIC",
                "GRANT SELECT ON t TO PUBLIC",
                "CREATE INDEX t_x ON t(x)",
                "ALTER TABLE t ADD CONSTRAINT positive CHECK (x > 0)",
                "CREATE SEQUENCE s", "SELECT nextval('s')",
                "CREATE VIEW v AS SELECT x FROM t", "CREATE OR REPLACE VIEW v AS SELECT x + 1 AS x FROM t",
                "CREATE FUNCTION f() RETURNS int LANGUAGE sql AS 'SELECT 1'",
                "ALTER FUNCTION f() SECURITY DEFINER",
                "CREATE TYPE mood AS ENUM ('ok')", "ALTER TYPE mood ADD VALUE 'meh'"):
        assert alice.exec(sql)["status"] == "ok", sql
        assert state() not in seen, sql
        seen.add(state())
    assert node.q1("SELECT ledger_hash FROM sqlchain.blocks ORDER BY height DESC LIMIT 1") == \
        node.q1("SELECT sqlchain.ledger_hash()")


def test_templates_and_failed_imports_keep_sequences(make_node, node, alice):
    """nextval() is not undone by a rollback: templates and rejected blocks put sequences back,
    so the next block numbers rows the same on every node."""
    other = make_node()
    other.init(genesis(), node_key=SERVER2)
    alice.exec("CREATE TABLE t(id serial, x int)")
    other.sync_from(node)
    alice.submit(alice.tx("exec", "INSERT INTO t(x) VALUES (1)"))
    good = node.mine(apply=False)
    for _ in range(3):
        node.build()                                                     # templates
        with pytest.raises(ChainError):                                  # a block that fails late
            other.import_block(reseal(good, ledger_hash="11" * 32))
    node.import_block(good)
    other.import_block(good)
    assert node.q("SELECT id FROM schema_1.t") == other.q("SELECT id FROM schema_1.t") == [(1,)]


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
    a.transfer(CAROL, 60_000)                     # enough for two blocks
    carol = Wallet(n, CAROL)
    carol_id = carol.acc_id
    r = carol.exec("CREATE TABLE shared(x int); INSERT INTO shared VALUES (1); "
                   f"GRANT USAGE ON SCHEMA schema_{carol_id} TO role_{a.acc_id}; "
                   f"GRANT SELECT ON shared TO role_{a.acc_id}", fee=2000)
    assert r["status"] == "ok", r
    r = a.exec(f"CREATE VIEW mirror AS SELECT x FROM schema_{carol_id}.shared")
    assert r["status"] == "ok", r
    for _ in range(3):
        n.mine()
    assert n.account(CAROL) is None
    assert n.q1("SELECT count(*) FROM pg_namespace WHERE nspname = %s", f"schema_{carol_id}") == 0
    # Its role stays (roles are shared with the node's checkpoint copies), without anything.
    assert n.q1("SELECT count(*) FROM pg_class c JOIN pg_roles r ON r.oid = c.relowner "
                "WHERE r.rolname = %s", f"role_{carol_id}") == 0
    # Objects of other accounts that depended on Carol's are gone too.
    assert n.q1(f"SELECT count(*) FROM pg_views WHERE schemaname = 'schema_{a.acc_id}'") == 0
    # The same key can be funded again: it gets a new account id, so old signatures do not replay.
    a.transfer(CAROL, 10**6)
    assert n.account(CAROL)["id"] != carol_id


# pruning --------------------------------------------------------------------------------------

def test_pruning(node, alice):
    alice.exec("SELECT 'old'")
    for _ in range(5):
        node.mine()
    assert node.export(1) is not None
    assert node.call("prune", 1) == 1          # keeps at least confirmations + 1 blocks: 6 - 4
    assert node.q("SELECT payload, signature FROM sqlchain.tx_log WHERE height = 1 AND kind = 'exec'") == \
        [(None, None)]
    assert node.q1("SELECT count(*) FROM sqlchain.tx_log WHERE height = 1") == 3  # entries kept
    with pytest.raises(ChainError, match="pruned") as e:
        node.export(1)
    assert e.value.code == "SQ008"
    assert node.export(2) is not None

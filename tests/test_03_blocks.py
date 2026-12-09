"""T63: blocks: templates, mining, import checks, rewards, linkage, difficulty, rent, pruning."""

import time
from types import SimpleNamespace

import psycopg
import psycopg.types.json
import pytest

from conftest import (ALICE, CAROL, GENESIS_TS, MINER, SERVER, SERVER2, SERVER3, TEST_CONFIG, ChainError,
                      Wallet, genesis, reseal)
from sqlchaind.keys import valid_pub, verify
from sqlchaind.tx import (block_hash, block_work, entry_hash, header_hash, meets_difficulty, pow_hash,
                          seal_message, tx_root)


def test_template(node, alice):
    alice.submit(alice.tx("exec", "SELECT 1"))
    t = node.build()
    h = t["header"]
    assert h["height"] == 1 and h["prev_hash"] == node.chain_id.hex() and h["difficulty"] == 256
    assert h["server_pub"] == SERVER.pub.hex() and h["miner_pub"] == MINER.pub.hex()
    assert "server_sig" not in h and "nonce" not in h and "pow_hash" not in h
    assert bytes.fromhex(h["block_hash"]) == header_hash(h)
    assert h["chain_work"] == 256 and h["n_entries"] == 3              # exec + 2 coinbase outputs
    assert [e["seq"] for e in t["entries"]] == [4, 5, 6] and t["dropped"] == 0
    assert node.height() == 1                                             # nothing applied
    with pytest.raises(ChainError) as e:
        node.call("build_block", "02" * 10, MINER.pub.hex())
    assert e.value.code == "SQ010"


def test_mine_and_rewards(node, alice):
    alice.exec("SELECT 1")
    b = node.q("SELECT miner_pub, server_pub, pow_hash FROM sqlchain.blocks WHERE height = 1")[0]
    assert bytes(b[0]) == MINER.pub and bytes(b[1]) == SERVER.pub and meets_difficulty(bytes(b[2]), 256)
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
                     if not meets_difficulty(pow_hash(bytes.fromhex(gh["block_hash"]), n), 256))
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
    bad(reseal(good, difficulty=257), "difficulty 257 should be 256")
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
        entries = node.q("SELECT seq, ts, tx_hash, status = 'ok', fee_acc, "
                         "sqlchain.entry_hash(seq, ts, tx_hash, status, fee_acc) FROM sqlchain.tx_log "
                         "WHERE height = %s ORDER BY seq", h)
        hashes = [entry_hash(s, t, bytes(x), ok, fa) for s, t, x, ok, fa, _ in entries]
        assert hashes == [bytes(e[5]) for e in entries]
        assert n == len(entries) and bytes(root) == tx_root(hashes)
        assert bytes(prev) == (prev_pow or bytes(32))
        assert bytes(bh) == block_hash(h, bytes(prev), bytes(root), bytes(lh), ts, d, bytes(server), bytes(miner))
        assert h == 0 or verify(bytes(server), seal_message(bytes(bh)), bytes(sig))
        assert bytes(pw) == pow_hash(bytes(bh), nonce)
        assert h == 0 or meets_difficulty(bytes(pw), d)
        work += block_work(d)
        assert cw == work
        prev_pow = bytes(pw)
    assert prev_pow.hex() != node.chain_id.hex()
    assert node.call("status")["chain_work"] == work


def test_chain_id_is_pow_of_block_0(node):
    assert bytes(node.q1("SELECT pow_hash FROM sqlchain.blocks WHERE height = 0")) == node.chain_id


# difficulty and timestamps --------------------------------------------------------------------

def expected_difficulties(rows, cfg) -> list[int]:
    """The difficulty of blocks 1.. recomputed in Python from their timestamps, as
    next_difficulty() should: the same for retarget_blocks blocks, then scaled by how long the
    last ones took (at most ×4 or ÷4, within [min_difficulty, max_difficulty])."""
    ts = {h: t for h, t, _ in rows}
    n, d = cfg["retarget_blocks"], {}
    for h in sorted(ts)[1:]:
        if h == 1:
            d[h] = cfg["initial_difficulty"]
        elif h % n or max(1, h - 1 - n) >= h - 1:
            d[h] = d[h - 1]
        else:
            first = max(1, h - 1 - n)
            span, expected = ts[h - 1] - ts[first], (h - 1 - first) * cfg["block_rate_ms"]
            new = (d[h - 1] * 4 if span * 4 < expected else d[h - 1] // 4 if span > expected * 4
                   else d[h - 1] * expected // span)
            d[h] = max(cfg["min_difficulty"], min(cfg["max_difficulty"], new))
    return [d[h] for h in sorted(d)]


def mine_blocks(cfg: dict, n_blocks: int, make_node, pause: float = 0.0):
    n = make_node()
    n.init(genesis(**cfg))
    for _ in range(n_blocks):
        n.mine()
        time.sleep(pause)
    rows = n.q("SELECT height, ts, difficulty FROM sqlchain.blocks ORDER BY height")
    assert [d for _, _, d in rows[1:]] == expected_difficulties(rows, {**TEST_CONFIG, **cfg})
    return n, [d for _, _, d in rows[1:]]


def test_difficulty_rises_every_epoch_when_blocks_are_fast(make_node):
    n, ds = mine_blocks(dict(initial_difficulty=2, min_difficulty=1, max_difficulty=100,
                             block_rate_ms=10**9, retarget_blocks=3), 10, make_node)
    #                   epoch: ×4 at most     ×4           ×4 → 128, at most 100
    assert ds == [2, 2, 8, 8, 8, 32, 32, 32, 100, 100]
    s = n.call("status")
    assert s["difficulty"] == 100 and s["next_retarget"] == 12


def test_difficulty_falls_every_epoch_when_blocks_are_slow(make_node):
    _, ds = mine_blocks(dict(initial_difficulty=256, min_difficulty=4, max_difficulty=256,
                             block_rate_ms=1, retarget_blocks=3), 11, make_node, pause=0.01)
    assert ds == [256, 256, 64, 64, 64, 16, 16, 16, 4, 4, 4]


def test_difficulty_follows_the_block_rate(make_node):
    """Within ×4: new = old × expected / actual time, in integers (every node gets the same)."""
    _, ds = mine_blocks(dict(initial_difficulty=10**6, min_difficulty=1, max_difficulty=10**9,
                             block_rate_ms=40, retarget_blocks=4), 9, make_node, pause=0.04)
    assert ds[:3] == [10**6] * 3 and len(set(ds[3:7])) == len(set(ds[7:])) == 1
    assert 10**6 // 4 <= ds[3] < 10**6             # blocks took a little longer than 40 ms


def test_blocks_from_the_future_wait(node, alice):
    """A block dated more than max_future_ms ahead of this node's clock is refused for now
    (SQ014), not as invalid: once the clock has caught up it is accepted. Without this a node
    could date its blocks ahead to make the next difficulty lower."""
    alice.submit(alice.tx("exec", "SELECT 1"))
    blk = node.mine(apply=False)
    ahead = TEST_CONFIG["max_future_ms"]
    future = reseal(blk, ts=int(time.time() * 1000) + ahead + 1500)
    with pytest.raises(ChainError, match="ahead of this node's clock") as e:
        node.import_block(future)
    assert e.value.code == "SQ014" and node.height() == 1
    with pytest.raises(ChainError, match="not after the previous block") as e:
        node.import_block(reseal(blk, ts=GENESIS_TS))
    assert e.value.code == "SQ011"
    while time.time() * 1000 < future["header"]["ts"] - ahead:
        time.sleep(0.05)
    node.import_block(future)
    assert node.height() == 2 and node.q1("SELECT ts FROM sqlchain.blocks WHERE height = 1") == \
        future["header"]["ts"]
    nxt = node.mine()                                   # dated after it, even if that is ahead
    assert nxt["header"]["ts"] > future["header"]["ts"]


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


# Rows of enum arrays, as an account writes them: 1,200 elements, stored compressed.
ENUM_ARRAYS = ("SELECT g, (SELECT array_agg((ARRAY['a', 'b', 'c', 'd']::{e}[])[1 + (g * j * 7919) % 4]) "
               "FROM generate_series(1, 1200) j) FROM generate_series(1, 20) g")


def test_storage_counts_values_uncompressed(node, alice):
    """Rent is charged on the rows with nothing in them compressed (sqlchain_exec.row_bytes).
    PostgreSQL stores a large value compressed, and the compressed size of one that holds OIDs
    differs from node to node, so storage_bytes, in the ledger hash, would too. Each of these
    rows is stored in about 120 bytes, and pays for its 4,852."""
    before = node.account(ALICE)
    r = alice.exec("CREATE TYPE e AS ENUM ('a', 'b', 'c', 'd'); CREATE TABLE big(id int, x e[]); "
                   "INSERT INTO big " + ENUM_ARRAYS.format(e="e"), fee=10**5)
    assert r["status"] == "ok", r
    after = node.account(ALICE)
    big = f"schema_{alice.acc_id}.big"
    assert node.q1(f"SELECT sum(pg_column_size(t.*)) FROM {big} t") < 20 * 200
    assert node.q1(f"SELECT sum(sqlchain_exec.row_bytes(t.*)) FROM {big} t") == 20 * (24 + 4 + 4824)
    assert after["storage_bytes"] - before["storage_bytes"] >= 20 * (24 + 4 + 4824)


def test_row_bytes_does_not_depend_on_oids(node):
    """The same rows under 40 enum types, whose OIDs differ, are stored in sizes that differ
    (the problem) and measure the same (the fix)."""
    node.su.execute("CREATE SCHEMA rb")
    for i in range(40):
        node.su.execute(f"CREATE TYPE rb.e{i} AS ENUM ('a', 'b', 'c', 'd'); CREATE TABLE rb.t{i}(id int, x rb.e{i}[]); "
               f"INSERT INTO rb.t{i} " + ENUM_ARRAYS.format(e=f"rb.e{i}"))
    sizes = [node.q(f"SELECT sum(pg_column_size(t.*)), sum(sqlchain_exec.row_bytes(t.*)) FROM rb.t{i} t")[0]
             for i in range(40)]
    assert len({stored for stored, _ in sizes}) > 1
    assert {raw for _, raw in sizes} == {20 * (24 + 4 + 4824)}


def test_row_bytes_is_the_uncompressed_size(node):
    """sqlchain_exec.row_bytes(t.*) is pg_column_size(t.*) of the same row with nothing in it
    compressed. A value of a composite type keeps the fields it was made from compressed, also
    inside an array, a range or a multirange: those are measured uncompressed too."""
    node.su.execute("""
        CREATE SCHEMA rb;
        SET search_path = rb;
        CREATE TYPE e AS ENUM ('a', 'b', 'c', 'd');
        CREATE TYPE c AS (k text, v e[]);
        CREATE TYPE cr AS RANGE (subtype = c);
        CREATE FUNCTION gen() RETURNS TABLE(id int, x e[], t text) LANGUAGE sql AS $$
          SELECT g, (SELECT array_agg((ARRAY['a', 'b', 'c', 'd']::e[])[1 + (g * j * 7919) % 4])
                       FROM generate_series(1, 1200) j), repeat(md5(g::text), 100)
            FROM generate_series(1, 10) g $$;
        CREATE FUNCTION nested(id int, x e[], t text) RETURNS TABLE(id int, r c, rs c[], q cr, m cr_multirange)
          LANGUAGE sql AS $$
          SELECT id, ROW(t, x)::c, ARRAY[ROW(t, x)::c, NULL], cr(ROW(t, x)::c, ROW(t || 'z', x)::c),
                 cr_multirange(cr(ROW(t, x)::c, ROW(t || 'z', x)::c), cr(ROW(t || 'zz', x)::c, NULL)) $$;
        -- Stored compressed, and values of c made from those compressed fields.
        CREATE TABLE src AS SELECT * FROM gen();
        CREATE TABLE nest AS SELECT n.* FROM src, nested(src.id, src.x, src.t) n;
        -- The same values never compressed: made afresh, and stored out of line as they are.
        CREATE TABLE src_plain (LIKE src);
        ALTER TABLE src_plain ALTER x SET STORAGE EXTERNAL, ALTER t SET STORAGE EXTERNAL;
        INSERT INTO src_plain SELECT * FROM gen();
        CREATE TABLE nest_plain (LIKE nest);
        ALTER TABLE nest_plain ALTER r SET STORAGE EXTERNAL, ALTER rs SET STORAGE EXTERNAL,
                               ALTER q SET STORAGE EXTERNAL, ALTER m SET STORAGE EXTERNAL;
        INSERT INTO nest_plain SELECT n.* FROM gen() g, nested(g.id, g.x, g.t) n;
    """)
    for t in ("src", "nest"):
        stored, raw, plain = node.q(
            f"SELECT sum(pg_column_size(s.*)), sum(sqlchain_exec.row_bytes(s.*)), sum(pg_column_size(p.*)) "
            f"FROM rb.{t} s JOIN rb.{t}_plain p USING (id) "
            f"WHERE sqlchain_exec.row_bytes(s.*) = pg_column_size(p.*) "
            f"  AND sqlchain_exec.row_bytes(p.*) = pg_column_size(p.*)")[0]
        assert stored < plain / 10, t                   # stored compressed
        assert raw == plain and node.q1(f"SELECT count(*) FROM rb.{t}") == 10, t
    for col in ("r", "rs", "q", "m"):                   # one column at a time, as anonymous records
        assert node.q(f"SELECT count(*) FROM rb.nest s JOIN rb.nest_plain p USING (id) "
                      f"WHERE sqlchain_exec.row_bytes(ROW(s.{col})) = pg_column_size(ROW(p.{col}))") == [(10,)], col

    # Rows with nothing compressed: exactly pg_column_size, with NULLs, short values (up to 127
    # bytes with their header), a dropped column, and columns added later.
    node.su.execute("""
        SET search_path = rb;
        CREATE TABLE mix(a int2, b text, c int8, d numeric, e bool, f text, g float8, h bytea, i jsonb,
                         j timestamptz, k e, l c, m int4range, n char(3), o text COLLATE "C");
        INSERT INTO mix VALUES
          (1, 'x', 2, 3.5, true, repeat('y', 200), 1.5, decode('00ff', 'hex'), '{"a": [1, 2]}', '2026-01-01', 'b',
           ROW('k', '{a,b}'), '[1,5)', 'ab', NULL),
          (NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL),
          (-7, repeat('z', 126), 9, -1e30, false, repeat('w', 127), -0.0, decode(repeat('ab', 300), 'hex'),
           '[]', NULL, 'd', ROW(NULL, NULL), 'empty', NULL, 'q');
        ALTER TABLE mix DROP COLUMN c;
        INSERT INTO mix (a, b) VALUES (3, 'after the drop');
        ALTER TABLE mix ADD COLUMN p text DEFAULT 'missing', ADD COLUMN q int8 DEFAULT 5;
        INSERT INTO mix (a, p) VALUES (4, 'set');
        CREATE TABLE nocols();
        INSERT INTO nocols DEFAULT VALUES;
    """)
    sizes = node.q("SELECT sqlchain_exec.row_bytes(m.*), pg_column_size(m.*) FROM rb.mix m")
    assert len(sizes) == 5 and all(a == b for a, b in sizes), sizes
    assert node.q("SELECT sqlchain_exec.row_bytes(n.*), pg_column_size(n.*) FROM rb.nocols n") == [(24, 24)]
    # Not how the plan passes the row on: an aggregate copies its first row, and gives a row
    # value of up to 127 bytes a 1-byte header (pg_column_size then counts 3 bytes less).
    assert node.q1("SELECT sum(sqlchain_exec.row_bytes(m.*)) FROM rb.mix m") == sum(a for a, _ in sizes)
    assert node.q1("SELECT sum(sqlchain_exec.row_bytes(n.*)) FROM rb.nocols n") == 24
    assert node.q1("SELECT sum(pg_column_size(n.*)) FROM rb.nocols n") == 21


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


def test_state_hashes_follow_changes_made_by_other_accounts(node, alice, bob):
    """Sealing hashes only the accounts that changed (sqlchain.changed_accounts). Changes reach an
    account through other accounts too: through its dependencies (an enum label, a composite type,
    a renamed table its view reads, an operator it uses), through functions and
    triggers that write its tables, through its sequences, and through drops that cascade. After
    every block, every account's stored state must be the one computed from scratch."""
    alice.transfer(CAROL, 10**7)
    alice.transfer(SERVER3, 10**7)
    carol, dave = Wallet(node, CAROL), Wallet(node, SERVER3)
    while node.height() <= max(w.acc_id for w in (alice, bob, carol, dave)):
        node.mine()                       # past the heights at which these accounts are rehashed in turn
    a, b = (f"schema_{w.acc_id}" for w in (alice, bob))
    ra = f"role_{alice.acc_id}"

    def states():
        return dict(node.q("SELECT id, state_hash FROM sqlchain.ledger"))

    steps = [
        (alice, "CREATE TABLE t(id int PRIMARY KEY, x text); INSERT INTO t VALUES (1, 'one');"
                "CREATE TYPE mood AS ENUM ('ok', 'meh'); CREATE TYPE pair AS (n int, m mood);"
                "CREATE SEQUENCE s; CREATE FUNCTION twice(int) RETURNS int IMMUTABLE LANGUAGE sql AS 'SELECT 2 * $1';"
                f"CREATE FUNCTION add(int) RETURNS void SECURITY DEFINER LANGUAGE sql AS 'INSERT INTO {a}.t VALUES ($1, null)';"
                "CREATE FUNCTION eq(int, int) RETURNS bool IMMUTABLE LANGUAGE sql AS 'SELECT $1 = $2';"
                "CREATE OPERATOR === (leftarg = int, rightarg = int, function = eq);"
                f"GRANT USAGE ON SCHEMA {a} TO PUBLIC; GRANT USAGE ON TYPE mood, pair TO PUBLIC;"
                "GRANT SELECT, REFERENCES ON t TO PUBLIC; GRANT USAGE ON SEQUENCE s TO PUBLIC", {alice}),
        (bob, f"CREATE DOMAIN dmood AS {a}.mood; CREATE TYPE tagged AS (m {a}.mood);"
              f"GRANT USAGE ON SCHEMA {b} TO PUBLIC; GRANT USAGE ON TYPE dmood, tagged TO PUBLIC;"
              f"CREATE TABLE u(p {a}.pair, ms {a}.mood[], ref int REFERENCES {a}.t(id));"
              f"INSERT INTO u VALUES ((1, 'ok'), '{{ok,meh}}', 1);"
              f"CREATE VIEW v AS SELECT x, {a}.twice(id) FROM {a}.t;"
              f"CREATE VIEW ops AS SELECT id OPERATOR({a}.===) 1 AS one FROM {a}.t;"
              "CREATE TABLE log(what text); GRANT INSERT ON log TO PUBLIC", {bob}),
        (carol, f"CREATE TABLE w(t {b}.tagged); INSERT INTO w VALUES (ROW('ok'))", {carol}),
        (dave, f"CREATE TABLE w(d {b}.dmood); INSERT INTO w VALUES ('ok')", {dave}),
        # Bob writes Alice's table and moves her sequence; Alice writes Bob's table.
        (bob, f"SELECT {a}.add(2)", {alice}),
        (bob, f"SELECT nextval('{a}.s')", {alice}),
        (alice, f"INSERT INTO {b}.log VALUES ('hello')", {bob}),
        # Alice changes what other accounts' rows and definitions print.
        (alice, "ALTER TYPE mood RENAME VALUE 'ok' TO 'fine'", {alice, bob, carol, dave}),
        (alice, "ALTER TABLE t RENAME COLUMN x TO label", {alice, bob}),
        (alice, "ALTER TABLE t RENAME TO items", {alice, bob}),
        (alice, "ALTER FUNCTION twice(int) RENAME TO double", {alice, bob}),
        (alice, "ALTER TYPE pair ADD ATTRIBUTE note text", {bob}),    # Bob's rows print it
        # Switches that only touch one catalog row.
        (alice, "CREATE FUNCTION note() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NEW; END';"
                "CREATE TRIGGER noted BEFORE INSERT ON items FOR EACH ROW EXECUTE FUNCTION note()", {alice}),
        (alice, "ALTER TABLE items DISABLE TRIGGER noted", {alice}),
        (alice, "SELECT setval('s', 100, false)", {alice}),
        (bob, "TRUNCATE log", {bob}),
        # Objects that leave a schema: moved to another one, or dropped with what depends on them.
        (bob, f"GRANT CREATE ON SCHEMA {b} TO {ra}", {bob}),
        # An object that no account hashes, but that Bob's view names.
        (alice, f"ALTER OPERATOR === (int, int) SET SCHEMA {b}", {bob}),
        (alice, "CREATE TABLE gift(n int)", {alice}),
        (alice, f"ALTER TABLE gift SET SCHEMA {b}", {alice, bob}),     # Alice keeps no trace of it
        (alice, "DROP TABLE items CASCADE", {alice, bob}),
        (alice, "DROP TYPE pair CASCADE", {alice, bob}),
    ]
    for wallet, sql, changed in steps:
        before = states()
        r = wallet.exec(sql, fee=10**5)
        assert r["status"] == "ok", (sql, r)
        after = states()
        stale = node.q("SELECT l.id FROM sqlchain.ledger l, sqlchain.account_state(l.id) s "
                       "WHERE s.bytes <> l.storage_bytes OR s.hash <> l.state_hash")
        assert stale == [], sql
        for w in changed:
            assert after[w.acc_id] != before[w.acc_id], (sql, w.acc_id)


def test_changed_accounts_count_only_the_blocks_writes(node, alice):
    """PostgreSQL holds back a session's row counts for a while before reporting them (it reports
    at most once a second), so the counters that sealing reads can also hold writes made before
    the block, which differ from node to node. Sealing subtracts what they held at its start."""
    while node.height() <= alice.acc_id:
        node.mine()
    alice.exec("CREATE TABLE t(x int)")
    t = f"schema_{alice.acc_id}.t"
    oid = str(node.su.execute(f"SELECT '{t}'::regclass::oid").fetchone()[0])
    height = 1023 - alice.acc_id                       # not Alice's turn
    for _ in range(10):
        with node.su.transaction(force_rollback=True):     # a write before the block, undone
            node.su.execute(f"INSERT INTO {t} VALUES (1)")
        with node.su.transaction(force_rollback=True):
            counts = node.su.execute("SELECT sqlchain.write_counts()").fetchone()[0]
            if not counts.get(oid):
                continue                                   # reported already: try again
            changed = lambda: [r[0] for r in node.su.execute(           # noqa: E731
                "SELECT sqlchain.changed_accounts(%s, %s)", [height, psycopg.types.json.Jsonb(counts)])]
            assert alice.acc_id not in changed()
            node.su.execute(f"INSERT INTO {t} VALUES (2)")              # a write in the block
            assert alice.acc_id in changed()
            return
    pytest.fail("the counters never held the earlier write")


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


def test_a_key_off_the_curve_is_still_an_address(make_node):
    """Only the faucet checks that a key is a point of the curve (keys.valid_pub). The chain takes
    any 33 bytes that start with 02 or 03: credits sent to a key that is not a point can never be
    spent, and rent deletes its account like any other."""
    n = make_node()
    n.init(genesis(rent_per_kib_block=102_400))   # 25,600 credits per block for an empty account
    a = Wallet(n, ALICE)
    off_curve = next(p for p in (b"\x02" + x.to_bytes(32, "big") for x in range(1, 100)) if not valid_pub(p))
    nobody = SimpleNamespace(pub=off_curve)
    r = a.send(a.tx("transfer", to_pub=off_curve, amount=60_000))
    assert r["status"] == "ok", r
    assert n.account(nobody)["credits"] == 60_000
    for _ in range(3):
        n.mine()
    assert n.account(nobody) is None
    # A malformed key is still refused.
    with pytest.raises(ChainError, match="valid to_pub"):
        a.submit(a.tx("transfer", to_pub=b"\x04" + off_curve[1:], amount=1))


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
    # A call only visits the blocks that became old enough since the last one.
    assert node.q1("SELECT value FROM node.settings WHERE key = 'pruned_below'") == "3"   # open height 7 - 4
    assert node.call("prune", 1) == 0
    alice.exec("SELECT 'newer'")                  # block 7
    for _ in range(5):
        node.mine()
    assert node.call("prune", 1) == 1             # blocks 3 to 8: only block 7 has a transaction
    assert node.q1("SELECT value FROM node.settings WHERE key = 'pruned_below'") == "9"
    assert node.q1("SELECT count(*) FROM sqlchain.tx_log WHERE signature IS NULL AND kind = 'exec'") == 2

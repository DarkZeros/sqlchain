"""T62: security: sandbox escapes, privileges between accounts and roles, determinism guards."""

import json

import psycopg
import pytest
from eth_keys import keys

from conftest import ALICE, MINER, ROOT, ChainError


def fails(wallet, sql, match=None):
    r = wallet.exec(sql)
    assert r["status"] == "error", f"{sql!r} should fail but returned {r}"
    if match:
        assert match in r["error"], r["error"]
    return r["error"]


# escapes from the account role ----------------------------------------------------------------

@pytest.mark.parametrize("sql", [
    "RESET ROLE; SELECT current_user",
    "SET ROLE NONE; SELECT current_user",
    "SET ROLE root",
    "SET SESSION AUTHORIZATION root",
    "RESET SESSION AUTHORIZATION",
    "SELECT set_config('role', 'root', false)",
    "DO $$ BEGIN RESET ROLE; END $$",
    "DO $$ BEGIN EXECUTE 'SET ROLE root'; END $$",
])
def test_role_changes_are_blocked(alice, sql):
    fails(alice, sql)


def test_security_definer_function_cannot_reset_role(alice):
    alice.exec("CREATE FUNCTION f() RETURNS text LANGUAGE plpgsql SECURITY DEFINER "
               "AS $$ BEGIN RESET ROLE; RETURN current_user; END $$")
    fails(alice, "SELECT f()")


@pytest.mark.parametrize("sql,match", [
    ("CREATE TEMP TABLE t(x int)", None),
    ("LISTEN chan", None),
    ("PREPARE p AS SELECT 1", None),
    ("DISCARD ALL", None),
    ("COMMIT", "not allowed"),
    ("ROLLBACK", "not allowed"),
    ("COPY (SELECT 1) TO STDOUT", "COPY"),
    ("COPY (SELECT 1) TO PROGRAM 'id'", "permission denied"),
    ("SELECT pg_read_file('/etc/passwd')", "permission denied"),
    ("SELECT lo_import('/etc/passwd')", None),
    ("CREATE EXTENSION plpython3u", None),
    ("CREATE SCHEMA evil", None),
    ("ALTER SYSTEM SET work_mem = '1GB'", None),
    ("CREATE ROLE evil", None),
    ("GRANT role_2 TO role_1", None),
    ("ALTER ROLE role_1 SUPERUSER", None),
    ("LOAD 'sqlchain_exec'", None),
    ("CREATE FUNCTION f() RETURNS int LANGUAGE internal AS 'int4in'", None),
    ("CREATE FUNCTION f() RETURNS int LANGUAGE c AS 'x', 'y'", None),
])
def test_dangerous_statements_are_blocked(alice, sql, match):
    fails(alice, sql, match)


def test_settings_do_not_leak_between_transactions(node, alice):
    alice.exec("SET work_mem = '64MB'; SET search_path = pg_catalog; SET TimeZone = 'Asia/Tokyo'")
    assert alice.rows("SHOW work_mem") != [["64MB"]]
    assert alice.rows("SHOW search_path") == [[f"schema_{alice.acc_id}"]]
    assert alice.rows("SHOW TimeZone") == [["UTC"]]
    # And the node's own session is untouched.
    assert node.api.execute("SHOW search_path").fetchone()[0] != "pg_catalog"


def test_timeout(node, alice):
    r = alice.exec("SELECT count(*) FROM generate_series(1, 10000000000)")
    # Not included in a block: how far it gets depends on the node's speed.
    assert r["status"] == "pending" and r["dry_run"]["code"] == "SQ013", r
    assert "longer than" in r["dry_run"]["error"]
    # The node keeps working afterwards.
    assert alice.exec("SELECT 1")["status"] == "ok"


# privileges -----------------------------------------------------------------------------------

def test_cannot_touch_chain_internals(alice):
    for sql in ["UPDATE sqlchain.ledger SET credits = credits + 1",
                "INSERT INTO sqlchain.blocks DEFAULT VALUES",
                "SELECT * FROM sqlchain.tx_log",
                "UPDATE sqlchain.blocks SET nonce = 1",
                "SELECT sqlchain.build_block('', '')",
                "SELECT sqlchain.restore_sequences('{}')",
                "SELECT sqlchain.dry_run(NULL)",
                "SELECT * FROM node.mempool",
                "SELECT sqlchain.credit('\\x02'::bytea, 1)",
                "SELECT sqlchain.create_account('\\x02'::bytea, 1)",
                "SELECT sqlchain.submit_tx('{}')",
                "SELECT sqlchain.import_block('{}')",
                "SELECT sqlchain.serve_query('{}')",
                "SELECT sqlchain_exec.run(0, 1, '', 'SELECT 1', false, 0, 0, 0)",
                "SELECT sqlchain_exec.in_sandbox()"]:
        fails(alice, sql, "permission denied")


def test_public_chain_state_is_readable(alice):
    rows = alice.rows("SELECT id, credits > 0 FROM sqlchain.ledger WHERE id = sqlchain.tx_account()")
    assert rows == [[alice.acc_id, True]]
    # The headers of earlier blocks, whole: the same on every node at this point of the log.
    # (the first exec above went into block 1)
    assert alice.rows("SELECT height, encode(miner_pub, 'hex'), server_sig IS NOT NULL FROM sqlchain.blocks "
                      "ORDER BY height") == [[0, "00" * 33, False], [1, MINER.pub.hex(), True]]


def test_accounts_are_isolated(node, alice, bob):
    alice.exec("CREATE TABLE secret(x text); INSERT INTO secret VALUES ('mine')")
    fails(bob, f"SELECT * FROM schema_{alice.acc_id}.secret", "permission denied")
    fails(bob, f"DROP TABLE schema_{alice.acc_id}.secret")
    fails(bob, f"CREATE TABLE schema_{alice.acc_id}.t(x int)", "permission denied")


def test_inbox_pattern(node, alice, bob):
    """docs/ANDROID.md: others may only insert the body; the sender is filled in by the chain."""
    a = alice.acc_id
    alice.exec(f"""
        CREATE TABLE inbox (id bigserial PRIMARY KEY,
                            sender bigint NOT NULL DEFAULT sqlchain.tx_account(),
                            body bytea NOT NULL CHECK (octet_length(body) <= 4096));
        GRANT USAGE ON SCHEMA schema_{a} TO PUBLIC;
        GRANT INSERT (body) ON inbox TO PUBLIC;
        GRANT USAGE ON SEQUENCE inbox_id_seq TO PUBLIC;""")
    assert bob.exec(f"INSERT INTO schema_{a}.inbox(body) VALUES ('\\x68656c6c6f')")["status"] == "ok"
    fails(bob, f"INSERT INTO schema_{a}.inbox(sender, body) VALUES (99, '\\x00')", "permission denied")
    fails(bob, f"SELECT * FROM schema_{a}.inbox", "permission denied")
    fails(bob, f"DELETE FROM schema_{a}.inbox", "permission denied")
    assert alice.rows("SELECT sender, body FROM inbox") == [[bob.acc_id, "\\x68656c6c6f"]]


def test_other_accounts_code_runs_as_its_owner(node, alice, bob):
    """In plain PostgreSQL, another role's functions, triggers, defaults, views and policies run
    with the privileges of whoever uses them. sqlchain_exec only lets them run as their owner:
    SECURITY DEFINER, or called while the owner is the current user."""
    a, b = alice.acc_id, bob.acc_id
    alice.exec(f"""
        CREATE FUNCTION who() RETURNS text LANGUAGE sql AS $$ SELECT current_user::text $$;
        CREATE FUNCTION who_def() RETURNS text LANGUAGE sql SECURITY DEFINER
          SET search_path FROM CURRENT AS $$ SELECT who() $$;
        CREATE TABLE d(x int, w text DEFAULT who());
        CREATE VIEW v AS SELECT who() AS w;
        CREATE TABLE p(x int);
        INSERT INTO p VALUES (1);
        ALTER TABLE p ENABLE ROW LEVEL SECURITY;
        CREATE POLICY everyone ON p USING (who() IS NOT NULL);
        GRANT USAGE ON SCHEMA schema_{a} TO PUBLIC;
        GRANT INSERT ON d TO PUBLIC; GRANT SELECT ON v, p TO PUBLIC;""")
    assert alice.rows("SELECT who(), who_def()") == [[f"role_{a}", f"role_{a}"]]   # own code
    assert bob.rows(f"SELECT schema_{a}.who_def()") == [[f"role_{a}"]]              # SECURITY DEFINER
    for sql in (f"SELECT schema_{a}.who()",                                         # function
                f"INSERT INTO schema_{a}.d(x) VALUES (1)",                          # column default
                f"SELECT * FROM schema_{a}.v",                                      # view
                f"SELECT * FROM schema_{a}.p"):                                     # policy
        fails(bob, sql, f"function schema_{a}.who belongs to another account")
        if sql.startswith("SELECT"):                                                # paid queries too
            q = bob.query(sql)
            assert q["status"] == "error" and "belongs to another account" in q["error"], q
    # The other way round: Alice's SECURITY DEFINER code runs as Alice, so Bob's function that
    # it calls would run with Alice's privileges, and is refused too.
    bob.exec(f"CREATE FUNCTION helper() RETURNS int LANGUAGE sql AS $$ SELECT 1 $$; "
             f"GRANT USAGE ON SCHEMA schema_{b} TO PUBLIC")
    alice.exec(f"CREATE FUNCTION uses_bob() RETURNS int LANGUAGE sql SECURITY DEFINER "
               f"AS $$ SELECT schema_{b}.helper() $$")
    fails(alice, "SELECT uses_bob()", f"function schema_{b}.helper belongs to another account")
    fails(bob, f"SELECT schema_{a}.uses_bob()", "belongs to another account")
    assert bob.rows("SELECT helper()") == [[1]]


SECP256K1_N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141


def test_accounts_can_verify_signatures(alice):
    """sqlchain.verify_signature: secp256k1 ECDSA over sha256, with libsecp256k1 (sqlchain_exec)."""
    msg = b"hello"
    sig = ALICE.sign(msg)
    r, s = sig[:32], int.from_bytes(sig[32:], "big")
    uncompressed = keys.PrivateKey(ALICE.priv).public_key.to_bytes()
    cases = [
        (ALICE.pub, msg, sig, True),
        (uncompressed, msg, sig, True),                                 # 64 bytes: x, y
        (ALICE.pub, msg, r + (SECP256K1_N - s).to_bytes(32, "big"), True),   # high s
        (ALICE.pub, msg, r + s.to_bytes(33, "big"), True),             # s read as one number
        (ALICE.pub, b"hellO", sig, False),
        (MINER.pub, msg, sig, False),
        (ALICE.pub, msg, sig[:31], False),
        (ALICE.pub, msg, bytes(32) + sig[32:], False),                 # r = 0
        (ALICE.pub, msg, r + bytes(32), False),                        # s = 0
        (ALICE.pub, msg, r + SECP256K1_N.to_bytes(32, "big"), False),  # s = n
        (ALICE.pub, msg, r + (1 << 256).to_bytes(33, "big"), False),   # s > 32 bytes
        (b"\x05" + ALICE.pub[1:], msg, sig, False),
        (ALICE.pub[:32], msg, sig, False),
        (b"\x02" + bytes(32), msg, sig, False),                        # x = 0 is not on the curve
    ]
    hexa = lambda b: f"'\\x{b.hex()}'::bytea"
    sql = ", ".join(f"sqlchain.verify_signature({hexa(p)}, {hexa(m)}, {hexa(g)})" for p, m, g, _ in cases)
    assert alice.rows(f"SELECT {sql}") == [[ok for *_, ok in cases]]
    assert alice.rows("SELECT sqlchain.verify_signature(NULL, 'x', 'x')") == [[False]]
    # Through sqlchain.verify_signature only: the extension's own functions are not for accounts.
    fails(alice, f"SELECT sqlchain_exec.verify_secp256k1({hexa(ALICE.pub)}, {hexa(msg)}, {hexa(sig)})",
          "permission denied")


def test_anonymous_is_read_only(node):
    anon = node.connect("anonymous")
    assert anon.execute("SELECT count(*) FROM sqlchain.ledger").fetchone()[0] == 2
    assert anon.execute("SELECT sqlchain.status()").fetchone()[0]["open_height"] == 1
    for sql in ["UPDATE sqlchain.ledger SET credits = 0",
                "SELECT sqlchain.submit_tx('{}')",
                "SELECT sqlchain.free_read('SELECT 1')",
                "SELECT * FROM node.settings",
                "CREATE TABLE t(x int)"]:
        with pytest.raises(psycopg.Error):
            anon.execute(sql)
    anon.close()


def test_node_role_cannot_call_internals(node):
    for sql in ["SELECT sqlchain.credit('\\x02'::bytea, 1)",
                "SELECT sqlchain.seal_block(0, 0, '\\x00', '\\x00', '{}')",
                "SELECT sqlchain.restore_sequences('{}')",
                "SELECT sqlchain.apply_database_settings()",
                "SELECT sqlchain.init_genesis('{}')",
                "SELECT sqlchain_exec.run(0, 1, '', 'SELECT 1', false, 0, 0, 0)",
                "UPDATE sqlchain.ledger SET credits = 0"]:
        with pytest.raises(psycopg.Error, match="permission denied"):
            node.api.execute(sql)


def test_import_needs_the_next_block(node):
    with pytest.raises(ChainError) as e:
        node.call("import_block", {"header": {}, "entries": []})
    assert e.value.code == "SQ012"


def test_isolation_level_check(node, alice):
    c = node.connect("sqlchain_node")
    c.autocommit = False
    c.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
    with pytest.raises(psycopg.Error, match="READ COMMITTED"):
        c.execute("SELECT sqlchain.submit_tx(%s)", [json.dumps(alice.tx("exec", "SELECT 1").to_json())])
    c.close()


# free reads -----------------------------------------------------------------------------------

def test_free_reads(node, alice):
    with pytest.raises(ChainError) as e:
        node.call("free_read", "SELECT 1")
    assert e.value.code == "SQ008"
    node.call("configure_node", {"free_reads": "on"}, conn=node.su)
    r = node.call("free_read", "SELECT id FROM ledger ORDER BY id")
    assert r["rows"] == [[1], [2]]
    with pytest.raises(ChainError, match="read-only"):
        node.call("free_read", "UPDATE ledger SET credits = 0")
    alice.exec("CREATE TABLE pub(x int); INSERT INTO pub VALUES (1); CREATE TABLE priv(x int); "
               f"GRANT USAGE ON SCHEMA schema_{alice.acc_id} TO PUBLIC; GRANT SELECT ON pub TO PUBLIC")
    assert node.call("free_read", f"SELECT x FROM schema_{alice.acc_id}.pub")["rows"] == [[1]]
    with pytest.raises(ChainError, match="permission denied"):
        node.call("free_read", f"SELECT x FROM schema_{alice.acc_id}.priv")
    with pytest.raises(ChainError):
        node.call("free_read", "RESET ROLE; SELECT 1")


# determinism ----------------------------------------------------------------------------------

# A node-local value turned into an ordinary one: t's OID as a bigint.
OID = "'t'::regclass::oid::bigint"


@pytest.mark.parametrize("sql,match", [
    ("SELECT xmin FROM t", "system columns"),
    ("SELECT ctid FROM t", "system columns"),
    ("SELECT tableoid FROM t", "system columns"),
    ("INSERT INTO t SELECT x FROM t WHERE xmin::text <> ''", "system columns"),
    ("SELECT 't'::regclass", "regclass"),
    ("SELECT 't'::regclass::oid::bigint", "differ between nodes"),
    ("SELECT oid FROM pg_type LIMIT 1", "oid"),
    ("SELECT c FROM pg_type c LIMIT 1", "whole-row"),
    ("SELECT session_user", "session_user"),
    ("CREATE TABLE u AS SELECT xmin AS x FROM t", "system columns"),
    ("CREATE VIEW v AS SELECT ctid FROM t", "system columns"),
    ("EXPLAIN ANALYZE INSERT INTO t SELECT 1 FROM t WHERE ctid IS NOT NULL", "EXPLAIN"),
    ("EXPLAIN SELECT x FROM t", "EXPLAIN"),       # costs come from the node's statistics
    ("SELECT random()", "permission denied"),
    ("SELECT gen_random_uuid()", "permission denied"),
    ("SELECT clock_timestamp()", "permission denied"),
    ("SELECT txid_current()", "permission denied"),
    ("SELECT pg_backend_pid()", "permission denied"),
    ("SELECT current_setting('port')", "permission denied"),
    ("SELECT version()", "permission denied"),
    ("SELECT pg_relation_size('t')", None),
    ("SELECT pg_column_size(x) FROM t", "permission denied"),
    ("SELECT pg_advisory_lock(1)", "permission denied"),
    ("SELECT count(*) FROM pg_stat_activity", "permission denied"),
    ("SELECT count(*) FROM pg_settings", "permission denied"),
    ("SELECT count(*) FROM pg_database", "permission denied"),
    ("SELECT relpages FROM pg_class", "permission denied"),
    ("SELECT attoptions FROM pg_attribute", "permission denied"),   # column versions: WAL positions
    ("SELECT icu_unicode_version()", "permission denied"),          # the machine's ICU
    ("SELECT adbin::text FROM pg_attrdef", "pg_node_tree"),        # stored expressions name OIDs
    ("SELECT relpartbound FROM pg_class", "pg_node_tree"),
    # Floating-point maths from the machine's maths library (numeric has exact versions).
    ("SELECT exp(1)", "permission denied"),
    ("SELECT ln(2.0::float8)", "permission denied"),
    ("SELECT log(100::float8)", "permission denied"),
    ("SELECT power(2, 10)", "permission denied"),
    ("SELECT 2 ^ 10", "permission denied"),
    ("SELECT ||/ 27::float8", "permission denied"),
    ("SELECT sin(1), atan2d(1, 2)", "permission denied"),
    ("SELECT erf(0.5)", "permission denied"),
    ("SELECT ts_rank(to_tsvector('a b'), to_tsquery('a'))", "permission denied"),
    ("SELECT polygon(circle '<(0,0),1>')", "permission denied"),
    # Values that hold OIDs: their hashes and binary forms.
    ("CREATE TYPE e AS ENUM ('a'); SELECT hashenum('a'::e)", "permission denied"),
    ("CREATE TYPE e AS ENUM ('a'); SELECT hash_array(ARRAY['a'::e])", "permission denied"),
    ("CREATE TYPE e AS ENUM ('a'); SELECT array_send(ARRAY['a'::e])", "permission denied"),
    ("CREATE TYPE w AS (n int); SELECT record_send(ROW(1)::w)", "permission denied"),
    ("SELECT hash_aclitem(relacl[1]) FROM pg_class WHERE relacl IS NOT NULL", "permission denied"),
    ("CREATE TYPE e AS ENUM ('a'); CREATE TABLE p(x e) PARTITION BY HASH (x)", "hash partitioning"),
    ("CREATE TYPE e AS ENUM ('a'); CREATE DOMAIN d AS e;"
     "CREATE TABLE p(n int, x d[]) PARTITION BY HASH (n, x)", "hash partitioning"),
    ("CREATE TYPE e AS ENUM ('a'); CREATE TYPE w AS (x e);"
     "CREATE TABLE p(n int) PARTITION BY HASH ((ROW(CASE WHEN n > 0 THEN 'a'::e END)::w))",
     "hash partitioning"),
    ("CREATE TABLE p(a aclitem) PARTITION BY HASH (a)", "hash partitioning"),
    ("CREATE TYPE e AS ENUM ('a'); CREATE TABLE p(n int, x e) PARTITION BY LIST (n);"
     "CREATE TABLE p1 PARTITION OF p FOR VALUES IN (1) PARTITION BY HASH (x)", "hash partitioning"),
    ("CREATE UNLOGGED TABLE u(x int)", "unlogged"),
    ("CREATE SEQUENCE s CACHE 10", "CACHE 1"),
    ("CREATE TABLE u(id int GENERATED ALWAYS AS IDENTITY (CACHE 5))", "CACHE 1"),
    ("CREATE RULE r AS ON INSERT TO t DO ALSO NOTHING", "CREATE RULE"),
    ("DROP SCHEMA schema_1 CASCADE", "DROP SCHEMA"),
    # Columns that could store object or transaction ids, however the values would get there.
    ("CREATE TABLE u(r regclass DEFAULT 't')", "type regclass"),
    ("ALTER TABLE t ADD COLUMN r regclass[]", "t.r is of type regclass"),
    ("CREATE TYPE w AS (n int, r regtype)", "w.r is of type regtype"),
    ("CREATE TYPE w AS (n int); ALTER TYPE w ADD ATTRIBUTE r oid", "w.r is of type oid"),
    ("CREATE DOMAIN d AS xid; CREATE TABLE u(x d)", "u.x is of type schema_"),
    ("CREATE TYPE r AS RANGE (subtype = oid); CREATE TABLE u(x r)", "u.x is of type schema_"),
    ("CREATE TABLE u(x int); ALTER TABLE u ALTER x TYPE pg_lsn USING '0/0'", "u.x is of type pg_lsn"),
    # Values of such types are refused also inside ranges and composite types.
    ("CREATE TYPE r AS RANGE (subtype = oid); SELECT '[1,2]'::r", "differ between nodes"),
    # ... and inside the expressions DDL stores, before they are used: defaults (also the value
    # ADD COLUMN gives the existing rows), generated columns, constraints, indexes, policies,
    # trigger conditions, function parameter defaults and bodies, domains, statistics, partition
    # keys; and inside those it evaluates without storing them (USING, partition bounds).
    (f"CREATE TABLE u(x bigint DEFAULT {OID})", "differ between nodes"),
    (f"ALTER TABLE t ADD COLUMN y bigint DEFAULT {OID}", "differ between nodes"),
    (f"ALTER TABLE t ALTER x SET DEFAULT {OID}", "differ between nodes"),
    (f"ALTER TABLE t ADD COLUMN g bigint GENERATED ALWAYS AS (x + {OID}) STORED", "differ between nodes"),
    (f"ALTER TABLE t ADD CHECK (x <> {OID})", "differ between nodes"),
    ("CREATE TABLE u(x int CHECK (tableoid::text <> ''))", "system columns"),
    (f"CREATE INDEX ON t ((x + {OID}))", "differ between nodes"),
    (f"CREATE UNIQUE INDEX ON t (x) WHERE x <> {OID}", "differ between nodes"),
    (f"CREATE POLICY p ON t USING (x <> {OID})", "differ between nodes"),
    (f"CREATE POLICY p ON t USING (true); ALTER POLICY p ON t WITH CHECK (x <> {OID})", "differ between nodes"),
    ("CREATE POLICY p ON t USING (xmin::text <> '')", "system columns"),
    ("CREATE FUNCTION f() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NEW; END';"
     f"CREATE TRIGGER tr BEFORE INSERT ON t FOR EACH ROW WHEN (NEW.x <> {OID}) EXECUTE FUNCTION f()",
     "differ between nodes"),
    (f"CREATE FUNCTION f(a bigint DEFAULT {OID}) RETURNS bigint LANGUAGE sql AS 'SELECT a'", "differ between nodes"),
    (f"CREATE FUNCTION f() RETURNS bigint LANGUAGE sql RETURN {OID}", "differ between nodes"),
    (f"CREATE FUNCTION f() RETURNS bigint LANGUAGE sql BEGIN ATOMIC SELECT {OID}; END", "differ between nodes"),
    (f"CREATE PROCEDURE pr(a bigint) LANGUAGE sql AS 'SELECT 1'; CALL pr({OID})", "differ between nodes"),
    (f"CREATE DOMAIN d AS bigint DEFAULT {OID}", "differ between nodes"),
    (f"CREATE DOMAIN d AS bigint; ALTER DOMAIN d SET DEFAULT {OID}", "differ between nodes"),
    (f"CREATE DOMAIN d AS bigint CHECK (VALUE <> {OID})", "differ between nodes"),
    (f"CREATE DOMAIN d AS bigint; ALTER DOMAIN d ADD CHECK (VALUE <> {OID})", "differ between nodes"),
    (f"CREATE STATISTICS st ON (x + {OID}) FROM t", "differ between nodes"),
    (f"ALTER TABLE t ALTER x TYPE bigint USING x + {OID}", "differ between nodes"),
    (f"CREATE TABLE p(x bigint) PARTITION BY RANGE ((x + {OID}))", "differ between nodes"),
    ("CREATE TABLE p(x bigint) PARTITION BY RANGE (x);"
     f"CREATE TABLE p1 PARTITION OF p FOR VALUES FROM (0) TO ({OID})", "differ between nodes"),
    ("CREATE TABLE p(x bigint) PARTITION BY LIST (x); CREATE TABLE p1(x bigint);"
     f"ALTER TABLE p ATTACH PARTITION p1 FOR VALUES IN (1, {OID})", "differ between nodes"),
])
def test_nondeterminism_is_rejected(alice, sql, match):
    alice.exec("CREATE TABLE IF NOT EXISTS t(x int)")
    fails(alice, sql, match)


def test_deterministic_ddl_is_allowed(alice):
    """The checks of DDL expressions let ordinary DDL through (sequence defaults included)."""
    for sql in [
        "CREATE TABLE u(id serial PRIMARY KEY, n bigint GENERATED ALWAYS AS IDENTITY,"
        " x text DEFAULT 'a' CHECK (length(x) < 10), y int GENERATED ALWAYS AS (id * 2) STORED);"
        "INSERT INTO u(x) VALUES ('b')",
        "ALTER TABLE u ADD COLUMN z bigint DEFAULT nextval('u_id_seq')",
        "ALTER TABLE u ADD CHECK (z > 0); CREATE INDEX ON u (lower(x)) WHERE id > 0",
        "ALTER TABLE u ALTER x TYPE varchar(20) USING upper(x)",
        "CREATE POLICY p ON u USING (x <> 'secret'); ALTER POLICY p ON u USING (x <> 'hidden')",
        "CREATE FUNCTION f(a int DEFAULT 2) RETURNS int LANGUAGE sql BEGIN ATOMIC SELECT a * 2; END;"
        "CREATE PROCEDURE pr(a int) LANGUAGE sql AS 'SELECT 1'; CALL pr(f())",
        "CREATE DOMAIN d AS int DEFAULT 1 CHECK (VALUE > 0); ALTER DOMAIN d SET DEFAULT 2",
        "CREATE TABLE p(x bigint, s text COLLATE \"C\") PARTITION BY RANGE ((x * 2));"
        "CREATE TABLE p1 PARTITION OF p FOR VALUES FROM (MINVALUE) TO (10);"
        "CREATE TABLE p2(x bigint, s text COLLATE \"C\"); ALTER TABLE p ATTACH PARTITION p2 FOR VALUES FROM (10) TO (MAXVALUE);"
        "INSERT INTO p VALUES (1, 'a'), (100, 'b')",
        "CREATE STATISTICS st ON (x * 2) FROM p1",
    ]:
        r = alice.exec(sql)
        assert r["status"] == "ok", (sql, r)
    assert alice.rows("SELECT id, n, x, y, z FROM u") == [[1, 1, "B", 2, 2]]


def test_collations_must_sort_the_same_on_every_node(node, alice):
    """Only collations whose rules are the same on every machine: C, POSIX and the builtin
    provider's. ICU and C library locales follow the libraries installed on the machine."""
    alice.exec("CREATE TABLE IF NOT EXISTS t(x int)")
    for c in ["C", "POSIX", "ucs_basic", "pg_c_utf8", "pg_unicode_fast"]:
        assert alice.rows(f"SELECT upper('é' COLLATE \"{c}\"), 'a' < 'B' COLLATE \"{c}\"") in \
            ([["é", False]], [["É", False]]), c
    fails(alice, "CREATE COLLATION c1 (provider = libc, locale = 'C')", "CREATE COLLATION")
    # The built-in ICU collation, and a C library locale as initdb imports them (the node's
    # schema drops those: test_collations_are_the_same_on_every_node).
    node.su.execute("CREATE COLLATION pg_catalog.machine_locale (provider = libc, locale = 'C.UTF-8')")
    for coll in ["unicode", "machine_locale"]:
        machine_collation_is_refused(alice, coll)


def machine_collation_is_refused(alice, coll):
    for sql in [
        f"SELECT 'a' < 'B' COLLATE {coll}",
        f"SELECT x FROM t ORDER BY x::text COLLATE {coll}",
        f"SELECT upper('é' COLLATE {coll})",
        f"DO $$ DECLARE v text COLLATE {coll} := 'a'; BEGIN PERFORM v < 'b'; END $$",
        f"CREATE VIEW v AS SELECT x::text COLLATE {coll} AS s FROM t",
        f"CREATE TABLE u(s text COLLATE {coll})",
        f"CREATE TABLE u(s text); ALTER TABLE u ALTER s TYPE text COLLATE {coll}",
        f"CREATE TABLE u(s text); CREATE INDEX ON u (s COLLATE {coll})",
        f"CREATE TABLE u(s text); ALTER TABLE u ADD CONSTRAINT k EXCLUDE (s COLLATE {coll} WITH =)",
        f"CREATE TABLE u(s text CHECK (s COLLATE {coll} > 'a'))",
        f"CREATE TABLE u(s text) PARTITION BY RANGE (s COLLATE {coll})",
        f"CREATE TYPE w AS (s text COLLATE {coll})",
        f"CREATE DOMAIN d AS text COLLATE {coll}",
        f"CREATE TYPE r AS RANGE (subtype = text, collation = {coll})",
    ]:
        fails(alice, sql, "depend on the machine")


# The collations every node has, as account SQL reads them in pg_collation: name, provider,
# encoding, collate, ctype, locale, version.
COLLATIONS = [
    ["C", "c", -1, "C", "C", None, None],
    ["POSIX", "c", -1, "POSIX", "POSIX", None, None],
    ["default", "d", -1, None, None, None, None],
    ["pg_c_utf8", "b", 6, None, None, "C.UTF-8", "1"],
    ["pg_unicode_fast", "b", 6, None, None, "PG_UNICODE_FAST", "1"],
    ["ucs_basic", "b", 6, None, None, "C", "1"],
    ["unicode", "i", -1, None, None, "und", None],
]
COLLATION_COLUMNS = "collname, collprovider, collencoding, collcollate, collctype, colllocale, collversion"


def test_collations_are_the_same_on_every_node(node, alice):
    """initdb adds to pg_collation the locales of the machine's ICU and C library, and the ICU
    version to "unicode": account SQL could store them. The schema removes them."""
    assert alice.rows(f"SELECT {COLLATION_COLUMNS} FROM pg_collation ORDER BY collname") == COLLATIONS
    # Their comments too (initdb describes each ICU locale), which pg_description shows.
    assert node.q1("SELECT count(*) FROM pg_description WHERE classoid = 'pg_collation'::regclass") \
        == len(COLLATIONS)
    for f in ["pg_collation_actual_version(oid)", "pg_database_collation_actual_version(oid)",
              "icu_unicode_version()"]:
        assert not node.q1("SELECT has_function_privilege('anonymous', %s, 'EXECUTE')", f), f


def test_collations_of_other_encodings_are_removed(node):
    """initdb imports also the C library's locales of other encodings (de_DE is LATIN1), which
    DROP COLLATION cannot name in a UTF8 database."""
    with node.connect("root", "template1") as t:
        t.execute("INSERT INTO pg_collation (oid, collname, collnamespace, collowner, collprovider, "
                  "collisdeterministic, collencoding, collcollate, collctype) "
                  "VALUES (16000, 'xx_TEST', 'pg_catalog'::regnamespace, 10, 'c', true, "
                  "pg_char_to_encoding('LATIN1'), 'xx_TEST', 'xx_TEST')")
    node.su.execute("CREATE DATABASE other")    # from template1, as sqlchaind/checkpoint.py does
    with node.connect("root", "other") as c:
        with c.transaction():
            for f in sorted((ROOT / "db").glob("*.sql")):
                c.execute(f.read_text())
        rows = c.execute(f"SELECT {COLLATION_COLUMNS} FROM pg_collation ORDER BY collname").fetchall()
    assert [list(r) for r in rows] == COLLATIONS


def test_portable_maths_and_partitions_are_allowed(alice):
    """numeric maths, float + - * / and sqrt (exact on every machine), and partitions whose keys
    hash the same on every node, or that compare enums by their order."""
    assert alice.rows(
        "SELECT (power(2::numeric, 10))::text, (2::numeric ^ 3)::text, round(exp(1::numeric), 6)::text,"
        " round(ln(10::numeric), 6)::text, sqrt(2::float8)::text, (0.1::float8 * 3)::text,"
        " round(2.5::float8)::text, degrees(pi())::text") == [[
            "1024.0000000000000", "8.0000000000000000", "2.718282", "2.302585",
            "1.4142135623730951", "0.30000000000000004", "2", "180"]]
    r = alice.exec(
        "CREATE TYPE e AS ENUM ('a', 'b');"
        "CREATE TABLE pl(x e) PARTITION BY LIST (x); CREATE TABLE pl_a PARTITION OF pl FOR VALUES IN ('a');"
        "CREATE TABLE ph(n int, s text) PARTITION BY HASH (n, s);"
        "CREATE TABLE ph0 PARTITION OF ph FOR VALUES WITH (MODULUS 2, REMAINDER 0);"
        "CREATE TABLE ph1 PARTITION OF ph FOR VALUES WITH (MODULUS 2, REMAINDER 1);"
        "INSERT INTO pl VALUES ('a'); INSERT INTO ph VALUES (1, 'a'), (2, 'b'), (3, 'c')")
    assert r["status"] == "ok", r
    assert alice.rows("SELECT (SELECT count(*) FROM ph0), (SELECT count(*) FROM ph1), "
                      "(SELECT count(*) FROM pg_attribute WHERE attname = 'n')") == [[2, 1, 3]]


def test_sequence_session_state_does_not_leak(node, alice):
    """currval()/lastval() only see nextval() calls of the same transaction, on every node."""
    alice.exec("CREATE SEQUENCE s")
    assert alice.rows("SELECT nextval('s'), currval('s'), lastval()") == [[1, 1, 1]]
    fails(alice, "SELECT currval('s')", "not yet defined in this session")
    fails(alice, "SELECT lastval()", "not yet defined in this session")
    # The node's own session does not see the account's sequence use either.
    with pytest.raises(psycopg.Error, match="not yet defined"):
        node.su.execute("SELECT lastval()")


def test_deterministic_sql_is_allowed(alice):
    alice.exec("CREATE TABLE s(id serial PRIMARY KEY, at timestamptz DEFAULT now(), u text DEFAULT current_user); "
               "CREATE SEQUENCE seq; CREATE VIEW v AS SELECT id FROM s; "
               "INSERT INTO s DEFAULT VALUES; SELECT nextval('seq'), setval('seq', 5), currval('seq')")
    assert alice.rows("SELECT nextval('seq')") == [[6]]
    fails(alice, "SELECT nextval('seq'::regclass::oid::regclass)", "differ between nodes")
    rows = alice.rows("SELECT id, u, (SELECT count(*) FROM v), relname FROM s, pg_class WHERE relname = 's'")
    assert rows == [[1, f"role_{alice.acc_id}", 1, "s"]]
    # Read-only queries are not guarded: nothing they return is stored.
    assert alice.query("SELECT 's'::regclass::text")["status"] == "ok"


# who calls: sqlchain.caller() -----------------------------------------------------------------

@pytest.fixture
def three(make_node):
    from conftest import BOB, CAROL, Wallet, genesis
    n = make_node()
    n.init(genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 10**9)]))
    n.call("configure_node", {"free_reads": "on"}, conn=n.su)
    a, b, c = (Wallet(n, k) for k in (ALICE, BOB, CAROL))
    for w in (a, b, c):
        w.exec(f"GRANT USAGE ON SCHEMA schema_{w.acc_id} TO PUBLIC")
    return n, a, b, c


def who_sql(name: str, body: str = "") -> str:
    """A SECURITY DEFINER function `name` that returns (caller, signer) after running `body`."""
    return f"""
      CREATE FUNCTION {name}() RETURNS bigint[] LANGUAGE plpgsql SECURITY DEFINER
      SET search_path FROM CURRENT AS $f$ BEGIN {body}
        RETURN ARRAY[sqlchain.caller(), sqlchain.tx_account()]; END $f$;
      GRANT EXECUTE ON FUNCTION {name}() TO PUBLIC;"""


def arr(*xs) -> str:
    """A bigint[] as results show it."""
    return "{" + ",".join("NULL" if x is None else str(x) for x in xs) + "}"


def test_caller_is_whose_code_calls(three):
    """tx_account() is the signer everywhere; caller() is the account whose code called the
    running function: the signer for its own SQL, the owner of the calling function otherwise."""
    n, alice, bob, carol = three
    a, b, c = alice.acc_id, bob.acc_id, carol.acc_id
    carol.exec(who_sql("who"))
    alice.exec(who_sql("who") + f"""
      CREATE FUNCTION via_carol() RETURNS bigint[] LANGUAGE sql SECURITY DEFINER
        SET search_path FROM CURRENT AS $f$ SELECT schema_{c}.who() $f$;
      CREATE FUNCTION via_own() RETURNS bigint[] LANGUAGE sql SECURITY DEFINER
        SET search_path FROM CURRENT AS $f$ SELECT who() $f$;
      GRANT EXECUTE ON FUNCTION via_carol(), via_own() TO PUBLIC;""")
    bob.exec(f"""CREATE FUNCTION mine() RETURNS bigint[] LANGUAGE sql SECURITY DEFINER
                 SET search_path FROM CURRENT AS $f$ SELECT schema_{a}.who() $f$""")
    assert bob.rows("SELECT sqlchain.caller(), sqlchain.tx_account()") == [[b, b]]
    assert bob.rows(f"SELECT schema_{a}.who()") == [[arr(b, b)]]           # Bob's SQL calls Alice's
    assert bob.rows(f"SELECT schema_{a}.via_carol()") == [[arr(a, b)]]     # Alice's code calls Carol's
    assert bob.rows(f"SELECT schema_{a}.via_own()") == [[arr(b, b)]]       # Alice's own helper: still Bob
    assert bob.rows("SELECT mine()") == [[arr(b, b)]]                      # through Bob's own function
    q = bob.query(f"SELECT schema_{a}.via_carol()")                     # paid queries alike
    assert q["status"] == "ok" and q["result"]["rows"] == [[arr(a, b)]]
    assert n.call("free_read", f"SELECT schema_{a}.who()")["rows"] == [[arr(None, None)]]


def test_a_function_cannot_call_others_in_its_callers_name(three):
    """The confused deputy: Bob calls Alice's function, which calls Carol's function that trusts
    its caller. Carol sees Alice, not Bob."""
    n, alice, bob, carol = three
    a, b, c = alice.acc_id, bob.acc_id, carol.acc_id
    carol.exec("""CREATE TABLE allowed(acc bigint); CREATE TABLE done(acc bigint);
      CREATE FUNCTION act() RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT
      AS $f$ BEGIN
        IF NOT EXISTS (SELECT FROM allowed WHERE acc = sqlchain.caller()) THEN
          RAISE EXCEPTION 'account % may not', sqlchain.caller();
        END IF;
        INSERT INTO done VALUES (sqlchain.caller());
      END $f$;
      GRANT EXECUTE ON FUNCTION act() TO PUBLIC;""" + f"INSERT INTO allowed VALUES ({b})")
    alice.exec(f"""CREATE FUNCTION innocent() RETURNS int LANGUAGE sql SECURITY DEFINER
                   SET search_path FROM CURRENT AS $f$ SELECT schema_{c}.act(); SELECT 1 $f$;
                   GRANT EXECUTE ON FUNCTION innocent() TO PUBLIC""")
    fails(bob, f"SELECT schema_{a}.innocent()", f"account {a} may not")
    assert bob.exec(f"SELECT schema_{c}.act()")["status"] == "ok"       # Bob himself may
    assert carol.rows("SELECT acc FROM done") == [[b]]


def test_caller_survives_errors(three):
    """Functions that fail inside an exception block leave the record of calls as it was."""
    n, alice, bob, carol = three
    a, b, c = alice.acc_id, bob.acc_id, carol.acc_id
    carol.exec(who_sql("who") + """
      CREATE FUNCTION boom() RETURNS int LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT
        AS $f$ BEGIN RAISE EXCEPTION 'boom'; END $f$;
      GRANT EXECUTE ON FUNCTION boom() TO PUBLIC;""")
    alice.exec(who_sql("who", f"""
        FOR i IN 1..3 LOOP
          BEGIN PERFORM schema_{c}.boom(); EXCEPTION WHEN others THEN NULL; END;
        END LOOP;
        IF schema_{c}.who() <> ARRAY[{a}, {b}]::bigint[] THEN RAISE EXCEPTION 'wrong caller'; END IF;"""))
    assert bob.rows(f"""DO $$ BEGIN
        BEGIN PERFORM schema_{c}.boom(); EXCEPTION WHEN others THEN NULL; END;
      END $$; SELECT schema_{a}.who(), sqlchain.caller()""") == [[arr(b, b), b]]
    fails(bob, f"SELECT schema_{c}.boom()", "boom")                     # the next transaction is fresh
    assert bob.rows(f"SELECT schema_{c}.who()") == [[arr(b, b)]]


def test_caller_is_unknown_inside_foreign_key_actions(three):
    """PostgreSQL runs foreign key actions as the table's owner, without calling a function:
    code that runs inside them cannot know who started them, and caller() says so (NULL)."""
    n, alice, bob, carol = three
    a = alice.acc_id
    alice.exec("""CREATE TABLE parent(id int PRIMARY KEY);
      CREATE TABLE child(id int REFERENCES parent ON DELETE CASCADE);
      CREATE TABLE seen(caller bigint, signer bigint);
      CREATE FUNCTION note() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT
        AS $f$ BEGIN INSERT INTO seen VALUES (sqlchain.caller(), sqlchain.tx_account()); RETURN OLD; END $f$;
      CREATE TRIGGER note BEFORE DELETE ON child FOR EACH ROW EXECUTE FUNCTION note();
      INSERT INTO parent VALUES (1), (2); INSERT INTO child VALUES (1), (2);
      GRANT SELECT, DELETE ON parent TO PUBLIC;""")
    assert bob.exec(f"DELETE FROM schema_{a}.parent WHERE id = 1")["status"] == "ok"
    alice.exec("DELETE FROM child WHERE id = 2")                         # directly: known
    assert alice.rows("SELECT caller, signer FROM seen") == [[None, bob.acc_id], [a, a]]


@pytest.mark.parametrize("sql", [
    "GRANT MAINTAIN ON t TO PUBLIC",
    "GRANT ALL ON t TO PUBLIC",
    "GRANT ALL ON m TO PUBLIC",
    "GRANT ALL ON ALL TABLES IN SCHEMA {s} TO PUBLIC",
    "ALTER DEFAULT PRIVILEGES GRANT ALL ON TABLES TO PUBLIC",
    "ALTER DEFAULT PRIVILEGES GRANT MAINTAIN ON TABLES TO PUBLIC",
])
def test_maintain_cannot_be_granted(alice, sql):
    """With MAINTAIN, another account could REFRESH, REINDEX, CLUSTER or ANALYZE a table: its
    owner's code would run without a function call, and caller() could not tell who started it."""
    alice.exec("CREATE TABLE t(x int); CREATE MATERIALIZED VIEW m AS SELECT 1 AS x")
    fails(alice, sql.format(s=f"schema_{alice.acc_id}"), "MAINTAIN cannot be granted")
    assert alice.exec("GRANT SELECT, INSERT, UPDATE, DELETE ON t TO PUBLIC")["status"] == "ok"


def test_deferred_triggers_never_run_outside_the_sandbox(node, alice):
    """A deferred constraint trigger would fire at the block's commit, after the sandbox: as the
    node's role, without the owner check. PostgreSQL refuses to fire it inside the sandbox's
    security-restricted operation, so the transaction that queues it fails, on every node."""
    alice.exec("""
      CREATE TABLE seen(who text); CREATE TABLE t(x int);
      CREATE FUNCTION f() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN INSERT INTO seen VALUES (current_user); RETURN NULL; END $$;
      CREATE CONSTRAINT TRIGGER tr AFTER INSERT ON t DEFERRABLE INITIALLY DEFERRED
        FOR EACH ROW EXECUTE FUNCTION f();""")
    fails(alice, "INSERT INTO t VALUES (1)", "cannot fire deferred trigger")
    fails(alice, "SET CONSTRAINTS ALL DEFERRED; INSERT INTO t VALUES (1)")
    node.mine()
    assert alice.rows("SELECT (SELECT count(*) FROM seen), (SELECT count(*) FROM t)") == [[0, 0]]

"""T62: security: sandbox escapes, privileges between accounts and roles, determinism guards."""

import json

import psycopg
import pytest

from conftest import ALICE, MINER, ChainError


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


def test_ecdsa_verify_is_available_to_accounts(node, alice):
    msg = b"hello"
    sig = ALICE.sign(msg)
    rows = alice.rows(f"SELECT ecdsa_verify.ecdsa_verify('\\x{ALICE.pub.hex()}', '\\x{msg.hex()}', "
                      f"'\\x{sig.hex()}', 'sha256', 'secp256k1')")
    assert rows == [[True]]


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
    ("EXPLAIN ANALYZE INSERT INTO t SELECT 1 FROM t WHERE ctid IS NOT NULL", "system columns"),
    ("SELECT random()", "permission denied"),
    ("SELECT gen_random_uuid()", "permission denied"),
    ("SELECT clock_timestamp()", "permission denied"),
    ("SELECT txid_current()", "permission denied"),
    ("SELECT pg_backend_pid()", "permission denied"),
    ("SELECT current_setting('port')", "permission denied"),
    ("SELECT version()", "permission denied"),
    ("SELECT pg_relation_size('t')", None),
    ("SELECT pg_advisory_lock(1)", "permission denied"),
    ("SELECT count(*) FROM pg_stat_activity", "permission denied"),
    ("SELECT count(*) FROM pg_settings", "permission denied"),
    ("SELECT count(*) FROM pg_database", "permission denied"),
    ("SELECT relpages FROM pg_class", "permission denied"),
    ("CREATE UNLOGGED TABLE u(x int)", "unlogged"),
    ("CREATE SEQUENCE s CACHE 10", "CACHE 1"),
    ("CREATE TABLE u(id int GENERATED ALWAYS AS IDENTITY (CACHE 5))", "CACHE 1"),
    ("CREATE RULE r AS ON INSERT TO t DO ALSO NOTHING", "CREATE RULE"),
    ("DROP SCHEMA schema_1 CASCADE", "DROP SCHEMA"),
    # Columns that could store object or transaction ids, however the values would get there.
    ("CREATE TABLE u(r regclass DEFAULT 't')", "u.r is of type regclass"),
    ("ALTER TABLE t ADD COLUMN r regclass[]", "t.r is of type regclass"),
    ("CREATE TYPE w AS (n int, r regtype)", "w.r is of type regtype"),
    ("CREATE TYPE w AS (n int); ALTER TYPE w ADD ATTRIBUTE r oid", "w.r is of type oid"),
    ("CREATE DOMAIN d AS xid; CREATE TABLE u(x d)", "u.x is of type schema_"),
    ("CREATE TYPE r AS RANGE (subtype = oid); CREATE TABLE u(x r)", "u.x is of type schema_"),
    ("CREATE TABLE u(x int); ALTER TABLE u ALTER x TYPE pg_lsn USING '0/0'", "u.x is of type pg_lsn"),
    # Values of such types are refused also inside ranges and composite types.
    ("CREATE TYPE r AS RANGE (subtype = oid); SELECT '[1,2]'::r", "differ between nodes"),
])
def test_nondeterminism_is_rejected(alice, sql, match):
    alice.exec("CREATE TABLE IF NOT EXISTS t(x int)")
    fails(alice, sql, match)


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

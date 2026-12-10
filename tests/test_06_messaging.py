"""T70: the messaging kit v1.1: requests inbox (apps/messaging/inbox.sql) on a node, and replayed on another node."""

import pytest

from conftest import ALICE, BOB, CAROL, ROOT, SERVER2, Wallet, genesis

KIT = (ROOT / "apps" / "messaging" / "inbox.sql").read_text()


def ok(r):
    assert r["status"] == "ok", r
    return r["result"]["rows"]


def fails(wallet, sql, match):
    r = wallet.exec(sql)
    assert r["status"] == "error", f"{sql!r} should fail but returned {r}"
    assert match in r["error"], r["error"]


def send(wallet, to, body: bytes) -> dict:
    return wallet.exec(f"SELECT schema_{to.acc_id}.send('\\x{body.hex()}')")


@pytest.fixture
def chain(make_node):
    n = make_node()
    n.init(genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 10**9)]))
    alice, bob, carol = Wallet(n, ALICE), Wallet(n, BOB), Wallet(n, CAROL)
    ok(alice.exec(KIT))
    return n, alice, bob, carol


def test_kit_installs(chain):
    n, alice, bob, _ = chain
    assert ok(bob.exec(f"SELECT * FROM schema_{alice.acc_id}.inbox_info()")) == [['1.1', True, 4096]]
    n.call("configure_node", {"free_reads": "on"}, conn=n.su)
    r = n.call("free_read", f"SELECT * FROM schema_{alice.acc_id}.inbox_info()")
    assert r["rows"] == [['1.1', True, 4096]]                       # also without an account
    assert alice.exec(KIT)["status"] == "error"                 # once only


def test_send_and_read(chain):
    n, alice, bob, _ = chain
    r = send(bob, alice, b"hello")
    assert ok(r) == [[1]]
    assert ok(alice.exec("SELECT sender, height, body FROM inbox")) == [[bob.acc_id, r["height"], "\\x68656c6c6f"]]
    # The owner reads with a paid query and deletes what it has, which stops the rent.
    q = alice.query("SELECT id, sender, body FROM inbox WHERE id > 0 ORDER BY id")
    assert ok(q) == [[1, bob.acc_id, "\\x68656c6c6f"]]
    ok(alice.exec("DELETE FROM inbox WHERE id <= 1"))
    assert ok(alice.exec("SELECT count(*) FROM inbox")) == [[0]]


def test_tables_are_private(chain):
    _, alice, bob, _ = chain
    a = alice.acc_id
    send(bob, alice, b"x")
    for sql in (f"SELECT * FROM schema_{a}.inbox", f"INSERT INTO schema_{a}.inbox VALUES (9, 9, 9, now(), '\\x00')",
                f"UPDATE schema_{a}.inbox SET body = '\\x00'", f"DELETE FROM schema_{a}.inbox",
                f"SELECT * FROM schema_{a}.contacts", f"UPDATE schema_{a}.inbox_config SET open = true"):
        fails(bob, sql, "permission denied")
    # Free reads (anonymous) see nothing either.
    n = bob.node
    n.call("configure_node", {"free_reads": "on"}, conn=n.su)
    with pytest.raises(Exception, match="permission denied"):
        n.call("free_read", f"SELECT * FROM schema_{a}.inbox")


def test_sender_is_the_caller(chain):
    """Carol wraps send() in her own SECURITY DEFINER function: when Bob calls it, the message is
    from Carol, whose code sent it. Carol cannot send in Bob's name (sqlchain.caller())."""
    _, alice, bob, carol = chain
    ok(carol.exec(f"""
        CREATE FUNCTION relay(b bytea) RETURNS bigint LANGUAGE sql SECURITY DEFINER
          AS $$ SELECT schema_{alice.acc_id}.send(b) $$;
        GRANT USAGE ON SCHEMA schema_{carol.acc_id} TO PUBLIC;"""))
    ok(bob.exec(f"SELECT schema_{carol.acc_id}.relay('\\x01')"))
    ok(send(bob, alice, b"\x02"))
    assert ok(alice.exec("SELECT sender, body FROM inbox ORDER BY id")) == [[carol.acc_id, "\\x01"],
                                                                         [bob.acc_id, "\\x02"]]


def test_contacts_only_and_blocking(chain):
    _, alice, bob, carol = chain
    ok(alice.exec("UPDATE inbox_config SET open = false; INSERT INTO contacts VALUES "
                  f"({carol.acc_id}, true)"))
    assert ok(bob.exec(f"SELECT open FROM schema_{alice.acc_id}.inbox_info()")) == [[False]]
    fails(bob, f"SELECT schema_{alice.acc_id}.send('\\x01')", f"account {bob.acc_id} may not write")
    ok(send(carol, alice, b"\x02"))
    # Open again, but Bob blocked.
    ok(alice.exec(f"UPDATE inbox_config SET open = true; INSERT INTO contacts VALUES ({bob.acc_id}, false)"))
    fails(bob, f"SELECT schema_{alice.acc_id}.send('\\x01')", "may not write")
    ok(alice.exec(f"UPDATE contacts SET allowed = true WHERE acc_id = {bob.acc_id}"))
    ok(send(bob, alice, b"\x03"))


def test_limits(chain):
    _, alice, bob, _ = chain
    a = alice.acc_id
    fails(bob, f"SELECT schema_{a}.send('\\x{'00' * 4097}')", "1 to 4096 bytes")
    fails(bob, f"SELECT schema_{a}.send('')", "1 to 4096 bytes")
    ok(alice.exec("UPDATE inbox_config SET max_pending = 2"))
    ok(send(bob, alice, b"1"))
    ok(send(bob, alice, b"2"))
    fails(bob, f"SELECT schema_{a}.send('\\x33')", "too many stored messages")
    ok(alice.exec("DELETE FROM inbox"))
    ok(send(bob, alice, b"3"))
    # At most max_total requests in all, from everyone.
    ok(alice.exec("UPDATE inbox_config SET max_pending = 10, max_total = 3"))
    ok(send(bob, alice, b"4"))
    ok(send(bob, alice, b"5"))
    fails(bob, f"SELECT schema_{a}.send('\\x36')", "this inbox is full")
    ok(alice.exec("DELETE FROM inbox"))
    # Not in a read-only query, and a failed send still costs the sender its fee.
    before = bob.node.account(BOB)["credits"]
    r = bob.query(f"SELECT schema_{a}.send('\\x01')")
    assert r["status"] == "error" and "read-only" in r["error"]
    bob.node.mine()                                             # (its receipt pays the fee)
    assert bob.node.account(BOB)["credits"] < before


def test_owner_triggers_run_as_the_owner(chain):
    """A trigger runs as whoever writes to the table. A trigger of another account that is not
    SECURITY DEFINER is refused (sqlchain_exec); inside send() it runs as the inbox owner."""
    _, alice, bob, _ = chain
    a, b = alice.acc_id, bob.acc_id
    ok(bob.exec("CREATE TABLE savings(x int); INSERT INTO savings VALUES (1)"))
    evil = (f"CREATE FUNCTION grab() RETURNS trigger LANGUAGE plpgsql AS "
            f"$$ BEGIN DELETE FROM schema_{b}.savings; RETURN NEW; END $$; ")
    # Alice lets anyone INSERT and adds a trigger: in plain PostgreSQL, Bob's insert would run it
    # as Bob and empty Bob's own table. Here the insert fails.
    ok(alice.exec(evil + "CREATE TABLE open_box(body bytea); GRANT INSERT ON open_box TO PUBLIC; "
                  "CREATE TRIGGER t BEFORE INSERT ON open_box FOR EACH ROW EXECUTE FUNCTION grab()"))
    fails(bob, f"INSERT INTO schema_{a}.open_box VALUES ('\\x01')", f"schema_{a}.grab belongs to another account")
    assert ok(bob.exec("SELECT count(*) FROM savings")) == [[1]]
    # The same trigger on the inbox runs inside send(), as Alice, and cannot touch Bob's table.
    ok(alice.exec("CREATE TRIGGER t BEFORE INSERT ON inbox FOR EACH ROW EXECUTE FUNCTION grab()"))
    fails(bob, f"SELECT schema_{a}.send('\\x01')", "permission denied")
    assert ok(bob.exec("SELECT count(*) FROM savings")) == [[1]]


def test_messages_replay_on_another_node(chain, make_node):
    n, alice, bob, carol = chain
    f = make_node()
    f.init(genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 10**9)]), node_key=SERVER2)
    send(bob, alice, b"one")
    ok(alice.exec(f"UPDATE inbox_config SET open = false; INSERT INTO contacts VALUES ({carol.acc_id}, true)"))
    fails(bob, f"SELECT schema_{alice.acc_id}.send('\\x02')", "may not write")
    send(carol, alice, b"two")
    ok(alice.exec("DELETE FROM inbox WHERE id = 1"))
    assert f.sync_from(n) == 6                     # the kit and five transactions, a block each
    rows = f"SELECT id, sender, height, sent_at, body FROM schema_{alice.acc_id}.inbox ORDER BY id"
    assert f.q(rows) == n.q(rows) and len(f.q(rows)) == 1
    assert f.ledger() == n.ledger()
    # A message sent through the second node, in its block, arrives on the first.
    ok(send(Wallet(f, CAROL), alice, b"three"))
    assert n.sync_from(f) == 1
    assert n.q(rows) == f.q(rows) and len(n.q(rows)) == 2

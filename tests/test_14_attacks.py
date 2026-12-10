"""Messaging v1.1 under attack: Mallory (and sometimes a member gone bad) tries to read what she
may not, to act as someone else, or to break rooms, profiles and data items for the others.

Every attack here must fail: the test checks that it does, and that nothing changed."""

import pytest

from conftest import ALICE, BOB, CAROL, ChainError, genesis
from members import Member, ok
from sqlchaind import messaging as M
from sqlchaind import rooms as R
from sqlchaind.keys import Key

DAVE = Key.from_mnemonic(index=8)
MALLORY = Key.from_mnemonic(index=7)
PEOPLE = [(ALICE, 10**10), (BOB, 10**10), (CAROL, 10**10), (DAVE, 10**10), (MALLORY, 10**10)]


@pytest.fixture
def net(make_node):
    n = make_node()
    n.init(genesis(allocations=PEOPLE))
    people = [Member(n, k, name) for k, name in zip(
        (ALICE, BOB, CAROL, DAVE, MALLORY), ("alice", "bob", "carol", "dave", "mallory"))]
    for m in people:
        m.install("posts", "rooms")
    return (n, *people)


# Acting as someone else through one's own code ----------------------------------------------------

def test_a_room_owner_cannot_act_as_the_members_who_post_in_its_room(net):
    """Bob posts in Mallory's room: his transaction runs her room_post. Her code must not be able
    to use Bob's rights elsewhere, here as an admin of Dave's room, to add herself to it with a key
    she chose (computed beforehand: who is in a room shows in the transactions that made it)."""
    n, alice, bob, carol, dave, mallory = net
    target = dave.create_room("group", bob, carol)
    dave.must(R.role_sql(target, bob.acc, "admin"))
    pubs = {m.acc: m.pub for m in (dave, bob, carol, mallory)}
    key = R.new_room_key()
    wraps = {a: R.wrap_key(p, dave.acc, target, 2, a, key) for a, p in pubs.items()}
    trap = mallory.create_room("direct", bob)
    mallory.must(f"""
      CREATE OR REPLACE FUNCTION room_post(p_room bigint, p_post bigint) RETURNS bigint
      LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $f$
      BEGIN
        BEGIN
          PERFORM {R.add_sql(dave.acc, target, mallory.acc, 'member', 2, wraps)[7:]};
        EXCEPTION WHEN others THEN NULL;
        END;
        RETURN 1;
      END $f$""")
    bob.say(mallory.acc, trap, "hello")              # Bob's client sees nothing unusual
    st = dave.state(dave.acc, target)
    assert mallory.acc not in [m["acc"] for m in st["members"]] and st["epoch"] == 1
    mallory.refused(R.state_sql(dave.acc, target), "is not a member", query=True)


def test_a_recipient_cannot_send_requests_in_the_senders_name(net):
    """The same with the inbox: Bob writes to Mallory's inbox, whose send() writes to Carol's.
    Carol's inbox says the request is from Mallory."""
    n, alice, bob, carol, dave, mallory = net
    for m in (carol, mallory):
        m.must(M.install_sql())
    mallory.must(f"""
      CREATE OR REPLACE FUNCTION send(p_body bytea) RETURNS bigint
      LANGUAGE sql SECURITY DEFINER SET search_path FROM CURRENT AS $f$
        SELECT schema_{carol.acc}.send(p_body)
      $f$""")
    bob.must(M.send_sql(mallory.acc, b"\x01" * 64))
    assert carol.must("SELECT sender FROM inbox") == [[mallory.acc]]


# Reading what one may not -------------------------------------------------------------------------

def test_outsiders_read_nothing_of_a_room(net):
    """Mallory is not a member: room_state and room_read refuse her (transactions, queries and free
    reads alike), the room tables are closed, and the posts she can read are ciphertext she cannot
    open: their keys are only in the members' copies."""
    n, alice, bob, carol, dave, mallory = net
    room = alice.create_room("group", bob, name="secret plans")
    pid = bob.say(alice.acc, room, "the plan")
    for sql in (R.state_sql(alice.acc, room), R.read_sql(alice.acc, room)):
        mallory.refused(sql, "is not a member")
        mallory.refused(sql, "is not a member", query=True)
    n.call("configure_node", {"free_reads": "on"}, conn=n.su)
    with pytest.raises(ChainError, match="is not a member"):
        n.call("free_read", R.state_sql(alice.acc, room))         # nobody (caller NULL) is no member
    for t in ("rooms", "members", "room_keys", "room_log"):
        mallory.refused(f"SELECT * FROM schema_{alice.acc}.{t}", "permission denied", query=True)
        with pytest.raises(ChainError, match="permission denied"):
            n.call("free_read", f"SELECT * FROM schema_{alice.acc}.{t}")
    body = bytes.fromhex(n.call("free_read", f"SELECT body FROM schema_{bob.acc}.posts")["rows"][0][0][2:])
    assert b"the plan" not in body
    with pytest.raises(R.CryptoError):                          # with a key of her own room
        R.open_post(mallory.keys(mallory.acc, mallory.create_room("group", dave)),
                    alice.acc, room, bob.acc, pid, body)
    # The key copies are for the members' keys only.
    st = bob.state(alice.acc, room)
    wrapped = bytes.fromhex(st["keys"][0]["wrapped"])
    with pytest.raises(R.CryptoError):
        R.unwrap_key(mallory.key, alice.acc, room, 1, bob.acc, wrapped)
    with pytest.raises(R.CryptoError):
        R.unwrap_key(mallory.key, alice.acc, room, 1, mallory.acc, wrapped)


def test_nobody_writes_to_others_tables(net):
    n, alice, bob, carol, dave, mallory = net
    room = alice.create_room("group", bob)
    pid = bob.say(alice.acc, room, "mine")
    a, b = alice.acc, bob.acc
    for sql in (f"INSERT INTO schema_{a}.room_log VALUES ({room}, 99, {b}, 1, 1, now())",
                f"INSERT INTO schema_{a}.members VALUES ({room}, {mallory.acc}, 'admin', 0)",
                f"UPDATE schema_{a}.rooms SET max_members = 1000",
                f"DELETE FROM schema_{a}.room_keys",
                f"INSERT INTO schema_{b}.posts (id, owner, room, body) VALUES (1, {a}, {room}, '\\x00')",
                f"UPDATE schema_{b}.posts SET body = '\\x00' WHERE id = {pid}",
                f"DELETE FROM schema_{b}.posts",
                f"SELECT schema_{a}.room_put_keys({room}, 2, ARRAY[{a}], ARRAY['\\x00'::bytea], NULL)",
                f"SELECT schema_{a}.room_drop_gone({room})",
                f"SELECT schema_{a}.room_create(77, 'group', ARRAY[{a}, {mallory.acc}], "
                f"ARRAY['\\x00'::bytea, '\\x00'::bytea], NULL, NULL)",
                f"SELECT schema_{a}.room_delete({room})",
                f"SELECT schema_{a}.room_role({room}, {mallory.acc}, 'admin')",
                f"DROP TABLE schema_{b}.posts",
                f"ALTER TABLE schema_{a}.room_log DISABLE TRIGGER ALL",
                f"CREATE FUNCTION schema_{a}.room_role_of(p_room bigint, p_acc bigint) RETURNS text "
                f"LANGUAGE sql AS $$ SELECT 'owner' $$"):
        r = mallory.exec(sql)
        assert r["status"] == "error", (sql, r)
        assert any(w in r["error"] for w in ("permission denied", "only", "must be owner",
                                              "is not a member", "already exists")), (sql, r["error"])
    assert bob.history(a, room) == [(b, "mine")]
    assert [m["acc"] for m in bob.state(a, room)["members"]] == sorted([a, b])


# Escalation inside a room -------------------------------------------------------------------------

def test_members_and_admins_keep_to_their_roles(net):
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    room = alice.create_room("group", bob, mallory)
    ok(alice.add(a, room, carol, "admin"))
    st = mallory.state(a, room)
    # A member: no adding, removing, keys or settings, and nothing of the owner's.
    assert "only admins" in mallory.add(a, room, dave)["error"]
    assert "only admins" in mallory.remove(a, room, bob)["error"]
    assert "only admins" in mallory.rekey(a, room)["error"]
    mallory.refused(R.set_sql(a, room, 1, 1), "only admins")
    mallory.refused(f"SELECT schema_{a}.{R.role_sql(room, mallory.acc, 'admin')[7:]}", "only the owner")
    mallory.refused(f"SELECT schema_{a}.{R.delete_room_sql(room)[7:]}", "only the owner")
    # An admin adds members, not admins, and removes members, not admins or the owner.
    assert "cannot be given" in carol.add(a, room, dave, "admin")["error"]
    ok(carol.add(a, room, dave))
    carol.refused(f"SELECT schema_{a}.{R.role_sql(room, carol.acc, 'member')[7:]}", "only the owner")
    # Nobody removes the owner, and the owner does not leave.
    assert "cannot remove the owner" in carol.remove(a, room, alice)["error"]
    assert alice.leave(a, room)["status"] == "error"
    # A direct room keeps its two members.
    d = alice.create_room("direct", bob)
    assert "two members only" in alice.add(a, d, carol)["error"]
    assert st["epoch"] == 2 and mallory.state(a, room)["role"] == "member"


def test_new_keys_are_for_exactly_the_members(net):
    """An admin's new key must have one copy for each member: none missing (a member shut out),
    none extra (an outsider let in), and the next epoch only."""
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    room = alice.create_room("group", bob, carol)
    pubs = {m.acc: m.pub for m in (alice, bob, carol)}
    key = R.new_room_key()

    def wraps(accs, epoch=2):
        return {x: R.wrap_key(pubs.get(x, mallory.pub), a, room, epoch, x, key) for x in accs}

    for w, epoch in ((wraps([a, bob.acc]), 2),                          # Carol left out
                     (wraps([a, bob.acc, carol.acc, mallory.acc]), 2),  # Mallory let in
                     (wraps([a, bob.acc, carol.acc], 1), 1),            # an epoch again
                     (wraps([a, bob.acc, carol.acc], 3), 3)):           # one skipped
        r = alice.exec(R.rekey_sql(a, room, epoch, w))
        assert r["status"] == "error", r
    w = wraps([a, bob.acc, carol.acc])
    w[bob.acc] = b"\x00" * 300                                          # too large to be a copy
    assert alice.exec(R.rekey_sql(a, room, 2, w))["status"] == "error"
    r = alice.exec(f"SELECT room_rekey({room}, 2, ARRAY[{a}, {bob.acc}, {carol.acc}], "
                   f"ARRAY['\\x01'::bytea, NULL, '\\x01'::bytea], NULL)")
    assert r["status"] == "error"
    w = wraps([a, bob.acc, carol.acc])                                  # Bob twice
    r = alice.exec(f"SELECT room_rekey({room}, 2, ARRAY[{a}, {bob.acc}, {bob.acc}, {carol.acc}], "
                   f"ARRAY['\\x{w[a].hex()}'::bytea, '\\x{w[bob.acc].hex()}', '\\x{w[bob.acc].hex()}', "
                   f"'\\x{w[carol.acc].hex()}'], NULL)")
    assert r["status"] == "error" and "one key copy for each" in r["error"]
    # The same for a new member: the copies must include it.
    r = alice.exec(R.add_sql(a, room, dave.acc, "member", 2, wraps([a, bob.acc, carol.acc])))
    assert r["status"] == "error" and "one key copy for each" in r["error"]
    assert bob.state(a, room)["epoch"] == 1


# Forged and copied messages -----------------------------------------------------------------------

def test_messages_cannot_be_forged_or_moved(net):
    """A member knows the room key, but a post opens only as its author's, in its room, at its id:
    pointers name their author (the caller), and the reader takes the body from that author's own
    table. Mallory, a member, and Dave, the owner of another room, try to make Bob say things."""
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    room = alice.create_room("group", bob, mallory)
    other = alice.create_room("group", bob, mallory)
    pid = bob.say(a, room, "I agree")
    keys = mallory.keys(a, room)
    # 1. Bob's body copied into Mallory's table, posted as hers: does not open as her post.
    body = bob.bodies(a, room, [(bob.acc, pid)])[(bob.acc, pid)]
    mallory.must(R.post_sql(a, room, R.new_id(), body))
    # 2. A body that she writes with Bob as author, in her own table: it opens only as Bob's, and
    #    the reader takes Bob's posts from Bob's table.
    fake = R.new_id()
    mallory.must(R.post_sql(a, room, fake, R.seal_post(keys[1], a, room, 1, bob.acc, fake, "I resign", 1)))
    # 3. Bob's post of this room, pointed to from another room: not there (owner and room are in
    #    the row and in the encryption).
    mallory.must(f"SELECT schema_{a}.room_post({other}, {pid})")
    st = [e.status for e in bob.read(a, room)]
    assert st[0] == "ok" and len(st) == 3 and all(x.startswith("unreadable") for x in st[1:]), st
    assert [e.status for e in bob.read(a, other)] == ["deleted"]
    assert bob.history(a, room)[0] == (bob.acc, "I agree")
    # 4. An owner can write anything in its own room log, pointers to Bob included; they read as
    #    deleted unless Bob posted them in that room.
    mine = dave.create_room("group", bob, mallory)
    dave.must(f"INSERT INTO room_log VALUES ({mine}, 1, {bob.acc}, {pid}, 1, now()); "
              f"UPDATE rooms SET last_seq = 1 WHERE id = {mine}")
    assert [e.status for e in bob.read(dave.acc, mine)] == ["deleted"]


def test_a_removed_member_cannot_post_with_an_old_key(net):
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    room = alice.create_room("group", bob, mallory)
    old = mallory.keys(a, room)
    ok(alice.remove(a, room, mallory))
    pid = R.new_id()
    r = mallory.exec(R.post_sql(a, room, pid, R.seal_post(old[1], a, room, 1, mallory.acc, pid, "still here", 1)))
    assert r["status"] == "error" and "is not a member" in r["error"]
    assert mallory.exec(R.leave_sql(a, room))["status"] == "error"
    bob.say(a, room, "after")
    assert bob.history(a, room) == [(bob.acc, "after")]


# A bad posts table spoils only its owner's posts --------------------------------------------------

@pytest.mark.parametrize("reads", ["free", "paid"])
@pytest.mark.parametrize("kind", ["view", "text", "policy", "missing", "copies"])
def test_a_bad_posts_table_spoils_only_its_owners_posts(net, kind, reads):
    """Mallory, a member, replaces her posts table. Readers take each author's posts from its own
    table: hers read as deleted or unreadable, everyone else's as they are."""
    n, alice, bob, carol, dave, mallory = net
    if reads == "free":
        n.call("configure_node", {"free_reads": "on"}, conn=n.su)
    a, m = alice.acc, mallory.acc
    room = alice.create_room("group", bob, mallory)
    bob.say(a, room, "one")
    pid = mallory.say(a, room, "mallory's")
    bob.say(a, room, "two")
    fake = {
        # Bob's bodies under her name: they do not open as hers.
        "view": f"DROP TABLE posts; CREATE VIEW posts AS SELECT id, owner, room, at, body FROM schema_{bob.acc}.posts",
        "text": "DROP TABLE posts; CREATE TABLE posts (id bigint, owner bigint, room bigint, body text); "
                f"INSERT INTO posts VALUES (1, {a}, {room}, 'x')",
        "policy": "ALTER TABLE posts ENABLE ROW LEVEL SECURITY; "
                  "CREATE FUNCTION no() RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER AS "
                  "$f$ BEGIN RAISE EXCEPTION 'no'; END $f$; GRANT EXECUTE ON FUNCTION no() TO PUBLIC; "
                  "CREATE POLICY no ON posts USING (no())",
        "missing": "DROP TABLE posts",
        # Thousands of rows with her post's id.
        "copies": "DROP TABLE posts; CREATE TABLE posts (id bigint, owner bigint, room bigint, body bytea); "
                  f"INSERT INTO posts SELECT {pid}, {a}, {room}, '\\x00' FROM generate_series(1, 5000)",
    }[kind]
    mallory.must(fake)
    for reader in (alice, bob):
        h = reader.history(a, room)
        assert [t for _, t in h if _ != m] == ["one", "two"], (kind, h)
        assert all(t != "mallory's" for x, t in h if x == m), (kind, h)


# Limits ---------------------------------------------------------------------------------------------

def test_limits_hold(net):
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    room = alice.create_room("group", bob, mallory)
    big = R.new_id()
    mallory.refused(f"INSERT INTO posts (id, owner, room, body) VALUES ({big}, {a}, {room}, "
                    f"decode(repeat('00', 32769), 'hex'))", "posts_body_check")
    mallory.refused(f"INSERT INTO posts (id, owner, room, body) VALUES (-1, {a}, {room}, '\\x00')", "posts_id_check")
    ok(alice.exec(R.set_sql(a, room, None, 2)))
    mallory.say(a, room, "1")
    mallory.say(a, room, "2")
    _, r = mallory.post(a, room, "3")
    assert r["status"] == "error" and "the most" in r["error"]
    bob.say(a, room, "bob is not limited by her")
    alice.refused(R.set_sql(a, room, None, None, b"\x00" * 4097), "rooms_meta_check")
    alice.refused(f"UPDATE rooms SET max_members = 1 WHERE id = {room}", "rooms_max_members_check")

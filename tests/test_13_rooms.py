"""Messaging v1.1: rooms and posts (apps/messaging/rooms.sql, posts.sql) with mock users.

Alice owns the rooms. Bob and Carol are members, Dave joins later, and Mallory tries to read or
change what she should not (more of her in test_14_attacks.py). Messages stay in their writers'
posts tables; rooms only point to them."""

import pytest

from conftest import ALICE, BOB, CAROL, SERVER2, genesis
from members import Member, ok
from sqlchaind import rooms as R
from sqlchaind.keys import Key

DAVE = Key.from_mnemonic(index=8)
MALLORY = Key.from_mnemonic(index=7)
PEOPLE = [(ALICE, 10**10), (BOB, 10**10), (CAROL, 10**10), (DAVE, 10**10), (MALLORY, 10**10)]


@pytest.fixture
def net(make_node):
    n = make_node()
    n.init(genesis(allocations=PEOPLE))
    n.call("configure_node", {"free_reads": "on"}, conn=n.su)   # members read posts as the app does
    alice, bob, carol, dave, mallory = (Member(n, k, name) for k, name in zip(
        (ALICE, BOB, CAROL, DAVE, MALLORY), ("alice", "bob", "carol", "dave", "mallory")))
    alice.install("posts", "rooms")
    for m in (bob, carol, dave, mallory):
        m.install("posts")
    return n, alice, bob, carol, dave, mallory


def texts(entries):
    return [e.message.text if e.message else e.status for e in entries]


def test_kits_install_once_and_cost_little(net):
    n, alice, bob, *_ = net
    assert alice.exec(R.kit_sql("rooms"))["status"] == "error"          # once only
    assert bob.exec(R.kit_sql("posts"))["status"] == "error"
    # A writer only needs its posts table: a small fraction of the rooms kit's rent.
    assert n.account(BOB)["storage_bytes"] < 1500 < n.account(ALICE)["storage_bytes"]


def test_direct_chat(net):
    """Two accounts, one history: each reads the other's messages and its own, in order."""
    n, alice, bob, *_ = net
    room = alice.create_room("direct", bob)
    alice.say(alice.acc, room, "hi bob")
    bob.say(alice.acc, room, "hi alice")
    alice.say(alice.acc, room, "how are you?")
    for m in (alice, bob):
        assert m.history(alice.acc, room) == [(alice.acc, "hi bob"), (bob.acc, "hi alice"),
                                              (alice.acc, "how are you?")]
    # Bob finds the room by asking Alice's kit which rooms he is in.
    assert bob.my_rooms(alice) == [[alice.acc, room, "direct", "member", 1, 3]]
    # Reading from a position: only what follows.
    assert texts(bob.read(alice.acc, room, after=2)) == ["how are you?"]
    # The messages are in their writers' tables, the room holds pointers.
    assert n.q1(f"SELECT count(*) FROM schema_{bob.acc}.posts") == 1
    assert n.q1(f"SELECT count(*) FROM schema_{alice.acc}.room_log") == 3


def test_group_roles(net):
    """The owner adds an admin; admins add members; members only post."""
    n, alice, bob, carol, dave, mallory = net
    room = alice.create_room("group", name="friends")
    ok(alice.add(alice.acc, room, bob, "admin"))
    ok(bob.add(alice.acc, room, carol))                 # an admin adds a member
    assert bob.add(alice.acc, room, dave, "admin")["status"] == "error"   # but not an admin
    r = carol.add(alice.acc, room, dave)                # a member adds nobody
    assert r["status"] == "error" and "only admins" in r["error"]
    st = carol.state(alice.acc, room)
    assert [(m["acc"], m["role"]) for m in st["members"]] == [
        (alice.acc, "owner"), (bob.acc, "admin"), (carol.acc, "member")]
    assert st["epoch"] == 3 and st["role"] == "member"
    # Everyone reads the name, encrypted with the current key.
    assert R.open_meta(carol.keys(alice.acc, room), alice.acc, room, bytes.fromhex(st["meta"])) == {"name": "friends"}
    carol.say(alice.acc, room, "thanks for adding me")
    assert alice.history(alice.acc, room) == [(carol.acc, "thanks for adding me")]
    # The owner makes Bob a member again: he can no longer add anyone.
    alice.must(R.role_sql(room, bob.acc, "member"))
    assert bob.add(alice.acc, room, dave)["status"] == "error"
    assert bob.exec(f"SELECT schema_{alice.acc}.room_role({room}, {carol.acc}, 'admin')")["status"] == "error"


def test_new_members_read_from_when_they_joined(net):
    n, alice, bob, carol, dave, _ = net
    room = alice.create_room("group", bob)
    alice.say(alice.acc, room, "before dave")
    ok(alice.add(alice.acc, room, dave))
    bob.say(alice.acc, room, "after dave")
    assert dave.history(alice.acc, room) == [(bob.acc, "after dave")]
    assert bob.history(alice.acc, room) == [(alice.acc, "before dave"), (bob.acc, "after dave")]
    # Dave has no key for what came before, even reading Alice's posts table directly.
    keys = dave.keys(alice.acc, room)
    assert sorted(keys) == [2]
    old_post, old_body = n.q(f"SELECT id, body FROM schema_{alice.acc}.posts")[0]
    with pytest.raises(R.CryptoError, match="no key for epoch 1"):
        R.open_post(keys, alice.acc, room, alice.acc, old_post, bytes(old_body))


def test_removed_members_cannot_read_or_post(net):
    n, alice, bob, carol, *_ = net
    room = alice.create_room("group", bob, carol)
    carol.say(alice.acc, room, "hello")
    carol_keys = carol.keys(alice.acc, room)
    ok(alice.remove(alice.acc, room, carol))
    pid = bob.say(alice.acc, room, "carol is gone")
    carol.refused(R.state_sql(alice.acc, room), "is not a member", query=True)
    carol.refused(R.read_sql(alice.acc, room), "is not a member", query=True)
    r = carol.exec(R.post_sql(alice.acc, room, R.new_id(), b"\x11" * 256))
    assert r["status"] == "error" and "is not a member" in r["error"]
    # Bob's new post is in his public table, but under a key Carol never had.
    body = bytes(n.q1(f"SELECT body FROM schema_{bob.acc}.posts WHERE id = %s", pid))
    assert R.post_epoch(body) == 2
    with pytest.raises(R.CryptoError):
        R.open_post(carol_keys, alice.acc, room, bob.acc, pid, body)
    # Her copies of the keys are gone from the room.
    assert n.q1(f"SELECT count(*) FROM schema_{alice.acc}.room_keys WHERE acc = %s", carol.acc) == 0


def test_leaving_needs_a_new_key_before_the_next_post(net):
    n, alice, bob, carol, *_ = net
    room = alice.create_room("group", bob, carol)
    ok(carol.leave(alice.acc, room))
    _, r = bob.post(alice.acc, room, "too early")
    assert r["status"] == "error" and "needs a new key" in r["error"]
    # Only admins make keys: a member could give the others copies that do not open.
    r = bob.rekey(alice.acc, room)
    assert r["status"] == "error" and "only admins" in r["error"]
    ok(alice.rekey(alice.acc, room))
    bob.say(alice.acc, room, "now")
    assert alice.history(alice.acc, room) == [(bob.acc, "now")]
    ok(alice.rekey(alice.acc, room))                   # admins may at any time
    # The owner does not leave: it deletes the room.
    assert alice.leave(alice.acc, room)["status"] == "error"


def test_deleted_and_edited_messages(net):
    """A pointer to a post that is gone reads as deleted; an edit shows the new text."""
    n, alice, bob, *_ = net
    room = alice.create_room("direct", bob)
    p1 = bob.say(alice.acc, room, "first")
    p2 = bob.say(alice.acc, room, "second")
    alice.say(alice.acc, room, "third")
    bob.must(R.delete_posts_sql([p1]))
    bob.must(R.edit_post_sql(p2, bob.seal(alice.acc, room, p2, "second, edited")))
    assert texts(alice.read(alice.acc, room)) == ["deleted", "second, edited", "third"]


def test_messages_of_an_account_that_is_gone_read_as_deleted(make_node):
    """Rent: an account that runs out of credits is deleted with its tables, its posts with them."""
    n = make_node()
    n.init(genesis(allocations=PEOPLE[:1]))
    alice = Member(n, ALICE, "alice")
    alice.install("posts", "rooms")
    poor = Member(n, Key.from_mnemonic(index=9), "poor")
    alice.w.transfer(poor.key, 6_000)             # the fees of two transactions, and a little rent
    poor.install("posts")
    room = alice.create_room("direct", poor)
    poor.say(alice.acc, room, "bye")
    alice.say(alice.acc, room, "still here")
    for _ in range(1000):
        if not n.account(poor.key):
            break
        n.mine()
    assert not n.account(poor.key)
    assert texts(alice.read(alice.acc, room)) == ["deleted", "still here"]
    # A member whose account is gone leaves its rooms at the next change of key.
    ok(alice.rekey(alice.acc, room))
    assert [m["acc"] for m in alice.state(alice.acc, room)["members"]] == [alice.acc]


def test_retention_deletes_old_pointers(net):
    n, alice, bob, *_ = net
    room = alice.create_room("direct", bob, keep_blocks=3)
    bob.say(alice.acc, room, "old")
    for _ in range(4):
        n.mine()
    bob.say(alice.acc, room, "new")                    # each post deletes what is too old
    assert alice.history(alice.acc, room) == [(bob.acc, "new")]
    # Admins change it; NULL keeps everything.
    alice.must(R.set_sql(alice.acc, room, None))
    assert alice.state(alice.acc, room).get("keep_blocks") is None   # results drop JSON nulls
    assert bob.exec(R.set_sql(alice.acc, room, 1))["status"] == "error"     # not an admin


def test_limits(net):
    n, alice, bob, carol, dave, mallory = net
    room = alice.create_room("group", bob)
    alice.must(R.set_sql(alice.acc, room, None, max_posts=2))
    bob.say(alice.acc, room, "1")
    bob.say(alice.acc, room, "2")
    _, r = bob.post(alice.acc, room, "3")
    assert r["status"] == "error" and "stored posts" in r["error"]
    alice.say(alice.acc, room, "the limit is per member")
    # Members: at most max_members.
    alice.must(f"UPDATE rooms SET max_members = 3 WHERE id = {room}")
    ok(alice.add(alice.acc, room, carol))
    r = alice.add(alice.acc, room, dave)
    assert r["status"] == "error" and "the most" in r["error"]
    # A direct room keeps its two members.
    d = alice.create_room("direct", bob)
    r = alice.add(alice.acc, d, carol)
    assert r["status"] == "error" and "two members only" in r["error"]
    with pytest.raises(AssertionError, match="a direct room has two members"):
        alice.create_room("direct", bob, carol)
    # Posts are at most 32 KiB, and a message at most what fits in one transaction.
    with pytest.raises(R.CryptoError):
        R.seal_post(bytes(32), 1, 1, 1, 1, 1, b"x" * (R.MAX_CONTENT + 1), 0)
    pid = R.new_id()
    big = R.seal_post(alice.keys(alice.acc, room)[alice.state(alice.acc, room)["epoch"]], alice.acc, room,
                      alice.state(alice.acc, room)["epoch"], carol.acc, pid, b"y" * R.MAX_CONTENT, 0)
    assert len(big) == R.BUCKETS[-1]
    ok(carol.exec(R.post_sql(alice.acc, room, pid, big)))


def test_owner_deletes_a_room_and_writers_clean_their_tables(net):
    """Deleting a room deletes its pointers, keys and members. The posts stay in their writers'
    tables until each writer's client deletes them: the posts no room points to any more."""
    n, alice, bob, carol, *_ = net
    room = alice.create_room("group", bob, carol)
    keep = alice.create_room("direct", bob)
    gone = [bob.say(alice.acc, room, "in the group"), bob.say(alice.acc, room, "again")]
    kept = bob.say(alice.acc, keep, "in the direct chat")
    assert bob.exec(R.delete_room_sql(room))["status"] == "error"         # not the owner
    assert bob.exec(f"SELECT schema_{alice.acc}.room_delete({room})")["status"] == "error"
    alice.must(R.delete_room_sql(room))
    bob.refused(R.state_sql(alice.acc, room), "is not a member", query=True)
    assert [r[1] for r in bob.my_rooms(alice)] == [keep]
    assert n.q1(f"SELECT count(*) FROM schema_{alice.acc}.room_log WHERE room = %s", room) == 0
    # Bob's client: the rooms it has posts in, and those it is no longer in; one statement each.
    assert bob.rows(R.my_posts_rooms_sql()) == sorted([[alice.acc, room, 2], [alice.acc, keep, 1]])
    for owner, r, _ in bob.rows(R.my_posts_rooms_sql()):
        if bob.query(R.state_sql(owner, r))["status"] == "error":
            bob.must(R.delete_room_posts_sql(owner, r))
    assert {row[0] for row in bob.rows("SELECT id FROM posts")} == {kept}
    assert set(gone).isdisjoint({row[0] for row in bob.rows("SELECT id FROM posts")})
    assert bob.history(alice.acc, keep) == [(bob.acc, "in the direct chat")]


def test_rooms_replay_on_another_node(net, make_node):
    n, alice, bob, carol, dave, mallory = net
    room = alice.create_room("group", bob, name="replayed")
    bob.say(alice.acc, room, "one")
    ok(alice.add(alice.acc, room, carol))
    ok(carol.leave(alice.acc, room))
    ok(alice.rekey(alice.acc, room))
    bob.say(alice.acc, room, "two")
    r = mallory.exec(R.post_sql(alice.acc, room, R.new_id(), b"\x11" * 256))   # refused, in a block
    assert r["status"] == "error"
    f = make_node()
    f.init(genesis(allocations=PEOPLE), node_key=SERVER2)
    f.sync_from(n)
    assert f.ledger() == n.ledger()
    for t in ("rooms", "members", "room_keys", "room_log"):
        sql = f"SELECT * FROM schema_{alice.acc}.{t} ORDER BY 1, 2"
        assert f.q(sql) == n.q(sql)

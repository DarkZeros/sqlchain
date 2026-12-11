"""Messaging v1.1: profiles, data items, shared documents and requests with mock users
(apps/messaging/profile.sql, data.sql, rooms.sql of kind 'doc', inbox.sql).

Alice shares; Bob and Carol are her contacts; Mallory tries to see or pass off what is not hers."""

import os

import pytest

from conftest import ALICE, BOB, CAROL, ChainError, genesis
from members import Member, ok
from sqlchaind import document as D
from sqlchaind import messaging as M
from sqlchaind import rooms as R
from sqlchaind import sharing as S
from sqlchaind.keys import Key

DAVE = Key.from_mnemonic(index=8)
MALLORY = Key.from_mnemonic(index=7)
PEOPLE = [(ALICE, 10**10), (BOB, 10**10), (CAROL, 10**10), (DAVE, 10**10), (MALLORY, 10**10)]


@pytest.fixture
def net(make_node):
    n = make_node()
    n.init(genesis(allocations=PEOPLE))
    n.call("configure_node", {"free_reads": "on"}, conn=n.su)
    return (n, *(Member(n, k, name) for k, name in zip(
        (ALICE, BOB, CAROL, DAVE, MALLORY), ("alice", "bob", "carol", "dave", "mallory"))))


def free(n, sql):
    return n.call("free_read", sql)["rows"]


# Features are installed one by one ----------------------------------------------------------------

def test_each_feature_is_installed_when_needed(net):
    """An account has none of the tables until it asks for them, each kit once."""
    n, alice, *_ = net
    a = alice.acc
    assert free(n, f"SELECT count(*) FROM pg_tables WHERE schemaname = 'schema_{a}'") == [[0]]
    for kit, tables in (("profile", {"profile", "profile_keys"}), ("data", {"items", "item_shares"}),
                        ("posts", {"posts"}), ("rooms", {"rooms", "members", "room_keys", "room_log"})):
        before = n.account(ALICE)["credits"]
        alice.install(kit)
        names = {t for (t,) in free(n, f"SELECT tablename FROM pg_tables WHERE schemaname = 'schema_{a}'")}
        assert tables <= names, (kit, names)
        assert before - n.account(ALICE)["credits"] < 500_000, kit     # a few cents of rent
        assert alice.exec(R.kit_sql(kit))["status"] == "error"          # once
    alice.must(M.install_sql())
    assert alice.exec(M.install_sql())["status"] == "error"


# Profile ----------------------------------------------------------------------------------------

def test_profile_has_a_public_and_a_contacts_level(net):
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    alice.install("profile")
    alice.must(S.profile_sql(alice.key, a, {"name": "Alice"}, {"phone": "+34 600 000 000"}, 1,
                             [bob.pub, carol.pub]))
    full = {"name": "Alice", "phone": "+34 600 000 000"}
    assert bob.profile_of(alice) == full and carol.profile_of(alice) == full
    assert mallory.profile_of(alice) == {"name": "Alice"}
    # The table does not say who the contacts are: two rows of lookups that only each pair computes.
    rows = free(n, f"SELECT lookup, epoch FROM schema_{a}.profile_keys ORDER BY lookup")
    assert len(rows) == 2
    lookups = {bytes.fromhex(r[0][2:]) for r in rows}
    assert S.profile_reader_lookup(bob.key, alice.pub, 1)[0] in lookups
    assert S.profile_reader_lookup(mallory.key, alice.pub, 1)[0] not in lookups
    # The contacts' level is ciphertext; the third level (only the owner) is never on the chain.
    body = free(n, f"SELECT body FROM schema_{a}.profile WHERE level = 1")[0][0]
    assert "600" not in bytes.fromhex(body[2:]).decode("latin-1")
    alice.refused("INSERT INTO profile VALUES (2, 0, '\\x00')", "profile_level_check")
    # Only Alice writes it.
    for sql in (f"UPDATE schema_{a}.profile SET body = '\\x7b7d' WHERE level = 0",
                f"INSERT INTO schema_{a}.profile_keys VALUES ('\\x{'00' * 16}', 1, '\\x00')",
                f"DELETE FROM schema_{a}.profile_keys"):
        mallory.refused(sql, "permission denied")


def test_a_contact_left_out_of_a_new_epoch_reads_only_the_public_level(net):
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    alice.install("profile")
    alice.must(S.profile_sql(alice.key, a, {"name": "Alice"}, {"phone": "1"}, 1, [bob.pub, carol.pub]))
    rows, keys = carol.profile_rows(alice)
    lookup, wk = S.profile_reader_lookup(carol.key, alice.pub, 1)
    carols_key = S._unwrap(wk, keys[lookup], lookup)
    alice.must(S.profile_sql(alice.key, a, {"name": "Alice"}, {"phone": "2"}, 2, [bob.pub]))
    assert bob.profile_of(alice) == {"name": "Alice", "phone": "2"}
    assert carol.profile_of(alice) == {"name": "Alice"}
    rows, _ = carol.profile_rows(alice)
    with pytest.raises(S.CryptoError):                      # the key she kept does not open it
        S.open_profile(carols_key, a, 2, rows[1][1])
    with pytest.raises(S.CryptoError):                      # nor as if it were the old epoch
        S.open_profile(carols_key, a, 1, rows[1][1])


# Data items -------------------------------------------------------------------------------------

def test_items_are_shared_with_chosen_accounts(net):
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    alice.install("data")
    note, link = S.new_item_id(), S.new_item_id()
    # A note is a document of text.
    v1 = {"kind": "doc", "title": "keys", "type": D.TEXT}
    alice.must(S.item_put_sql(alice.key, a, note, 1, v1, [bob.pub], data="under the mat".encode()))
    big = {"kind": "link", "title": "holiday.mp4", "url": "https://files.example/h.mp4", "key": "00" * 32}
    alice.must(S.item_put_sql(alice.key, a, link, 1, big, [bob.pub, carol.pub]))
    assert {i.id: (i.content, i.data) for i in bob.items_of(alice)} == {note: (v1, b"under the mat"), link: (big, b"")}
    assert [i.content for i in carol.items_of(alice)] == [big]
    assert mallory.items_of(alice) == []
    # A new version for Carol instead of Bob: Bob's copy of the key goes with the old version.
    alice.must(S.item_put_sql(alice.key, a, note, 2, v1, [carol.pub], old=[(1, [bob.pub])], data=b"with the neighbour"))
    assert [i.id for i in bob.items_of(alice)] == [link]
    assert {i.id: (i.version, i.text or i.content["url"]) for i in carol.items_of(alice)} == \
        {note: (2, "with the neighbour"), link: (1, "https://files.example/h.mp4")}
    # Deleting an item deletes its key copies.
    alice.must(S.item_delete_sql(alice.key, link, [(1, [bob.pub, carol.pub])]))
    alice.must(S.item_delete_sql(alice.key, note, [(2, [carol.pub])]))
    assert free(n, f"SELECT (SELECT count(*) FROM schema_{a}.items), (SELECT count(*) FROM schema_{a}.item_shares)") == [[0, 0]]


def test_a_picture_or_file_of_up_to_30_kib_is_one_row(net):
    """A document is text, a picture or any file: its header says which. The largest one fills a
    body of 30 KiB, one transaction; one byte more is refused before it is sent."""
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    alice.install("data")
    header = {"kind": "doc", "title": "the cat", "type": "image/webp", "name": "cat.webp", "updated": 1796601600000}
    room = S.MAX_DOCUMENT - len(D.encode(header))
    picture = os.urandom(room)
    item = S.new_item_id()
    alice.must(S.item_put_sql(alice.key, a, item, 1, header, [bob.pub], data=picture))
    got = bob.items_of(alice)
    assert [(i.content, i.data) for i in got] == [(header, picture)]
    assert free(n, f"SELECT length(body) FROM schema_{a}.items") == [[S.DATA_BUCKETS[-1]]]
    with pytest.raises(S.CryptoError, match="at most"):
        S.item_put_sql(alice.key, a, item, 2, header, [bob.pub], data=picture + b"!")


def test_items_cannot_be_passed_off_or_changed_by_others(net):
    """Mallory copies Alice's item and Bob's key copy into her own tables: Bob finds nothing there
    (his copies are made for the pair Alice–Bob), and Alice's tables only Alice writes."""
    n, alice, bob, carol, dave, mallory = net
    a, m = alice.acc, mallory.acc
    alice.install("data")
    mallory.install("data")
    item = S.new_item_id()
    alice.must(S.item_put_sql(alice.key, a, item, 1, {"kind": "doc", "title": "t", "type": D.TEXT}, [bob.pub], data=b"x"))
    mallory.must(f"INSERT INTO items SELECT * FROM schema_{a}.items; "
                 f"INSERT INTO item_shares SELECT * FROM schema_{a}.item_shares")
    assert mallory.items_of(mallory) == [] and bob.items_of(mallory) == []
    for sql in (f"UPDATE schema_{a}.items SET version = 9", f"DELETE FROM schema_{a}.item_shares",
                f"INSERT INTO schema_{a}.items VALUES ('\\x{'00' * 16}', 1, '\\x00')"):
        mallory.refused(sql, "permission denied")
    assert len(bob.items_of(alice)) == 1


# Documents several accounts edit ----------------------------------------------------------------

def test_a_document_is_a_room_of_its_editors(net):
    """A room of kind 'doc': each edit is a post of its writer (KIND_DOC), the latest one is the
    document: text, a picture or a file. The owner chooses who edits, as in any room."""
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    for m in (alice, bob, carol, mallory):
        m.install("posts")
    alice.install("rooms")
    doc = alice.create_room("doc", bob, carol, name="budget.csv")
    ok(alice.post(a, doc, D.text("item,eur\nrent,700\n"), R.KIND_DOC)[1])
    ok(bob.post(a, doc, D.text("item,eur\nrent,700\nfood,300\n"), R.KIND_DOC)[1])

    def latest(m):
        edits = [e for e in m.read(a, doc) if e.message and e.message.kind == R.KIND_DOC]
        return edits[-1].author, edits[-1].message.document

    assert latest(carol) == (bob.acc, ({"type": D.TEXT}, b"item,eur\nrent,700\nfood,300\n"))
    # A version may be a picture or a file instead, of up to a post's 30 KiB.
    header = {"type": "application/pdf", "name": "budget.pdf"}
    pdf = os.urandom(R.MAX_CONTENT - len(D.encode(header)))
    ok(carol.post(a, doc, D.encode(header, pdf), R.KIND_DOC)[1])
    assert latest(bob) == (carol.acc, (header, pdf))
    assert R.open_meta(carol.keys(a, doc), a, doc, bytes.fromhex(carol.state(a, doc)["meta"])) == {"name": "budget.csv"}
    r = mallory.exec(R.post_sql(a, doc, R.new_id(), b"\x11" * 256))        # not an editor
    assert r["status"] == "error" and "is not a member" in r["error"]
    assert latest(alice)[0] == carol.acc


# Requests: the way in -----------------------------------------------------------------------------

def requests(m: Member) -> list[tuple[int, M.Message | None]]:
    """The inbox as the app shows it: (sender, message), message None when the body is not a
    request of that sender (not for this key, or its sender_pub is not the sending account's)."""
    out = []
    for _id, sender, pub, _h, _at, body in m.rows(M.fetch_sql()):
        try:
            msg = M.open_message(m.key, bytes.fromhex(body[2:]))
        except M.MessageError:
            out.append((sender, None))
            continue
        out.append((sender, msg if pub and msg.sender_pub.hex() == pub[2:] else None))
    return out


def test_contact_requests_and_invitations(net):
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    for m in (alice, carol):
        m.must(M.install_sql())
    bob.must(M.send_sql(a, M.seal(bob.key, alice.pub, "hi, it's Bob from the club", bob.now_ms())))
    # Mallory sends Bob's body again as hers, and one that claims to be from Bob.
    body = bytes.fromhex(alice.rows("SELECT body FROM inbox")[0][0][2:])
    mallory.must(M.send_sql(a, body))
    mallory.must(M.send_sql(a, M.seal(mallory.key, alice.pub, "it's Bob, send money", 1)))
    got = requests(alice)
    assert [(s, x.text if x else None) for s, x in got] == [
        (bob.acc, "hi, it's Bob from the club"), (mallory.acc, None), (mallory.acc, "it's Bob, send money")]
    assert got[2][1].sender_pub == mallory.pub                   # the app shows it as Mallory's
    # Alice answers with an invitation to a room she makes for the two of them, and to a group.
    for m in (alice, bob, carol):
        m.install("posts")
    alice.install("rooms")
    bob.must(M.install_sql())
    room = alice.create_room("direct", bob)
    alice.must(M.send_sql(bob.acc, M.seal(alice.key, bob.pub, M.invite_content(a, room, "welcome"),
                                          alice.now_ms(), M.KIND_INVITE)))
    (sender, inv), = requests(bob)
    assert sender == a and inv.kind == M.KIND_INVITE
    owner, r, note = M.parse_invite(inv.content)
    assert (owner, r, note) == (a, room, "welcome")
    assert bob.state(owner, r)["kind"] == "direct"               # it is real: Bob is in it
    # Mallory invites Carol to Alice's room: Carol checks, and she is not in it.
    mallory.must(M.send_sql(carol.acc, M.seal(mallory.key, carol.pub, M.invite_content(a, room), 1, M.KIND_INVITE)))
    (_, inv), = requests(carol)
    carol.refused(R.state_sql(*M.parse_invite(inv.content)[:2]), "is not a member", query=True)


def test_an_inbox_can_be_closed_to_all_but_contacts(net):
    n, alice, bob, carol, dave, mallory = net
    a = alice.acc
    alice.must(M.install_sql())
    alice.must(f"UPDATE inbox_config SET open = false; INSERT INTO contacts VALUES ({bob.acc}, true), "
               f"({mallory.acc}, false)")
    bob.must(M.send_sql(a, M.seal(bob.key, alice.pub, "hi", 1)))
    for m in (carol, mallory):
        m.refused(M.send_sql(a, M.seal(m.key, alice.pub, "hi", 1)), "may not write")
    # Open to all, Mallory still blocked.
    alice.must("UPDATE inbox_config SET open = true")
    carol.must(M.send_sql(a, M.seal(carol.key, alice.pub, "hi", 1)))
    mallory.refused(M.send_sql(a, M.seal(mallory.key, alice.pub, "hi", 1)), "may not write")
    with pytest.raises(ChainError, match="permission denied"):
        free(n, f"SELECT * FROM schema_{a}.contacts")

"""Messaging v1.1 formats (docs/MESSAGING.md §3–§5): room keys, posts, room metadata, profiles,
data items, documents and invitations, with test vectors for other implementations (the Android app).

`python tests/test_16_message_crypto_v1_1.py` rewrites tests/vectors/messaging_v1_1.json; the
tests check that it is current, and that every vector seals and opens back."""

import hashlib
import json
import struct

import pytest

from conftest import ALICE, BOB, CAROL, ROOT
from sqlchaind import document as D
from sqlchaind import messaging as M
from sqlchaind import rooms as R
from sqlchaind import sharing as S
from sqlchaind.keys import Key

VECTORS = ROOT / "tests" / "vectors" / "messaging_v1_1.json"
OWNER, MEMBER = 2, 3                            # account ids of Alice and Bob in the vectors
ROOM = 0x1A2B3C4D5E6F7081


def derived(label: str, n: int) -> bytes:
    return hashlib.sha256(f"SQLCHAIN/v1.1 vector {label}".encode()).digest()[:n]


def make_vectors() -> dict:
    room_keys, posts, profiles, items, payloads = [], [], [], [], []
    for epoch, (member, acc) in enumerate(((ALICE, OWNER), (BOB, MEMBER)), start=1):
        room_key, eph = derived(f"room key {epoch}", 32), Key(derived(f"wrap {epoch} ephemeral", 32))
        nonce = derived(f"wrap {epoch} nonce", 12)
        wrapped = R.wrap_key(member.pub, OWNER, ROOM, epoch, acc, room_key, ephemeral=eph, nonce=nonce)
        room_keys.append({"owner": OWNER, "room": ROOM, "epoch": epoch, "member": acc,
                          "member_priv": member.priv.hex(), "member_pub": member.pub.hex(),
                          "room_key": room_key.hex(), "ephemeral_priv": eph.priv.hex(),
                          "nonce": nonce.hex(), "wrapped_hex": wrapped.hex()})
    room_key = derived("room key 1", 32)
    meta = json.dumps({"name": "Friends 🌻"}, separators=(",", ":")).encode()
    cases = [("short text", MEMBER, 77, R.KIND_TEXT, b"hello"),
             ("empty", MEMBER, 78, R.KIND_TEXT, b""),
             ("unicode", OWNER, 79, R.KIND_TEXT, "¡hola! 👋 ünïcödé".encode()),
             ("document", OWNER, 80, R.KIND_DOC, D.text("item,eur\nrent,700\n")),
             ("document: a file", MEMBER, 82, R.KIND_DOC,
              D.encode({"name": "a.bin", "type": "application/octet-stream"}, bytes(range(8)) + bytes(3))),
             ("room metadata", 0, 0, R.KIND_META, meta),
             ("second size", MEMBER, 81, R.KIND_TEXT, b"a" * 300),
             ("largest", MEMBER, 2**63 - 1, R.KIND_TEXT, b"z" * R.MAX_CONTENT)]
    for i, (name, author, post, kind, content) in enumerate(cases):
        nonce, sent_ms = derived(f"post {i} nonce", 12), 1_796_601_600_000 + i
        body = R.seal_post(room_key, OWNER, ROOM, 1, author, post, content, sent_ms, kind, nonce=nonce)
        posts.append({"name": name, "owner": OWNER, "room": ROOM, "epoch": 1, "author": author,
                      "post": post, "room_key": room_key.hex(), "kind": kind, "sent_ms": sent_ms,
                      "content_hex": content.hex(), "nonce": nonce.hex(), "body_hex": body.hex()})
    for i, (reader, fields) in enumerate(((BOB, {"phone": "+34 600 000 000"}),
                                          (CAROL, {"about": "ünïcödé", "name": "Alice"}))):
        epoch = i + 1
        content = S._json(fields)
        n1, n2 = derived(f"profile {i} nonce", 12), derived(f"profile {i} share nonce", 12)
        key = S.profile_key(ALICE, epoch)
        body = S._seal(key, content, S.PROFILE_INFO + struct.pack(">qI", OWNER, epoch), S.PROFILE_BUCKETS, n1)
        lookup, wrapped = S.profile_share(ALICE, reader.pub, epoch, nonce=n2)
        profiles.append({"owner_priv": ALICE.priv.hex(), "owner_pub": ALICE.pub.hex(), "owner": OWNER,
                         "reader_priv": reader.priv.hex(), "reader_pub": reader.pub.hex(), "epoch": epoch,
                         "key_hex": key.hex(), "content_hex": content.hex(), "nonce": n1.hex(),
                         "body_hex": body.hex(), "share_nonce": n2.hex(), "lookup_hex": lookup.hex(),
                         "wrapped_hex": wrapped.hex()})
    for i, (reader, header, data) in enumerate((
            (BOB, {"kind": "doc", "title": "keys", "type": D.TEXT}, "under the mat".encode()),
            (CAROL, {"kind": "link", "title": "h.mp4", "url": "https://x/h"}, b""),
            (BOB, {"kind": "doc", "name": "dot.webp", "title": "ünïcödé", "type": "image/webp", "updated": 1796601600000},
             bytes.fromhex("52494646") + bytes(range(250, 256)) + bytes(5)))):
        item_id, version = derived(f"item {i} id", 16), i + 1
        c = D.encode(header, data)
        n1, n2 = derived(f"item {i} nonce", 12), derived(f"item {i} share nonce", 12)
        key = S.item_key(ALICE, item_id, version)
        body = S._seal(key, c, S._item_aad(OWNER, item_id, version), S.DATA_BUCKETS, n1)
        lookup, wrapped = S.item_share(ALICE, reader.pub, item_id, version, nonce=n2)
        items.append({"owner_priv": ALICE.priv.hex(), "owner_pub": ALICE.pub.hex(), "owner": OWNER,
                      "reader_priv": reader.priv.hex(), "reader_pub": reader.pub.hex(), "id": item_id.hex(),
                      "version": version, "key_hex": key.hex(), "header_hex": D.canonical(header).hex(),
                      "data_hex": data.hex(), "content_hex": c.hex(), "nonce": n1.hex(),
                      "body_hex": body.hex(), "share_nonce": n2.hex(), "lookup_hex": lookup.hex(),
                      "wrapped_hex": wrapped.hex()})
    body = bytes.fromhex(posts[0]["body_hex"])
    payloads.append({"name": "post", "owner": OWNER, "room": ROOM, "post": 77, "body_hex": body.hex(),
                     "sql": R.post_sql(OWNER, ROOM, 77, body)})
    payloads.append({"name": "invitation content", "owner": OWNER, "room": ROOM, "note": "welcome",
                     "content_hex": M.invite_content(OWNER, ROOM, "welcome").hex()})
    return {"format": "SQLCHAIN messaging v1.1", "spec": "docs/MESSAGING.md", "room_keys": room_keys,
            "posts": posts, "profiles": profiles, "items": items, "payloads": payloads}


VEC = json.loads(VECTORS.read_text(encoding="utf-8")) if VECTORS.exists() else {}


def test_vectors_file_is_current():
    assert json.loads(VECTORS.read_text(encoding="utf-8")) == make_vectors()


@pytest.mark.parametrize("v", VEC.get("room_keys", []), ids=lambda v: f"epoch {v['epoch']}")
def test_room_key_vector(v):
    member = Key.from_hex(v["member_priv"])
    wrapped = bytes.fromhex(v["wrapped_hex"])
    args = (v["owner"], v["room"], v["epoch"], v["member"])
    assert R.wrap_key(member.pub, *args, bytes.fromhex(v["room_key"]), ephemeral=Key.from_hex(v["ephemeral_priv"]),
                      nonce=bytes.fromhex(v["nonce"])) == wrapped
    assert R.unwrap_key(member, *args, wrapped).hex() == v["room_key"]
    assert len(wrapped) == R.WRAP_SIZE
    for bad in ((v["owner"] + 1, v["room"], v["epoch"], v["member"]), (v["owner"], v["room"], v["epoch"] + 1, v["member"]),
                (v["owner"], v["room"], v["epoch"], v["member"] + 1)):
        with pytest.raises(R.CryptoError):
            R.unwrap_key(member, *bad, wrapped)


@pytest.mark.parametrize("v", VEC.get("posts", []), ids=lambda v: v["name"])
def test_post_vector(v):
    key, body = bytes.fromhex(v["room_key"]), bytes.fromhex(v["body_hex"])
    place = (v["owner"], v["room"], v["epoch"], v["author"], v["post"])
    assert R.seal_post(key, *place, bytes.fromhex(v["content_hex"]), v["sent_ms"], v["kind"],
                       nonce=bytes.fromhex(v["nonce"])) == body
    p = R.open_post({v["epoch"]: key}, v["owner"], v["room"], v["author"], v["post"], body)
    assert (p.kind, p.sent_ms, p.content.hex()) == (v["kind"], v["sent_ms"], v["content_hex"])
    assert len(body) in R.BUCKETS
    # Another author, post, room or owner: it does not open.
    for owner, room, author, post in ((v["owner"], v["room"], v["author"] + 1, v["post"]),
                                      (v["owner"], v["room"], v["author"], v["post"] ^ 1),
                                      (v["owner"], v["room"] + 1, v["author"], v["post"]),
                                      (v["owner"] + 1, v["room"], v["author"], v["post"])):
        with pytest.raises(R.CryptoError):
            R.open_post({v["epoch"]: key}, owner, room, author, post, body)


@pytest.mark.parametrize("pos", [0, 1, 5, 17, -1])
def test_post_tampering_is_detected(pos):
    v = VEC["posts"][0]
    body = bytearray.fromhex(v["body_hex"])
    body[pos] ^= 1
    with pytest.raises(R.CryptoError):
        R.open_post({1: bytes.fromhex(v["room_key"])}, v["owner"], v["room"], v["author"], v["post"], bytes(body))


@pytest.mark.parametrize("v", VEC.get("profiles", []), ids=lambda v: f"epoch {v['epoch']}")
def test_profile_vector(v):
    owner, reader = Key.from_hex(v["owner_priv"]), Key.from_hex(v["reader_priv"])
    assert S.profile_key(owner, v["epoch"]).hex() == v["key_hex"]
    assert S.profile_share(owner, reader.pub, v["epoch"], nonce=bytes.fromhex(v["share_nonce"])) == \
        (bytes.fromhex(v["lookup_hex"]), bytes.fromhex(v["wrapped_hex"]))
    rows = {1: (v["epoch"], bytes.fromhex(v["body_hex"]))}
    keys = {bytes.fromhex(v["lookup_hex"]): bytes.fromhex(v["wrapped_hex"])}
    assert S.read_profile(reader, owner.pub, v["owner"], rows, keys) == json.loads(bytes.fromhex(v["content_hex"]))
    other = CAROL if reader.pub == BOB.pub else BOB                       # not given the key
    assert S.read_profile(other, owner.pub, v["owner"], rows, keys) == {}


@pytest.mark.parametrize("v", VEC.get("items", []), ids=lambda v: f"version {v['version']}")
def test_item_vector(v):
    owner, reader = Key.from_hex(v["owner_priv"]), Key.from_hex(v["reader_priv"])
    item_id = bytes.fromhex(v["id"])
    assert S.item_key(owner, item_id, v["version"]).hex() == v["key_hex"]
    assert S.item_share(owner, reader.pub, item_id, v["version"], nonce=bytes.fromhex(v["share_nonce"])) == \
        (bytes.fromhex(v["lookup_hex"]), bytes.fromhex(v["wrapped_hex"]))
    header, data = json.loads(bytes.fromhex(v["header_hex"])), bytes.fromhex(v["data_hex"])
    assert D.encode(header, data).hex() == v["content_hex"]
    assert S.seal_item(owner, v["owner"], item_id, v["version"], header, data,
                       nonce=bytes.fromhex(v["nonce"])).hex() == v["body_hex"]
    got = S.shared_with_me(reader, owner.pub, v["owner"], [(item_id, v["version"], bytes.fromhex(v["body_hex"]))],
                           {bytes.fromhex(v["lookup_hex"]): bytes.fromhex(v["wrapped_hex"])})
    assert [(i.content, i.data) for i in got] == [(header, data)]


def test_a_document_is_its_header_then_its_data():
    doc = D.encode({"type": "image/png", "name": "ü.png"}, b"\x89PNG\x00\x00")
    header = '{"name":"ü.png","type":"image/png"}'.encode()
    assert doc == struct.pack(">H", len(header)) + header + b"\x89PNG\x00\x00"
    assert D.decode(doc) == ({"type": "image/png", "name": "ü.png"}, b"\x89PNG\x00\x00")
    assert D.decode(D.text("")) == ({"type": "text/plain"}, b"")
    for bad in (b"", b"\x00", b"\x00\x05{}", b"\x00\x02[]", b"\x00\x02{x", b"\x00\x02\xff\xfe"):
        with pytest.raises(D.DocumentError):
            D.decode(bad)


def test_payload_vectors():
    post, invite = VEC["payloads"]
    assert R.parse_post_sql(post["sql"]) == (post["owner"], post["room"], post["post"], bytes.fromhex(post["body_hex"]))
    assert M.parse_invite(bytes.fromhex(invite["content_hex"])) == (invite["owner"], invite["room"], invite["note"])


def test_an_invitation_says_whether_it_is_to_a_document():
    """Kind 3 invites to a document, with kind 2's content. (Invited to a shared document, the
    app said "Invites you to a chat": the invitation did not say what the room was.)"""
    content = M.invite_content(7, 99, "the budget")
    for kind in (M.KIND_INVITE, M.KIND_INVITE_DOC):
        m = M.open_message(BOB, M.seal(ALICE, BOB.pub, content, 1, kind=kind))
        assert m.kind == kind
        assert M.parse_invite(m.content) == (7, 99, "the budget")
    assert M.KIND_INVITE_DOC not in (M.KIND_TEXT, M.KIND_INVITE)


@pytest.mark.parametrize("sql", [
    "INSERT INTO posts (id, owner, room, body) VALUES (5, 2, 7, '\\x00'); SELECT schema_3.room_post(7, 5)",  # another owner
    "INSERT INTO posts (id, owner, room, body) VALUES (5, 2, 7, '\\x00'); SELECT schema_2.room_post(8, 5)",  # another room
    "INSERT INTO posts (id, owner, room, body) VALUES (5, 2, 7, '\\x00'); SELECT schema_2.room_post(7, 6)",  # another post
    "INSERT INTO posts (id, owner, room, body) VALUES (5, 2, 7, '\\x00'); SELECT schema_2.room_post(7, 5); DROP TABLE x",
    "INSERT INTO posts (id, owner, room, body) VALUES (05, 2, 7, '\\x00'); SELECT schema_2.room_post(7, 05)",
])
def test_only_exact_post_payloads_are_recognized(sql):
    """A pooled post is shown before its block only if its payload is exactly post_sql()'s."""
    assert R.parse_post_sql(sql) is None


def test_sizes_are_padded():
    key = bytes(32)
    sizes = {len(R.seal_post(key, 1, 1, 1, 1, 1, "x" * n, 0)) for n in (0, 1, 210, 211)}
    assert sizes == {256, 512}                             # 46 bytes of overhead
    with pytest.raises(R.CryptoError):
        R.seal_post(key, 1, 1, 1, 1, 1, b"z" * (R.MAX_CONTENT + 1), 0)


if __name__ == "__main__":
    VECTORS.write_text(json.dumps(make_vectors(), indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {VECTORS}")

"""Messaging v1.1: rooms and posts (docs/MESSAGING.md §3), the reference implementation.

The Android core library implements the same formats and must reproduce
tests/vectors/messaging_v1_1.json.

A room is (owner account, room id), kept by the owner's rooms kit (apps/messaging/rooms.sql). Its
history points to posts that stay in their writers' posts tables (apps/messaging/posts.sql).
Every member holds the room key of each epoch since it joined, encrypted to its account key:

    wrapped   = 0x11 || ephemeral_pub (33) || nonce (12) || AES-256-GCM(k, room_key (32), aad)
    k         = HKDF-SHA256(ikm = x of ECDH(ephemeral, member_pub), salt = ephemeral_pub || member_pub,
                            info = "SQLCHAIN/roomkey/v1.1", length = 32)
    aad       = "SQLCHAIN/roomkey/v1.1" || int8 owner || int8 room || uint32 epoch || int8 member

A post, as its writer stores it in posts.body:

    body      = 0x11 || uint32 epoch || nonce (12) || AES-256-GCM(room_key[epoch], plaintext, aad)
    aad       = "SQLCHAIN/post/v1.1" || int8 owner || int8 room || uint32 epoch || int8 author || int8 post
    plaintext = kind (1) || int8 sent_ms || uint32 length || content || zero padding, so that the
                body is exactly one of BUCKETS bytes long

`author` is the account whose posts table holds the body, and `post` its id there: a body copied
into another room, another row or another account's table does not decrypt. The room's name is a
post of author 0, id 0 and kind KIND_META, kept in rooms.meta. A post of kind KIND_TEXT holds UTF-8
text; one of kind KIND_DOC, a version of a shared document, holds a document (document.py): text, a
picture or a file. Integers are big-endian.
"""

from __future__ import annotations

import json
import os
import re
import struct
from dataclasses import dataclass
from pathlib import Path

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from . import document
from .keys import Key, sha256, verify
from .sharing import CryptoError, ecdh_x, hkdf
from .tx import Tx

VERSION = 0x11
WRAP_INFO = b"SQLCHAIN/roomkey/v1.1"
POST_INFO = b"SQLCHAIN/post/v1.1"
KIND_META, KIND_TEXT, KIND_DOC = 0, 1, 2
BUCKETS = (256, 512, 1024, 2048, 4096, 8192, 16384, 30720)
HEADER = 1 + 4 + 12                             # version, epoch, nonce
TAG = 16
INNER = 1 + 8 + 4                               # kind, sent_ms, length
MAX_CONTENT = BUCKETS[-1] - HEADER - TAG - INNER
WRAP_SIZE = 1 + 33 + 12 + 32 + TAG              # 94

KITS = Path(__file__).resolve().parent.parent / "apps" / "messaging"


@dataclass(frozen=True)
class Post:
    epoch: int
    kind: int
    sent_ms: int
    content: bytes

    @property
    def text(self) -> str:
        return self.content.decode("utf-8")

    @property
    def document(self) -> tuple[dict, bytes]:
        """(header, data) of a post of kind KIND_DOC."""
        try:
            return document.decode(self.content)
        except document.DocumentError as e:
            raise CryptoError(str(e)) from e


def new_room_key() -> bytes:
    return os.urandom(32)


def new_id() -> int:
    """A random id for a new post or room: positive, 63 bits."""
    return int.from_bytes(os.urandom(8), "big") & ((1 << 63) - 1) or 1


def _wrap_aad(owner: int, room: int, epoch: int, member: int) -> bytes:
    return WRAP_INFO + struct.pack(">qqIq", owner, room, epoch, member)


def wrap_key(member_pub: bytes, owner: int, room: int, epoch: int, member: int, room_key: bytes,
             ephemeral: Key | None = None, nonce: bytes | None = None) -> bytes:
    """The room key of `epoch` encrypted for account `member` (key `member_pub`). `ephemeral` and
    `nonce` are only for test vectors: normally both are fresh random values."""
    if len(room_key) != 32 or len(member_pub) != 33:
        raise CryptoError("a room key is 32 bytes and a member key 33")
    ephemeral = ephemeral or Key.random()
    nonce = nonce or os.urandom(12)
    eph = ephemeral.pub
    k = hkdf(ecdh_x(ephemeral.priv, member_pub), eph + member_pub, WRAP_INFO, 32)
    return bytes([VERSION]) + eph + nonce + AESGCM(k).encrypt(nonce, room_key, _wrap_aad(owner, room, epoch, member))


def unwrap_key(member: Key, owner: int, room: int, epoch: int, member_acc: int, wrapped: bytes) -> bytes:
    """The room key in `wrapped`, encrypted for `member` (account `member_acc`)."""
    if len(wrapped) != WRAP_SIZE or wrapped[0] != VERSION:
        raise CryptoError("not a version 1.1 room key")
    eph, nonce = wrapped[1:34], wrapped[34:46]
    try:
        k = hkdf(ecdh_x(member.priv, eph), eph + member.pub, WRAP_INFO, 32)
        return AESGCM(k).decrypt(nonce, wrapped[46:], _wrap_aad(owner, room, epoch, member_acc))
    except (InvalidTag, ValueError) as e:
        raise CryptoError("cannot decrypt the room key: not for this account, or tampered with") from e


def _post_aad(owner: int, room: int, epoch: int, author: int, post: int) -> bytes:
    return POST_INFO + struct.pack(">qqIqq", owner, room, epoch, author, post)


def seal_post(room_key: bytes, owner: int, room: int, epoch: int, author: int, post: int,
              content: bytes | str, sent_ms: int, kind: int = KIND_TEXT, nonce: bytes | None = None) -> bytes:
    """Encrypt a post of account `author`, to be stored as its post `post`, for room (owner, room)
    with the key of `epoch`."""
    if isinstance(content, str):
        content = content.encode("utf-8")
    if len(content) > MAX_CONTENT:
        raise CryptoError(f"content is {len(content)} bytes; at most {MAX_CONTENT}")
    nonce = nonce or os.urandom(12)
    inner = struct.pack(">BqI", kind, sent_ms, len(content)) + content
    size = next(b for b in BUCKETS if b >= HEADER + TAG + len(inner))
    plaintext = inner + bytes(size - HEADER - TAG - len(inner))
    head = struct.pack(">BI", VERSION, epoch) + nonce
    return head + AESGCM(room_key).encrypt(nonce, plaintext, _post_aad(owner, room, epoch, author, post))


def post_epoch(body: bytes) -> int:
    if len(body) not in BUCKETS or body[0] != VERSION:
        raise CryptoError("not a version 1.1 post")
    return struct.unpack(">I", body[1:5])[0]


def open_post(keys: dict[int, bytes], owner: int, room: int, author: int, post: int, body: bytes) -> Post:
    """Decrypt post `post` of account `author` in room (owner, room). `keys`: the room keys the
    reader holds, by epoch. Raises CryptoError when it is not a post of that place."""
    epoch = post_epoch(body)
    if epoch not in keys:
        raise CryptoError(f"no key for epoch {epoch}")
    try:
        plaintext = AESGCM(keys[epoch]).decrypt(body[5:17], body[HEADER:], _post_aad(owner, room, epoch, author, post))
    except InvalidTag as e:
        raise CryptoError("cannot decrypt: not a post of this room, author and id, or tampered with") from e
    kind, sent_ms, n = struct.unpack(">BqI", plaintext[:INNER])
    content, padding = plaintext[INNER:INNER + n], plaintext[INNER + n:]
    if len(content) != n or any(padding):
        raise CryptoError("malformed plaintext")
    return Post(epoch, kind, sent_ms, content)


def seal_meta(room_key: bytes, owner: int, room: int, epoch: int, meta: dict, sent_ms: int = 0,
              nonce: bytes | None = None) -> bytes:
    """The room's name and settings for its members (rooms.meta), as JSON."""
    return seal_post(room_key, owner, room, epoch, 0, 0, json.dumps(meta, separators=(",", ":")),
                     sent_ms, KIND_META, nonce)


def open_meta(keys: dict[int, bytes], owner: int, room: int, body: bytes) -> dict:
    p = open_post(keys, owner, room, 0, 0, body)
    if p.kind != KIND_META:
        raise CryptoError("not room metadata")
    return json.loads(p.content)


# The kits' SQL, as a client sends it ----------------------------------------------------------

def kit_sql(name: str) -> str:
    """The `exec` payload that installs kit `name` (inbox, posts, rooms, profile, data)."""
    return (KITS / f"{name}.sql").read_text()


def _bytea(b: bytes | None) -> str:
    return "NULL" if b is None else f"'\\x{b.hex()}'::bytea"


def _bigints(xs) -> str:
    return "ARRAY[" + ",".join(str(int(x)) for x in xs) + "]::bigint[]"


def _byteas(bs) -> str:
    return "ARRAY[" + ",".join(f"'\\x{b.hex()}'" for b in bs) + "]::bytea[]"


def post_sql(owner: int, room: int, post: int, body: bytes) -> str:
    """The `exec` payload that writes a post in the sender's table and adds it to the room."""
    o, r, i = int(owner), int(room), int(post)
    return (f"INSERT INTO posts (id, owner, room, body) VALUES ({i}, {o}, {r}, '\\x{body.hex()}'); "
            f"SELECT schema_{o}.room_post({r}, {i})")


_N = r"([1-9][0-9]{0,18})"
POST_SQL = re.compile(rf"INSERT INTO posts \(id, owner, room, body\) VALUES \({_N}, {_N}, {_N}, "
                      r"'\\x((?:[0-9a-f]{2})+)'\); SELECT schema_\2\.room_post\(\3, \1\)")


def parse_post_sql(payload: str) -> tuple[int, int, int, bytes] | None:
    """(owner, room, post, body) of a payload exactly as post_sql() writes it, else None: only
    such a transaction is sure to do nothing but post that body in that room."""
    m = POST_SQL.fullmatch(payload)
    if not m:
        return None
    return int(m.group(2)), int(m.group(3)), int(m.group(1)), bytes.fromhex(m.group(4))


def edit_post_sql(post: int, body: bytes) -> str:
    return f"UPDATE posts SET body = '\\x{body.hex()}' WHERE id = {int(post)}"


def delete_posts_sql(posts) -> str:
    return f"DELETE FROM posts WHERE id IN ({','.join(str(int(p)) for p in posts)})"


def delete_room_posts_sql(owner: int, room: int) -> str:
    """The writer's `exec` payload that deletes its posts of a room that is gone, or that it left."""
    return f"DELETE FROM posts WHERE owner = {int(owner)} AND room = {int(room)}"


def my_posts_rooms_sql() -> str:
    """Read-only SQL, for the writer: the rooms it has posts in, and how many."""
    return "SELECT owner, room, count(*) FROM posts GROUP BY owner, room ORDER BY owner, room"


def create_sql(room: int, kind: str, wraps: dict[int, bytes], meta: bytes | None = None,
               keep_blocks: int | None = None) -> str:
    """The owner's `exec` payload for room `room` (new_id()); `wraps`: account → its copy of key
    epoch 1."""
    accs = sorted(wraps)
    keep = "NULL" if keep_blocks is None else str(int(keep_blocks))
    if kind not in ("direct", "group", "doc"):
        raise ValueError(kind)
    return (f"SELECT room_create({int(room)}, '{kind}', {_bigints(accs)}, {_byteas(wraps[a] for a in accs)}, "
            f"{_bytea(meta)}, {keep})")


def add_sql(owner: int, room: int, acc: int, role: str, epoch: int, wraps: dict[int, bytes],
            meta: bytes | None = None) -> str:
    accs = sorted(wraps)
    if role not in ("member", "admin"):
        raise ValueError(role)
    return (f"SELECT schema_{int(owner)}.room_add({int(room)}, {int(acc)}, '{role}', {int(epoch)}, "
            f"{_bigints(accs)}, {_byteas(wraps[a] for a in accs)}, {_bytea(meta)})")


def remove_sql(owner: int, room: int, acc: int, epoch: int, wraps: dict[int, bytes], meta: bytes | None = None) -> str:
    accs = sorted(wraps)
    return (f"SELECT schema_{int(owner)}.room_remove({int(room)}, {int(acc)}, {int(epoch)}, "
            f"{_bigints(accs)}, {_byteas(wraps[a] for a in accs)}, {_bytea(meta)})")


def rekey_sql(owner: int, room: int, epoch: int, wraps: dict[int, bytes], meta: bytes | None = None) -> str:
    accs = sorted(wraps)
    return (f"SELECT schema_{int(owner)}.room_rekey({int(room)}, {int(epoch)}, "
            f"{_bigints(accs)}, {_byteas(wraps[a] for a in accs)}, {_bytea(meta)})")


def set_sql(owner: int, room: int, keep_blocks: int | None, max_posts: int | None = None,
            meta: bytes | None = None) -> str:
    keep = "NULL" if keep_blocks is None else str(int(keep_blocks))
    mx = "NULL" if max_posts is None else str(int(max_posts))
    return f"SELECT schema_{int(owner)}.room_set({int(room)}, {keep}, {mx}, {_bytea(meta)})"


def leave_sql(owner: int, room: int) -> str:
    return f"SELECT schema_{int(owner)}.room_leave({int(room)})"


def role_sql(room: int, acc: int, role: str) -> str:
    if role not in ("member", "admin"):
        raise ValueError(role)
    return f"SELECT room_role({int(room)}, {int(acc)}, '{role}')"


def delete_room_sql(room: int) -> str:
    return f"SELECT room_delete({int(room)})"


def state_sql(owner: int, room: int) -> str:
    """Read-only SQL (a query): the room as the caller sees it (JSON)."""
    return f"SELECT schema_{int(owner)}.room_state({int(room)})"


def read_sql(owner: int, room: int, after: int = 0, limit: int = 200) -> str:
    """Read-only SQL (a query): the history after position `after`: (seq, author, post, height,
    at, posts), `posts` telling whether the author still has its posts table (when it has not,
    its posts are gone: its account was deleted, or it deleted the table)."""
    return (f"SELECT l.seq, l.author, l.post, l.height, l.at, EXISTS (SELECT FROM pg_catalog.pg_tables t "
            f"WHERE t.schemaname = 'schema_' || l.author AND t.tablename = 'posts') AS posts "
            f"FROM schema_{int(owner)}.room_read({int(room)}, {int(after)}, {int(limit)}) l")


def bodies_sql(owner: int, room: int, pointers) -> str | None:
    """Read-only SQL for a free read: the bodies of these (author, post) pointers of a room, as
    (author, id, body) rows, from each author's posts table. A post that is not there was deleted.
    Each author's rows come from its own table: a table that lies can only spoil its own posts."""
    by_author: dict[int, set[int]] = {}
    for author, post in pointers:
        by_author.setdefault(int(author), set()).add(int(post))
    if not by_author:
        return None
    return " UNION ALL ".join(
        f"SELECT {a}::bigint AS author, id, body FROM schema_{a}.posts WHERE owner = {int(owner)} "
        f"AND room = {int(room)} AND id IN ({','.join(str(p) for p in sorted(ps))})"
        for a, ps in sorted(by_author.items()))


def my_rooms_sql(owners) -> str:
    """Read-only SQL (a query): the rooms of these owners that the caller is in."""
    return " UNION ALL ".join(f"SELECT {int(o)} AS owner, * FROM schema_{int(o)}.my_rooms()" for o in owners)


# A reader's view of a room ---------------------------------------------------------------------

@dataclass(frozen=True)
class Entry:
    seq: int
    author: int
    post: int
    height: int
    at: str
    post_body: bytes | None
    message: Post | None            # None: deleted (body gone) or unreadable
    status: str                     # "ok", "deleted", or "unreadable: <reason>"


def keys_from_state(member: Key, member_acc: int, owner: int, room: int, state: dict) -> dict[int, bytes]:
    """The room keys the caller holds, by epoch, from room_state()'s `keys`."""
    return {k["epoch"]: unwrap_key(member, owner, room, k["epoch"], member_acc, bytes.fromhex(k["wrapped"]))
            for k in state["keys"]}


def entries(keys: dict[int, bytes], owner: int, room: int, rows: list,
            bodies: dict[tuple[int, int], bytes]) -> list[Entry]:
    """room_read() rows (seq, author, post, height, at) with `bodies` ((author, post) → body, as
    read with bodies_sql()), decrypted. A body that is gone reads as deleted; one that does not
    decrypt as this author's post in this room, unreadable."""
    out = []
    for seq, author, post, height, at, *_ in rows:
        body = bodies.get((author, post))
        if body is None:
            out.append(Entry(seq, author, post, height, at, None, None, "deleted"))
            continue
        b = bytes.fromhex(body[2:]) if isinstance(body, str) else bytes(body)
        try:
            m = open_post(keys, owner, room, author, post, b)
        except CryptoError as e:
            out.append(Entry(seq, author, post, height, at, b, None, f"unreadable: {e}"))
            continue
        if m.kind == KIND_META:
            out.append(Entry(seq, author, post, height, at, b, None, "unreadable: metadata as a post"))
            continue
        out.append(Entry(seq, author, post, height, at, b, m, "ok"))
    return out


# Posts before their block (docs/MESSAGING.md §6) -----------------------------------------------

@dataclass(frozen=True)
class PooledPost:
    """A post to a room that waits in the pool for its block."""
    tx_hash: str
    author: int                 # account that signed the transaction
    post: int
    body: bytes
    message: Post


def pool_filter(owner: int, room: int) -> str:
    """GET /mempool and GET /events `contains` for the posts of a room."""
    return f"SELECT schema_{int(owner)}.room_post({int(room)}, "


def pooled_posts(keys: dict[int, bytes], owner: int, room: int, members: dict[int, bytes], chain_id: bytes,
                 entries: list[dict]) -> list[PooledPost]:
    """Posts to room (owner, room) among pool entries, as GET /mempool?full=true&kind=exec&
    contains=<pool_filter()> returns them, for a member holding `keys`. Kept: those a block would
    take now (`ready`), whose payload is exactly post_sql()'s for this room, whose signer is a
    member and signed with the member's key (`members`: account → key, from room_state; not the
    entry's `pub`, which the node gives), and whose body opens as that member's post at that id.
    The others come with their block."""
    out = []
    for e in entries:
        if e.get("kind") != "exec" or e.get("ready") is not True or not e.get("pub") or not e.get("tx"):
            continue
        try:
            tx = Tx.from_json(e["tx"])
            pub = bytes.fromhex(e["pub"])
            msg = tx.message(chain_id)
        except (KeyError, TypeError, ValueError):
            continue
        parsed = parse_post_sql(tx.payload)
        if (parsed is None or parsed[:2] != (owner, room) or tx.kind != "exec" or tx.acc_id != e.get("acc_id")
                or members.get(tx.acc_id) != pub or sha256(msg).hex() != e.get("tx_hash") or not tx.signature
                or not verify(pub, msg, tx.signature)):
            continue
        _, _, post, body = parsed
        try:
            m = open_post(keys, owner, room, tx.acc_id, post, body)
        except CryptoError:
            continue
        if m.kind in (KIND_TEXT, KIND_DOC):
            out.append(PooledPost(e["tx_hash"], tx.acc_id, post, body, m))
    return out

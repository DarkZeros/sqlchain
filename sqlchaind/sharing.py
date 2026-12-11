"""Messaging v1.1: profile and data items (docs/MESSAGING.md §4 and §5), the reference implementation.

Both keep encrypted records in tables of the owner's schema that everyone can read, and give
their keys to chosen accounts in a second table, one row per account. A row's lookup is computed
from the secret that only the owner and that account share (ECDH of their two keys), so the table
does not say who the rows are for:

    s           = x of ECDH(owner_priv, reader_pub) = x of ECDH(reader_priv, owner_pub)       (32)
    lookup_key || wrap_key = HKDF-SHA256(ikm = s, salt = owner_pub || reader_pub, info, 64)

Profile (apps/messaging/profile.sql), info = "SQLCHAIN/profile/v1.1 share":

    key[e]    = HKDF-SHA256(ikm = owner_priv, salt = owner_pub, info = "SQLCHAIN/profile/v1.1 key" || uint32 e, 32)
    lookup    = HMAC-SHA256(lookup_key, uint32 e)[:16]
    wrapped   = nonce (12) || AES-256-GCM(wrap_key, key[e], aad = lookup)                       (60)
    level 1   = 0x11 || nonce (12) || AES-256-GCM(key[e], plaintext, aad = "SQLCHAIN/profile/v1.1" || int8 owner || uint32 e)
    level 0   = UTF-8 JSON, in clear

Data items (apps/messaging/data.sql), info = "SQLCHAIN/data/v1.1 share":

    key[id,v] = HKDF-SHA256(ikm = owner_priv, salt = id, info = "SQLCHAIN/data/v1.1 key" || uint32 v, 32)
    body      = 0x11 || nonce (12) || AES-256-GCM(key[id,v], plaintext, aad = "SQLCHAIN/data/v1.1" || int8 owner || id || uint32 v)
    lookup    = HMAC-SHA256(lookup_key, id || uint32 v)[:16]
    wrapped   = nonce (12) || AES-256-GCM(wrap_key, key[id,v], aad = lookup || id || uint32 v)  (60)

plaintext = uint32 length || content || zero padding, so that the body is one of the format's
sizes. A profile's content is UTF-8 JSON; an item's is a document (document.py): its header (kind,
title, …) and its data (the text, picture or file). The owner's keys come from its account key: the
recovery words bring everything back.
"""

from __future__ import annotations

import hashlib
import hmac
import json
import os
import struct
from dataclasses import dataclass

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from . import document
from .keys import Key

VERSION = 0x11
PROFILE_INFO = b"SQLCHAIN/profile/v1.1"
DATA_INFO = b"SQLCHAIN/data/v1.1"
PROFILE_BUCKETS = (256, 512, 1024, 2048, 4096, 8192, 16384)
DATA_BUCKETS = (256, 512, 1024, 2048, 4096, 8192, 16384, 30720)
PROFILE_FIELDS = ("name", "phone", "email", "address", "about")
TAG = 16
HEADER = 1 + 12
WRAPPED_SIZE = 12 + 32 + TAG                    # 60


class CryptoError(ValueError):
    """A body or key copy that is malformed, not for this key, or tampered with."""


def ecdh_x(priv: bytes, pub: bytes) -> bytes:
    """x coordinate of priv · pub on secp256k1 (32 bytes)."""
    k = ec.derive_private_key(int.from_bytes(priv, "big"), ec.SECP256K1())
    try:
        point = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256K1(), pub)
    except ValueError as e:
        raise CryptoError("not a public key of the curve") from e
    return k.exchange(ec.ECDH(), point)


def hkdf(ikm: bytes, salt: bytes, info: bytes, length: int) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=length, salt=salt, info=info).derive(ikm)


def pair_keys(me: Key, other_pub: bytes, owner_pub: bytes, reader_pub: bytes, info: bytes) -> tuple[bytes, bytes]:
    """(lookup_key, wrap_key) of the owner–reader pair; `me` is either of the two."""
    k = hkdf(ecdh_x(me.priv, other_pub), owner_pub + reader_pub, info, 64)
    return k[:32], k[32:]


def _pad(content: bytes, buckets, overhead: int) -> bytes:
    inner = struct.pack(">I", len(content)) + content
    size = next((b for b in buckets if b >= overhead + len(inner)), None)
    if size is None:
        raise CryptoError(f"content is {len(content)} bytes; at most {buckets[-1] - overhead - 4}")
    return inner + bytes(size - overhead - len(inner))


def _unpad(plaintext: bytes) -> bytes:
    n = struct.unpack(">I", plaintext[:4])[0]
    content, padding = plaintext[4:4 + n], plaintext[4 + n:]
    if len(content) != n or any(padding):
        raise CryptoError("malformed plaintext")
    return content


def _seal(key: bytes, content: bytes, aad: bytes, buckets, nonce: bytes | None) -> bytes:
    nonce = nonce or os.urandom(12)
    plaintext = _pad(content, buckets, HEADER + TAG)
    return bytes([VERSION]) + nonce + AESGCM(key).encrypt(nonce, plaintext, aad)


def _open(key: bytes, body: bytes, aad: bytes, buckets) -> bytes:
    if len(body) not in buckets or body[0] != VERSION:
        raise CryptoError("not a version 1.1 body")
    try:
        return _unpad(AESGCM(key).decrypt(body[1:13], body[HEADER:], aad))
    except InvalidTag as e:
        raise CryptoError("cannot decrypt: wrong key, or tampered with") from e


def _wrap(wrap_key: bytes, key: bytes, aad: bytes, nonce: bytes | None) -> bytes:
    nonce = nonce or os.urandom(12)
    return nonce + AESGCM(wrap_key).encrypt(nonce, key, aad)


def _unwrap(wrap_key: bytes, wrapped: bytes, aad: bytes) -> bytes:
    if len(wrapped) != WRAPPED_SIZE:
        raise CryptoError("not a key copy")
    try:
        return AESGCM(wrap_key).decrypt(wrapped[:12], wrapped[12:], aad)
    except InvalidTag as e:
        raise CryptoError("cannot decrypt the key copy: not for this account, or tampered with") from e


def _json(d: dict) -> bytes:
    return json.dumps(d, separators=(",", ":"), sort_keys=True, ensure_ascii=False).encode("utf-8")


# Profile ---------------------------------------------------------------------------------------

def profile_key(owner: Key, epoch: int) -> bytes:
    return hkdf(owner.priv, owner.pub, PROFILE_INFO + b" key" + struct.pack(">I", epoch), 32)


def profile_lookup(lookup_key: bytes, epoch: int) -> bytes:
    return hmac.new(lookup_key, struct.pack(">I", epoch), hashlib.sha256).digest()[:16]


def profile_share(owner: Key, reader_pub: bytes, epoch: int, nonce: bytes | None = None) -> tuple[bytes, bytes]:
    """(lookup, wrapped): the row of profile_keys that gives `reader_pub` the level-1 key of `epoch`."""
    lk, wk = pair_keys(owner, reader_pub, owner.pub, reader_pub, PROFILE_INFO + b" share")
    lookup = profile_lookup(lk, epoch)
    return lookup, _wrap(wk, profile_key(owner, epoch), lookup, nonce)


def profile_reader_lookup(reader: Key, owner_pub: bytes, epoch: int) -> tuple[bytes, bytes]:
    """(lookup, wrap_key) for `reader`: the profile_keys row to look for, and its key."""
    lk, wk = pair_keys(reader, owner_pub, owner_pub, reader.pub, PROFILE_INFO + b" share")
    return profile_lookup(lk, epoch), wk


def seal_profile(owner: Key, owner_acc: int, epoch: int, fields: dict, nonce: bytes | None = None) -> bytes:
    """profile.body of level 1 (the contacts' fields)."""
    return _seal(profile_key(owner, epoch), _json(fields), PROFILE_INFO + struct.pack(">qI", owner_acc, epoch),
                 PROFILE_BUCKETS, nonce)


def open_profile(key: bytes, owner_acc: int, epoch: int, body: bytes) -> dict:
    return json.loads(_open(key, body, PROFILE_INFO + struct.pack(">qI", owner_acc, epoch), PROFILE_BUCKETS))


def read_profile(reader: Key, owner_pub: bytes, owner_acc: int, rows: dict[int, tuple[int, bytes]],
                 keys: dict[bytes, bytes]) -> dict:
    """What `reader` may see of a profile: level 0, and level 1 if it holds the key.
    `rows`: level → (epoch, body); `keys`: lookup → wrapped (profile_keys)."""
    out = {}
    if 0 in rows:
        out.update(json.loads(rows[0][1]))
    if 1 in rows:
        epoch, body = rows[1]
        lookup, wk = profile_reader_lookup(reader, owner_pub, epoch)
        if lookup in keys:
            key = _unwrap(wk, keys[lookup], lookup)
            out.update(open_profile(key, owner_acc, epoch, body))
    return out


def profile_sql(owner: Key, owner_acc: int, public: dict, contacts: dict, epoch: int,
                readers: list[bytes]) -> str:
    """The owner's `exec` payload that writes its whole profile: `public` for everyone, `contacts`
    for the accounts of `readers` (their keys), with key `epoch`. Rows of other epochs go: a
    reader left out of a new epoch cannot read what follows."""
    stmts = ["DELETE FROM profile_keys", "DELETE FROM profile"]
    if public:
        stmts.append(f"INSERT INTO profile (level, epoch, body) VALUES (0, 0, '\\x{_json(public).hex()}')")
    if contacts:
        stmts.append(f"INSERT INTO profile (level, epoch, body) VALUES (1, {int(epoch)}, "
                     f"'\\x{seal_profile(owner, owner_acc, epoch, contacts).hex()}')")
        rows = sorted(profile_share(owner, r, epoch) for r in readers)
        if rows:
            stmts.append("INSERT INTO profile_keys (lookup, epoch, wrapped) VALUES " + ", ".join(
                f"('\\x{lk.hex()}', {int(epoch)}, '\\x{w.hex()}')" for lk, w in rows))
    return "; ".join(stmts)


def profile_read_sql(owner_acc: int) -> str:
    """Read-only SQL: an account's profile rows and key copies (free read or query)."""
    s = f"schema_{int(owner_acc)}"
    return (f"SELECT 'p' AS t, level::bigint AS a, epoch, body FROM {s}.profile UNION ALL "
            f"SELECT 'k', NULL, epoch, lookup || wrapped FROM {s}.profile_keys")


# Data items ------------------------------------------------------------------------------------

KIND_DOC, KIND_LINK = "doc", "link"
# The largest document an item holds (its header and data together).
MAX_DOCUMENT = DATA_BUCKETS[-1] - HEADER - TAG - 4


@dataclass(frozen=True)
class Item:
    id: bytes
    version: int
    content: dict           # the header: {"kind": "doc" | "link", "title", "updated", "type", "name" or "url"}
    data: bytes = b""       # a doc's text (UTF-8, type text/plain), picture or file; nothing for a link

    @property
    def text(self) -> str:
        return self.data.decode("utf-8")


def new_item_id() -> bytes:
    return os.urandom(16)


def item_key(owner: Key, item_id: bytes, version: int) -> bytes:
    return hkdf(owner.priv, item_id, DATA_INFO + b" key" + struct.pack(">I", version), 32)


def _item_aad(owner_acc: int, item_id: bytes, version: int) -> bytes:
    return DATA_INFO + struct.pack(">q", owner_acc) + item_id + struct.pack(">I", version)


def seal_item(owner: Key, owner_acc: int, item_id: bytes, version: int, content: dict, data: bytes = b"",
              nonce: bytes | None = None) -> bytes:
    if len(item_id) != 16:
        raise CryptoError("an item id is 16 bytes")
    return _seal(item_key(owner, item_id, version), document.encode(content, data),
                 _item_aad(owner_acc, item_id, version), DATA_BUCKETS, nonce)


def open_item(key: bytes, owner_acc: int, item_id: bytes, version: int, body: bytes) -> Item:
    try:
        content, data = document.decode(_open(key, body, _item_aad(owner_acc, item_id, version), DATA_BUCKETS))
    except document.DocumentError as e:
        raise CryptoError(str(e)) from e
    return Item(item_id, version, content, data)


def _share_lookup(lookup_key: bytes, item_id: bytes, version: int) -> bytes:
    return hmac.new(lookup_key, item_id + struct.pack(">I", version), hashlib.sha256).digest()[:16]


def item_share(owner: Key, reader_pub: bytes, item_id: bytes, version: int,
               nonce: bytes | None = None) -> tuple[bytes, bytes]:
    """(lookup, wrapped): the item_shares row that gives `reader_pub` the key of this item version."""
    lk, wk = pair_keys(owner, reader_pub, owner.pub, reader_pub, DATA_INFO + b" share")
    lookup = _share_lookup(lk, item_id, version)
    vid = item_id + struct.pack(">I", version)
    return lookup, _wrap(wk, item_key(owner, item_id, version), lookup + vid, nonce)


def shared_with_me(reader: Key, owner_pub: bytes, owner_acc: int, items: list[tuple[bytes, int, bytes]],
                   shares: dict[bytes, bytes]) -> list[Item]:
    """The items of an owner that `reader` was given: `items` (id, version, body) and `shares`
    (lookup → wrapped) as items and item_shares hold them."""
    lk, wk = pair_keys(reader, owner_pub, owner_pub, reader.pub, DATA_INFO + b" share")
    out = []
    for item_id, version, body in items:
        lookup = _share_lookup(lk, item_id, version)
        if lookup not in shares:
            continue
        key = _unwrap(wk, shares[lookup], lookup + item_id + struct.pack(">I", version))
        out.append(open_item(key, owner_acc, item_id, version, body))
    return out


def item_put_sql(owner: Key, owner_acc: int, item_id: bytes, version: int, content: dict,
                 readers: list[bytes], old: list[tuple[int, list[bytes]]] = (), data: bytes = b"") -> str:
    """The owner's `exec` payload that stores an item version (header `content`, `data`) and
    shares it with `readers` (keys). `old`: earlier versions and their readers, whose rows go (a
    new version stops the old key)."""
    body = seal_item(owner, owner_acc, item_id, version, content, data)
    stmts = []
    gone = sorted(item_share(owner, r, item_id, v)[0] for v, rs in old for r in rs)
    if gone:
        stmts.append("DELETE FROM item_shares WHERE lookup IN (" + ", ".join(f"'\\x{g.hex()}'" for g in gone) + ")")
    stmts.append(f"INSERT INTO items (id, version, body) VALUES ('\\x{item_id.hex()}', {int(version)}, "
                 f"'\\x{body.hex()}') ON CONFLICT (id) DO UPDATE SET version = excluded.version, body = excluded.body")
    rows = sorted(item_share(owner, r, item_id, version) for r in readers)
    if rows:
        stmts.append("INSERT INTO item_shares (lookup, wrapped) VALUES " + ", ".join(
            f"('\\x{lk.hex()}', '\\x{w.hex()}')" for lk, w in rows) + " ON CONFLICT (lookup) DO NOTHING")
    return "; ".join(stmts)


def item_delete_sql(owner: Key, item_id: bytes, versions_readers: list[tuple[int, list[bytes]]]) -> str:
    gone = sorted(item_share(owner, r, item_id, v)[0] for v, rs in versions_readers for r in rs)
    stmts = [f"DELETE FROM items WHERE id = '\\x{item_id.hex()}'"]
    if gone:
        stmts.append("DELETE FROM item_shares WHERE lookup IN (" + ", ".join(f"'\\x{g.hex()}'" for g in gone) + ")")
    return "; ".join(stmts)


def items_read_sql(owner_acc: int) -> str:
    """Read-only SQL: an account's items and share rows (free read or query)."""
    s = f"schema_{int(owner_acc)}"
    return (f"SELECT 'i' AS t, id, version, body FROM {s}.items UNION ALL "
            f"SELECT 's', lookup, NULL, wrapped FROM {s}.item_shares")

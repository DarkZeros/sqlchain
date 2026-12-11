"""Messaging v1.1: requests, the encrypted message format of the inbox kit (docs/MESSAGING.md §2).

The inbox (apps/messaging/inbox.sql) is the way in for accounts that share no room yet: a contact
request (KIND_TEXT) or an invitation to a room (KIND_INVITE). Conversations happen in rooms
(rooms.py). The format is version 1's; the Android app implements the same and must reproduce
tests/vectors/messaging_v1.json.

A request body, as stored in the recipient's `inbox.body`:

    body      = version (0x01) || ephemeral_pub (33) || nonce (12) || ciphertext || tag (16)
    shared    = x coordinate of ECDH(ephemeral key, recipient_pub)                       (32)
    key       = HKDF-SHA256(ikm = shared, salt = ephemeral_pub || recipient_pub,
                            info = "SQLCHAIN/msg/v1", length = 32)
    aad       = version || ephemeral_pub || recipient_pub
    plaintext = sender_pub (33) || int8 sent_ms || kind (1) || uint16 length || content
                || zero padding, so that the body is exactly one of BUCKETS bytes long

Integers are big-endian. The chain already says which account sent a message (the inbox's
`sender` column); `sender_pub` inside lets the recipient check that the content was written by
that account and not copied from someone else's message.
"""

from __future__ import annotations

import os
import re
import struct
from dataclasses import dataclass

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from .keys import Key, sha256, verify
from .tx import Tx

VERSION = 1
INFO = b"SQLCHAIN/msg/v1"
KIND_TEXT = 1                                   # a contact request: UTF-8 text
KIND_INVITE = 2                                 # int8 owner || int8 room || UTF-8 text: to a chat
KIND_INVITE_DOC = 3                             # the same, to a document (a room of kind doc)
BUCKETS = (256, 512, 1024, 2048, 4096)          # body sizes; 4096 is the kit's default limit
HEADER = 1 + 33 + 12                            # version, ephemeral_pub, nonce
TAG = 16
INNER = 33 + 8 + 1 + 2                          # sender_pub, sent_ms, kind, length
MAX_CONTENT = BUCKETS[-1] - HEADER - TAG - INNER  # 3990 bytes


class MessageError(ValueError):
    """A body that is malformed, not for this key, or tampered with."""


@dataclass(frozen=True)
class Message:
    sender_pub: bytes
    sent_ms: int
    kind: int
    content: bytes

    @property
    def text(self) -> str:
        return self.content.decode("utf-8")


def invite_content(owner: int, room: int, note: str = "") -> bytes:
    """The content of a KIND_INVITE or KIND_INVITE_DOC request: room (owner, room), and a note."""
    return struct.pack(">qq", owner, room) + note.encode("utf-8")


def parse_invite(content: bytes) -> tuple[int, int, str]:
    if len(content) < 16:
        raise MessageError("not an invitation")
    owner, room = struct.unpack(">qq", content[:16])
    return owner, room, content[16:].decode("utf-8")


def _shared_key(priv: bytes, pub: bytes, ephemeral_pub: bytes, recipient_pub: bytes) -> bytes:
    k = ec.derive_private_key(int.from_bytes(priv, "big"), ec.SECP256K1())
    point = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256K1(), pub)
    shared = k.exchange(ec.ECDH(), point)
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=ephemeral_pub + recipient_pub,
                info=INFO).derive(shared)


def seal(sender: Key, recipient_pub: bytes, content: bytes | str, sent_ms: int, kind: int = KIND_TEXT,
         ephemeral: Key | None = None, nonce: bytes | None = None) -> bytes:
    """Encrypt a message to `recipient_pub`. `ephemeral` and `nonce` are only for test vectors:
    normally both are fresh random values."""
    if isinstance(content, str):
        content = content.encode("utf-8")
    if len(content) > MAX_CONTENT:
        raise MessageError(f"content is {len(content)} bytes; at most {MAX_CONTENT}")
    ephemeral = ephemeral or Key.random()
    nonce = nonce or os.urandom(12)
    if len(nonce) != 12 or len(recipient_pub) != 33:
        raise MessageError("nonce must be 12 bytes and recipient_pub 33")
    eph_pub = ephemeral.pub
    inner = sender.pub + struct.pack(">qBH", sent_ms, kind, len(content)) + content
    size = next(b for b in BUCKETS if b >= HEADER + TAG + len(inner))
    plaintext = inner + bytes(size - HEADER - TAG - len(inner))
    header = bytes([VERSION]) + eph_pub + nonce
    key = _shared_key(ephemeral.priv, recipient_pub, eph_pub, recipient_pub)
    return header + AESGCM(key).encrypt(nonce, plaintext, bytes([VERSION]) + eph_pub + recipient_pub)


def open_message(recipient: Key, body: bytes) -> Message:
    """Decrypt a body sent to `recipient`. Raises MessageError if it is not a valid message for
    this key. The caller must still check `sender_pub` against the sending account's key."""
    if len(body) not in BUCKETS or body[0] != VERSION:
        raise MessageError("not a version 1 message")
    eph_pub, nonce = body[1:34], body[34:46]
    try:
        key = _shared_key(recipient.priv, eph_pub, eph_pub, recipient.pub)
        plaintext = AESGCM(key).decrypt(nonce, body[HEADER:], bytes([VERSION]) + eph_pub + recipient.pub)
    except (InvalidTag, ValueError) as e:
        raise MessageError("cannot decrypt: not for this key, or tampered with") from e
    sender_pub = plaintext[:33]
    sent_ms, kind, n = struct.unpack(">qBH", plaintext[33:INNER])
    content, padding = plaintext[INNER:INNER + n], plaintext[INNER + n:]
    if len(content) != n or any(padding):
        raise MessageError("malformed plaintext")
    return Message(sender_pub, sent_ms, kind, content)


# The kit's SQL, as a client sends it ----------------------------------------------------------

def install_sql() -> str:
    """The `exec` payload that creates an inbox in the sender's own schema."""
    from pathlib import Path
    return (Path(__file__).resolve().parent.parent / "apps" / "messaging" / "inbox.sql").read_text()


def send_sql(recipient_acc_id: int, body: bytes) -> str:
    """The `exec` payload that delivers a body to an account's inbox."""
    return f"SELECT schema_{int(recipient_acc_id)}.send('\\x{body.hex()}'::bytea)"


SEND_SQL = re.compile(r"SELECT schema_([1-9][0-9]{0,18})\.send\('\\x((?:[0-9a-f]{2})+)'::bytea\)")


def parse_send_sql(payload: str) -> tuple[int, bytes] | None:
    """(recipient account id, body) of a payload exactly as send_sql() writes it, else None:
    only such a transaction is sure to do nothing but deliver that body."""
    m = SEND_SQL.fullmatch(payload)
    return (int(m.group(1)), bytes.fromhex(m.group(2))) if m else None


def fetch_sql(after_id: int = 0, limit: int = 100) -> str:
    """The `query` payload with which an inbox owner reads new messages."""
    return (f"SELECT i.id, i.sender, l.pub, i.height, i.sent_at, i.body FROM inbox i "
            f"LEFT JOIN sqlchain.ledger l ON l.id = i.sender "
            f"WHERE i.id > {int(after_id)} ORDER BY i.id LIMIT {int(limit)}")


def delete_sql(up_to_id: int) -> str:
    """The `exec` payload with which an inbox owner deletes what it has read (stops the rent)."""
    return f"DELETE FROM inbox WHERE id <= {int(up_to_id)}"


def info_sql(acc_id: int) -> str:
    """Read-only SQL (free read or query): does account acc_id have an inbox, and is it open."""
    return f"SELECT * FROM schema_{int(acc_id)}.inbox_info()"


# Messages before their block (docs/MESSAGING.md §3) --------------------------------------------

@dataclass(frozen=True)
class Pooled:
    """A message to this account that waits in the pool for its block."""
    tx_hash: str
    sender: int                 # account id that signed the transaction
    sender_pub: bytes
    body: bytes                 # the inbox row's body, once a block includes it
    message: Message


def pooled_messages(recipient: Key, acc_id: int, chain_id: bytes, entries: list[dict]) -> list[Pooled]:
    """Messages to account `acc_id` (key `recipient`) among pool entries, as GET
    /mempool?full=true&kind=exec&contains=schema_<acc_id>.send( returns them. Kept: those a
    block would take now (`ready`), whose payload is exactly send_sql()'s, whose transaction is
    signed by the sender's key, and whose content that key wrote (check 3 of §2). The others come
    with their block, through the inbox."""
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
        sent = parse_send_sql(tx.payload)
        if (sent is None or sent[0] != acc_id or tx.kind != "exec" or tx.acc_id != e.get("acc_id")
                or sha256(msg).hex() != e.get("tx_hash") or not tx.signature or not verify(pub, msg, tx.signature)):
            continue
        try:
            m = open_message(recipient, sent[1])
        except MessageError:
            continue
        if m.sender_pub == pub:
            out.append(Pooled(e["tx_hash"], tx.acc_id, pub, sent[1], m))
    return out

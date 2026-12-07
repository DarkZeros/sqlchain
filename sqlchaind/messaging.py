"""Messaging, version 1 (T71): the encrypted message format and the inbox kit's SQL.

This is the reference implementation of docs/MESSAGING.md. The Android app implements the same
format and must reproduce tests/vectors/messaging_v1.json.

A message body, as stored in the recipient's `inbox.body`:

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
import struct
from dataclasses import dataclass

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from .keys import Key

VERSION = 1
INFO = b"SQLCHAIN/msg/v1"
KIND_TEXT = 1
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

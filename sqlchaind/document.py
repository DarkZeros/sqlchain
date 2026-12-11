"""Messaging v1.1: documents (docs/MESSAGING.md §5), the reference implementation.

A document is text, a picture or any file: one format for what a data item of kind "doc" holds
(sharing.py) and for each version of a document several accounts edit (a room post of kind 2,
rooms.py):

    document = uint16 n || header (n bytes: UTF-8 JSON object, keys sorted, no spaces) || data

The header says what the data is: "type", its MIME type, and "name", a file name, when it has
one. Text is "text/plain", in UTF-8: a note is a document of text. A data item's header also
holds the item's own fields ("kind", "title", "updated"); a link item is a header with "url" and
no data. Everything fits one row: a document is at most a body's 30 KiB, less its overhead.
"""

from __future__ import annotations

import json
import struct

TEXT = "text/plain"


class DocumentError(ValueError):
    """Bytes that are not a document."""


def canonical(header: dict) -> bytes:
    """The header's bytes: keys sorted, no spaces, UTF-8 (sharing._json, Kotlin canonicalJson)."""
    return json.dumps(header, separators=(",", ":"), sort_keys=True, ensure_ascii=False).encode("utf-8")


def encode(header: dict, data: bytes = b"") -> bytes:
    h = canonical(header)
    if len(h) > 0xFFFF:
        raise DocumentError("the header is over 65535 bytes")
    return struct.pack(">H", len(h)) + h + bytes(data)


def decode(doc: bytes) -> tuple[dict, bytes]:
    """(header, data) of a document."""
    if len(doc) < 2:
        raise DocumentError("not a document")
    n = struct.unpack(">H", doc[:2])[0]
    if 2 + n > len(doc):
        raise DocumentError("not a document: the header is cut")
    try:
        header = json.loads(doc[2:2 + n].decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as e:
        raise DocumentError("not a document: the header is not JSON") from e
    if not isinstance(header, dict):
        raise DocumentError("not a document: the header is not a JSON object")
    return header, doc[2 + n:]


def text(t: str, **header) -> bytes:
    """A document of text (what a note is)."""
    return encode({"type": TEXT, **header}, t.encode("utf-8"))

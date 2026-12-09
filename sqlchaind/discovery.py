"""Peer discovery in the manner of Kademlia (docs/NETWORK.md §6): node ids, distances, buckets,
and the signed hello that proves which key a peer's URL answers for.

- A node's id is sha256(node_pub). The distance between two ids is their XOR, read as a number.
- A node keeps the peers it knows in 256 buckets, by distance: bucket i holds the peers whose
  distance from it is in [2^i, 2^(i+1)). Bucket 255 is the farthest half of all ids, bucket 254
  the next quarter, and so on, so a node knows many peers near it and a few far away.
- Each bucket uses at most K peers: those it has known alive the longest. A flood of new ids
  cannot push out peers that have been up for a while.
- A lookup for an id asks the closest peers known for theirs (GET /p2p/nodes?target=), and those
  it learns of, until no closer ones appear. Looking up random ids finds the rest of the network.
- Before a peer goes into a bucket it is greeted (POST /p2p/hello): it signs a fresh challenge
  with its node key, so its id is its own, and the hello carries the sender's own URL (or its
  port, from which the receiver forms the URL at the address it sees), so peers learn of each
  other in both directions.
"""

from __future__ import annotations

import ipaddress
import re

from .keys import sha256, verify

K = 8                     # peers used per bucket
ALPHA = 3                 # peers asked at once in a lookup
HELLO_MAGIC = b"SQLCHAIN/hello/v1"
URL_RE = re.compile(r"^https?://[A-Za-z0-9.\-\[\]:]+(:\d+)?(/[\w\-./]*)?$")


def node_id(pub: bytes) -> bytes:
    return sha256(pub)


def distance(a: bytes, b: bytes) -> int:
    return int.from_bytes(a, "big") ^ int.from_bytes(b, "big")


def bucket(mine: bytes, other: bytes) -> int:
    """The bucket of `other` in the table of `mine`: 0 (nearest) to 255; -1 for the same id."""
    return distance(mine, other).bit_length() - 1


def hello_message(chain_id: bytes, challenge: bytes) -> bytes:
    """What a node signs to answer a hello: it holds the key of node_pub, on this chain, now."""
    return HELLO_MAGIC + chain_id + challenge


def check_hello(answer: dict, chain_id: bytes, challenge: bytes) -> bytes:
    """The node_pub a hello answer proves, or ValueError."""
    if not isinstance(answer, dict):
        raise ValueError("not a hello answer")
    if answer.get("chain_id") != chain_id.hex():
        raise ValueError("another chain")
    try:
        pub = bytes.fromhex(answer["node_pub"])
        sig = bytes.fromhex(answer["sig"])
    except (KeyError, TypeError, ValueError):
        raise ValueError("unsigned hello (a node without a key)") from None
    if len(pub) != 33 or len(sig) != 64 or not verify(pub, hello_message(chain_id, challenge), sig):
        raise ValueError("bad hello signature")
    return pub


def valid_url(url) -> bool:
    return isinstance(url, str) and len(url) <= 200 and bool(URL_RE.match(url))


def url_at(ip: str, port: int) -> str:
    """http://ip:port, with brackets for IPv6."""
    try:
        addr = ipaddress.ip_address(ip)
    except ValueError:
        return f"http://{ip}:{port}"
    if isinstance(addr, ipaddress.IPv6Address):
        if addr.ipv4_mapped:
            return f"http://{addr.ipv4_mapped}:{port}"
        return f"http://[{addr.compressed}]:{port}"
    return f"http://{addr}:{port}"

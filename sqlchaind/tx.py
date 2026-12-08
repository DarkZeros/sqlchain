"""Canonical transaction encoding. Must match sqlchain.tx_message() in db/20_core.sql byte for byte.

    message = "SQLCHAIN/tx/v1" || chain_id (32) || kind (1: exec 1, query 2, transfer 3)
              || acc_id || nonce || fee || ref_height        (8 bytes each, signed big-endian)
              || fee_to (33) || to_pub (33) || amount (8) || sha256(payload as UTF-8)
    signature = ECDSA secp256k1 over sha256(message), 64 bytes r || s
    tx_hash   = sha256(message)
"""

from __future__ import annotations

import struct
from dataclasses import dataclass, field

from .keys import Key, sha256

MAGIC = b"SQLCHAIN/tx/v1"
KINDS = {"exec": 1, "query": 2, "transfer": 3}
ZERO_PUB = bytes(33)


def i64(v: int) -> bytes:
    return struct.pack(">q", v)


def unhex(v: str | bytes | None) -> bytes | None:
    if v is None or isinstance(v, bytes):
        return v
    v = v.removeprefix("0x").removeprefix("\\x")
    return bytes.fromhex(v) if v else None


@dataclass
class Tx:
    kind: str
    acc_id: int
    nonce: int
    fee: int
    payload: str = ""
    ref_height: int = 0
    fee_to: bytes = ZERO_PUB
    to_pub: bytes = ZERO_PUB
    amount: int = 0
    signature: bytes | None = field(default=None, repr=False)

    def message(self, chain_id: bytes) -> bytes:
        if self.kind not in KINDS:
            raise ValueError(f"unknown kind {self.kind!r}")
        if len(chain_id) != 32 or len(self.fee_to) != 33 or len(self.to_pub) != 33:
            raise ValueError("chain_id must be 32 bytes, fee_to and to_pub 33 bytes")
        return (MAGIC + chain_id + bytes([KINDS[self.kind]])
                + i64(self.acc_id) + i64(self.nonce) + i64(self.fee) + i64(self.ref_height)
                + self.fee_to + self.to_pub + i64(self.amount)
                + sha256(self.payload.encode("utf-8")))

    def tx_hash(self, chain_id: bytes) -> bytes:
        return sha256(self.message(chain_id))

    def sign(self, key: Key, chain_id: bytes) -> "Tx":
        self.signature = key.sign(self.message(chain_id))
        return self

    def to_json(self) -> dict:
        d = {"kind": self.kind, "acc_id": self.acc_id, "nonce": self.nonce, "fee": self.fee,
             "ref_height": self.ref_height, "payload": self.payload}
        if self.fee_to != ZERO_PUB:
            d["fee_to"] = self.fee_to.hex()
        if self.to_pub != ZERO_PUB:
            d["to_pub"] = self.to_pub.hex()
        if self.amount:
            d["amount"] = self.amount
        if self.signature is not None:
            d["signature"] = self.signature.hex()
        return d

    @classmethod
    def from_json(cls, d: dict) -> "Tx":
        return cls(kind=d["kind"], acc_id=int(d["acc_id"]), nonce=int(d["nonce"]), fee=int(d["fee"]),
                   payload=d.get("payload") or "", ref_height=int(d.get("ref_height") or 0),
                   fee_to=unhex(d.get("fee_to")) or ZERO_PUB, to_pub=unhex(d.get("to_pub")) or ZERO_PUB,
                   amount=int(d.get("amount") or 0), signature=unhex(d.get("signature")))


def entry_hash(seq: int, ts: int, tx_hash: bytes, ok: bool, fee_acc: int | None) -> bytes:
    """Hash of one log entry, as sqlchain.entry_hash() computes it."""
    return sha256(b"SQLCHAIN/entry/v1" + i64(seq) + i64(ts) + tx_hash + bytes([1 if ok else 0])
                  + i64(fee_acc or 0))


def tx_root(entry_hashes: list[bytes]) -> bytes:
    """The block's running hash over its entries, starting from 32 zero bytes."""
    root = bytes(32)
    for h in entry_hashes:
        root = sha256(root + h)
    return root


def block_hash(height: int, prev_hash: bytes, tx_root_: bytes, ledger_hash: bytes, ts: int,
               difficulty: int, server_pub: bytes, miner_pub: bytes) -> bytes:
    """Header hash, as sqlchain.block_hash() computes it (v3: the state hash, the server that built
    the block and the miner are part of it; the difficulty is the expected number of hashes)."""
    return sha256(b"SQLCHAIN/block/v3" + i64(height) + prev_hash + tx_root_ + ledger_hash + i64(ts)
                  + i64(difficulty) + server_pub + miner_pub)


def header_hash(h: dict) -> bytes:
    """block_hash() of a header as JSON (block_json)."""
    return block_hash(h["height"], bytes.fromhex(h["prev_hash"]), bytes.fromhex(h["tx_root"]),
                      bytes.fromhex(h["ledger_hash"]), h["ts"], h["difficulty"],
                      bytes.fromhex(h["server_pub"]), bytes.fromhex(h["miner_pub"]))


def seal_message(block_hash_: bytes) -> bytes:
    """What the server that built a block signs, as sqlchain.seal_message() builds it."""
    return b"SQLCHAIN/seal/v2" + block_hash_


def pow_hash(block_hash_: bytes, nonce: int) -> bytes:
    """Proof of work, and the block's id, as sqlchain.pow_hash() computes it."""
    return sha256(block_hash_ + i64(nonce))


def block_work(difficulty: int) -> int:
    """What a block adds to its chain's work (fork choice: the most work wins): the expected
    number of hashes, which is the difficulty."""
    return difficulty


def pow_target(difficulty: int) -> int:
    """A proof of work is valid if pow_hash, as a 256-bit big-endian number, is below this:
    2^256 / difficulty, rounded up (so that h < target exactly when h × difficulty < 2^256)."""
    return -(-(1 << 256) // difficulty)


def meets_difficulty(pw: bytes, difficulty: int) -> bool:
    """As sqlchain.meets_difficulty(): on average `difficulty` hashes find one."""
    return difficulty >= 1 and len(pw) == 32 and int.from_bytes(pw, "big") * difficulty < 1 << 256

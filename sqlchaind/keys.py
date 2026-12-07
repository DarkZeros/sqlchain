"""secp256k1 keys: BIP39 mnemonics, compressed public keys, signatures as PostgreSQL checks them."""

from __future__ import annotations

import hashlib
import os
from dataclasses import dataclass

from eth_account import Account
from eth_keys import keys

Account.enable_unaudited_hdwallet_features()

DEFAULT_MNEMONIC = "remember always you liberty human group will win over abuse govern virus"
# Ethereum's path; whether SQLChain keeps it is decision D6 (TASKS.md).
DERIVATION_PATH = "m/44'/60'/0'/0/{index}"


def sha256(data: bytes) -> bytes:
    return hashlib.sha256(data).digest()


@dataclass(frozen=True)
class Key:
    """A private key. `pub` is the 33-byte compressed public key used as the address."""

    priv: bytes

    @classmethod
    def from_mnemonic(cls, mnemonic: str = DEFAULT_MNEMONIC, index: int = 0) -> "Key":
        acct = Account.from_mnemonic(mnemonic, account_path=DERIVATION_PATH.format(index=index))
        return cls(bytes(acct.key))

    @classmethod
    def from_hex(cls, hex_priv: str) -> "Key":
        return cls(bytes.fromhex(hex_priv.lower().removeprefix("0x")))

    @classmethod
    def random(cls) -> "Key":
        return cls(os.urandom(32))

    @property
    def pub(self) -> bytes:
        return keys.PrivateKey(self.priv).public_key.to_compressed_bytes()

    def sign(self, message: bytes) -> bytes:
        """ECDSA over sha256(message), as 64 bytes r || s (what pg_ecdsa_verify expects)."""
        sig = keys.PrivateKey(self.priv).sign_msg_hash(sha256(message))
        return sig.r.to_bytes(32, "big") + sig.s.to_bytes(32, "big")


def verify(pub: bytes, message: bytes, signature: bytes) -> bool:
    try:
        pk = keys.PublicKey.from_compressed_bytes(pub)
        r = int.from_bytes(signature[:32], "big")
        s = int.from_bytes(signature[32:], "big")
        return keys.Signature(vrs=(0, r, s)).verify_msg_hash(sha256(message), pk) or \
            keys.Signature(vrs=(1, r, s)).verify_msg_hash(sha256(message), pk)
    except Exception:
        return False

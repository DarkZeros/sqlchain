"""secp256k1 keys: BIP39 mnemonics, compressed public keys, signatures as PostgreSQL checks them."""

from __future__ import annotations

import hashlib
import hmac
import os
from dataclasses import dataclass

from eth_keys import keys

DEFAULT_MNEMONIC = "remember always you liberty human group will win over abuse govern virus"
# Ethereum's path; whether SQLChain keeps it is decision D6 (TASKS.md).
DERIVATION_PATH = "m/44'/60'/0'/0/{index}"

_N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141   # the order of secp256k1
_HARDENED = 0x80000000


def sha256(data: bytes) -> bytes:
    return hashlib.sha256(data).digest()


def mnemonic_seed(mnemonic: str, passphrase: str = "") -> bytes:
    """The BIP39 seed of a mnemonic, after checking its words and checksum. Words may be
    abbreviated to their first four letters, as BIP39 allows."""
    from mnemonic import Mnemonic        # here: only key derivation needs it
    lang = Mnemonic.detect_language(mnemonic)
    words = Mnemonic(lang).expand(mnemonic)
    if not Mnemonic(lang).check(words):
        raise ValueError(f"not a valid BIP39 mnemonic: {words!r}")
    return Mnemonic.to_seed(words, passphrase)


def derive(seed: bytes, path: str) -> bytes:
    """BIP32: the private key at `path` (e.g. m/44'/60'/0'/0/1) below the master key of `seed`."""
    i = hmac.digest(b"Bitcoin seed", seed, "sha512")
    k, chain = int.from_bytes(i[:32], "big"), i[32:]
    if not 0 < k < _N:
        raise ValueError("this seed has no master key (odds about 1 in 2^127)")
    parts = path.split("/")
    if parts[0] != "m":
        raise ValueError(f"a derivation path starts with m/: {path!r}")
    for part in parts[1:]:
        index = int(part.rstrip("'hH"))
        if not 0 <= index < _HARDENED:
            raise ValueError(f"index out of range in {path!r}")
        if part[-1] in "'hH":
            index += _HARDENED
        if index >= _HARDENED:
            data = b"\0" + k.to_bytes(32, "big")
        else:
            data = keys.PrivateKey(k.to_bytes(32, "big")).public_key.to_compressed_bytes()
        i = hmac.digest(chain, data + index.to_bytes(4, "big"), "sha512")
        tweak = int.from_bytes(i[:32], "big")
        k, chain = (tweak + k) % _N, i[32:]
        if tweak >= _N or k == 0:     # BIP32: such an index has no key (odds about 1 in 2^127)
            raise ValueError(f"{path!r} has no key: use the next index")
    return k.to_bytes(32, "big")


@dataclass(frozen=True)
class Key:
    """A private key. `pub` is the 33-byte compressed public key used as the address."""

    priv: bytes

    @classmethod
    def from_mnemonic(cls, mnemonic: str = DEFAULT_MNEMONIC, index: int = 0) -> "Key":
        return cls(derive(mnemonic_seed(mnemonic), DERIVATION_PATH.format(index=index)))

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
        """ECDSA over sha256(message), as 64 bytes r || s (what sqlchain.verify_signature checks)."""
        sig = keys.PrivateKey(self.priv).sign_msg_hash(sha256(message))
        return sig.r.to_bytes(32, "big") + sig.s.to_bytes(32, "big")


_P = 2**256 - 2**32 - 977      # the field of secp256k1: y^2 = x^3 + 7 (mod _P)


def valid_pub(pub: bytes) -> bool:
    """Whether `pub` is a compressed secp256k1 public key: 02 or 03, then the x of a point on
    the curve (eth_keys does not check that x is on it)."""
    if not isinstance(pub, (bytes, bytearray)) or len(pub) != 33 or pub[0] not in (2, 3):
        return False
    x = int.from_bytes(pub[1:], "big")
    if x >= _P:
        return False
    rhs = (pow(x, 3, _P) + 7) % _P
    return pow(rhs, (_P - 1) // 2, _P) in (0, 1)     # Euler's criterion: rhs has a square root


def verify(pub: bytes, message: bytes, signature: bytes) -> bool:
    try:
        pk = keys.PublicKey.from_compressed_bytes(pub)
        r = int.from_bytes(signature[:32], "big")
        s = int.from_bytes(signature[32:], "big")
        return keys.Signature(vrs=(0, r, s)).verify_msg_hash(sha256(message), pk) or \
            keys.Signature(vrs=(1, r, s)).verify_msg_hash(sha256(message), pk)
    except Exception:
        return False

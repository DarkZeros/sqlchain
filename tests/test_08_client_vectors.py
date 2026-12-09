"""Vectors for other client implementations (the Android app): key derivation and signed
transactions, from the Python reference (sqlchaind/keys.py, sqlchaind/tx.py).

`python tests/test_08_client_vectors.py` rewrites tests/vectors/client_v1.json; the tests check
that it is current and that its signatures verify."""

import json

from mnemonic import Mnemonic

import pytest

from conftest import ALICE, BOB, ROOT
from sqlchaind.keys import DEFAULT_MNEMONIC, DERIVATION_PATH, Key, derive, sha256, verify
from sqlchaind.tx import Tx

VECTORS = ROOT / "tests" / "vectors" / "client_v1.json"
CHAIN_ID = sha256(b"SQLCHAIN test vectors chain")


def make_vectors() -> dict:
    mnemonics = []
    for entropy in (bytes(16), bytes(range(16)), sha256(b"SQLCHAIN mnemonic vector")[:16]):
        mnemonics.append({"entropy": entropy.hex(), "mnemonic": Mnemonic("english").to_mnemonic(entropy)})
    keys = []
    for words in (DEFAULT_MNEMONIC, mnemonics[2]["mnemonic"]):
        for index in (0, 1, 6):
            k = Key.from_mnemonic(words, index)
            keys.append({"mnemonic": words, "index": index, "path": DERIVATION_PATH.format(index=index),
                         "priv": k.priv.hex(), "pub": k.pub.hex()})
    signer = Key.from_mnemonic(index=1)
    txs = [Tx("exec", 2, 7, 1036, "CREATE TABLE notes(body text)"),
           Tx("query", 2, 123456789, 140, "SELECT * FROM notes", ref_height=42, fee_to=ALICE.pub),
           Tx("transfer", 2, 8, 100, to_pub=BOB.pub, amount=5_000_000),
           Tx("exec", 2, 9, 1100, "SELECT schema_1.send('\\x0102'::bytea) -- ¡ünïcödé!")]
    out = []
    for t in txs:
        t.sign(signer, CHAIN_ID)
        out.append({"tx": t.to_json(), "message": t.message(CHAIN_ID).hex(),
                    "tx_hash": t.tx_hash(CHAIN_ID).hex()})
    return {"format": "SQLCHAIN client vectors v1", "chain_id": CHAIN_ID.hex(),
            "signer_priv": signer.priv.hex(), "signer_pub": signer.pub.hex(),
            "mnemonics": mnemonics, "keys": keys, "transactions": out}


def test_vectors_file_is_current():
    assert json.loads(VECTORS.read_text(encoding="utf-8")) == make_vectors()


def test_bip32_vector_1():
    """sqlchaind/keys.py derives BIP32 keys itself (it used eth_account, which took most of a
    second to import at every start of a daemon, miner or wallet): BIP32's own test vector 1."""
    seed = bytes.fromhex("000102030405060708090a0b0c0d0e0f")
    assert derive(seed, "m").hex() == "e8f32e723decf4051aefac8e2c93c9c5b214313817cdb01a1494b917c8436b35"
    for path, priv in [
            ("m/0'", "edb2e14f9ee77d26dd93b4ecede8d16ed408ce149b6cd80b0715a2d911a0afea"),
            ("m/0'/1", "3c6cb8d0f6a264c91ea8b5030fadaa8e538b020f0a387421a12de9319dc93368"),
            ("m/0'/1/2'", "cbce0d719ecf7431d88e6a89fa1483e02e35092af60c042b1df2ff59fa424dca"),
            ("m/0'/1/2'/2", "0f479245fb19a38a1954c5c7c0ebab2f9bdfd96a17563ef28a6a4b1a2a764ef4"),
            ("m/0'/1/2'/2/1000000000", "471b76e389e528d6de6d816857e012c5455051cad6660850e58372a6c3e6e7c8")]:
        assert derive(seed, path).hex() == priv, path
    for bad in ["0/1", "m/2147483648", "m/-1", "m/x"]:
        with pytest.raises(ValueError):
            derive(seed, bad)


def test_mnemonics_are_checked():
    """A mnemonic's words and checksum are checked; words may be cut to four letters (BIP39)."""
    short = " ".join(w[:4] for w in DEFAULT_MNEMONIC.split())
    assert Key.from_mnemonic(short, 3) == Key.from_mnemonic(DEFAULT_MNEMONIC, 3)
    with pytest.raises(ValueError, match="not a valid BIP39 mnemonic"):
        Key.from_mnemonic(DEFAULT_MNEMONIC.replace("virus", "abuse"))


def test_signatures_verify():
    v = make_vectors()
    pub = bytes.fromhex(v["signer_pub"])
    for t in v["transactions"]:
        assert verify(pub, bytes.fromhex(t["message"]), bytes.fromhex(t["tx"]["signature"]))
        assert sha256(bytes.fromhex(t["message"])).hex() == t["tx_hash"]


if __name__ == "__main__":
    VECTORS.parent.mkdir(exist_ok=True)
    VECTORS.write_text(json.dumps(make_vectors(), indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {VECTORS}")

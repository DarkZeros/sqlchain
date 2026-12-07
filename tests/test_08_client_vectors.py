"""Vectors for other client implementations (the Android app): key derivation and signed
transactions, from the Python reference (sqlchaind/keys.py, sqlchaind/tx.py).

`python tests/test_08_client_vectors.py` rewrites tests/vectors/client_v1.json; the tests check
that it is current and that its signatures verify."""

import json

from mnemonic import Mnemonic

from conftest import ALICE, BOB, ROOT
from sqlchaind.keys import DEFAULT_MNEMONIC, DERIVATION_PATH, Key, sha256, verify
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

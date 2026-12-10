"""T71: the encrypted message format (sqlchaind/messaging.py, docs/MESSAGING.md), its test
vectors, and a message sent end to end through the inbox kit."""

import hashlib
import json

import pytest

from conftest import ALICE, BOB, CAROL, ROOT, Wallet, genesis
from sqlchaind import messaging as m
from sqlchaind.keys import Key

VECTORS = ROOT / "tests" / "vectors" / "messaging_v1.json"


def derived(label: str, n: int) -> bytes:
    return hashlib.sha256(label.encode()).digest()[:n]


def make_vectors() -> dict:
    """The vectors, from fixed inputs. `python tests/test_07_message_crypto.py` rewrites the file."""
    cases = [("short text", "hello"), ("empty", ""), ("unicode", "¡hola! 👋 ünïcödé"),
             ("second bucket", "a" * 300), ("largest", "z" * m.MAX_CONTENT)]
    out = []
    for i, (name, text) in enumerate(cases):
        eph = Key(derived(f"SQLCHAIN/msg/v1 vector {i} ephemeral", 32))
        nonce = derived(f"SQLCHAIN/msg/v1 vector {i} nonce", 12)
        sent_ms = 1_796_601_600_000 + i
        body = m.seal(BOB, ALICE.pub, text, sent_ms, ephemeral=eph, nonce=nonce)
        out.append({"name": name, "sender_priv": BOB.priv.hex(), "sender_pub": BOB.pub.hex(),
                    "recipient_priv": ALICE.priv.hex(), "recipient_pub": ALICE.pub.hex(),
                    "ephemeral_priv": eph.priv.hex(), "nonce": nonce.hex(), "sent_ms": sent_ms,
                    "kind": m.KIND_TEXT, "content_hex": text.encode().hex(), "body_hex": body.hex()})
    return {"format": "SQLCHAIN/msg/v1", "spec": "docs/MESSAGING.md", "vectors": out}


def load_vectors() -> list:
    return json.loads(VECTORS.read_text(encoding="utf-8"))["vectors"] if VECTORS.exists() else []


def test_vectors_file_is_current():
    assert json.loads(VECTORS.read_text(encoding="utf-8")) == make_vectors()


@pytest.mark.parametrize("v", load_vectors(), ids=lambda v: v["name"])
def test_vector(v):
    sender, recipient = Key.from_hex(v["sender_priv"]), Key.from_hex(v["recipient_priv"])
    body = bytes.fromhex(v["body_hex"])
    assert m.seal(sender, recipient.pub, bytes.fromhex(v["content_hex"]), v["sent_ms"], v["kind"],
                  ephemeral=Key.from_hex(v["ephemeral_priv"]), nonce=bytes.fromhex(v["nonce"])) == body
    msg = m.open_message(recipient, body)
    assert (msg.sender_pub.hex(), msg.sent_ms, msg.kind, msg.content.hex()) == \
        (v["sender_pub"], v["sent_ms"], v["kind"], v["content_hex"])
    assert len(body) in m.BUCKETS


def test_sizes_are_padded_to_buckets():
    overhead = m.HEADER + m.TAG + m.INNER                              # 106 bytes
    sizes = {len(m.seal(BOB, ALICE.pub, "x" * n, 0)) for n in (0, 1, 100, 256 - overhead)}
    assert sizes == {256}
    assert len(m.seal(BOB, ALICE.pub, "x" * (256 - overhead + 1), 0)) == 512
    assert len(m.seal(BOB, ALICE.pub, "x" * m.MAX_CONTENT, 0)) == 4096
    with pytest.raises(m.MessageError):
        m.seal(BOB, ALICE.pub, "x" * (m.MAX_CONTENT + 1), 0)
    # Fresh randomness: the same message never gives the same body twice.
    assert m.seal(BOB, ALICE.pub, "same", 1) != m.seal(BOB, ALICE.pub, "same", 1)


def test_only_the_recipient_can_read_it():
    body = m.seal(BOB, ALICE.pub, "for alice", 5)
    assert m.open_message(ALICE, body).text == "for alice"
    with pytest.raises(m.MessageError):
        m.open_message(CAROL, body)


@pytest.mark.parametrize("pos", [0, 1, 34, 46, 100, -1])
def test_tampering_is_detected(pos):
    body = bytearray(m.seal(BOB, ALICE.pub, "pay 5", 5))
    body[pos] ^= 1
    with pytest.raises(m.MessageError):
        m.open_message(ALICE, bytes(body))
    with pytest.raises(m.MessageError):
        m.open_message(ALICE, bytes(body[:-1]))


def test_end_to_end_through_the_kit(make_node):
    n = make_node()
    n.init(genesis(allocations=[(ALICE, 10**9), (BOB, 10**9), (CAROL, 10**9)]))
    alice, bob, carol = Wallet(n, ALICE), Wallet(n, BOB), Wallet(n, CAROL)
    assert alice.exec(m.install_sql())["status"] == "ok"
    assert bob.exec(m.info_sql(alice.acc_id))["result"]["rows"] == [['1.1', True, 4096]]
    # Bob writes to Alice: encrypted to the public key the ledger has for her account.
    alice_pub = bytes.fromhex(n.q1("SELECT encode(pub, 'hex') FROM sqlchain.ledger WHERE id = %s", alice.acc_id))
    r = bob.exec(m.send_sql(alice.acc_id, m.seal(BOB, alice_pub, "hi Alice, it's Bob", 1)))
    assert r["status"] == "ok", r
    # Carol copies Bob's ciphertext into a message of her own: it decrypts, but sender_pub inside
    # says Bob while the chain says Carol sent it, so the app rejects it.
    copied = m.seal(BOB, alice_pub, "copied", 2)       # e.g. read from a node's database
    assert carol.exec(m.send_sql(alice.acc_id, copied))["status"] == "ok"
    q = alice.query(m.fetch_sql())
    assert q["status"] == "ok", q
    accepted = []
    for msg_id, sender_id, sender_pub_hex, height, sent_at, body_hex in q["result"]["rows"]:
        msg = m.open_message(ALICE, bytes.fromhex(body_hex.removeprefix("\\x")))
        if msg.sender_pub.hex() == sender_pub_hex.removeprefix("\\x"):
            accepted.append((sender_id, msg.text))
    assert accepted == [(bob.acc_id, "hi Alice, it's Bob")]
    assert alice.exec(m.delete_sql(2))["status"] == "ok"
    assert alice.query(m.fetch_sql())["result"]["rows"] == []


if __name__ == "__main__":
    VECTORS.parent.mkdir(exist_ok=True)
    VECTORS.write_text(json.dumps(make_vectors(), indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {VECTORS}")

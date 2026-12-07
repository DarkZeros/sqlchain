"""T61: the server step by step: genesis, accounts, exec, query, transfer, fees, nonces."""

import pytest

from conftest import ALICE, BOB, CAROL, PRODUCER, TEST_CONFIG, ChainError, Wallet, genesis
from sqlchaind.tx import Tx


# genesis --------------------------------------------------------------------------------------

def test_genesis_creates_block_0_and_accounts(node):
    assert node.height() == 1
    b = node.q("SELECT height, n_entries, difficulty, pow_hash IS NOT NULL FROM sqlchain.blocks")
    assert b == [(0, 3, 0, True)]  # config entry + 2 allocations
    assert node.account(ALICE)["credits"] == 10**9
    assert node.account(BOB)["credits"] == 10**9
    assert node.q1("SELECT count(*) FROM pg_roles WHERE rolname IN ('role_1', 'role_2')") == 2
    assert node.q1("SELECT count(*) FROM pg_namespace WHERE nspname IN ('schema_1', 'schema_2')") == 2


def test_genesis_is_deterministic(make_node):
    a, b = make_node(), make_node()
    assert a.init(genesis()) == b.init(genesis())
    assert a.ledger() == b.ledger()
    c = make_node()
    assert c.init(genesis(block_reward=1)) != a.chain_id.hex()


def test_genesis_validates_config(make_node):
    n = make_node()
    doc = genesis()
    del doc["config"]["min_fee_exec"]
    with pytest.raises(ChainError, match="min_fee_exec"):
        n.call("init_genesis", doc, conn=n.su)
    n.init(genesis())
    with pytest.raises(ChainError, match="already applied"):
        n.call("init_genesis", genesis(), conn=n.su)


def test_status(node):
    s = node.call("status")
    assert s["chain_id"] == node.chain_id.hex()
    assert s["role"] == "producer" and s["open_height"] == 1 and s["mined_height"] == 0
    assert s["config"]["block_reward"] == 10**12


# exec -----------------------------------------------------------------------------------------

def test_exec_creates_tables_and_returns_rows(node, alice):
    r = alice.exec("CREATE TABLE notes(id int, body text); "
                   "INSERT INTO notes VALUES (1, 'hi'), (2, 'there') RETURNING id, body")
    assert r["status"] == "ok"
    assert r["result"]["columns"] == ["id", "body"]
    assert r["result"]["rows"] == [[1, "hi"], [2, "there"]]
    assert r["height"] == 1 and r["seq"] == 4
    assert node.q("SELECT body FROM schema_1.notes ORDER BY id") == [("hi",), ("there",)]


def test_exec_result_types(alice):
    rows = alice.rows("SELECT 1::int, 2::bigint, 1.5::float8, 2.50::numeric, true, NULL::text, "
                      "'{\"a\": [1]}'::jsonb, '\\x0102'::bytea, 'x'")
    assert rows == [[1, 2, 1.5, "2.50", True, None, {"a": [1]}, "\\x0102", "x"]]


def test_exec_charges_fee_to_producer_and_bumps_nonce(node, alice):
    before, prod_before = node.account(ALICE), node.account(PRODUCER)
    tx = alice.tx("exec", "SELECT 1", fee=5000)
    alice.send(tx)
    after = node.account(ALICE)
    assert after["nonce"] == before["nonce"] + 1
    rent = (node.height() - 1 - before["rent_paid_height"]) * before["rent_per_block"]
    assert after["credits"] == before["credits"] - 5000 - rent
    # The producer's account is created by its first fee.
    assert prod_before is None and node.account(PRODUCER)["credits"] == 5000


def test_failed_exec_is_logged_and_pays(node, alice):
    before = node.account(ALICE)["credits"]
    r = alice.exec("SELECT 1/0")
    assert r["status"] == "error" and "division by zero" in r["error"]
    assert node.account(ALICE)["credits"] < before
    assert node.q1("SELECT status::text FROM sqlchain.tx_log WHERE seq = %s", r["seq"]) == "error"
    # Partial effects are rolled back.
    r = alice.exec("CREATE TABLE t(x int); INSERT INTO t VALUES (1); SELECT 1/0")
    assert r["status"] == "error"
    assert node.q1("SELECT count(*) FROM pg_tables WHERE schemaname = 'schema_1'") == 0


def test_now_is_the_logged_timestamp(node, alice):
    r = alice.exec("SELECT (extract(epoch FROM now()) * 1000)::bigint, "
                   "(extract(epoch FROM CURRENT_TIMESTAMP) * 1000)::bigint, "
                   "(extract(epoch FROM 'now'::timestamptz) * 1000)::bigint")
    ts = node.q1("SELECT ts FROM sqlchain.tx_log WHERE seq = %s", r["seq"])
    assert r["result"]["rows"] == [[ts, ts, ts]]


def test_tx_account_and_block_height(node, alice):
    assert alice.rows("SELECT sqlchain.tx_account(), sqlchain.block_height(), current_user") == \
        [[alice.acc_id, 1, f"role_{alice.acc_id}"]]


def test_search_path_is_own_schema(alice):
    alice.exec("CREATE TABLE t(x int)")
    assert alice.rows("SELECT current_schema, count(*) FROM t GROUP BY 1") == []
    assert alice.rows("SELECT current_schema") == [[f"schema_{alice.acc_id}"]]


def test_functions_in_own_schema(alice):
    alice.exec("CREATE FUNCTION double(x int) RETURNS int LANGUAGE plpgsql AS $$ BEGIN RETURN 2 * x; END $$")
    assert alice.rows("SELECT double(21)") == [[42]]


# nonces, fees, rejection ----------------------------------------------------------------------

def test_strict_nonce(node, alice):
    with pytest.raises(ChainError) as e:
        alice.exec("SELECT 1", nonce=alice.nonce + 2)
    assert e.value.code == "SQ005"
    alice.exec("SELECT 1")
    with pytest.raises(ChainError) as e:
        alice.exec("SELECT 2", nonce=alice.nonce)  # a different transaction, used nonce
    assert e.value.code == "SQ004"


def test_replayed_transaction_is_rejected(node, alice):
    tx = alice.tx("exec", "SELECT 1")
    alice.send(tx)
    with pytest.raises(ChainError) as e:
        alice.send(tx)
    assert e.value.code in ("SQ009", "SQ004")


def test_bad_signature_is_rejected_without_trace(node, alice):
    seq = node.q1("SELECT last_seq FROM sqlchain.chain_state")
    tx = Tx("exec", alice.acc_id, alice.nonce + 1, 5000, "SELECT 1").sign(BOB, node.chain_id)
    with pytest.raises(ChainError) as e:
        alice.send(tx)
    assert e.value.code == "SQ002"
    tx = alice.tx("exec", "SELECT 1")
    tx.payload = "SELECT 2"  # signed something else
    with pytest.raises(ChainError) as e:
        alice.send(tx)
    assert e.value.code == "SQ002"
    assert node.q1("SELECT last_seq FROM sqlchain.chain_state") == seq


def test_wrong_chain_id_is_rejected(node, alice):
    tx = Tx("exec", alice.acc_id, alice.nonce + 1, 5000, "SELECT 1").sign(ALICE, bytes(32))
    with pytest.raises(ChainError) as e:
        alice.send(tx)
    assert e.value.code == "SQ002"


def test_minimum_fee(node, alice):
    sql = "SELECT 1"
    with pytest.raises(ChainError) as e:
        alice.exec(sql, fee=TEST_CONFIG["min_fee_exec"] + len(sql) - 1)
    assert e.value.code == "SQ006"
    assert alice.exec(sql, fee=TEST_CONFIG["min_fee_exec"] + len(sql))["status"] == "ok"


def test_not_enough_credits(node, alice):
    with pytest.raises(ChainError) as e:
        alice.exec("SELECT 1", fee=10**10)
    assert e.value.code == "SQ007"


def test_unknown_account(node):
    w = Wallet(node, ALICE)
    w.acc_id = 99
    with pytest.raises(ChainError) as e:
        w.exec("SELECT 1")
    assert e.value.code == "SQ003"


@pytest.mark.parametrize("bad", [
    {"kind": "nope"}, {"acc_id": "x"}, {"signature": "00"}, {"fee": -1}, {"payload": ""},
    {"kind": "transfer"}, {"to_pub": "02" + "11" * 32}, {"fee_to": "02" + "11" * 32},
])
def test_malformed_transactions(node, alice, bad):
    d = {**alice.tx("exec", "SELECT 1").to_json(), **bad}
    with pytest.raises(ChainError) as e:
        node.call("submit_tx", d)
    assert e.value.code == "SQ001"


def test_payload_size_limit(make_node):
    n = make_node()
    n.init(genesis(max_payload_bytes=100))
    with pytest.raises(ChainError) as e:
        Wallet(n, ALICE).exec("SELECT '" + "x" * 200 + "'")
    assert e.value.code == "SQ001"


# query ----------------------------------------------------------------------------------------

def test_query_returns_rows_and_cannot_write(node, alice):
    alice.exec("CREATE TABLE t(x int); INSERT INTO t VALUES (7)")
    nonce = node.account(ALICE)["nonce"]
    r = alice.query("SELECT x FROM t")
    assert r["status"] == "ok" and r["result"]["rows"] == [[7]]
    assert node.account(ALICE)["nonce"] == nonce  # queries do not use the sequential nonce
    r = alice.query("INSERT INTO t VALUES (8)")
    assert r["status"] == "error" and "read-only" in r["error"]
    assert node.q1("SELECT count(*) FROM schema_1.t") == 1


def test_query_window(node, alice):
    for _ in range(2):
        node.mine()
    with pytest.raises(ChainError) as e:
        alice.query("SELECT 1", ref_height=node.height() + 1)
    assert e.value.code == "SQ004"
    assert alice.query("SELECT 1", ref_height=0)["status"] == "ok"


def test_query_fee_to_another_node_is_a_receipt(node, alice):
    other = CAROL.pub
    r = alice.query("SELECT 1", fee_to=other)
    assert r["status"] == "ok" and "result" not in r   # not executed here
    assert node.account(CAROL)["credits"] == TEST_CONFIG["min_fee_query"] + len("SELECT 1")


# transfer -------------------------------------------------------------------------------------

def test_transfer_creates_account(node, alice):
    assert node.account(CAROL) is None
    r = alice.transfer(CAROL, 12345)
    assert r["status"] == "ok"
    carol = node.account(CAROL)
    assert carol["credits"] == 12345 and carol["nonce"] == 0
    assert node.q1("SELECT count(*) FROM pg_roles WHERE rolname = %s", f"role_{carol['id']}") == 1
    # The new account can send transactions right away.
    assert Wallet(node, CAROL).exec("CREATE TABLE t(x int)")["status"] == "ok"


def test_transfer_to_existing_account(node, alice):
    before = node.account(BOB)["credits"]
    alice.transfer(BOB, 500)
    assert node.account(BOB)["credits"] == before + 500


def test_transfer_limits(node, alice):
    with pytest.raises(ChainError) as e:
        alice.transfer(CAROL, 10**12)
    assert e.value.code == "SQ007"
    with pytest.raises(ChainError) as e:
        alice.transfer(ALICE, 1)
    assert e.value.code == "SQ001"


# pool -----------------------------------------------------------------------------------------

def test_pool_holds_future_nonces(node, alice):
    t1, t2, t3 = (alice.tx("exec", f"SELECT {i}", nonce=alice.nonce + i) for i in (1, 2, 3))
    for t in (t3, t2):
        assert node.call("pool_add", t.to_json())["accepted"]
    assert node.call("pool_add", t2.to_json())["accepted"] is False  # already known
    assert node.call("process_pool") == {"executed": 0, "waiting": 2, "dropped": 0}
    node.call("pool_add", t1.to_json())
    assert node.call("process_pool") == {"executed": 3, "waiting": 0, "dropped": 0}
    assert node.account(ALICE)["nonce"] == 3

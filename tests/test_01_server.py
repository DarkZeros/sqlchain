"""T61: the server step by step: genesis, accounts, exec, query, transfer, fees, nonces, the
pool, templates and dry runs."""

import json

import pytest

from conftest import ALICE, BOB, CAROL, MINER, SERVER, SERVER2, TEST_CONFIG, ChainError, Wallet, genesis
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
    for bad in (dict(min_difficulty=0), dict(initial_difficulty=10**3), dict(max_difficulty=2**62),
                dict(retarget_blocks=0)):
        with pytest.raises(ChainError, match="difficult|retarget_blocks"):
            n.call("init_genesis", genesis(**bad), conn=n.su)
    n.init(genesis())
    with pytest.raises(ChainError, match="already applied"):
        n.call("init_genesis", genesis(), conn=n.su)


def test_status(node):
    s = node.call("status")
    assert s["chain_id"] == node.chain_id.hex()
    assert s["open_height"] == 1 and s["height"] == 0 and s["chain_work"] == 0
    assert s["tip_hash"] == node.chain_id.hex() and s["node_pub"] == SERVER.pub.hex()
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


def test_exec_charges_fee_and_bumps_nonce(node, alice):
    before = node.account(ALICE)
    tx = alice.tx("exec", "SELECT 1", fee=5000)
    alice.send(tx)
    after = node.account(ALICE)
    assert after["nonce"] == before["nonce"] + 1
    rent = (node.height() - 2 - before["rent_paid_height"]) * before["rent_per_block"]
    assert after["credits"] == before["credits"] - 5000 - rent


def test_fees_are_burned_and_half_goes_to_the_server(node, alice, bob):
    """The coinbase, the block's last entries: the reward to the miner, server_fee_share_bp of
    the exec and transfer fees to the node that built the block. The rest of the fees is burned."""
    supply = node.q1("SELECT sum(credits) FROM sqlchain.ledger")
    alice.submit(alice.tx("exec", "SELECT 1", fee=5001))
    bob.submit(bob.tx("transfer", to_pub=CAROL.pub, amount=7, fee=1000))
    b = node.mine(server=SERVER2)
    assert [(e["kind"], e.get("nonce"), e.get("amount")) for e in b["entries"]][-2:] == \
        [("coinbase", 0, TEST_CONFIG["block_reward"]), ("coinbase", 1, 3000)]
    assert b["header"]["server_pub"] == SERVER2.pub.hex() and b["header"]["miner_pub"] == MINER.pub.hex()
    assert node.credits(SERVER2) == 3000 and node.credits(MINER) == TEST_CONFIG["block_reward"]
    rent = sum(r for (r,) in node.q("SELECT rent_per_block FROM sqlchain.ledger WHERE id IN (1, 2)"))
    assert node.q1("SELECT sum(credits) FROM sqlchain.ledger") == \
        supply + TEST_CONFIG["block_reward"] - 6001 + 3000 - rent
    # An empty block pays only the reward.
    b = node.mine()
    assert [e["kind"] for e in b["entries"]] == ["coinbase"]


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
    r = alice.exec("SELECT 1", nonce=2)                   # ahead: pooled, not included yet
    assert r["status"] == "pending" and r["dry_run"]["code"] == "SQ005"
    assert node.account(ALICE)["nonce"] == 0 and node.q1("SELECT count(*) FROM node.mempool") == 1
    assert alice.exec("SELECT 1", nonce=1)["status"] == "ok"
    assert node.account(ALICE)["nonce"] == 2               # both went into that block
    with pytest.raises(ChainError) as e:
        alice.exec("SELECT 2", nonce=2)                   # a different transaction, used nonce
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
    assert node.q1("SELECT count(*) FROM node.mempool") == 0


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
    {"kind": "query"},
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
    assert r["served_by"] == SERVER.pub.hex() and r["height"] == node.tip()
    assert node.account(ALICE)["nonce"] == nonce  # queries do not use the sequential nonce
    r = alice.query("INSERT INTO t VALUES (8)")
    assert r["status"] == "error" and "read-only" in r["error"]
    assert node.q1("SELECT count(*) FROM schema_1.t") == 1


def test_query_fee_goes_to_the_serving_node(node, alice):
    fee = TEST_CONFIG["min_fee_query"] + len("SELECT 1")
    r = alice.query("SELECT 1")
    with pytest.raises(ChainError) as e:              # served once
        node.call("serve_query", alice.tx("query", "SELECT 1", nonce=alice._qnonce).to_json())
    assert e.value.code == "SQ009"
    assert node.q1("SELECT kind::text FROM node.mempool") == "query"      # the receipt
    before = node.credits(ALICE)
    b = node.mine(server=SERVER2)                     # any node's block records the receipt
    e = next(x for x in b["entries"] if x["kind"] == "query")
    assert e["tx_hash"] == r["tx_hash"] and e["fee_to"] == SERVER.pub.hex() and e["status"] == "ok"
    assert node.credits(SERVER) == fee                # all of it: queries pay for a service
    assert node.credits(SERVER2) == 0                 # no exec fees in that block
    assert node.credits(ALICE) < before - fee + 1


def test_queries_name_the_serving_node(node, alice):
    with pytest.raises(ChainError) as e:              # for another node
        alice.query("SELECT 1", fee_to=SERVER2.pub)
    assert e.value.code == "SQ008"
    # Its receipt still travels between nodes, and pays that node once in a block.
    node.call("pool_add", alice.tx("query", "SELECT 1", fee_to=SERVER2.pub).to_json())
    node.mine()
    assert node.credits(SERVER2) == TEST_CONFIG["min_fee_query"] + len("SELECT 1")


def test_query_window(node, alice):
    for _ in range(2):
        node.mine()
    with pytest.raises(ChainError) as e:
        alice.query("SELECT 1", ref_height=node.height() + 1)
    assert e.value.code == "SQ004"
    assert alice.query("SELECT 1", ref_height=0)["status"] == "ok"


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


# pool, templates, dry runs --------------------------------------------------------------------

def test_pool_holds_future_nonces(node, alice):
    t1, t2, t3 = (alice.tx("exec", f"SELECT {i}", nonce=i) for i in (1, 2, 3))
    for t in (t3, t2):
        assert node.call("pool_add", t.to_json())["accepted"]
    assert node.call("pool_add", t2.to_json())["accepted"] is False  # already known
    assert [e["kind"] for e in node.mine()["entries"]] == ["coinbase"]    # nothing can go yet
    assert node.q1("SELECT count(*) FROM node.mempool") == 2
    node.call("pool_add", t1.to_json())
    b = node.mine()
    assert [e.get("nonce") for e in b["entries"] if e["kind"] == "exec"] == [1, 2, 3]
    assert node.account(ALICE)["nonce"] == 3 and node.q1("SELECT count(*) FROM node.mempool") == 0


def test_a_transfer_can_fund_a_new_account_in_the_same_block(node, alice):
    alice.submit(alice.tx("transfer", to_pub=CAROL.pub, amount=10**6))
    carol = Wallet(node, CAROL, mine=False)
    carol.acc_id = 3                                  # the next account id
    tx = carol.tx("exec", "CREATE TABLE t(x int)")
    with pytest.raises(ChainError) as e:              # not yet: the account does not exist
        carol.submit(tx)
    assert e.value.code == "SQ003"
    node.mine(apply=False)                            # (a template only: nothing changes)
    assert node.account(CAROL) is None
    node.su.execute("INSERT INTO node.mempool (tx_hash, tx, kind, acc_id, nonce) VALUES (%s, %s, 'exec', 3, 1)",
                    [tx.tx_hash(node.chain_id), json.dumps(tx.to_json())])   # as if a peer sent it later
    b = node.mine()
    assert [e["kind"] for e in b["entries"]] == ["transfer", "exec", "coinbase", "coinbase"]
    assert node.q1("SELECT count(*) FROM pg_tables WHERE schemaname = 'schema_3'") == 1


def test_pool_drops_what_can_never_apply(node, alice):
    tx = alice.tx("exec", "SELECT 1", nonce=1)
    alice.submit(tx)
    node.su.execute("UPDATE sqlchain.ledger SET nonce = 5 WHERE id = 1")   # (a block used nonce 1)
    t = node.build()
    assert t["dropped"] == 1 and node.q1("SELECT count(*) FROM node.mempool") == 0


def test_templates_change_nothing(node, alice):
    alice.exec("CREATE TABLE t(id serial, x int)")
    alice.submit(alice.tx("exec", "INSERT INTO t(x) VALUES (1) RETURNING id"))
    before = (node.ledger(), node.q("SELECT * FROM sqlchain.chain_state"),
              node.q("SELECT * FROM sqlchain.blocks"), node.q1("SELECT last_value FROM schema_1.t_id_seq"))
    t1, t2 = node.build(), node.build()
    assert t1["results"] == t2["results"] and len(t1["results"]) == 1
    assert next(iter(t1["results"].values()))["result"]["rows"] == [[1]]
    assert t1["header"]["ledger_hash"] == t2["header"]["ledger_hash"]
    after = (node.ledger(), node.q("SELECT * FROM sqlchain.chain_state"),
             node.q("SELECT * FROM sqlchain.blocks"), node.q1("SELECT last_value FROM schema_1.t_id_seq"))
    assert after == before                            # the sequence too
    b = node.mine()
    assert next(iter(b["results"].values()))["result"]["rows"] == [[1]]
    assert node.q("SELECT id, x FROM schema_1.t") == [(1, 1)]


def test_dry_run(node, alice):
    alice.auto_mine = False
    r = alice.exec("CREATE TABLE t(x int); INSERT INTO t VALUES (1), (2) RETURNING x")
    assert r["status"] == "pending" and r["accepted"]
    assert r["dry_run"]["status"] == "ok" and r["dry_run"]["result"]["rows"] == [[1], [2]]
    # The next one runs after the pooled one of the same account.
    r = alice.exec("SELECT count(*) FROM t")
    assert r["dry_run"]["result"]["rows"] == [[2]]
    r = alice.exec("SELECT 1/0")
    assert r["dry_run"]["status"] == "error"
    assert node.q1("SELECT count(*) FROM pg_tables WHERE schemaname = 'schema_1'") == 0
    assert node.q1("SELECT count(*) FROM node.mempool") == 3
    b = node.mine()
    assert sorted(r["status"] for r in b["results"].values()) == ["error", "ok", "ok"]
    assert b["results"][r["tx_hash"]]["status"] == "error"      # (a JSON object: in no order)


def test_dry_run_skipped_behind_a_long_queue(node, alice):
    """Past dry_run_max_pending earlier pooled transactions of the same account, the dry run is
    skipped rather than replaying them all for every new one (O(n²) under the chain lock)."""
    node.call("configure_node", {"dry_run_max_pending": "2"}, conn=node.su)
    alice.auto_mine = False
    rs = [alice.exec(f"SELECT {i}") for i in range(4)]
    assert [r["dry_run"]["status"] for r in rs] == ["ok", "ok", "ok", "skipped"]
    assert rs[2]["dry_run"]["result"]["rows"] == [[2]] and rs[3]["dry_run"]["pending"] == 3
    assert all(r["accepted"] for r in rs)                           # pooled all the same
    b = node.mine()
    assert sorted(r["status"] for r in b["results"].values()) == ["ok"] * 4
    # Transactions already in the log do not count, even before the pool forgets them.
    assert alice.exec("SELECT 4")["dry_run"]["result"]["rows"] == [[4]]


def test_timed_out_transactions_are_not_included(node, alice):
    r = alice.exec("SELECT count(*) FROM generate_series(1, 10000000000)")
    assert r["status"] == "pending" and r["dry_run"]["code"] == "SQ013"
    assert node.q1("SELECT count(*) FROM node.mempool") == 0       # dropped when the block was built
    assert node.account(ALICE)["nonce"] == 0

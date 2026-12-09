"""The faucet (sqlchaind/faucet.py, T81): POST /faucet sends credits from the faucet's key to a
new account, within a budget of credits per minute, once an hour per key, a few times an hour
per address; off unless the node runs one; and `sqlchain.py` keeps its options for restarts."""

import httpx
import pytest

import sqlchain
from conftest import ALICE, BOB, SERVER, TEST_CONFIG, genesis, mining
from sqlchaind import faucet as faucet_mod
from sqlchaind.client import ApiError, Client
from sqlchaind.faucet import Faucet
from sqlchaind.keys import Key, valid_pub

FAUCET = Key.from_mnemonic(index=20)
AMOUNT = 10**6
FEE = TEST_CONFIG["min_fee_transfer"]


class Clock:
    def __init__(self):
        self.t = 1000.0

    def __call__(self):
        return self.t


@pytest.fixture
def api(make_node, make_api):
    n = make_node()
    n.init(genesis(allocations=[(ALICE, 10**9), (FAUCET, 100 * AMOUNT)]))
    return make_api(n, SERVER)


def run_faucet(api, per_minute=3 * AMOUNT, key=FAUCET, clock=None):
    f = Faucet(api.chain, key, AMOUNT, per_minute, **({"clock": clock} if clock else {}))
    api.api_node.faucet = f
    return f


def ask(api, pub) -> httpx.Response:
    return httpx.post(f"{api.url}/faucet", json={"pub": pub.hex() if isinstance(pub, bytes) else pub})


def test_faucet_creates_and_funds_an_account(api):
    run_faucet(api)
    new = Key.random()
    r = ask(api, new.pub)
    assert r.status_code == 202 and r.json()["status"] == "pending" and r.json()["amount"] == AMOUNT
    with mining(api):
        out = Client(api.url).wait(r.json()["tx_hash"], timeout=60)
    assert out["status"] == "ok"
    acc = Client(api.url).account(new.pub)
    assert acc["credits"] == AMOUNT
    # The new account can spend at once.
    with mining(api):
        Client(api.url, new).transfer(BOB.pub, 1000, wait=True, timeout=60)
    assert Client(api.url).account(BOB.pub)["credits"] == 1000


def test_requests_in_one_block_use_consecutive_nonces(api):
    run_faucet(api, per_minute=10 * AMOUNT)
    keys = [Key.random() for _ in range(4)]
    hashes = [ask(api, k.pub).json()["tx_hash"] for k in keys]
    assert api.node.q1("SELECT array_agg(nonce ORDER BY nonce) FROM node.mempool") == [1, 2, 3, 4]
    with mining(api):
        for h in hashes:
            assert Client(api.url).wait(h, timeout=60)["status"] == "ok"
    assert all(Client(api.url).account(k.pub)["credits"] == AMOUNT for k in keys)
    left = 100 * AMOUNT - 4 * (AMOUNT + FEE)
    assert left - 100 < Client(api.url).account(FAUCET.pub)["credits"] <= left     # less a little rent


def test_the_faucet_fills_a_nonce_gap(api):
    """A pooled faucet transfer that the pool dropped leaves a gap: the next request fills it."""
    run_faucet(api, per_minute=10 * AMOUNT)
    for _ in range(3):
        ask(api, Key.random().pub)
    api.node.su.execute("DELETE FROM node.mempool WHERE nonce = 2")
    ask(api, Key.random().pub)
    assert api.node.q1("SELECT array_agg(nonce ORDER BY nonce) FROM node.mempool") == [1, 2, 3]


def test_budget_per_minute(api):
    clock = Clock()
    f = run_faucet(api, per_minute=2 * AMOUNT, clock=clock)
    assert ask(api, Key.random().pub).status_code == 202
    assert ask(api, Key.random().pub).status_code == 202
    r = ask(api, Key.random().pub)
    assert r.status_code == 429 and "a minute" in r.json()["error"]["message"]
    clock.t += 29                                   # half a request's worth: not yet
    assert ask(api, Key.random().pub).status_code == 429
    clock.t += 2
    assert ask(api, Key.random().pub).status_code == 202
    assert Client(api.url).status()["faucet"] == {"pub": FAUCET.pub.hex(), "amount": AMOUNT,
                                                  "per_minute": 2 * AMOUNT, "available": AMOUNT // 30}
    clock.t += 600                                  # it refills to one minute's worth, no more
    assert f.info()["available"] == 2 * AMOUNT


def test_once_an_hour_per_key(api):
    clock = Clock()
    run_faucet(api, per_minute=10 * AMOUNT, clock=clock)
    k = Key.random()
    assert ask(api, k.pub).status_code == 202
    r = ask(api, k.pub)
    assert r.status_code == 429 and "an hour" in r.json()["error"]["message"]
    clock.t += 3601
    assert ask(api, k.pub).status_code == 202


def test_limit_per_address(api, monkeypatch):
    monkeypatch.setattr(faucet_mod, "PER_ADDRESS_HOUR", 2)
    clock = Clock()
    run_faucet(api, per_minute=10 * AMOUNT, clock=clock)
    assert [ask(api, Key.random().pub).status_code for _ in range(3)] == [202, 202, 429]
    clock.t += 3601
    assert ask(api, Key.random().pub).status_code == 202


def test_no_credits_for_an_account_that_has_some(api):
    run_faucet(api)
    r = ask(api, ALICE.pub)
    assert r.status_code == 429 and "already has credits" in r.json()["error"]["message"]
    assert ask(api, FAUCET.pub).status_code == 400                # not to itself


def test_an_empty_faucet_says_so(api):
    run_faucet(api, key=Key.random())                             # a key without an account
    r = ask(api, Key.random().pub)
    assert r.status_code == 503 and r.json()["error"]["code"] == "faucet_empty"
    poor = Key.from_mnemonic(index=21)                           # an account with too little
    with mining(api):
        Client(api.url, ALICE).transfer(poor.pub, AMOUNT, wait=True, timeout=60)
    run_faucet(api, key=poor)
    r = ask(api, Key.random().pub)
    assert r.status_code == 503 and "run out" in r.json()["error"]["message"]


def test_bad_requests(api):
    run_faucet(api)
    assert ask(api, "zz").status_code == 400
    assert ask(api, "04" + "11" * 32).status_code == 400          # not a compressed key
    assert ask(api, "02" + "ff" * 32).status_code == 400          # x beyond the field
    off_curve = next(x for x in range(1, 100) if not valid_pub(b"\x02" + x.to_bytes(32, "big")))
    assert ask(api, b"\x02" + off_curve.to_bytes(32, "big")).status_code == 400
    assert httpx.post(f"{api.url}/faucet", json={}).status_code == 400


def test_no_faucet_unless_the_node_runs_one(api):
    r = ask(api, Key.random().pub)
    assert r.status_code == 404 and r.json()["error"]["code"] == "no_faucet"
    assert httpx.get(f"{api.url}/faucet").status_code == 404
    assert "faucet" not in Client(api.url).status()


def test_valid_pub():
    for _ in range(50):
        assert valid_pub(Key.random().pub)
    assert not valid_pub(b"\x02" + (2**256 - 2**32 - 977).to_bytes(32, "big"))
    assert not valid_pub(b"\x05" + Key.random().pub[1:]) and not valid_pub(Key.random().pub[:32])
    # About half of all x are on the curve.
    assert 30 < sum(valid_pub(b"\x03" + x.to_bytes(32, "big")) for x in range(1, 101)) < 70


def test_faucet_settings_are_checked(api):
    with pytest.raises(ValueError):
        Faucet(api.chain, FAUCET, 0, 10)
    with pytest.raises(ValueError):
        Faucet(api.chain, FAUCET, 100, 99)


def test_client_and_wallet(api):
    run_faucet(api)
    new = Key.random()
    with mining(api):
        out = Client(api.url, new).faucet(wait=True, timeout=60)
    assert out["status"] == "ok" and Client(api.url).account(new.pub)["credits"] == AMOUNT
    with pytest.raises(ApiError) as e:
        Client(api.url, new).faucet()
    assert e.value.status == 429


def test_node_options_are_kept_for_restarts(tmp_path, monkeypatch):
    """`sqlchain.py init --network test --faucet` keeps the network's port and the faucet's key in
    run/nodeN/node.json, and `start` passes them to the node daemon."""
    monkeypatch.setattr(sqlchain, "RUN", tmp_path)
    nd = sqlchain.NodeDir(7)
    assert nd.api_port == sqlchain.API_PORT + 7 and nd.options == {}

    class Args:
        faucet, faucet_key_file, faucet_amount, faucet_per_minute = True, None, 5000, None

    f = sqlchain.faucet_options(Args, nd)
    key_file = tmp_path / "node7" / "faucet.key"
    assert f == {"key_file": str(key_file), "amount": 5000} and Key.from_hex(key_file.read_text().strip())
    assert oct(key_file.stat().st_mode & 0o777) == "0o600"
    nd.save_options({"network": "test", "api_host": "0.0.0.0", "api_port": 2010, "faucet": f})
    again = sqlchain.NodeDir(7)
    assert (again.api_port, again.api_host, again.api_url) == (2010, "0.0.0.0", "http://127.0.0.1:2010")
    assert sqlchain.faucet_options(Args, again) == f              # the same key, not a new one
    Args.faucet, Args.faucet_key_file = False, str(tmp_path / "missing.key")
    with pytest.raises(SystemExit):
        sqlchain.faucet_options(Args, again)

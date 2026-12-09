"""Peer discovery (sqlchaind/discovery.py, net.py, docs/NETWORK.md §6): node ids and XOR
buckets, the signed hello, lookups that find nodes no seed names, addresses learned from what
peers see, one entry per node, the routing table's preference for long-lived peers; and the
public networks (sqlchaind/networks.py, genesis/main.json, genesis/test.json)."""

import json
import os
from datetime import timedelta

import httpx
import pytest

from conftest import ROOT, SERVER, SERVER2, SERVER3, genesis
from sqlchaind import networks
from sqlchaind.__main__ import announce_port
from sqlchaind.client import Client
from sqlchaind.discovery import (ALPHA, K, bucket, check_hello, distance, hello_message, node_id,
                                 url_at, valid_url)
from sqlchaind.keys import Key, sha256

GENESIS = genesis()


def make(make_node, make_api, key, public=True, **net):
    """A node of GENESIS with its own key; with `public`, it announces its local URL."""
    n = make_node()
    n.init(GENESIS, node_key=key)
    a = make_api(n, key)
    if public:
        a.configure(public_url=a.url)
    a.net(**net)
    return a


def known(a) -> dict[str, str]:
    """Verified peers of `a` on its chain: url → node_pub (hex)."""
    return {r[0]: r[1].hex() for r in a.node.q(
        "SELECT url, node_pub FROM node.peers WHERE node_pub IS NOT NULL AND chain_id IS NOT NULL "
        "AND failures < 3")}


def rounds(apis, n):
    for _ in range(n):
        for a in apis:
            a.step()


def fake_peers(a, keys, ages_min):
    """Verified peers of `a` that exist only in its table (nothing answers at their URLs)."""
    mine = node_id(SERVER.pub)
    for i, (k, age) in enumerate(zip(keys, ages_min)):
        nid = node_id(k.pub)
        a.node.su.execute(
            "INSERT INTO node.peers (url, node_pub, node_id, bucket, chain_id, height, chain_work, last_seen, "
            "verified_at, verified_since, source) VALUES (%s, %s, %s, %s, %s, 0, 0, now(), now(), now() - %s, 'test')",
            [f"http://10.9.{i // 250}.{i % 250 + 1}:2010", k.pub, nid, bucket(mine, nid), a.node.chain_id,
             timedelta(minutes=age)])


# Kademlia pieces -------------------------------------------------------------------------------

def test_ids_distances_and_buckets():
    a, b, c = node_id(SERVER.pub), node_id(SERVER2.pub), node_id(SERVER3.pub)
    assert a == sha256(SERVER.pub) and len(a) == 32
    assert distance(a, a) == 0 and distance(a, b) == distance(b, a) > 0
    assert distance(a, b) == distance(a, c) ^ distance(c, b)

    def flip(bit):
        return (int.from_bytes(a, "big") ^ (1 << bit)).to_bytes(32, "big")

    assert bucket(a, a) == -1
    assert [bucket(a, flip(i)) for i in (0, 1, 100, 255)] == [0, 1, 100, 255]
    # Half of all ids are in the farthest bucket, a quarter in the next.
    ids = [node_id(Key.random().pub) for _ in range(400)]
    far = sum(bucket(a, i) == 255 for i in ids)
    assert 150 < far < 250


def test_urls():
    assert valid_url("http://1.2.3.4:2009") and valid_url("https://sqlchain.example.org")
    assert valid_url("http://[2001:db8::1]:2010")
    for bad in ("ftp://x", "javascript:alert(1)", "http://a b", "http://x/" + "a" * 300, None, 5):
        assert not valid_url(bad)
    assert url_at("1.2.3.4", 2009) == "http://1.2.3.4:2009"
    assert url_at("2001:db8::1", 2010) == "http://[2001:db8::1]:2010"
    assert url_at("::ffff:1.2.3.4", 2010) == "http://1.2.3.4:2010"


def test_announce_port_only_on_a_public_address():
    class A:
        listen = ""
    for listen, port in (("0.0.0.0:2009", 2009), ("[::]:2010", 2010), ("192.168.1.5:2009", 2009),
                         ("127.0.0.1:8401", None), ("localhost:8401", None), ("[::1]:2009", None)):
        A.listen = listen
        assert announce_port(A) == port, listen


# the hello -------------------------------------------------------------------------------------

def test_hello_proves_the_key_and_records_the_caller(make_node, make_api):
    a = make(make_node, make_api, SERVER)
    challenge = os.urandom(32)
    r = httpx.post(f"{a.url}/p2p/hello", json={"challenge": challenge.hex(), "url": "http://127.0.0.1:1"})
    ans = r.json()
    assert r.status_code == 200 and ans["your_ip"] == "127.0.0.1" and ans["url"] == a.url
    assert check_hello(ans, a.node.chain_id, challenge) == SERVER.pub
    with pytest.raises(ValueError, match="signature"):
        check_hello(ans, a.node.chain_id, os.urandom(32))          # a replayed answer
    with pytest.raises(ValueError, match="another chain"):
        check_hello(ans, sha256(b"other"), challenge)
    # The caller is a candidate (greeted back before use), not a peer yet.
    assert a.node.q1("SELECT source FROM node.peers WHERE url = 'http://127.0.0.1:1'") == "hello"
    assert Client(a.url).get("/p2p/nodes") == [] and Client(a.url).status()["peers"] == 0
    # A caller that gives its port is recorded at the address it is seen at.
    httpx.post(f"{a.url}/p2p/hello", json={"challenge": challenge.hex(), "port": 2010})
    assert a.node.q1("SELECT count(*) FROM node.peers WHERE url = 'http://127.0.0.1:2010'") == 1
    # Not a URL, not a challenge.
    httpx.post(f"{a.url}/p2p/hello", json={"challenge": challenge.hex(), "url": "javascript:alert(1)"})
    assert a.node.q1("SELECT count(*) FROM node.peers") == 2
    assert httpx.post(f"{a.url}/p2p/hello", json={"challenge": "zz"}).status_code == 400
    assert httpx.post(f"{a.url}/p2p/hello", json={}).status_code == 400


def test_a_node_without_its_key_cannot_answer(make_node, make_api):
    n = make_node()
    n.init(GENESIS, node_key=SERVER)
    keyless = make_api(n, None)
    challenge = os.urandom(32)
    ans = httpx.post(f"{keyless.url}/p2p/hello", json={"challenge": challenge.hex()}).json()
    with pytest.raises(ValueError, match="unsigned"):
        check_hello(ans, n.chain_id, challenge)


def forger(sign_with: Key, claim: Key, chain_id: bytes):
    """A peer that answers hellos with `claim`'s node_pub, signed by `sign_with` (over the
    challenge it was sent)."""
    def handler(req: httpx.Request) -> httpx.Response:
        if req.url.path == "/p2p/hello":
            challenge = bytes.fromhex(json.loads(req.content)["challenge"])
            return httpx.Response(200, json={
                "chain_id": chain_id.hex(), "node_pub": claim.pub.hex(), "height": 0, "chain_work": 0,
                "tip_hash": "", "sig": sign_with.sign(hello_message(chain_id, challenge)).hex()})
        return httpx.Response(404)
    return httpx.Client(transport=httpx.MockTransport(handler))


def test_forged_hello_is_refused(make_node, make_api):
    """A peer that claims another node's key, or signs a challenge it was not sent, is not a peer."""
    a = make(make_node, make_api, SERVER)
    impostor = Key.random()
    a.net().http = forger(impostor, SERVER2, a.node.chain_id)     # claims SERVER2, signs with its own key
    a.configure(seeds="http://impostor.test:2010")
    assert a.step()["peers"] == 0
    row = a.node.q("SELECT failures, node_pub FROM node.peers WHERE url = 'http://impostor.test:2010'")[0]
    assert row == (99, None)
    honest = forger(SERVER2, SERVER2, a.node.chain_id)          # the real key: accepted
    a.net().http = honest
    a.configure(seeds="http://honest.test:2010")
    assert a.step()["peers"] == 1
    assert known(a) == {"http://honest.test:2010": SERVER2.pub.hex()}


# discovery between nodes -----------------------------------------------------------------------

def test_nodes_find_nodes_no_seed_names(make_node, make_api):
    """A line of nodes, each seeded with the one before: hellos and lookups make every node
    know every other (Kademlia's transitive discovery)."""
    keys = (SERVER, SERVER2, SERVER3, Key.random())
    apis = []
    for k in keys:
        a = make(make_node, make_api, k)
        if apis:
            a.configure(seeds=apis[-1].url)
        apis.append(a)
    rounds(apis, 8)
    for a, k in zip(apis, keys):
        others = {b.url: kk.pub.hex() for b, kk in zip(apis, keys) if b is not a}
        assert known(a) == others, a.url
        assert Client(a.url).status()["peers"] == 3
    # The first node had no seeds: it learned of the others from their hellos and lookups.
    sources = {r[0] for r in apis[0].node.q("SELECT source FROM node.peers")}
    assert "hello" in sources
    # And it can tell, by id, which of them is closest to a given one.
    target = node_id(keys[3].pub)
    near = Client(apis[0].url).get("/p2p/nodes", target=target.hex(), limit=2)
    assert near[0]["node_pub"] == keys[3].pub.hex() and len(near) == 2


def test_a_node_is_announced_where_its_peers_see_it(make_node, make_api):
    """Without a public_url, a node that listens on a public address gives its port in its
    hellos: its peers record it at the address they see, and tell it that address."""
    a = make(make_node, make_api, SERVER)
    b = make(make_node, make_api, SERVER2, public=False)
    b.net().announce_port = b.port
    b.configure(seeds=a.url)
    b.step()
    a.step()
    assert known(a) == {b.url: SERVER2.pub.hex()}               # http://127.0.0.1:<b's port>
    assert b.node.q1("SELECT value FROM node.settings WHERE key = 'detected_url'") == b.url
    b.api_node._settings_at = 0
    assert Client(b.url).status()["public_url"] == b.url


def test_one_entry_per_node(make_node, make_api):
    """The same node under two URLs is one peer: the seed's name or the one it announces."""
    a = make(make_node, make_api, SERVER)
    b = make(make_node, make_api, SERVER2)
    alias = b.url.replace("127.0.0.1", "localhost")
    a.configure(seeds=f"{alias},{b.url}")
    rounds([a, b], 3)
    assert known(a) == {b.url: SERVER2.pub.hex()}
    assert a.node.q1("SELECT count(*) FROM node.peers WHERE node_pub = %s", SERVER2.pub) == 1
    rounds([a, b], 3)                                            # stays put
    assert known(a) == {b.url: SERVER2.pub.hex()}


def test_a_node_does_not_peer_with_itself(make_node, make_api):
    a = make(make_node, make_api, SERVER)
    alias = a.url.replace("127.0.0.1", "localhost")
    a.configure(seeds=f"{a.url},{alias}")
    rounds([a], 3)
    assert a.node.q1("SELECT count(*) FROM node.peers") == 0
    assert {a.url, alias} <= a.net()._self_urls


def test_the_table_prefers_long_lived_peers(make_node, make_api):
    """Push, gossip and pulls use at most K peers per bucket, those up the longest, spread over
    the buckets (the first of each bucket first)."""
    a = make(make_node, make_api, SERVER)
    keys = [Key.random() for _ in range(40)]
    fake_peers(a, keys, ages_min=range(40, 0, -1))              # the first key up the longest
    mine = node_id(SERVER.pub)
    by_bucket: dict[int, list[Key]] = {}
    for k in keys:
        by_bucket.setdefault(bucket(mine, node_id(k.pub)), []).append(k)
    chosen = [r["url"] for r in a.net().peers(limit=100)]
    url_of = {k.pub: f"http://10.9.0.{i + 1}:2010" for i, k in enumerate(keys)}
    for b, ks in by_bucket.items():
        picked = [url_of[k.pub] for k in ks[:K]]
        assert set(picked) <= set(chosen) and not set(url_of[k.pub] for k in ks[K:]) & set(chosen), b
    assert len(chosen) == sum(min(K, len(ks)) for ks in by_bucket.values())
    assert {url_of[ks[0].pub] for ks in by_bucket.values()} == set(chosen[:len(by_bucket)])
    # A newcomer in a full bucket waits for a place; it gets one when an older peer leaves.
    assert len(by_bucket[255]) > K
    newcomer = next(k for k in iter(Key.random, None) if bucket(mine, node_id(k.pub)) == 255)
    a.node.su.execute(
        "INSERT INTO node.peers (url, node_pub, node_id, bucket, chain_id, verified_at, verified_since) "
        "VALUES ('http://new.test:2010', %s, %s, 255, %s, now(), now())",
        [newcomer.pub, node_id(newcomer.pub), a.node.chain_id])
    assert "http://new.test:2010" not in [r["url"] for r in a.net().peers(limit=100)]
    oldest, next_in_line = by_bucket[255][0], by_bucket[255][K]
    for _ in range(3):
        a.net().peer_failed(url_of[oldest.pub])
    chosen = [r["url"] for r in a.net().peers(limit=100)]
    assert url_of[oldest.pub] not in chosen and url_of[next_in_line.pub] in chosen


def test_lookup_asks_the_closest_peers_first(make_node, make_api):
    a = make(make_node, make_api, SERVER)
    keys = [Key.random() for _ in range(6)]
    fake_peers(a, keys, ages_min=[10] * 6)
    url_of = {f"10.9.0.{i + 1}": k for i, k in enumerate(keys)}
    target = os.urandom(32)
    far_away = [Key.random() for _ in range(4)]
    asked = []

    def handler(req: httpx.Request) -> httpx.Response:
        asked.append(req.url.host)
        if req.url.host in url_of:          # each answers with two nodes the asker does not know
            found = far_away[:2] if len(asked) == 1 else far_away[2:]
            return httpx.Response(200, json=[{"url": f"http://{k.pub.hex()[:8]}.test:2010",
                                              "node_pub": k.pub.hex()} for k in found])
        return httpx.Response(200, json=[])

    a.net().http = httpx.Client(transport=httpx.MockTransport(handler))
    new = a.net().lookup(target, a.url)
    closest = sorted(url_of, key=lambda h: distance(target, node_id(url_of[h].pub)))
    assert asked[:ALPHA] == closest[:ALPHA]
    assert new == 4
    sources = dict(a.node.q("SELECT url, source FROM node.peers WHERE source <> 'test'"))
    assert sources[f"http://{far_away[0].pub.hex()[:8]}.test:2010"] == f"http://{closest[0]}:2010"


def test_peers_that_stop_answering_lose_their_place(make_node, make_api):
    a = make(make_node, make_api, SERVER)
    b = make(make_node, make_api, SERVER2)
    b.configure(seeds=a.url)
    rounds([a, b], 2)
    assert known(b) == {a.url: SERVER.pub.hex()} and b.net().peers()
    for _ in range(3):
        b.net().peer_failed(a.url)
    assert known(b) == {} and b.net().peers() == []
    assert b.node.q1("SELECT verified_since FROM node.peers WHERE url = %s", a.url) is None


# the public networks ---------------------------------------------------------------------------

def test_networks_and_their_ports():
    assert (networks.MAIN.port, networks.TEST.port) == (2009, 2010)
    assert networks.get("test") is networks.TEST and networks.MAIN.seeds == ("sqlchain.darkzeros.mooo.com",)
    assert networks.MAIN.seed_urls() == ["http://sqlchain.darkzeros.mooo.com:2009"]
    assert networks.TEST.seed_urls() == ["http://sqlchain.darkzeros.mooo.com:2010"]
    with pytest.raises(ValueError):
        networks.get("prod")
    for host, url in (("1.2.3.4", "http://1.2.3.4:2010"), ("1.2.3.4:99", "http://1.2.3.4:99"),
                      ("[2001:db8::1]", "http://[2001:db8::1]:2010"),
                      ("[2001:db8::1]:99", "http://[2001:db8::1]:99"), ("2001:db8::1", "http://[2001:db8::1]:2010"),
                      ("https://x.org", "https://x.org"), (" node.example ", "http://node.example:2010")):
        assert networks.seed_url(host, 2010) == url, host


def test_main_and_test_networks_are_different_chains(make_node, make_api):
    ids = {}
    for name in ("main", "test"):
        doc = json.loads((ROOT / "genesis" / f"{name}.json").read_text())
        assert doc["config"]["network"] == name and doc["allocations"] == []
        n = make_node()
        ids[name] = n.init(doc)
        a = make_api(n, SERVER)
        assert Client(a.url).status()["network"] == name
    assert ids["main"] != ids["test"]

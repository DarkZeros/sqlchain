"""Network daemon (D2, NETWORK.md): keeps one node in step with the others.

Every round it
- runs fork choice (consensus.py): imports stored blocks that extend the chain, switches to a
  branch with more work through the final checkpoint, and moves the checkpoint along;
- pulls blocks from peers that have more chain work than this node knows of (and when blocks
  arrived whose parent is missing);
- pushes its new tip to its peers (who pull what they miss);
- sends its pool's new transactions, and the receipts of the queries it served, to its peers;
- every `discover_every` seconds (every few seconds while it has fewer than two peers): greets the
  seeds and new or due peers with a signed hello (discovery.py), which also tells them this
  node's URL, and looks up its own id or a random one among the peers' peers, Kademlia-style;
- prunes the pool, old block store entries, and old transaction bodies if `keep_blocks` is set.

Peers are kept in buckets by XOR distance between node ids (discovery.py). Push, gossip and
pull use up to MAX_PEERS of them, spread over the buckets, so that blocks and transactions
reach the whole network in a few hops.

Run with `python -m sqlchaind net` (or `node`). Settings come from the node's `node.settings`
(written by `sqlchain.py init`): public_url, seeds (comma separated), network, keep_blocks. A node
without a public_url is announced at the address its peers see it at, on `announce_port` (the
API's port when it listens on a public address).
"""

from __future__ import annotations

import logging
import os
import threading
import time
from collections import Counter

import httpx

from . import networks
from .checkpoint import Databases
from .consensus import Consensus
from .db import Chain, ChainError
from .discovery import ALPHA, K, bucket, check_hello, distance, node_id, url_at, valid_url

log = logging.getLogger("sqlchaind.net")

BAD_PEER = 99          # failures recorded for a peer on another chain or serving bad blocks
MAX_PEERS = 8          # peers a node pulls from, pushes to and gossips with
MAX_KNOWN = 500        # peer URLs a node keeps, verified or not
REVERIFY = 600         # seconds between hellos to a peer that answers
HELLOS_PER_ROUND = 32
LOOKUP_ROUNDS = 3
ALIAS_MEMORY = 3600    # seconds a URL found to be another URL of a known node is not tried again

def retry_after(failures: int) -> float:
    """Seconds before greeting again a peer that failed `failures` times in a row."""
    return min(3600.0, 15.0 * 2 ** min(failures, 8))


# The routing table: verified peers on this chain that answer, the K longest-lived of each bucket.
TABLE = """
    SELECT url, node_pub, node_id, bucket, height, chain_work, tip_hash, last_seen,
           row_number() OVER (PARTITION BY bucket ORDER BY verified_since, url) AS rank
    FROM node.peers
    WHERE failures < 3 AND chain_id IS NOT NULL AND node_pub IS NOT NULL AND verified_since IS NOT NULL"""


class NetDaemon:
    def __init__(self, chain: Chain, dbs: Databases | None = None, http: httpx.Client | None = None,
                 interval: float = 0.5, discover_every: float = 30.0, pull_every: float = 5.0,
                 wake: threading.Event | None = None, batch: int = 100, announce_port: int | None = None):
        self.chain = chain
        self.http = http or httpx.Client(timeout=10)
        self.consensus = Consensus(chain, dbs, fetch=self.fetch, batch=batch)
        self.interval, self.discover_every, self.pull_every = interval, discover_every, pull_every
        self.wake = wake or threading.Event()
        self.batch = batch
        self.announce_port = announce_port
        self._last = {"discover": float("-inf"), "pull": float("-inf"), "prune": time.monotonic()}
        self._pushed: bytes | None = None
        self._refused: set[bytes] = set()
        self._self_urls: set[str] = set()                  # URLs that turned out to be this node
        self._aliases: dict[str, float] = {}               # other URLs of known nodes → when found
        self._seen_as: Counter[str] = Counter()            # addresses peers saw this node at
        self._lookups = 0
        self._table_id: bytes | None = None                # the id the stored buckets are relative to

    # settings --------------------------------------------------------------------------------

    def settings(self) -> dict[str, str]:
        return {r["key"]: r["value"] for r in self.chain.rows("SELECT key, value FROM node.settings")}

    def set_setting(self, key: str, value: str | None) -> None:
        if value is None:
            self.chain.execute("DELETE FROM node.settings WHERE key = %s", key)
        else:
            self.chain.execute("INSERT INTO node.settings (key, value) VALUES (%s, %s) "
                               "ON CONFLICT (key) DO UPDATE SET value = excluded.value", key, value)

    def peers(self, limit: int = MAX_PEERS) -> list[dict]:
        """Peers to push to, gossip with and pull from: the longest-lived peer of each bucket
        first (near and far), then the next of each, and so on; most work first within a rank."""
        return self.chain.rows(
            f"SELECT url, chain_work, height, tip_hash FROM ({TABLE}) t WHERE rank <= %s "
            "ORDER BY rank, chain_work DESC NULLS LAST, url LIMIT %s", K, limit)

    # one round -------------------------------------------------------------------------------

    def step(self) -> dict:
        s = self.settings()
        out: dict = {}
        now = time.monotonic()
        # While it has fewer than two peers, a node looks for more every few seconds.
        every = self.discover_every if self.live_peers() >= 2 else min(self.discover_every, 5.0)
        if now - self._last["discover"] >= every:
            self._last["discover"] = now
            out["peers"] = self.discover(s)
        self._consensus(out)
        orphans = self.chain.value("SELECT EXISTS (SELECT 1 FROM node.block_store WHERE chain_work IS NULL "
                                   "AND received_at > now() - interval '10 minutes')")
        if orphans or now - self._last["pull"] >= self.pull_every:
            self._last["pull"] = now
            pulled = self.pull()
            if pulled:
                out["pulled"] = pulled
                self._consensus(out)
        if self.push():
            out["pushed"] = True
        sent = self.gossip()
        if sent:
            out["gossiped"] = sent
        if now - self._last["prune"] >= 10:
            self._last["prune"] = now
            out["pool_pruned"] = self.chain.call("pool_prune")
            out["store_pruned"] = self.chain.value(
                "WITH d AS (DELETE FROM node.block_store WHERE height < %s - 1000 "
                "OR (invalid IS NOT NULL AND received_at < now() - interval '1 day') RETURNING 1) "
                "SELECT count(*) FROM d", self.consensus.final_height())
            if s.get("keep_blocks"):
                out["bodies_pruned"] = self.chain.call("prune", int(s["keep_blocks"]))
        return out

    def _consensus(self, out: dict) -> None:
        r = self.consensus.step()
        for k, v in r.items():
            out[k] = out.get(k, 0) + v if isinstance(v, int) and k in out else v
        self.check_refused(bool(r.get("imported") or r.get("reorg")))

    def check_refused(self, progressed: bool) -> None:
        """Blocks refused since the last round (here or by the API: their state did not check
        out): the peers that sent them are dropped, and the reason is shown in /status
        (sync_error) until the node moves on. A node whose own database was altered sees every
        new block refused this way."""
        rows = self.chain.rows(
            "SELECT pow_hash, height, invalid, source FROM node.block_store WHERE invalid IS NOT NULL "
            "AND invalid NOT LIKE 'ancestor%%' AND received_at > now() - interval '1 hour' "
            "AND NOT pow_hash = ANY(%s)", list(self._refused))
        for r in rows:
            self._refused.add(bytes(r["pow_hash"]))
            self.chain.execute("UPDATE node.peers SET failures = %s WHERE url = %s", BAD_PEER, r["source"])
        if rows:
            self.set_setting("sync_error", "; ".join(
                f"block {r['height']} {bytes(r['pow_hash']).hex()[:16]} from {r['source']}: {r['invalid']}"
                for r in rows)[-1000:])
        elif progressed:
            self.set_setting("sync_error", None)

    def run(self, stop: threading.Event | None = None) -> None:
        stop = stop or threading.Event()
        log.info("network daemon started")
        while not stop.is_set():
            try:
                out = self.step()
                if any(out.get(k) for k in ("imported", "reorg", "pulled", "gossiped", "stuck")):
                    log.info("%s", out)
            except ChainError as e:
                log.error("round failed: %s", e)
            except Exception:                       # keep the daemon alive; log and go on
                log.exception("round failed")
            self.wake.wait(self.interval)
            self.wake.clear()

    # blocks ----------------------------------------------------------------------------------

    def known_work(self) -> int:
        return int(self.chain.value(
            "SELECT greatest((SELECT chain_work FROM sqlchain.blocks ORDER BY height DESC LIMIT 1), "
            "(SELECT max(chain_work) FROM node.block_store WHERE invalid IS NULL))"))

    def pull(self) -> int:
        """Ask the peers where they are; fetch blocks from those with more work (the peers in use,
        and the two with the most work the node has heard of)."""
        n = 0
        best = self.chain.rows(
            f"SELECT url, chain_work, height, tip_hash FROM ({TABLE}) t "
            "ORDER BY chain_work DESC NULLS LAST LIMIT 2")
        chosen = self.peers()
        for p in chosen + [b for b in best if b["url"] not in {c["url"] for c in chosen}]:
            try:
                st = self.http.get(f"{p['url']}/status", timeout=5).json()
                work, height, tip = int(st["chain_work"]), int(st["height"]), str(st["tip_hash"])
            except (httpx.HTTPError, ValueError, KeyError, TypeError):
                self.peer_failed(p["url"])
                continue
            self.chain.execute("UPDATE node.peers SET chain_work = %s, height = %s, tip_hash = decode(%s, 'hex'), "
                               "last_seen = now(), failures = 0 WHERE url = %s", work, height, tip, p["url"])
            if work > self.known_work():
                n += self.sync_from(p["url"], height)
        return n

    def common_height(self, url: str, their_height: int) -> int | None:
        """The highest block that this node and the peer both have, from the peer's headers."""
        mine = self.consensus.tip()["height"]
        top = min(mine, their_height)
        span = 64
        while True:
            lo = max(0, top - span)
            r = self.http.get(f"{url}/headers", params={"from": lo, "limit": min(1000, top - lo + 1)})
            r.raise_for_status()
            hashes = [(h["height"], bytes.fromhex(h["pow_hash"])) for h in r.json()]
            for height, pw in reversed(hashes):
                if self.chain.value(
                        "SELECT EXISTS (SELECT 1 FROM sqlchain.blocks WHERE pow_hash = %s) OR EXISTS "
                        "(SELECT 1 FROM node.block_store WHERE pow_hash = %s AND chain_work IS NOT NULL)", pw, pw):
                    return height
            if lo == 0:
                return None                         # not even the genesis: another chain
            top, span = lo - 1, span * 4

    def sync_from(self, url: str, their_height: int) -> int:
        """Store the peer's blocks after the last one in common (up to `batch` per round)."""
        n = 0
        try:
            common = self.common_height(url, their_height)
            if common is None:
                self.chain.execute("UPDATE node.peers SET failures = %s WHERE url = %s", BAD_PEER, url)
                return 0
            for h in range(common + 1, min(their_height, common + self.batch) + 1):
                r = self.http.get(f"{url}/blocks/{h}")
                if r.status_code != 200:
                    break                           # pruned there, or it reorganised meanwhile
                res = self.consensus.add(r.json(), url)
                if res.get("orphan"):
                    break                           # its chain changed under us: next round
                n += bool(res.get("stored"))
            return n
        except ChainError as e:
            if e.code == "SQ014":                   # dated ahead of our clock: try again later
                log.warning("peer %s: %s", url, e.message)
                return n
            if e.code != "SQ011":
                raise
            log.error("peer %s sent a bad block: %s", url, e.message)
            self.chain.execute("UPDATE node.peers SET failures = %s WHERE url = %s", BAD_PEER, url)
            return 0
        except (httpx.HTTPError, ValueError, KeyError, TypeError) as e:
            log.warning("cannot sync from %s: %s", url, e)
            self.peer_failed(url)
            return 0

    def fetch(self, height: int, pw: bytes) -> dict | None:
        """Block `height` of this node's chain from a peer (for a checkpoint rebuild)."""
        for p in self.peers():
            try:
                r = self.http.get(f"{p['url']}/blocks/hash/{pw.hex()}")
                if r.status_code == 200 and r.json()["header"]["pow_hash"] == pw.hex():
                    return r.json()
            except (httpx.HTTPError, ValueError, KeyError, TypeError):
                continue
        return None

    def push(self) -> bool:
        """Send a new tip to the peers. Those that miss its parents pull them."""
        tip = self.consensus.tip()
        pw = bytes(tip["pow_hash"])
        if pw == self._pushed or tip["height"] == 0:
            return False
        self._pushed = pw
        block = self.chain.call("block_export", tip["height"])
        for p in self.peers():
            try:
                self.http.post(f"{p['url']}/p2p/block", json=block)
            except httpx.HTTPError as e:
                log.warning("cannot push to %s: %s", p["url"], e)
                self.peer_failed(p["url"])
        return True

    # pool ------------------------------------------------------------------------------------

    def gossip(self) -> int:
        """Send pooled transactions the peers have not had from this node yet (again after five
        minutes if still pooled)."""
        rows = self.chain.rows(
            "SELECT tx_hash, tx FROM node.mempool "
            "WHERE forwarded_at IS NULL OR forwarded_at < now() - interval '5 minutes' "
            "ORDER BY acc_id, nonce LIMIT 200")
        peers = self.peers()
        if not rows or not peers:
            return 0
        body = [r["tx"] for r in rows]
        for p in peers:
            try:
                self.http.post(f"{p['url']}/p2p/tx", json=body)
            except httpx.HTTPError as e:
                log.warning("cannot send transactions to %s: %s", p["url"], e)
                self.peer_failed(p["url"])
        self.chain.execute("UPDATE node.mempool SET forwarded_at = now() WHERE tx_hash = ANY(%s)",
                           [bytes(r["tx_hash"]) for r in rows])
        return len(rows)

    # peers -----------------------------------------------------------------------------------

    def live_peers(self) -> int:
        return self.chain.value(
            "SELECT count(*) FROM node.peers WHERE failures < 3 AND chain_id IS NOT NULL AND node_pub IS NOT NULL")

    def discover(self, s: dict[str, str]) -> int:
        """Greet the seeds and the peers that are new or due, look up an id, greet what the lookup
        found. Returns the number of peers on this chain that answer."""
        my_chain = bytes.fromhex(self.chain.value("SELECT encode(chain_id, 'hex') FROM sqlchain.chain_state"))
        my_pub = bytes.fromhex(s["node_pub"]) if s.get("node_pub") else None
        my_id = node_id(my_pub) if my_pub else None
        if my_id is not None and my_id != self._table_id:
            self.rebucket(my_id)
        mine = self.my_url(s)
        if mine:
            self._self_urls.add(mine)
        net = networks.NETWORKS.get(s.get("network", ""))
        port = net.port if net else (self.announce_port or networks.MAIN.port)
        seeds = [networks.seed_url(u, port) for u in s.get("seeds", "").split(",") if u.strip()]
        for u in seeds:
            self.add_candidate(u, "seed")
        self.chain.execute(
            "DELETE FROM node.peers WHERE (failures >= 10 OR node_pub IS NULL AND failures >= 3) "
            "AND added_at < now() - interval '1 day'")
        self.greet_due(my_chain, my_pub, s, set(seeds))
        if my_id is not None and self.live_peers():
            # Kademlia: one's own id finds the nearest nodes; random ids the rest of the network.
            target = my_id if self._lookups % 2 == 0 else os.urandom(32)
            self._lookups += 1
            if self.lookup(target, mine):
                self.greet_due(my_chain, my_pub, s, set(seeds), new_only=True)
        return self.live_peers()

    def my_url(self, s: dict[str, str]) -> str:
        return (s.get("public_url") or s.get("detected_url") or "").rstrip("/")

    def rebucket(self, my_id: bytes) -> None:
        """Buckets are relative to this node's id: compute them again (a new node key)."""
        for r in self.chain.rows("SELECT url, node_id FROM node.peers WHERE node_id IS NOT NULL"):
            self.chain.execute("UPDATE node.peers SET bucket = %s WHERE url = %s",
                               bucket(my_id, bytes(r["node_id"])), r["url"])
        self._table_id = my_id

    def add_candidate(self, url: str, source: str) -> bool:
        """A URL to greet. False if it is invalid, this node, a known alias, or there is no room."""
        url = url.strip().rstrip("/")
        if not valid_url(url) or url in self._self_urls:
            return False
        if time.monotonic() - self._aliases.get(url, float("-inf")) < ALIAS_MEMORY:
            return False
        if self.chain.value("SELECT count(*) FROM node.peers") >= MAX_KNOWN:
            return False
        return self.chain.value(
            "WITH i AS (INSERT INTO node.peers (url, source) VALUES (%s, %s) ON CONFLICT DO NOTHING RETURNING 1) "
            "SELECT count(*) FROM i", url, source) > 0

    def greet_due(self, chain_id: bytes, my_pub: bytes | None, s: dict[str, str], seeds: set[str],
                  new_only: bool = False) -> None:
        """Hello to the peers never greeted, those due again (REVERIFY), and those that failed,
        less often the more they failed."""
        rows = self.chain.rows(
            "SELECT url, failures, tried_at, now() AS now FROM node.peers WHERE failures < 10 "
            + ("AND verified_at IS NULL " if new_only else
               "AND (verified_at IS NULL OR verified_at < now() - make_interval(secs => %s)) ") +
            "ORDER BY verified_at NULLS FIRST, added_at LIMIT 200", *(() if new_only else (REVERIFY,)))
        rows = [r for r in rows if r["tried_at"] is None or r["failures"] == 0
                or (r["now"] - r["tried_at"]).total_seconds() >= retry_after(r["failures"])][:HELLOS_PER_ROUND]
        for r in rows:
            self.hello(r["url"], chain_id, my_pub, s, seeds)

    def hello(self, url: str, chain_id: bytes, my_pub: bytes | None, s: dict[str, str],
              seeds: set[str]) -> bool:
        """Greet one URL: on success it is a verified peer in its bucket."""
        challenge = os.urandom(32)
        body: dict = {"challenge": challenge.hex()}
        mine = self.my_url(s)
        if s.get("public_url"):
            body["url"] = s["public_url"].rstrip("/")
        elif self.announce_port:
            body["port"] = self.announce_port
        elif mine:
            body["url"] = mine
        self.chain.execute("UPDATE node.peers SET tried_at = now() WHERE url = %s", url)
        try:
            r = self.http.post(f"{url}/p2p/hello", json=body, timeout=5)
            r.raise_for_status()
            answer = r.json()
        except (httpx.HTTPError, ValueError):
            self.peer_failed(url)
            return False
        try:
            pub = check_hello(answer, chain_id, challenge)
        except ValueError as e:
            log.info("peer %s refused: %s", url, e)
            self.chain.execute("UPDATE node.peers SET failures = %s, chain_id = NULL, verified_since = NULL "
                               "WHERE url = %s", BAD_PEER, url)
            return False
        if pub == my_pub:                               # this node, under another name
            self._self_urls.add(url)
            self.chain.execute("DELETE FROM node.peers WHERE url = %s", url)
            return False
        self.learn_my_address(answer.get("your_ip"), s)
        other = self.chain.value("SELECT url FROM node.peers WHERE node_pub = %s AND url <> %s", pub, url)
        if other is not None:
            # The same node under two URLs: keep a seed's (a stable name), else the one the node
            # announces, else the one known first.
            announced = str(answer.get("url") or "").rstrip("/")

            def score(u: str) -> tuple[bool, bool]:
                return u in seeds, u == announced

            keep = url if score(url) > score(other) else other
            drop = other if keep == url else url
            self._aliases[drop] = time.monotonic()
            self.chain.execute("DELETE FROM node.peers WHERE url = %s", drop)
            if keep != url:
                return False
        nid = node_id(pub)
        self.chain.execute(
            "UPDATE node.peers SET node_pub = %s, node_id = %s, bucket = %s, chain_id = %s, height = %s, "
            "chain_work = %s, tip_hash = decode(%s, 'hex'), last_seen = now(), verified_at = now(), "
            "verified_since = coalesce(verified_since, now()), failures = 0 WHERE url = %s",
            pub, nid, bucket(self._table_id, nid) if self._table_id else None, chain_id,
            answer.get("height"), answer.get("chain_work"), answer.get("tip_hash") or "", url)
        return True

    def learn_my_address(self, ip, s: dict[str, str]) -> None:
        """Without a public_url, the node is announced at the address most peers see it at."""
        if s.get("public_url") or not self.announce_port or not isinstance(ip, str) or len(ip) > 64:
            return
        self._seen_as[ip] += 1
        url = url_at(self._seen_as.most_common(1)[0][0], self.announce_port)
        if url != s.get("detected_url"):
            self.set_setting("detected_url", url)
            s["detected_url"] = url
            self._self_urls.add(url)
            log.info("peers see this node at %s", url)

    def lookup(self, target: bytes, mine: str) -> int:
        """Kademlia lookup: ask the ALPHA closest known peers for the peers closest to `target`,
        then the closest of those not asked yet, for LOOKUP_ROUNDS rounds. Every URL learned is a
        candidate (greeted before use). Returns how many were new."""
        near = {r["url"]: distance(target, bytes(r["node_id"])) for r in self.chain.rows(
            f"SELECT url, node_id FROM ({TABLE}) t WHERE rank <= %s", K)}
        asked: set[str] = set()
        new = 0
        for _ in range(LOOKUP_ROUNDS):
            batch = [u for u, _ in sorted(near.items(), key=lambda x: x[1]) if u not in asked][:ALPHA]
            if not batch:
                break
            for u in batch:
                asked.add(u)
                try:
                    found = self.http.get(f"{u}/p2p/nodes", params={"target": target.hex(), "limit": K},
                                          timeout=5).json()
                except (httpx.HTTPError, ValueError):
                    continue
                if not isinstance(found, list):
                    continue
                for p in found[:K]:
                    url = str(p.get("url", "")).rstrip("/") if isinstance(p, dict) else ""
                    if not valid_url(url) or url == mine:
                        continue
                    new += self.add_candidate(url, u)
                    try:                    # the id it claims, to order the next round only
                        near.setdefault(url, distance(target, node_id(bytes.fromhex(p["node_pub"]))))
                    except (KeyError, TypeError, ValueError):
                        pass
        return new

    def peer_failed(self, url: str) -> None:
        """One more failure in a row; at 3 the peer leaves the table and loses its seniority."""
        self.chain.execute(
            "UPDATE node.peers SET failures = failures + 1, "
            "verified_since = CASE WHEN failures + 1 >= 3 THEN NULL ELSE verified_since END "
            "WHERE url = %s AND failures < %s", url, BAD_PEER)

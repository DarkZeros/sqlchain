"""Network daemon (D2, NETWORK.md): keeps one node in step with the others.

Every round it
- runs fork choice (consensus.py): imports stored blocks that extend the chain, switches to a
  branch with more work through the final checkpoint, and moves the checkpoint along;
- pulls blocks from peers that have more chain work than this node knows of (and when blocks
  arrived whose parent is missing);
- pushes its new tip to its peers (who pull what they miss);
- sends its pool's new transactions, and the receipts of the queries it served, to its peers;
- every `discover_every` seconds: checks the seed and known peer URLs (same chain_id?), learns
  their peers, and announces its own public URL;
- prunes the pool, old block store entries, and old transaction bodies if `keep_blocks` is set.

Run with `python -m sqlchaind net` (or `node`). Settings come from the node's `node.settings`
(written by `sqlchain.py init`): public_url, seeds (comma separated), keep_blocks.
"""

from __future__ import annotations

import logging
import threading
import time

import httpx

from .checkpoint import Databases
from .consensus import Consensus
from .db import Chain, ChainError

log = logging.getLogger("sqlchaind.net")

BAD_PEER = 99          # failures recorded for a peer on another chain or serving bad blocks
MAX_PEERS = 8          # peers a node pulls from, pushes to and gossips with


class NetDaemon:
    def __init__(self, chain: Chain, dbs: Databases | None = None, http: httpx.Client | None = None,
                 interval: float = 0.5, discover_every: float = 30.0, pull_every: float = 5.0,
                 wake: threading.Event | None = None, batch: int = 100):
        self.chain = chain
        self.http = http or httpx.Client(timeout=10)
        self.consensus = Consensus(chain, dbs, fetch=self.fetch, batch=batch)
        self.interval, self.discover_every, self.pull_every = interval, discover_every, pull_every
        self.wake = wake or threading.Event()
        self.batch = batch
        self._last = {"discover": float("-inf"), "pull": float("-inf"), "prune": time.monotonic()}
        self._pushed: bytes | None = None
        self._refused: set[bytes] = set()

    # settings --------------------------------------------------------------------------------

    def settings(self) -> dict[str, str]:
        return {r["key"]: r["value"] for r in self.chain.rows("SELECT key, value FROM node.settings")}

    def set_setting(self, key: str, value: str | None) -> None:
        if value is None:
            self.chain.execute("DELETE FROM node.settings WHERE key = %s", key)
        else:
            self.chain.execute("INSERT INTO node.settings (key, value) VALUES (%s, %s) "
                               "ON CONFLICT (key) DO UPDATE SET value = excluded.value", key, value)

    def peers(self) -> list[dict]:
        """Peers on this chain that answer, most work first."""
        return self.chain.rows(
            "SELECT url, chain_work, height, tip_hash FROM node.peers WHERE failures < 3 AND chain_id IS NOT NULL "
            "ORDER BY chain_work DESC NULLS LAST, last_seen DESC LIMIT %s", MAX_PEERS)

    # one round -------------------------------------------------------------------------------

    def step(self) -> dict:
        s = self.settings()
        out: dict = {}
        now = time.monotonic()
        if now - self._last["discover"] >= self.discover_every:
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
        """Ask the peers where they are; fetch blocks from those with more work."""
        n = 0
        for p in self.peers():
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

    def discover(self, s: dict[str, str]) -> int:
        """Check seeds and known peers, learn their peers, announce ourselves. Returns the
        number of peers on this chain that answered."""
        my_chain = self.chain.value("SELECT encode(chain_id, 'hex') FROM sqlchain.chain_state")
        mine = s.get("public_url", "").rstrip("/")
        seeds = [u.strip().rstrip("/") for u in s.get("seeds", "").split(",") if u.strip()]
        for u in seeds:
            if u != mine:
                self.chain.execute("INSERT INTO node.peers (url) VALUES (%s) ON CONFLICT DO NOTHING", u)
        self.chain.execute("DELETE FROM node.peers WHERE failures >= 10 AND added_at < now() - interval '1 day'")
        urls = [r["url"] for r in self.chain.rows(
            "SELECT url FROM node.peers WHERE failures < 10 ORDER BY last_seen DESC NULLS FIRST LIMIT 50")]
        good = 0
        for url in urls:
            if url == mine:
                self.chain.execute("DELETE FROM node.peers WHERE url = %s", url)
                continue
            try:
                st = self.http.get(f"{url}/status", timeout=5).json()
            except (httpx.HTTPError, ValueError):
                self.peer_failed(url)
                continue
            if not isinstance(st, dict) or st.get("chain_id") != my_chain:
                self.chain.execute("UPDATE node.peers SET failures = %s, chain_id = NULL WHERE url = %s",
                                   BAD_PEER, url)
                continue
            good += 1
            self.chain.execute(
                "UPDATE node.peers SET node_pub = decode(nullif(%s, ''), 'hex'), chain_id = decode(%s, 'hex'), "
                "height = %s, chain_work = %s, tip_hash = decode(%s, 'hex'), last_seen = now(), failures = 0 "
                "WHERE url = %s",
                st.get("node_pub") or "", my_chain, st.get("height"), st.get("chain_work"),
                st.get("tip_hash") or "", url)
            try:
                for p in self.http.get(f"{url}/peers", timeout=5).json()[:50]:
                    if isinstance(p, dict) and isinstance(p.get("url"), str) and p["url"] != mine:
                        if self.chain.value("SELECT count(*) FROM node.peers") < 500:
                            self.chain.execute("INSERT INTO node.peers (url) VALUES (%s) ON CONFLICT DO NOTHING",
                                               p["url"].rstrip("/"))
                if mine:
                    self.http.post(f"{url}/peers", json={"url": mine}, timeout=5)
            except (httpx.HTTPError, ValueError):
                pass
        return good

    def peer_failed(self, url: str) -> None:
        self.chain.execute("UPDATE node.peers SET failures = failures + 1 WHERE url = %s AND failures < %s",
                           url, BAD_PEER)

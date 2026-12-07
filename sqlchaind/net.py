"""Network daemon (D2, NETWORK.md): keeps one node in step with the others.

Every round it
- on the producer: executes pooled transactions whose turn has come (process_pool);
- on a follower: imports new mined blocks from its upstream or its peers (import_block checks
  everything and refuses any difference), and forwards its pool (transactions it was sent while
  the upstream was unreachable, and receipts of the paid queries it served) to its upstream;
- every `discover_every` seconds: checks the seed and known peer URLs (same chain_id?), learns
  their peers, and announces its own public URL;
- prunes the pool, and old transaction bodies if `keep_blocks` is set (D8).

Run with `python -m sqlchaind net`. Settings come from the node's `node.settings` (written by
`sqlchain.py init`): upstream_url, public_url, seeds (comma separated), keep_blocks.
"""

from __future__ import annotations

import logging
import threading
import time

import httpx

from .db import Chain, ChainError

log = logging.getLogger("sqlchaind.net")

BAD_PEER = 99          # failures recorded for a peer on another chain or serving bad blocks


class NetDaemon:
    def __init__(self, chain: Chain, http: httpx.Client | None = None, interval: float = 1.0,
                 discover_every: float = 30.0):
        self.chain = chain
        self.http = http or httpx.Client(timeout=10)
        self.interval, self.discover_every = interval, discover_every
        self._last = {"discover": 0.0, "prune": 0.0}

    # settings --------------------------------------------------------------------------------

    def settings(self) -> dict[str, str]:
        return {r["key"]: r["value"] for r in self.chain.rows("SELECT key, value FROM node.settings")}

    def set_setting(self, key: str, value: str | None) -> None:
        if value is None:
            self.chain.execute("DELETE FROM node.settings WHERE key = %s", key)
        else:
            self.chain.execute("INSERT INTO node.settings (key, value) VALUES (%s, %s) "
                               "ON CONFLICT (key) DO UPDATE SET value = excluded.value", key, value)

    def sources(self, s: dict[str, str]) -> list[str]:
        """Where to fetch blocks and send transactions: the upstream first, then producers, then
        the other peers that are ahead of this node."""
        urls = [s["upstream_url"].rstrip("/")] if s.get("upstream_url") else []
        urls += [r["url"] for r in self.chain.rows(
            "SELECT url FROM node.peers WHERE failures < 3 AND chain_id IS NOT NULL "
            "ORDER BY role = 'producer' DESC, height DESC NULLS LAST, last_seen DESC LIMIT 8")]
        mine = s.get("public_url", "").rstrip("/")
        return [u for i, u in enumerate(urls) if u not in urls[:i] and u != mine]

    # one round -------------------------------------------------------------------------------

    def step(self) -> dict:
        s = self.settings()
        out: dict = {}
        now = time.monotonic()
        if now - self._last["discover"] >= self.discover_every:
            self._last["discover"] = now
            out["peers"] = self.discover(s)
        if s.get("role", "producer") == "producer":
            if self.chain.value("SELECT EXISTS (SELECT 1 FROM node.mempool)"):
                out["pool"] = self.chain.call("process_pool")
        else:
            out["imported"] = self.sync(s)
            out["forwarded"] = self.forward_pool(s)
        if now - self._last["prune"] >= 10:
            self._last["prune"] = now
            out["pool_pruned"] = self.chain.call("pool_prune")
            if s.get("keep_blocks"):
                out["bodies_pruned"] = self.chain.call("prune", int(s["keep_blocks"]))
        return out

    def run(self, stop: threading.Event | None = None) -> None:
        stop = stop or threading.Event()
        log.info("network daemon started")
        while not stop.is_set():
            try:
                out = self.step()
                if any(out.get(k) for k in ("imported", "forwarded")) or \
                        (out.get("pool") or {}).get("executed"):
                    log.info("%s", out)
            except ChainError as e:
                log.error("round failed: %s", e)
            except Exception:                       # keep the daemon alive; log and go on
                log.exception("round failed")
            stop.wait(self.interval)

    # blocks ----------------------------------------------------------------------------------

    def sync(self, s: dict[str, str]) -> int:
        """Import every mined block the sources have. A source that serves a block this node
        cannot verify is marked bad and the next one is tried. If sources were reached but every
        one served blocks this node refuses, the reason is kept in the `sync_error` setting
        (shown by /status) until a block imports again."""
        n, refused = 0, []
        for src in self.sources(s):
            got, outcome, detail = self.sync_from(src)
            n += got
            if outcome == "current":                # nothing newer there: this node is caught up
                break
            if outcome == "refused":
                refused.append(f"{src}: {detail}")
        if n or not refused:
            if s.get("sync_error"):
                self.set_setting("sync_error", None)
        else:
            self.set_setting("sync_error", "; ".join(refused)[:1000])
        return n

    def sync_from(self, src: str) -> tuple[int, str, str]:
        """Import blocks from one source until it has no newer one. Returns (blocks imported,
        outcome, detail) with outcome current | refused | unreachable | unavailable."""
        n = 0
        while True:
            h = self.chain.value("SELECT open_height FROM sqlchain.chain_state")
            try:
                r = self.http.get(f"{src}/blocks/{h}")
            except httpx.HTTPError as e:
                self.peer_failed(src)
                return n, "unreachable", e.__class__.__name__
            if r.status_code == 404:
                return n, "current", ""
            if r.status_code != 200:                # 410: pruned there
                return n, "unavailable", f"HTTP {r.status_code} for block {h}"
            try:
                self.chain.call("import_block", r.json())
            except ChainError as e:
                if e.code not in ("SQ010", "SQ011"):
                    raise
                log.error("block %s from %s refused: %s", h, src, e.message)
                self.chain.execute("UPDATE node.peers SET failures = %s WHERE url = %s", BAD_PEER, src)
                return n, "refused", f"block {h}: {e.message}"
            n += 1
            log.info("imported block %s from %s", h, src)

    # pool ------------------------------------------------------------------------------------

    def forward_pool(self, s: dict[str, str]) -> int:
        """Send pooled transactions upstream; again after a minute if still here (not yet in a
        block this node imported)."""
        sources = self.sources(s)
        if not sources:
            return 0
        up = sources[0]
        rows = self.chain.rows(
            "SELECT tx_hash, tx FROM node.mempool "
            "WHERE forwarded_at IS NULL OR forwarded_at < now() - interval '60 seconds' "
            "ORDER BY acc_id, nonce LIMIT 200")
        n = 0
        for r in rows:
            try:
                resp = self.http.post(f"{up}/p2p/tx", json=r["tx"])
            except httpx.HTTPError as e:
                log.warning("cannot forward to %s: %s", up, e)
                break
            if resp.status_code < 300 or resp.status_code in (409,):     # accepted, or already known
                self.chain.execute("UPDATE node.mempool SET forwarded_at = now(), last_error = NULL "
                                   "WHERE tx_hash = %s", r["tx_hash"])
                n += 1
            elif resp.status_code < 500:            # invalid there (spent, stale): drop it
                err = _error_text(resp)
                log.info("dropping pooled transaction %s: %s", bytes(r["tx_hash"]).hex()[:16], err)
                self.chain.execute("DELETE FROM node.mempool WHERE tx_hash = %s", r["tx_hash"])
            else:
                self.chain.execute("UPDATE node.mempool SET last_error = %s WHERE tx_hash = %s",
                                   _error_text(resp), r["tx_hash"])
        return n

    # peers -----------------------------------------------------------------------------------

    def discover(self, s: dict[str, str]) -> int:
        """Check seeds and known peers, learn their peers, announce ourselves. Returns the
        number of peers on this chain that answered."""
        my_chain = self.chain.value("SELECT encode(chain_id, 'hex') FROM sqlchain.chain_state")
        mine = s.get("public_url", "").rstrip("/")
        seeds = [u.strip().rstrip("/") for u in s.get("seeds", "").split(",") if u.strip()]
        for u in seeds + ([s["upstream_url"].rstrip("/")] if s.get("upstream_url") else []):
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
            if st.get("chain_id") != my_chain:
                self.chain.execute("UPDATE node.peers SET failures = %s, chain_id = NULL WHERE url = %s",
                                   BAD_PEER, url)
                continue
            good += 1
            self.chain.execute(
                "UPDATE node.peers SET node_pub = decode(nullif(%s, ''), 'hex'), role = %s, chain_id = decode(%s, 'hex'), "
                "height = %s, last_seen = now(), failures = 0 WHERE url = %s",
                st.get("node_pub") or "", st.get("role"), my_chain, st.get("mined_height"), url)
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
        self.chain.execute("UPDATE node.peers SET failures = failures + 1 WHERE url = %s", url)


def _error_text(resp: httpx.Response) -> str:
    try:
        e = resp.json()["error"]
        return f"{e['code']}: {e['message']}"
    except Exception:
        return f"HTTP {resp.status_code}"

"""Fork choice (NETWORK.md §4): which chain a node follows, and how it gets there.

Blocks from anywhere (peers, this node's miners) go into node.block_store once their header is
checked: hashes, proof of work, the server's signature, and height and chain_work against the
parent. A block dated more than max_future_ms ahead of this node's clock is not stored yet
(SQ014): its sender can offer it again later. The node follows the valid branch with the most
chain work (the sum of the difficulties, the expected number of hashes):
- a branch that extends the live tip is imported block by block (import_block replays every
  entry and checks the resulting state hash);
- a branch that forks below the tip is replayed on a copy of the final checkpoint, which is
  then swapped in for the live database (checkpoint.py). A fork below the checkpoint rebuilds
  the checkpoint from genesis first. The transactions of the undone blocks go back to the pool.
A block that fails its import is marked invalid, with its descendants, and never tried again.

The network daemon runs the engine. The API stores the blocks it is sent with `add`, and imports
at once one that extends the live tip (a miner's block, or a peer's next block); anything else
waits for the daemon's next round.
"""

from __future__ import annotations

import logging
import time
from typing import Callable

import psycopg
from psycopg.types.json import Jsonb

from .checkpoint import Databases
from .db import Chain, ChainError
from .keys import verify
from .tx import header_hash, meets_difficulty, pow_hash, seal_message

log = logging.getLogger("sqlchaind.consensus")

HEX_FIELDS = {"prev_hash": 32, "tx_root": 32, "ledger_hash": 32, "server_pub": 33, "miner_pub": 33,
              "block_hash": 32, "server_sig": 64, "pow_hash": 32}
INT_FIELDS = ("height", "ts", "difficulty", "n_entries", "nonce", "chain_work")

# fetch(height, pow_hash) → a block of the live chain from a peer, for a checkpoint rebuild when
# this node pruned it.
Fetch = Callable[[int, bytes], "dict | None"]


def invalid(msg: str) -> ChainError:
    return ChainError("SQ011", msg)


class Consensus:
    def __init__(self, chain: Chain, dbs: Databases | None = None, fetch: Fetch | None = None,
                 batch: int = 100):
        self.chain, self.dbs, self.fetch, self.batch = chain, dbs, fetch, batch
        self._config: dict | None = None
        self._final_ready = False

    def config(self) -> dict:
        if self._config is None:
            self._config = self.chain.value("SELECT config FROM sqlchain.chain_state")
        return self._config

    # storing blocks ----------------------------------------------------------------------------

    def check_header(self, block: dict) -> dict:
        """What can be checked without the parent's state. Raises SQ011, or SQ014 for a block
        dated too far ahead of this node's clock (not invalid: too early)."""
        if not isinstance(block, dict) or not isinstance(block.get("header"), dict) \
                or not isinstance(block.get("entries"), list):
            raise invalid("a block is {\"header\": {...}, \"entries\": [...]}")
        h = block["header"]
        if set(h) != set(HEX_FIELDS) | set(INT_FIELDS):
            raise invalid(f"header fields must be {sorted(set(HEX_FIELDS) | set(INT_FIELDS))}")
        for k in INT_FIELDS:
            if not isinstance(h[k], int) or isinstance(h[k], bool) or h[k] < 0:
                raise invalid(f"header {k} must be a non-negative integer")
        for k, n in HEX_FIELDS.items():
            try:
                ok = len(bytes.fromhex(h[k])) == n and h[k] == h[k].lower()
            except (TypeError, ValueError):
                ok = False
            if not ok:
                raise invalid(f"header {k} must be {n} bytes in lowercase hex")
        cfg = self.config()
        if h["height"] < 1:
            raise invalid("block 0 is the genesis")
        if not cfg["min_difficulty"] <= h["difficulty"] <= cfg["max_difficulty"]:
            raise invalid(f"difficulty {h['difficulty']} is outside the chain's limits")
        bh = bytes.fromhex(h["block_hash"])
        if header_hash(h) != bh:
            raise invalid("block_hash does not match the header")
        pw = pow_hash(bh, h["nonce"])
        if pw.hex() != h["pow_hash"] or not meets_difficulty(pw, h["difficulty"]):
            raise invalid("invalid proof of work")
        if not verify(bytes.fromhex(h["server_pub"]), seal_message(bh), bytes.fromhex(h["server_sig"])):
            raise invalid("not signed by its server")
        if len(block["entries"]) != h["n_entries"]:
            raise invalid("n_entries does not match the entries")
        ahead = h["ts"] - int(time.time() * 1000)
        if ahead > cfg["max_future_ms"]:
            raise ChainError("SQ014", f"block {h['height']} is dated {ahead / 1000:.1f} s ahead of this "
                                      f"node's clock (at most {cfg['max_future_ms'] / 1000:g} s)")
        return h

    def add(self, block: dict, source: str, apply: bool = False) -> dict:
        """Check a block's header and store it. Returns {"known"} or {"stored", "orphan",
        "invalid", "height", "pow_hash"}; raises SQ011 for a bad header. With `apply`, a block that
        extends the live tip is imported right away ("imported"); anything else waits for step()."""
        h = self.check_header(block)
        pw = bytes.fromhex(h["pow_hash"])
        if self.chain.value("SELECT EXISTS (SELECT 1 FROM node.block_store WHERE pow_hash = %s) "
                            "OR EXISTS (SELECT 1 FROM sqlchain.blocks WHERE pow_hash = %s)", pw, pw):
            return {"known": True, "pow_hash": h["pow_hash"], "height": h["height"]}
        parent = self.parent(bytes.fromhex(h["prev_hash"]))
        work, bad = None, None
        if parent is not None:
            work, bad = self.work_after(parent, h)
        self.chain.execute(
            "INSERT INTO node.block_store (pow_hash, prev_hash, height, difficulty, chain_work, block, "
            "invalid, source) VALUES (%s, %s, %s, %s, %s, %s, %s, %s) ON CONFLICT DO NOTHING",
            pw, bytes.fromhex(h["prev_hash"]), h["height"], h["difficulty"], work,
            Jsonb({"header": h, "entries": block["entries"]}), bad, source)
        out = {"stored": True, "orphan": work is None, "invalid": bad, "height": h["height"],
               "pow_hash": h["pow_hash"]}
        if work is not None:
            self.link(pw)
            if apply and bad is None and self.parent_is_tip(bytes.fromhex(h["prev_hash"])):
                out["imported"] = self.import_now(pw, {"header": h, "entries": block["entries"]}, out)
        return out

    def parent_is_tip(self, prev: bytes) -> bool:
        return bool(self.chain.value("SELECT pow_hash = %s FROM sqlchain.blocks ORDER BY height DESC LIMIT 1", prev))

    def import_now(self, pw: bytes, block: dict, out: dict) -> bool:
        """import_block on the live database; False if it must wait (the tip moved, or the
        database is being swapped: step() will import it)."""
        try:
            self.chain.call("import_block", block)
            return True
        except ChainError as e:
            if e.code == "SQ011":
                self.mark_invalid(pw, e.message)
                out["invalid"] = e.message
            elif e.code != "SQ012":
                log.warning("block %s stored, not imported yet: %s", pw.hex()[:16], e)
            return False

    def parent(self, prev: bytes) -> dict | None:
        """{height, chain_work, invalid} of a block by pow_hash, stored or on the live chain;
        None while unknown (or stored without chain work yet)."""
        rows = self.chain.rows(
            "SELECT height, chain_work, invalid FROM node.block_store WHERE pow_hash = %s "
            "AND chain_work IS NOT NULL "
            "UNION ALL SELECT height, chain_work, NULL FROM sqlchain.blocks WHERE pow_hash = %s LIMIT 1",
            prev, prev)
        return rows[0] if rows else None

    @staticmethod
    def work_after(parent: dict, h: dict) -> tuple[int, str | None]:
        """The chain work of a block on `parent`, and why it is invalid (or None)."""
        work = int(parent["chain_work"]) + h["difficulty"]
        if parent["invalid"]:
            return work, f"ancestor: {parent['invalid']}"[:500]
        if h["height"] != parent["height"] + 1:
            return work, f"height {h['height']} on a parent at height {parent['height']}"
        if h["chain_work"] != work:
            return work, f"chain_work {h['chain_work']} should be {work}"
        return work, None

    def link(self, pw: bytes) -> int:
        """Give chain work to the stored descendants of a block that now has it."""
        todo, n = [pw], 0
        while todo:
            p = todo.pop()
            parent = self.parent(p)
            for c in self.chain.rows("SELECT pow_hash, block -> 'header' AS h FROM node.block_store "
                                     "WHERE prev_hash = %s AND chain_work IS NULL", p):
                work, bad = self.work_after(parent, c["h"])
                self.chain.execute("UPDATE node.block_store SET chain_work = %s, invalid = %s WHERE pow_hash = %s",
                                   work, bad, c["pow_hash"])
                todo.append(bytes(c["pow_hash"]))
                n += 1
        return n

    def link_orphans(self) -> int:
        """Orphans whose parent arrived in a race with them."""
        n = 0
        for r in self.chain.rows(
                "SELECT DISTINCT o.prev_hash FROM node.block_store o WHERE o.chain_work IS NULL AND ("
                "EXISTS (SELECT 1 FROM node.block_store p WHERE p.pow_hash = o.prev_hash AND p.chain_work IS NOT NULL) "
                "OR EXISTS (SELECT 1 FROM sqlchain.blocks l WHERE l.pow_hash = o.prev_hash))"):
            n += self.link(bytes(r["prev_hash"]))
        return n

    def mark_invalid(self, pw: bytes, reason: str) -> None:
        log.warning("block %s is invalid: %s", pw.hex()[:16], reason)
        self.chain.execute(
            "WITH RECURSIVE d AS (SELECT pow_hash FROM node.block_store WHERE pow_hash = %s "
            "  UNION SELECT b.pow_hash FROM node.block_store b JOIN d ON b.prev_hash = d.pow_hash) "
            "UPDATE node.block_store SET invalid = CASE WHEN pow_hash = %s THEN %s ELSE %s END "
            "WHERE pow_hash IN (SELECT pow_hash FROM d) AND invalid IS NULL",
            pw, pw, reason[:500], f"ancestor {pw.hex()[:16]}: {reason}"[:500])

    # following the best chain ------------------------------------------------------------------

    def tip(self) -> dict:
        return self.chain.rows("SELECT height, pow_hash, chain_work FROM sqlchain.blocks "
                               "ORDER BY height DESC LIMIT 1")[0]

    def best(self) -> dict | None:
        """The valid stored block with more chain work than the live tip, if any."""
        rows = self.chain.rows(
            "SELECT pow_hash, height, chain_work FROM node.block_store WHERE invalid IS NULL "
            "AND chain_work > (SELECT chain_work FROM sqlchain.blocks ORDER BY height DESC LIMIT 1) "
            "ORDER BY chain_work DESC, received_at LIMIT 1")
        return rows[0] if rows else None

    def step(self) -> dict:
        """One round: switch to the best chain if it is not the live one, and move the final
        checkpoint along."""
        out: dict = {}
        if self.dbs is not None and not self._final_ready:
            self.ensure_final()
        self.link_orphans()
        best = self.best()
        if best is not None:
            out.update(self.switch(bytes(best["pow_hash"])))
        if self.dbs is not None:
            n = self.advance_final()
            if n:
                out["finalised"] = n
        return out

    def branch(self, pw: bytes) -> tuple[int, list[dict]]:
        """(fork height, [{pow_hash, height}] from the block after the fork to `pw`): the stored
        blocks leading to `pw` from the live chain."""
        path = self.chain.rows(
            "WITH RECURSIVE p AS ("
            "  SELECT pow_hash, prev_hash, height FROM node.block_store WHERE pow_hash = %s"
            "  UNION ALL SELECT b.pow_hash, b.prev_hash, b.height FROM node.block_store b JOIN p "
            "    ON b.pow_hash = p.prev_hash "
            "   WHERE NOT EXISTS (SELECT 1 FROM sqlchain.blocks l WHERE l.pow_hash = p.prev_hash)) "
            "SELECT pow_hash, prev_hash, height FROM p ORDER BY height", pw)
        fork = self.chain.value("SELECT height FROM sqlchain.blocks WHERE pow_hash = %s", path[0]["prev_hash"])
        if fork is None or fork != path[0]["height"] - 1:
            raise RuntimeError(f"block {pw.hex()[:16]} does not lead to the live chain")
        return fork, path

    def switch(self, pw: bytes) -> dict:
        fork, path = self.branch(pw)
        tip = self.tip()
        if fork == tip["height"]:
            return {"imported": self.extend(path[:self.batch])}
        if self.dbs is None:
            log.error("a branch with more work forks at block %s, below the tip %s; this node needs "
                      "--admin-db to switch to it", fork, tip["height"])
            return {"stuck": fork}
        return {"reorg": self.reorg(fork, path)}

    def stored(self, pw: bytes) -> dict:
        return self.chain.value("SELECT block FROM node.block_store WHERE pow_hash = %s", pw)

    def extend(self, path: list[dict]) -> int:
        """Import stored blocks on the live tip. Stops at the first invalid one."""
        n = 0
        for p in path:
            pw = bytes(p["pow_hash"])
            try:
                self.chain.call("import_block", self.stored(pw))
            except ChainError as e:
                if e.code in ("SQ012", "SQ014"):    # the API imported it (or another) meanwhile;
                    break                           # or this node's clock went back
                if e.code != "SQ011":
                    raise
                self.mark_invalid(pw, e.message)
                break
            n += 1
            log.info("imported block %s %s", p["height"], pw.hex()[:16])
        return n

    def reorg(self, fork: int, path: list[dict]) -> dict:
        """Switch the live database to the branch `path`, which forks after block `fork`."""
        assert self.dbs is not None
        final = self.final_height()
        if fork < final:
            log.warning("the branch forks at block %s, below the final checkpoint %s: rebuilding it",
                        fork, final)
            self.rebuild_final(fork)
            final = fork
        self.dbs.clone(self.dbs.final, self.dbs.next)
        imported = 0
        with self.dbs.connect(self.dbs.next) as c:
            for h in range(final + 1, fork + 1):
                import_into(c, self.live_block(h))
            for p in path:
                pw = bytes(p["pow_hash"])
                try:
                    import_into(c, self.stored(pw))
                except ChainError as e:
                    if e.code == "SQ014":                # this node's clock went back: later
                        break
                    if e.code != "SQ011":
                        raise
                    self.mark_invalid(pw, e.message)
                    break
                imported += 1
            work = c.execute("SELECT chain_work FROM sqlchain.blocks ORDER BY height DESC LIMIT 1").fetchone()[0]
        tip = self.tip()
        if imported == 0 or work <= tip["chain_work"]:
            self.dbs.drop(self.dbs.next)
            return {"fork": fork, "abandoned": True}
        undone = self.chain.value(
            "SELECT coalesce(jsonb_agg(sqlchain.entry_json(l) ORDER BY seq), '[]') FROM sqlchain.tx_log l "
            "WHERE height > %s AND kind IN ('exec', 'transfer', 'query') AND signature IS NOT NULL", fork)
        self.dbs.swap(self.dbs.next)
        repooled = 0
        for e in undone:
            try:
                repooled += bool(self.chain.call("pool_add", e)["accepted"])
            except ChainError:
                pass                                # in the new chain too, or no longer valid
        log.warning("reorganised: blocks %s to %s undone, %s blocks of the new branch imported, "
                    "%s transactions back in the pool", fork + 1, tip["height"], imported, repooled)
        return {"fork": fork, "undone": tip["height"] - fork, "imported": imported, "repooled": repooled}

    # the final checkpoint ----------------------------------------------------------------------

    def final_height(self) -> int:
        v = self.chain.setting("final_height")
        return int(v) if v is not None else 0

    def set_final_height(self, h: int) -> None:
        self.chain.execute("INSERT INTO node.settings (key, value) VALUES ('final_height', %s) "
                           "ON CONFLICT (key) DO UPDATE SET value = excluded.value", str(h))

    def live_block(self, h: int) -> dict:
        """Block h of the live chain: from the live database, else the block store, else a peer."""
        try:
            b = self.chain.call("block_export", h)
        except ChainError as e:
            if e.code != "SQ008":                   # pruned here
                raise
            b = None
        if b is not None:
            return b
        pw = bytes(self.chain.value("SELECT pow_hash FROM sqlchain.blocks WHERE height = %s", h))
        b = self.stored(pw) or (self.fetch(h, pw) if self.fetch else None)
        if b is None:
            raise ChainError("SQ008", f"block {h} is pruned here, and no peer sent it")
        return b

    def ensure_final(self) -> None:
        """Create the checkpoint if there is none; rebuild it if it is not on the live chain."""
        assert self.dbs is not None
        self.dbs.recover()
        ok = False
        if self.dbs.exists(self.dbs.final):
            with self.dbs.connect(self.dbs.final) as c:
                r = c.execute("SELECT height, pow_hash FROM sqlchain.blocks ORDER BY height DESC LIMIT 1").fetchone()
            if r is not None:
                live = self.chain.value("SELECT pow_hash FROM sqlchain.blocks WHERE height = %s", r[0])
                ok = live is not None and bytes(live) == bytes(r[1])
                if ok:
                    self.set_final_height(r[0])
        if not ok:
            self.dbs.create(self.dbs.final, self.chain.call("genesis_doc"))
            self.set_final_height(0)
        self._final_ready = True

    def rebuild_final(self, height: int) -> None:
        """A new checkpoint at `height` of the live chain, from genesis."""
        assert self.dbs is not None
        tmp = f"{self.dbs.final}_new"
        self.dbs.create(tmp, self.chain.call("genesis_doc"))
        with self.dbs.connect(tmp) as c:
            for h in range(1, height + 1):
                import_into(c, self.live_block(h))
        self.dbs.replace(self.dbs.final, tmp)
        self.set_final_height(height)

    def advance_final(self) -> int:
        """Import into the checkpoint the live blocks that are `confirmations` deep."""
        assert self.dbs is not None
        k = int(self.config()["confirmations"])
        tip, f = self.tip()["height"], self.final_height()
        if tip - f <= k:
            return 0
        n = 0
        with self.dbs.connect(self.dbs.final) as c:
            while tip - f > k and n < self.batch:
                import_into(c, self.live_block(f + 1))
                f += 1
                n += 1
        self.set_final_height(f)
        return n


def import_into(conn: psycopg.Connection, block: dict) -> dict:
    """import_block in another database of the node (a checkpoint or its copy)."""
    try:
        return conn.execute("SELECT sqlchain.import_block(%s)",
                            [Jsonb({"header": block["header"], "entries": block["entries"]})]).fetchone()[0]
    except psycopg.Error as e:
        raise ChainError(e.diag.sqlstate or "", e.diag.message_primary or str(e)) from None

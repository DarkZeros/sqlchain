"""Live changes for clients (GET /events, T44): transactions new in this node's pool, new
blocks, and the account tables each new block wrote to, pushed as Server-Sent Events. An app keeps one stream open while it is on screen and reads
what changed when told, instead of asking every few seconds: a message shows as soon as its
recipient's node has it (the pool is gossiped every half second), not at the app's next check.

The events say what changed, not what it contains: a client reads it the usual way (GET /mempool,
/log, its inbox) and checks it as before. They tell nothing GET /mempool and /blocks do not.

A client follows the places it cares about: transactions whose payload names them (`contains`,
several at once: its inbox, the rooms it is in), and tables (`tables`, schema_<id>.<table>: the
posts of a room's members, a contact's profile). Each block imported here records the account
tables it wrote to (node.block_tables); a `rows` event names those a client follows.

One hub per API process. While anyone listens it reads the pool and the tip every PERIOD seconds,
and at once when this process stored a transaction or a block (`kick`). Pool rows are read again
for OVERLAP seconds after their `received_at`: a row is dated when its transaction starts, and
may commit a little later. A transaction that misses its event anyway is found by the client's
own, slower, checks. Events are not kept: a client that connects again starts from the
`hello` event, and reads everything once then.
"""

from __future__ import annotations

import asyncio
import json
import logging
from dataclasses import dataclass, field

from .db import Chain, ChainError

log = logging.getLogger("sqlchaind.events")

PERIOD = 0.5                # seconds between reads while someone listens
PING = 15.0                 # a comment line this often: keeps the connection, and proxies, open
MIN_PING, MAX_PING = 5.0, 300.0   # what a client may ask for instead (a phone in the background: fewer)
OVERLAP = 2.0               # seconds that pool rows are read again (late commits)
MAX_LISTENERS = 1000        # streams open at once on one node
QUEUE = 500                 # events waiting for a slow client; past that its stream is closed
MAX_CONTAINS = 64           # `contains` values of one stream
MAX_TABLES = 256            # `tables` of one stream


@dataclass(eq=False)
class Listener:
    """One open stream and its filters: for the pool, GET /mempool's (sender, kind, text in the
    payload: any of several); for blocks, the tables it follows. A stream that follows tables and
    sets no pool filter is told no pool events."""
    kind: str | None = None
    acc_id: int | None = None
    contains: tuple[str, ...] | None = None
    tables: frozenset[str] | None = None
    queue: asyncio.Queue = field(default_factory=lambda: asyncio.Queue(QUEUE))
    closed: bool = False

    def __post_init__(self):
        if isinstance(self.contains, str):
            self.contains = (self.contains,)
        self.contains = tuple(self.contains) if self.contains else None
        self.tables = frozenset(self.tables) if self.tables else None

    def wants(self, row: dict) -> bool:
        if self.tables is not None and self.kind is None and self.acc_id is None and self.contains is None:
            return False
        return ((self.kind is None or row["kind"] == self.kind)
                and (self.acc_id is None or row["acc_id"] == self.acc_id)
                and (self.contains is None or any(c in (row["payload"] or "") for c in self.contains)))

    def follows(self, tables: list[str]) -> list[str]:
        """The tables of a block's that this stream follows."""
        return [] if self.tables is None else [t for t in tables if t in self.tables]


def sse(event: str, data: dict | None = None) -> str:
    """One Server-Sent Event, as the stream sends it."""
    return f"event: {event}\ndata: {json.dumps(data or {}, separators=(',', ':'))}\n\n"


class Events:
    def __init__(self, chain: Chain):
        self.chain = chain
        self.listeners: set[Listener] = set()
        self._loop: asyncio.AbstractEventLoop | None = None
        self._wake: asyncio.Event | None = None
        self._task: asyncio.Task | None = None
        self._since: float | None = None        # the last read, by the database's clock
        self._seen: dict[str, float] = {}       # tx_hash → received_at, of rows announced
        self._blocks: dict[str, float] = {}     # pow_hash → noted_at, of block_tables rows announced
        self._tip: dict | None = None

    # in the event loop -------------------------------------------------------------------------

    def listen(self, kind: str | None = None, acc_id: int | None = None,
               contains: str | list[str] | None = None, tables: list[str] | None = None) -> Listener:
        if len(self.listeners) >= MAX_LISTENERS:
            raise ChainError("busy", f"this node has {MAX_LISTENERS} open event streams: try again later")
        l = Listener(kind, acc_id, contains, tables)
        self.listeners.add(l)
        self._loop = asyncio.get_running_loop()
        if self._task is None or self._task.done():
            self._wake = asyncio.Event()
            self._task = self._loop.create_task(self._run())
        return l

    def leave(self, l: Listener) -> None:
        l.closed = True
        self.listeners.discard(l)
        if not self.listeners and self._wake is not None:
            self._wake.set()                    # the last one: the hub stops now

    async def tip(self) -> dict | None:
        rows = await asyncio.to_thread(
            self.chain.rows, "SELECT height, encode(pow_hash, 'hex') AS pow_hash FROM sqlchain.blocks "
                             "ORDER BY height DESC LIMIT 1")
        return rows[0] if rows else None

    async def _run(self) -> None:
        self._since, self._seen, self._blocks, self._tip = None, {}, {}, None
        while self.listeners:
            self._wake.clear()                  # a kick during the read reads again at once
            try:
                pool, tip, blocks = await asyncio.to_thread(self._read)
                self._publish(pool, tip, blocks)
            except ChainError as e:             # the database restarts, or a checkpoint is swapped in
                log.warning("events: %s", e)
            except Exception:
                log.exception("events")
            try:
                await asyncio.wait_for(self._wake.wait(), PERIOD)
            except TimeoutError:
                pass
        self._task = None

    def _publish(self, pool: list[dict], tip: dict | None, blocks: list[dict] = ()) -> None:
        for l in list(self.listeners):
            for row in pool:
                if l.wants(row):
                    self._send(l, sse("pool", {k: row[k] for k in ("tx_hash", "kind", "acc_id", "nonce")}))
            for b in blocks:
                if tables := l.follows(b["tables"]):
                    self._send(l, sse("rows", {"height": b["height"], "pow_hash": b["pow_hash"], "tables": tables}))
            if tip is not None:
                self._send(l, sse("block", tip))

    def _send(self, l: Listener, event: str) -> None:
        try:
            l.queue.put_nowait(event)
        except asyncio.QueueFull:               # a client that does not read: it reconnects and reads
            self.leave(l)

    # in a worker thread ------------------------------------------------------------------------

    def _read(self) -> tuple[list[dict], dict | None, list[dict]]:
        """Pool rows not announced yet, the tip if it changed since the last read, and the
        tables of blocks imported since (when a stream follows tables). Rows are read while
        `received_at` (`noted_at`) is less than OVERLAP before the previous read (the database's
        clock), and remembered for as long as that: none is announced twice."""
        r = self.chain.rows(
            "SELECT extract(epoch FROM now())::float8 AS now, (SELECT json_build_object('height', height, "
            "'pow_hash', encode(pow_hash, 'hex')) FROM sqlchain.blocks ORDER BY height DESC LIMIT 1) AS tip")[0]
        first = self._since is None
        rows = [] if first else self.chain.rows(
            "SELECT encode(tx_hash, 'hex') AS tx_hash, kind::text, acc_id, nonce, "
            "extract(epoch FROM received_at)::float8 AS received_at, tx ->> 'payload' AS payload "
            "FROM node.mempool WHERE received_at > to_timestamp(%s) ORDER BY received_at",
            self._since - OVERLAP)
        new = [x for x in rows if x["tx_hash"] not in self._seen]
        self._seen.update((x["tx_hash"], x["received_at"]) for x in rows)
        blocks = [] if first or not any(l.tables for l in list(self.listeners)) else self.chain.rows(
            "SELECT height, encode(pow_hash, 'hex') AS pow_hash, tables, "
            "extract(epoch FROM noted_at)::float8 AS noted_at FROM node.block_tables "
            "WHERE noted_at > to_timestamp(%s) ORDER BY height", self._since - OVERLAP)
        new_blocks = [b for b in blocks if b["pow_hash"] not in self._blocks]
        self._blocks.update((b["pow_hash"], b["noted_at"]) for b in blocks)
        self._since = r["now"]
        self._seen = {h: t for h, t in self._seen.items() if t > self._since - OVERLAP}
        self._blocks = {h: t for h, t in self._blocks.items() if t > self._since - OVERLAP}
        tip = r["tip"]
        changed = None if first or tip == self._tip else tip
        self._tip = tip
        return new, changed, new_blocks

    # from any thread -------------------------------------------------------------------------

    def kick(self) -> None:
        """Something was stored in this process: read now, not at the next period."""
        loop, wake = self._loop, self._wake
        if loop is not None and wake is not None and self.listeners:
            try:
                loop.call_soon_threadsafe(wake.set)
            except RuntimeError:                # the loop is closed: the server stops
                pass

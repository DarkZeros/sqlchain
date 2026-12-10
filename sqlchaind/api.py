"""API daemon: HTTP/JSON in front of one node's database (D2).

Clients (wallets, the Android app, miners, other nodes) talk to this; PostgreSQL itself only
listens on localhost. Everything a client sends is signed (transactions, blocks), checked against
a proof of work (blocks), or read-only. Run with `python -m sqlchaind api` (or `node`, with the
network daemon in the same process).
"""

from __future__ import annotations

import asyncio
import logging
import re
import threading
import time
from typing import Any

from fastapi import Body, FastAPI, Query, Request
from fastapi.responses import JSONResponse, StreamingResponse
from psycopg.types.json import Jsonb

from . import __version__
from .consensus import Consensus
from .db import Chain, ChainError
from .discovery import distance, hello_message, url_at, valid_url
from . import events as live
from .events import Events, sse
from .faucet import Faucet
from .keys import Key
from .tx import pow_hash, seal_message

TABLE = re.compile(r"schema_[1-9][0-9]{0,18}\.[a-z_][a-z0-9_$]{0,62}")    # GET /events?tables=

log = logging.getLogger("sqlchaind.api")

MAX_BODY = 1 << 20
MAX_BLOCK = 64 << 20        # a block: up to 500 entries of up to max_payload_bytes
HEX = re.compile(r"^(0x|\\x)?[0-9a-fA-F]*$")


def to_json(v: Any) -> Any:
    if isinstance(v, (bytes, memoryview)):
        return bytes(v).hex()
    if isinstance(v, dict):
        return {k: to_json(x) for k, x in v.items()}
    if isinstance(v, list):
        return [to_json(x) for x in v]
    if hasattr(v, "isoformat"):
        return v.isoformat()
    return v


def unhex(s: str, what: str, length: int | None = None) -> bytes:
    if not isinstance(s, str) or not HEX.match(s):
        raise ChainError("SQ001", f"{what} must be hex")
    b = bytes.fromhex(s.removeprefix("0x").removeprefix("\\x"))
    if length is not None and len(b) != length:
        raise ChainError("SQ001", f"{what} must be {length} bytes")
    return b


class Node:
    """What the handlers need: the database, node settings (cached briefly), the node key (signs
    the blocks this node builds; without it the node hands out no templates) and the block store
    (consensus.py). `on_block` is called when a block was stored (the network daemon of the same
    process wakes up). `events` tells the clients listening to GET /events what changed
    (events.py)."""

    TEMPLATE_MAX_AGE = 30.0          # seconds; a template is rebuilt sooner when the tip or the pool changes

    def __init__(self, chain: Chain, key: Key | None = None, on_block=None, faucet: Faucet | None = None):
        self.chain, self.key, self.on_block, self.faucet = chain, key, on_block, faucet
        self.consensus = Consensus(chain)
        self.events = Events(chain)
        self._settings: dict[str, str] = {}
        self._settings_at = 0.0
        self._lock = threading.Lock()
        self._template_lock = threading.Lock()

    def settings(self) -> dict[str, str]:
        with self._lock:
            if time.monotonic() - self._settings_at > 2:
                rows = self.chain.rows("SELECT key, value FROM node.settings")
                self._settings = {r["key"]: r["value"] for r in rows}
                self._settings_at = time.monotonic()
            return self._settings

    def store(self, block: dict, source: str) -> dict:
        r = self.consensus.add(block, source, apply=True)
        if r.get("stored"):
            self.events.kick()
            if self.on_block is not None:
                self.on_block()
        return r

    def template(self, miner_pub: bytes) -> dict:
        """The header to mine for `miner_pub`, signed by this node. The same one while the tip and
        the pool stay the same (for TEMPLATE_MAX_AGE at most), so miners can poll it to know
        when to start over."""
        if self.key is None:
            raise ChainError("SQ008", "this node has no key to sign blocks (start it with --key-file)")
        with self._template_lock:
            fp = self.chain.rows(
                "SELECT (SELECT pow_hash FROM sqlchain.blocks ORDER BY height DESC LIMIT 1) AS tip, "
                "(SELECT count(*) FROM node.mempool) AS n, (SELECT max(received_at) FROM node.mempool) AS t")[0]
            cached = self.chain.rows(
                "SELECT block -> 'header' AS header FROM node.templates WHERE miner_pub = %s AND prev_hash = %s "
                "AND created_at > now() - make_interval(secs => %s) AND created_at > coalesce(%s::timestamptz, '-infinity') "
                "AND (block ->> 'pool')::bigint = %s ORDER BY created_at DESC LIMIT 1",
                miner_pub, fp["tip"], self.TEMPLATE_MAX_AGE, fp["t"], fp["n"])
            if cached:
                return cached[0]["header"]
            t = self.chain.call("build_block", self.key.pub.hex(), miner_pub.hex())
            h = t["header"]
            h["server_sig"] = self.key.sign(seal_message(bytes.fromhex(h["block_hash"]))).hex()
            self.chain.execute(
                "INSERT INTO node.templates (block_hash, prev_hash, miner_pub, block) VALUES (%s, %s, %s, %s) "
                "ON CONFLICT (block_hash) DO NOTHING",
                bytes.fromhex(h["block_hash"]), bytes.fromhex(h["prev_hash"]), miner_pub,
                Jsonb({"header": h, "entries": t["entries"], "pool": fp["n"]}))
            self.chain.execute("DELETE FROM node.templates WHERE created_at < now() - interval '10 minutes'")
            return h


def create_app(node: Node) -> FastAPI:
    app = FastAPI(title="SQLChain node", version=__version__)
    chain = node.chain

    @app.exception_handler(ChainError)
    def chain_error(_: Request, e: ChainError):
        return JSONResponse(e.to_json(), status_code=e.http_status)

    @app.middleware("http")
    async def limit_body(request: Request, call_next):
        n = request.headers.get("content-length")
        limit = MAX_BLOCK if request.url.path == "/p2p/block" else MAX_BODY
        if n and n.isdigit() and int(n) > limit:
            return JSONResponse({"error": {"code": "SQ001", "message": "request body too large"}},
                                status_code=413)
        return await call_next(request)

    # node and chain --------------------------------------------------------------------------

    @app.get("/")
    def index():
        return {"service": "sqlchaind", "version": __version__,
                "endpoints": sorted({r.path for r in app.routes if not r.path.startswith(("/docs", "/openapi", "/redoc"))})}

    @app.get("/status")
    def status():
        s = chain.status()
        settings = node.settings()
        s["version"] = __version__
        s["signing"] = node.key is not None
        s["network"] = s["config"].get("network") or settings.get("network")
        s["public_url"] = settings.get("public_url") or settings.get("detected_url")
        s["peers"] = chain.value("SELECT count(*) FROM node.peers WHERE failures < 3 AND chain_id IS NOT NULL")
        if node.faucet is not None:
            s["faucet"] = node.faucet.info()
        if settings.get("sync_error"):
            s["sync_error"] = settings["sync_error"]
        return s

    @app.get("/genesis")
    def genesis():
        """The genesis document of this chain, rebuilt from block 0, so new nodes can join."""
        return chain.call("genesis_doc")

    @app.get("/headers")
    def headers(from_: int = Query(0, alias="from", ge=0), limit: int = Query(100, ge=1, le=1000)):
        return chain.value(
            "SELECT coalesce(jsonb_agg(sqlchain.block_json(b) ORDER BY height), '[]') FROM "
            "(SELECT * FROM sqlchain.blocks WHERE height >= %s ORDER BY height LIMIT %s) b", from_, limit)

    @app.get("/blocks/{height}")
    def block(height: int):
        try:
            b = chain.call("block_export", height)
        except ChainError as e:
            if e.code == "SQ008":
                return JSONResponse(e.to_json(), status_code=410)
            raise
        if b is None:
            raise ChainError("not_found", f"block {height} is not mined yet")
        return b

    @app.get("/blocks/hash/{pow_hash}")
    def block_by_hash(pow_hash: str):
        """A block of this node's chain, or one it stored (another branch), by its pow_hash."""
        pw = unhex(pow_hash, "pow_hash", 32)
        h = chain.value("SELECT height FROM sqlchain.blocks WHERE pow_hash = %s", pw)
        if h is not None:
            return block(h)
        b = chain.value("SELECT block FROM node.block_store WHERE pow_hash = %s AND invalid IS NULL", pw)
        if b is None:
            raise ChainError("not_found", "unknown block")
        return b

    @app.get("/log")
    def tx_log(from_seq: int | None = Query(None, ge=0), limit: int = Query(100, ge=1, le=1000),
               acc_id: int | None = None, to_pub: str | None = None, height: int | None = None,
               kind: str | None = None):
        """Log entries, oldest first from `from_seq`, or the latest `limit` without it."""
        where, args = [], []
        if from_seq is not None:
            where.append("seq >= %s")
            args.append(from_seq)
        if acc_id is not None:
            where.append("acc_id = %s")
            args.append(acc_id)
        if to_pub is not None:
            where.append("to_pub = %s")
            args.append(unhex(to_pub, "to_pub", 33))
        if height is not None:
            where.append("height = %s")
            args.append(height)
        if kind is not None:
            where.append("kind::text = %s")
            args.append(kind)
        cond = ("WHERE " + " AND ".join(where)) if where else ""
        order = "ASC" if from_seq is not None else "DESC"
        return chain.value(
            f"SELECT coalesce(jsonb_agg(sqlchain.entry_json(l) ORDER BY seq), '[]') FROM "
            f"(SELECT * FROM sqlchain.tx_log {cond} ORDER BY seq {order} LIMIT %s) l", *args, limit)

    # accounts and transactions ---------------------------------------------------------------

    @app.get("/account/{ref}")
    def account(ref: str):
        """An account by id or public key (hex), with what it can spend and the next nonce to use.
        `spendable`: credits less the rent due; `pending`: credits promised to its transactions
        waiting in this node's pool (fees and amounts); `available`: spendable less pending, what
        a new transaction can use here. An id has at most 19 digits (bigint); a key's 66 hex
        digits can all be decimal ones."""
        if ref.isdigit() and len(ref) <= 19:
            rows = chain.rows("SELECT * FROM sqlchain.ledger WHERE id = %s", int(ref))
        else:
            rows = chain.rows("SELECT * FROM sqlchain.ledger WHERE pub = %s", unhex(ref, "pub", 33))
        if not rows:
            raise ChainError("SQ003", f"no account {ref}")
        a = rows[0]
        h = chain.value("SELECT open_height FROM sqlchain.chain_state")
        # As serve_query counts what pooled transactions will pay (db/30_tx.sql).
        pool = chain.rows("SELECT max(nonce) FILTER (WHERE kind <> 'query') AS nonce, "
                          "coalesce(sum((tx ->> 'fee')::numeric + coalesce((tx ->> 'amount')::numeric, 0)), 0) "
                          "AS promised FROM node.mempool WHERE acc_id = %s", a["id"])[0]
        a["spendable"] = max(0, a["credits"] - max(0, h - 1 - a["rent_paid_height"]) * a["rent_per_block"])
        a["pending"] = int(pool["promised"])
        a["available"] = max(0, a["spendable"] - a["pending"])
        a["next_nonce"] = max(a["nonce"], pool["nonce"] or 0) + 1
        return to_json(a)

    @app.post("/tx")
    def submit(tx: dict = Body(...)):
        """Send a signed transaction. A query must name this node in fee_to: it is answered now,
        and its receipt goes into a block later. An exec or transfer is checked, dry-run and
        pooled: 202 {"status": "pending", "tx_hash", "dry_run": {...}}; GET /tx/{tx_hash} tells
        when a block includes it."""
        if tx.get("kind") == "query":
            return chain.call("serve_query", tx)
        r = chain.call("submit_tx", tx)
        node.events.kick()
        return JSONResponse(r, status_code=202)

    @app.get("/tx/{tx_hash}")
    def tx_status(tx_hash: str):
        """Where a transaction is: in a block (with its confirmations; `final` once the node's
        checkpoint has it), in the pool, or unknown (never seen, or dropped)."""
        h = unhex(tx_hash, "tx_hash", 32)
        e = chain.value("SELECT sqlchain.entry_json(l) FROM sqlchain.tx_log l WHERE tx_hash = %s", h)
        if e is not None:
            st = chain.status()
            return {"in": "block", "height": e["height"], "confirmations": st["height"] - e["height"] + 1,
                    "final": e["height"] <= (st.get("final_height") or 0), "entry": e}
        p = chain.rows("SELECT kind::text, acc_id, nonce, received_at, forwarded_at, last_error "
                       "FROM node.mempool WHERE tx_hash = %s", h)
        if p:
            return {"in": "pool", **to_json(p[0])}
        raise ChainError("not_found", "unknown transaction")

    @app.post("/read")
    def read(body: dict = Body(...)):
        """Free read-only SQL as `anonymous`, if this node allows it (D3)."""
        sql = body.get("sql")
        if not isinstance(sql, str) or not sql.strip():
            raise ChainError("SQ001", "body must be {\"sql\": \"...\"}")
        return chain.call("free_read", sql)

    @app.get("/mempool")
    def mempool(limit: int = Query(100, ge=1, le=1000), kind: str | None = None, acc_id: int | None = None,
                contains: str | None = Query(None, min_length=1, max_length=256), full: bool = False):
        """The node's pool, oldest first: `kind`, `acc_id` (the sender) and `contains` (text in the
        payload) filter it. With `full`, an entry also has the signed transaction as its client
        sent it (`tx`), the sender's key (`pub`), and `ready`: whether a block built now would take
        it (exec and transfer; null for query receipts). It is ready when each of the account's
        nonces before it is pooled once, no other pooled transaction has its nonce, and the
        account's credits pay for it and for those before it. The pool is what every node
        gossips: clients read it to show writes before their block (docs/MESSAGING.md §3), which
        may still be dropped or fail there."""
        where, args = [], []
        if kind is not None:
            where.append("m.kind::text = %s")
            args.append(kind)
        if acc_id is not None:
            where.append("m.acc_id = %s")
            args.append(acc_id)
        if contains is not None:
            where.append("strpos(m.tx ->> 'payload', %s) > 0")
            args.append(contains)
        cond = ("WHERE " + " AND ".join(where)) if where else ""
        if not full:
            return to_json(chain.rows(
                "SELECT encode(tx_hash, 'hex') AS tx_hash, kind::text, acc_id, nonce, received_at, "
                f"forwarded_at, last_error FROM node.mempool m {cond} ORDER BY received_at LIMIT %s",
                *args, limit))
        # One statement, so the pool and the ledger are read at the same moment. `p`: the
        # transactions of the senders that a block would apply in nonce order (build_block).
        return to_json(chain.rows(
            f"WITH m AS (SELECT * FROM node.mempool m {cond} ORDER BY received_at LIMIT %s), "
            "a AS (SELECT l.id, l.pub, l.nonce, sqlchain.spendable(l, sqlchain.block_height()) AS spendable "
            "      FROM sqlchain.ledger l WHERE l.id IN (SELECT acc_id FROM m)), "
            "p AS (SELECT q.acc_id, q.nonce, (q.tx ->> 'fee')::numeric + coalesce((q.tx ->> 'amount')::numeric, 0) AS cost "
            "      FROM node.mempool q JOIN a ON a.id = q.acc_id WHERE q.kind <> 'query' AND q.nonce > a.nonce) "
            "SELECT encode(m.tx_hash, 'hex') AS tx_hash, m.kind::text, m.acc_id, m.nonce, m.received_at, "
            "       m.forwarded_at, m.last_error, m.tx, a.pub, "
            "       CASE WHEN m.kind <> 'query' THEN coalesce(m.nonce > a.nonce AND ("
            "         SELECT count(*) = m.nonce - a.nonce AND count(DISTINCT p.nonce) = m.nonce - a.nonce "
            "                AND sum(p.cost) <= a.spendable "
            "           FROM p WHERE p.acc_id = m.acc_id AND p.nonce <= m.nonce), false) END AS ready "
            "FROM m LEFT JOIN a ON a.id = m.acc_id ORDER BY m.received_at",
            *args, limit))

    @app.get("/events")
    async def events(request: Request, kind: str | None = None, acc_id: int | None = None,
                     contains: list[str] | None = Query(None),
                     tables: str | None = Query(None, max_length=16384),
                     ping: float | None = Query(None, ge=live.MIN_PING, le=live.MAX_PING)):
        """What changes on this node, as it happens (Server-Sent Events, T44): `hello` {height,
        pow_hash} first, then `pool` {tx_hash, kind, acc_id, nonce} for each transaction new in
        the pool that matches the filters (as GET /mempool's; `contains` may be given several
        times: any of them), `rows` {height, pow_hash, tables} when a block imported here wrote
        to tables the client follows (`tables`: comma-separated schema_<id>.<table>; a stream
        with only `tables` gets no `pool` events), and `block` {height, pow_hash} when the tip
        changes. A comment line every `ping` seconds keeps the connection open: PING,
        or what the client asks for (a phone in the background, whose radio each line wakes, asks
        for fewer). The
        events name what changed; a client reads it as usual (GET /mempool, /log). None are kept
        for later: after a reconnection, read everything once again. A node streams to at most
        MAX_LISTENERS clients (503 busy past that)."""
        every = live.PING if ping is None else ping
        if contains is not None and (len(contains) > live.MAX_CONTAINS
                                     or any(not 1 <= len(c) <= 256 for c in contains)):
            raise ChainError("SQ001", f"contains: at most {live.MAX_CONTAINS} values of 1 to 256 characters")
        follow = None
        if tables is not None:
            follow = [t for t in tables.split(",") if t]
            if len(follow) > live.MAX_TABLES or not all(TABLE.fullmatch(t) for t in follow):
                raise ChainError("SQ001", f"tables: at most {live.MAX_TABLES} names schema_<id>.<table>, "
                                          "separated by commas")
        listener = node.events.listen(kind, acc_id, contains, follow)
        try:
            tip = await node.events.tip()
        except BaseException:
            node.events.leave(listener)
            raise

        async def gone():
            while (await request.receive())["type"] != "http.disconnect":
                pass

        async def stream():
            # The client going away is noticed at once, not at the next write (ASGI 2.4).
            left, get = asyncio.ensure_future(gone()), None
            try:
                yield sse("hello", {**(tip or {}), "period": live.PERIOD, "ping": every})
                while not listener.closed:
                    get = get or asyncio.ensure_future(listener.queue.get())
                    done, _ = await asyncio.wait((get, left), timeout=every,
                                                 return_when=asyncio.FIRST_COMPLETED)
                    if left in done:
                        break
                    if get in done:
                        event, get = get.result(), None
                        yield event
                    else:
                        yield ": ping\n\n"
            finally:
                for t in (left, get):
                    if t is not None:
                        t.cancel()
                node.events.leave(listener)

        return StreamingResponse(stream(), media_type="text/event-stream",
                                 headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"})

    # mining ----------------------------------------------------------------------------------

    @app.get("/mining/template")
    def template(miner_pub: str = Query(...)):
        """A block header to mine, built from this node's pool and signed by it: find a nonce
        with sha256(block_hash || nonce) below 2^256 / difficulty. The coinbase pays the block
        reward to miner_pub. Poll it: a new block_hash means start over."""
        return node.template(unhex(miner_pub, "miner_pub", 33))

    @app.post("/mining/submit")
    def mining_submit(body: dict = Body(...)):
        try:
            bh, nonce = unhex(str(body["block_hash"]), "block_hash", 32), int(body["nonce"])
        except (KeyError, TypeError, ValueError):
            raise ChainError("SQ010", "body must be {\"block_hash\", \"nonce\"}") from None
        t = chain.value("SELECT block FROM node.templates WHERE block_hash = %s", bh)
        if t is None:
            raise ChainError("SQ010", "unknown template (built by another node, or expired)")
        h = {**t["header"], "nonce": nonce, "pow_hash": pow_hash(bh, nonce).hex()}
        r = node.store({"header": h, "entries": t["entries"]}, "mined")
        if r.get("stored"):
            log.info("block %s %s mined", h["height"], h["pow_hash"][:16])
        return r

    # peer to peer ----------------------------------------------------------------------------

    @app.post("/p2p/block")
    def p2p_block(request: Request, block: dict = Body(...)):
        """A block from a peer (or anyone): stored if its header checks out, imported when it
        extends this node's chain; fork choice does the rest (consensus.py)."""
        return node.store(block, f"push:{request.client.host if request.client else '?'}")

    @app.post("/p2p/tx")
    def p2p_tx(tx: dict | list = Body(...)):
        """Transactions from another node's pool (one, or a list): checked and pooled here."""
        if isinstance(tx, dict):
            r = chain.call("pool_add", tx)
            node.events.kick()
            return r
        out = []
        for t in tx[:500]:
            try:
                out.append(chain.call("pool_add", t))
            except ChainError as e:
                out.append(e.to_json())
        node.events.kick()
        return out

    @app.post("/p2p/hello")
    def hello(request: Request, body: dict = Body(...)):
        """A node greets this one (sqlchaind/discovery.py). The answer signs the caller's challenge
        with this node's key, so the caller knows which node it reached, and says at which
        address the caller is seen. The caller's own URL (`url`, or `port` at that address) is a
        candidate peer here, listed once this node's daemon has greeted it back."""
        challenge = unhex(str(body.get("challenge", "")), "challenge", 32)
        st = chain.status()
        settings = node.settings()
        ip = request.client.host if request.client else None
        out = {"chain_id": st["chain_id"], "node_pub": st.get("node_pub"), "height": st["height"],
               "chain_work": st["chain_work"], "tip_hash": st["tip_hash"], "version": __version__,
               "url": settings.get("public_url") or settings.get("detected_url"), "your_ip": ip}
        if node.key is not None:
            out["sig"] = node.key.sign(hello_message(bytes.fromhex(st["chain_id"]), challenge)).hex()
        url, port = body.get("url"), body.get("port")
        cand = None
        if valid_url(url):
            cand = url.rstrip("/")
        elif isinstance(port, int) and 0 < port < 65536 and ip:
            cand = url_at(ip, port)
        if cand and chain.value("SELECT count(*) FROM node.peers WHERE chain_id IS NULL") < 100:
            chain.execute("INSERT INTO node.peers (url, source) VALUES (%s, 'hello') ON CONFLICT DO NOTHING", cand)
        return out

    @app.get("/p2p/nodes")
    def p2p_nodes(target: str | None = None, limit: int = Query(16, ge=1, le=32)):
        """Kademlia's FIND_NODE: the verified peers closest to `target` (a 32-byte node id, hex:
        sha256 of a node_pub) by XOR distance; without a target, those seen last."""
        rows = chain.rows(
            "SELECT url, node_pub, node_id, height, chain_work, last_seen FROM node.peers "
            "WHERE failures < 3 AND chain_id IS NOT NULL AND node_pub IS NOT NULL "
            "ORDER BY last_seen DESC NULLS LAST LIMIT 1000")
        if target is not None:
            t = unhex(target, "target", 32)
            rows.sort(key=lambda r: distance(t, bytes(r["node_id"])))
        return to_json([{k: r[k] for k in ("url", "node_pub", "height", "chain_work", "last_seen")}
                        for r in rows[:limit]])

    # faucet ----------------------------------------------------------------------------------

    @app.get("/faucet")
    def faucet_info():
        """The faucet of this node, if it runs one: its key, how much it sends per request, its
        budget per minute and what is left of it now."""
        if node.faucet is None:
            raise ChainError("no_faucet", "this node runs no faucet")
        return node.faucet.info()

    @app.post("/faucet")
    def faucet(request: Request, body: dict = Body(...)):
        """Credits for a new account: {"pub": "<hex>"} → 202 {"status": "pending", "tx_hash",
        "amount"} (sqlchaind/faucet.py)."""
        if node.faucet is None:
            raise ChainError("no_faucet", "this node runs no faucet")
        pub = unhex(str(body.get("pub", "")), "pub", 33)
        r = node.faucet.fund(pub, request.client.host if request.client else "?")
        node.events.kick()
        return JSONResponse(r, status_code=202)

    @app.get("/peers")
    def peers(limit: int = Query(50, ge=1, le=200)):
        return to_json(chain.rows(
            "SELECT url, node_pub, height, chain_work, last_seen FROM node.peers "
            "WHERE failures < 3 AND chain_id IS NOT NULL ORDER BY last_seen DESC NULLS LAST LIMIT %s", limit))

    @app.post("/peers")
    def announce(body: dict = Body(...)):
        """A node announces its public URL (POST /p2p/hello does this too). It is listed once the
        network daemon has greeted it and found the same chain."""
        url = str(body.get("url", "")).rstrip("/")
        if not valid_url(url):
            raise ChainError("SQ001", "url must be an http(s) URL")
        unverified = chain.value("SELECT count(*) FROM node.peers WHERE chain_id IS NULL")
        if unverified >= 100:
            raise ChainError("SQ008", "too many unverified peers; try later")
        chain.execute("INSERT INTO node.peers (url, source) VALUES (%s, 'announce') ON CONFLICT DO NOTHING", url)
        return {"accepted": True}

    return app

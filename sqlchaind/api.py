"""API daemon: HTTP/JSON in front of one node's database (D2).

Clients (wallets, the Android app, miners, other nodes) talk to this; PostgreSQL itself only
listens on localhost. Everything a client sends is either signed (transactions), checked by the
database (proofs of work), or read-only. Run with `python -m sqlchaind api`.
"""

from __future__ import annotations

import logging
import re
import threading
import time
from typing import Any

import httpx
from fastapi import Body, FastAPI, Query, Request
from fastapi.responses import JSONResponse

from . import __version__
from .db import Chain, ChainError
from .keys import Key
from .tx import seal_message

log = logging.getLogger("sqlchaind.api")

MAX_BODY = 1 << 20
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
    """What the handlers need: the database, node settings (cached briefly), the producer key
    (producers only) and an HTTP client for the upstream node (followers only)."""

    def __init__(self, chain: Chain, key: Key | None = None, http: httpx.Client | None = None):
        self.chain, self.key = chain, key
        self.http = http or httpx.Client(timeout=15)
        self._settings: dict[str, str] = {}
        self._settings_at = 0.0
        self._lock = threading.Lock()

    def settings(self) -> dict[str, str]:
        with self._lock:
            if time.monotonic() - self._settings_at > 2:
                rows = self.chain.rows("SELECT key, value FROM node.settings")
                self._settings = {r["key"]: r["value"] for r in rows}
                self._settings_at = time.monotonic()
            return self._settings

    @property
    def role(self) -> str:
        return self.settings().get("role", "producer")

    @property
    def node_pub(self) -> str | None:
        return self.settings().get("node_pub")

    def upstream(self) -> str | None:
        """Where a follower sends what it cannot handle itself: the configured upstream, else
        the most recently seen producer among its peers."""
        url = self.settings().get("upstream_url")
        if url:
            return url.rstrip("/")
        return self.chain.value(
            "SELECT url FROM node.peers WHERE role = 'producer' AND failures < 3 "
            "ORDER BY last_seen DESC NULLS LAST LIMIT 1")

    def require(self, role: str) -> None:
        if self.role != role:
            raise ChainError("SQ008", f"this node is a {self.role}; this needs the {role}")


def create_app(node: Node) -> FastAPI:
    app = FastAPI(title="SQLChain node", version=__version__)
    chain = node.chain

    @app.exception_handler(ChainError)
    def chain_error(_: Request, e: ChainError):
        return JSONResponse(e.to_json(), status_code=e.http_status)

    @app.middleware("http")
    async def limit_body(request: Request, call_next):
        n = request.headers.get("content-length")
        if n and n.isdigit() and int(n) > MAX_BODY:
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
        s["version"] = __version__
        s["signing"] = node.role == "producer" and node.key is not None
        s["peers"] = chain.value("SELECT count(*) FROM node.peers WHERE failures < 3")
        if node.role == "follower":
            s["upstream"] = node.upstream()
        if node.settings().get("sync_error"):
            s["sync_error"] = node.settings()["sync_error"]
        return s

    @app.get("/genesis")
    def genesis():
        """The genesis document of this chain, rebuilt from block 0, so new nodes can join."""
        b0 = chain.rows("SELECT ts FROM sqlchain.blocks WHERE height = 0")
        if not b0:
            raise ChainError("SQ008", "this node has no genesis block")
        allocations = chain.rows(
            "SELECT to_pub AS pub, amount AS credits FROM sqlchain.tx_log "
            "WHERE height = 0 AND kind = 'genesis' AND nonce > 0 ORDER BY nonce")
        return {"timestamp": b0[0]["ts"],
                "config": chain.value("SELECT config FROM sqlchain.chain_state"),
                "allocations": to_json(allocations)}

    @app.get("/headers")
    def headers(from_: int = Query(0, alias="from", ge=0), limit: int = Query(100, ge=1, le=1000)):
        return chain.value(
            "SELECT coalesce(jsonb_agg(sqlchain.block_json(b) ORDER BY height), '[]') FROM "
            "(SELECT * FROM sqlchain.blocks WHERE height >= %s AND pow_hash IS NOT NULL "
            " ORDER BY height LIMIT %s) b", from_, limit)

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
        """An account by id or public key (hex), with what it can spend now and the next nonce
        to use (counting transactions waiting in this node's pool). A follower answers with its
        upstream's view, which is ahead of its own; from its own only if the upstream is down."""
        if node.role == "follower" and (up := node.upstream()):
            try:
                r = node.http.get(f"{up}/account/{ref}", timeout=5)
                if r.status_code in (200, 404):
                    body = r.json()
                    if r.status_code == 200:
                        pooled = chain.value("SELECT max(nonce) FROM node.mempool WHERE acc_id = %s "
                                             "AND kind <> 'query'", body["id"]) or 0
                        body["next_nonce"] = max(body["next_nonce"], pooled + 1)
                        body["source"] = "upstream"
                    return JSONResponse(body, status_code=r.status_code)
            except (httpx.HTTPError, ValueError, KeyError):
                pass
        if ref.isdigit():
            rows = chain.rows("SELECT * FROM sqlchain.ledger WHERE id = %s", int(ref))
        else:
            rows = chain.rows("SELECT * FROM sqlchain.ledger WHERE pub = %s", unhex(ref, "pub", 33))
        if not rows:
            raise ChainError("SQ003", f"no account {ref}")
        a = rows[0]
        h = chain.value("SELECT open_height FROM sqlchain.chain_state")
        pooled = chain.value("SELECT max(nonce) FROM node.mempool WHERE acc_id = %s AND kind <> 'query'",
                             a["id"]) or 0
        a["spendable"] = max(0, a["credits"] - max(0, h - 1 - a["rent_paid_height"]) * a["rent_per_block"])
        a["next_nonce"] = max(a["nonce"], pooled) + 1
        a["source"] = "local"
        return to_json(a)

    @app.post("/tx")
    def submit(tx: dict = Body(...)):
        """Send a signed transaction. The producer executes it now and returns the outcome; a
        follower serves queries addressed to it (fee_to = its node_pub) and forwards the rest."""
        if node.role == "follower":
            if tx.get("kind") == "query" and tx.get("fee_to") and node.node_pub and \
                    tx["fee_to"].removeprefix("0x").lower() == node.node_pub.lower():
                return chain.call("serve_query", tx)
            return forward(tx)
        try:
            return chain.call("submit_tx", tx)
        except ChainError as e:
            if e.code != "SQ005":
                raise
            r = chain.call("pool_add", tx)          # nonce ahead: wait for its turn
            return JSONResponse({"status": "pooled", "tx_hash": r["tx_hash"], "reason": e.message},
                                status_code=202)

    def forward(tx: dict):
        up = node.upstream()
        if up:
            try:
                r = node.http.post(f"{up}/tx", json=tx)
                return JSONResponse(r.json(), status_code=r.status_code,
                                    headers={"X-Forwarded-To": up})
            except (httpx.HTTPError, ValueError) as e:
                log.warning("upstream %s unreachable (%s); pooling the transaction", up, e)
        r = chain.call("pool_add", tx)              # the network daemon forwards it later
        return JSONResponse({"status": "pooled", "tx_hash": r["tx_hash"]}, status_code=202)

    @app.get("/tx/{tx_hash}")
    def tx_status(tx_hash: str):
        h = unhex(tx_hash, "tx_hash", 32)
        e = chain.value("SELECT sqlchain.entry_json(l) FROM sqlchain.tx_log l WHERE tx_hash = %s", h)
        if e is not None:
            return {"in": "log", "entry": e}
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
    def mempool(limit: int = Query(100, ge=1, le=1000)):
        return to_json(chain.rows(
            "SELECT encode(tx_hash, 'hex') AS tx_hash, kind::text, acc_id, nonce, received_at, "
            "forwarded_at, last_error FROM node.mempool ORDER BY received_at LIMIT %s", limit))

    # mining (producer) -----------------------------------------------------------------------

    @app.get("/mining/template")
    def template():
        """The sealed block to mine, signed by the producer."""
        node.require("producer")
        t = chain.call("get_block_template")
        if "producer_sig" not in t:
            if node.key is None:
                raise ChainError("SQ008", "this producer has no key to sign blocks (start the API with --key-file)")
            msg = seal_message(bytes.fromhex(t["block_hash"]), bytes.fromhex(t["ledger_hash"]))
            t = chain.call("sign_block", t["height"], node.key.sign(msg).hex())
        return t

    @app.post("/mining/submit")
    def mining_submit(body: dict = Body(...)):
        node.require("producer")
        try:
            height, pub, nonce = int(body["height"]), str(body["miner_pub"]), int(body["nonce"])
        except (KeyError, TypeError, ValueError):
            raise ChainError("SQ010", "body must be {\"height\", \"miner_pub\", \"nonce\"}") from None
        r = chain.call("submit_block", height, pub, nonce)
        log.info("block %s mined by %s", height, pub[:16])
        return r

    # peer to peer ----------------------------------------------------------------------------

    @app.post("/p2p/tx")
    def p2p_tx(tx: dict = Body(...)):
        """A transaction from another node's pool: checked and pooled here."""
        return chain.call("pool_add", tx)

    @app.get("/peers")
    def peers(limit: int = Query(50, ge=1, le=200)):
        return to_json(chain.rows(
            "SELECT url, role, height, last_seen FROM node.peers WHERE failures < 3 AND chain_id IS NOT NULL "
            "ORDER BY last_seen DESC NULLS LAST LIMIT %s", limit))

    @app.post("/peers")
    def announce(body: dict = Body(...)):
        """A node announces its public URL. It is listed once the network daemon has reached it
        and found the same chain."""
        url = str(body.get("url", "")).rstrip("/")
        if not re.match(r"^https?://[A-Za-z0-9.\-\[\]:]+(:\d+)?(/[\w\-./]*)?$", url) or len(url) > 200:
            raise ChainError("SQ001", "url must be an http(s) URL")
        unverified = chain.value("SELECT count(*) FROM node.peers WHERE chain_id IS NULL")
        if unverified >= 100:
            raise ChainError("SQ008", "too many unverified peers; try later")
        chain.execute("INSERT INTO node.peers (url) VALUES (%s) ON CONFLICT DO NOTHING", url)
        return {"accepted": True}

    return app

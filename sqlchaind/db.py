"""Database access for the daemons: a connection pool as `sqlchain_node`, chain calls, errors."""

from __future__ import annotations

import json
from typing import Any

import psycopg
from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool

DEFAULT_DSN = "postgresql://sqlchain_node@127.0.0.1:5400/sqlchain"

# SQLSTATE class SQ (raised by the chain functions in db/) → HTTP status.
HTTP_STATUS = {
    "SQ001": 400,  # malformed
    "SQ002": 400,  # bad signature
    "SQ003": 404,  # unknown account
    "SQ004": 409,  # stale: nonce used, query outside its window
    "SQ005": 202,  # nonce ahead: pooled until its turn
    "SQ006": 402,  # fee too low
    "SQ007": 402,  # not enough credits
    "SQ008": 403,  # not allowed on this node (setting, pruned block)
    "SQ009": 409,  # duplicate
    "SQ010": 422,  # bad mining request
    "SQ011": 422,  # invalid block
    "SQ012": 409,  # block does not extend the tip (stored for fork choice instead)
    "SQ013": 422,  # ran out of time where the block was built: not included
    "SQ014": 422,  # block dated too far ahead of this node's clock: not stored, send it later
    "not_found": 404,
    "no_faucet": 404,      # this node runs no faucet
    "rate_limited": 429,   # the faucet's budget per minute, or per key or address, is spent
    "faucet_empty": 503,   # the faucet's key has too few credits
    "busy": 503,           # too many clients listen to GET /events
}


class ChainError(Exception):
    """An error raised by a chain function (SQLSTATE `code`) or by the database itself."""

    def __init__(self, code: str, message: str):
        super().__init__(f"{code}: {message}")
        self.code, self.message = code, message

    @property
    def http_status(self) -> int:
        if self.code in HTTP_STATUS:
            return HTTP_STATUS[self.code]
        if self.code in ("57014",):          # query_canceled (timeout)
            return 408
        if self.code.startswith(("08", "57P")) or self.code in ("unavailable", "55000", "3D000"):
            return 503                       # down, restarting, or swapping in a checkpoint copy
        if self.code.startswith("42"):       # syntax error or access rule violation
            return 400
        return 500

    def to_json(self) -> dict:
        return {"error": {"code": self.code, "message": self.message}}


class Chain:
    """Calls the chain's SQL entry points. Every call is its own transaction (autocommit,
    READ COMMITTED), as the entry points require. Connections are checked before use: a
    reorganisation replaces the database and closes them (checkpoint.py)."""

    def __init__(self, dsn: str = DEFAULT_DSN, min_size: int = 1, max_size: int = 8):
        self.dsn = dsn
        self.pool = ConnectionPool(dsn, min_size=min_size, max_size=max_size, open=True,
                                   kwargs={"autocommit": True}, timeout=10,
                                   check=ConnectionPool.check_connection)

    def close(self) -> None:
        self.pool.close()

    def _run(self, sql: str, args=(), rows=False):
        try:
            with self.pool.connection() as conn:
                cur = conn.cursor(row_factory=dict_row) if rows else conn.cursor()
                cur.execute(sql, args)
                if cur.description is None:      # a statement without a result
                    return None
                if rows:
                    return cur.fetchall()
                r = cur.fetchone()
                return r[0] if r else None
        except psycopg.Error as e:               # includes pool timeouts and lost connections
            diag = getattr(e, "diag", None)
            code = (diag.sqlstate if diag else None) or "unavailable"
            msg = (diag.message_primary if diag else None) or str(e).strip()
            raise ChainError(code, msg) from None

    def call(self, fn: str, *args) -> Any:
        """SELECT sqlchain.fn(args); dicts and lists are passed as JSON."""
        args = [json.dumps(a) if isinstance(a, (dict, list)) else a for a in args]
        return self._run(f"SELECT sqlchain.{fn}({', '.join(['%s'] * len(args))})", args)

    def rows(self, sql: str, *args) -> list[dict]:
        return self._run(sql, args, rows=True)

    def value(self, sql: str, *args) -> Any:
        return self._run(sql, args)

    def execute(self, sql: str, *args) -> None:
        self._run(sql, args)

    # helpers -------------------------------------------------------------------------------

    def status(self) -> dict:
        return self.call("status")

    def setting(self, key: str, default: str | None = None) -> str | None:
        v = self.value("SELECT value FROM node.settings WHERE key = %s", key)
        return default if v is None else v

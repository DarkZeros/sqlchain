"""Client for a node's API: builds, signs and sends transactions, reads the chain.

    c = Client("http://127.0.0.1:8400", Key.from_mnemonic(index=1))
    c.exec("CREATE TABLE notes(body text)")             # pooled: {"status": "pending", "dry_run"}
    c.exec("INSERT INTO notes VALUES ('hi')", wait=True)  # … until a block includes it
    c.query("SELECT * FROM notes")          # paid read, served by this node at once
    c.read("SELECT count(*) FROM ledger")   # free read, if the node allows it
    c.transfer(other_pub, 1000)
"""

from __future__ import annotations

import json
import os
import time
from collections.abc import Iterable, Iterator
from typing import Any

import httpx

from .keys import Key
from .tx import Tx, unhex


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(f"{code}: {message} (HTTP {status})")
        self.status, self.code, self.message = status, code, message


class Client:
    def __init__(self, url: str, key: Key | None = None, http: httpx.Client | None = None):
        self.url = url.rstrip("/")
        self.key = key
        self.http = http or httpx.Client(timeout=30)
        self._status: dict | None = None
        self._next_nonce: int | None = None

    def close(self) -> None:
        self.http.close()

    def __enter__(self) -> "Client":
        return self

    def __exit__(self, *exc) -> None:
        self.close()

    # HTTP ------------------------------------------------------------------------------------

    def _check(self, r: httpx.Response) -> Any:
        try:
            body = r.json()
        except ValueError:
            body = None
        if r.status_code >= 400:
            err = (body or {}).get("error") if isinstance(body, dict) else None
            if err:
                raise ApiError(r.status_code, err.get("code", "?"), err.get("message", ""))
            raise ApiError(r.status_code, "http", r.text[:200])
        return body

    def get(self, path: str, **params) -> Any:
        return self._check(self.http.get(self.url + path, params={k: v for k, v in params.items() if v is not None}))

    def post(self, path: str, body: Any) -> Any:
        return self._check(self.http.post(self.url + path, json=body))

    # chain -----------------------------------------------------------------------------------

    def status(self, refresh: bool = True) -> dict:
        if refresh or self._status is None:
            self._status = self.get("/status")
        return self._status

    @property
    def chain_id(self) -> bytes:
        return bytes.fromhex(self.status(refresh=False)["chain_id"])

    @property
    def config(self) -> dict:
        return self.status(refresh=False)["config"]

    def account(self, ref: str | int | bytes | None = None) -> dict | None:
        """An account by id or public key; this client's own by default. None if it has none."""
        if ref is None:
            ref = self.key.pub
        if isinstance(ref, bytes):
            ref = ref.hex()
        try:
            return self.get(f"/account/{ref}")
        except ApiError as e:
            if e.code == "SQ003":
                return None
            raise

    def min_fee(self, kind: str, payload: str = "") -> int:
        c = self.config
        return c[f"min_fee_{kind}"] + len(payload.encode()) * c["fee_per_byte"]

    def log(self, **params) -> list:
        return self.get("/log", **params)

    def block(self, height: int) -> dict:
        return self.get(f"/blocks/{height}")

    def tx_status(self, tx_hash: str) -> dict:
        return self.get(f"/tx/{tx_hash}")

    def mempool(self, **params) -> list:
        """GET /mempool: the node's pool (filters `kind`, `acc_id`, `contains`; `full=True` adds
        each signed transaction, its sender's key and whether a block would take it now)."""
        return self.get("/mempool", **params)

    def events(self, read_timeout: float = 60, **params) -> Iterator[tuple[str, dict]]:
        """GET /events: (event, data) as the node sends them (`hello` first, then `pool` and
        `block`, and `rows`), until the connection ends or the caller closes the generator. The
        filters are GET /mempool's (`kind`, `acc_id`, `contains`, here a list: any of them) and
        `tables` (comma-separated schema_<id>.<table>: `rows` when a block writes to them). Raises ApiError if the node refuses, and
        httpx.ReadTimeout if nothing, not even a ping, comes for `read_timeout` seconds."""
        params = {k: v for k, v in params.items() if v is not None}
        with self.http.stream("GET", self.url + "/events", params=params,
                              timeout=httpx.Timeout(10, read=read_timeout)) as r:
            if r.status_code >= 400:
                r.read()
                self._check(r)
            yield from parse_sse(r.iter_lines())

    def read(self, sql: str) -> dict:
        return self.post("/read", {"sql": sql})

    # transactions ----------------------------------------------------------------------------

    def build(self, kind: str, payload: str = "", fee: int | None = None, nonce: int | None = None,
              **kw) -> Tx:
        if self.key is None:
            raise ValueError("this client has no key")
        acc = self.account()
        if acc is None:
            raise ApiError(404, "SQ003", "this key has no account yet: someone has to send it credits")
        if fee is None:
            fee = self.min_fee(kind, payload)
        if kind == "query":
            st = self.status()
            kw.setdefault("ref_height", st["open_height"])
            if "fee_to" not in kw:
                if not st.get("node_pub"):
                    raise ApiError(503, "SQ008", "this node has no node_pub: it serves no queries")
                kw["fee_to"] = bytes.fromhex(st["node_pub"])     # paid to the node that serves it
            if nonce is None:
                nonce = int.from_bytes(os.urandom(7), "big")   # any unused value
        elif nonce is None:
            nonce = max(acc["next_nonce"], self._next_nonce or 0)
        for k in ("fee_to", "to_pub"):
            if isinstance(kw.get(k), str):
                kw[k] = unhex(kw[k])
        return Tx(kind, acc["id"], nonce, fee, payload, **kw).sign(self.key, self.chain_id)

    def send(self, tx: Tx, wait: bool = False, timeout: float = 120.0) -> dict:
        """POST /tx. An exec or transfer is pending until a block includes it; with `wait`, this
        returns then: {"status", "error", "height", "seq", "tx_hash", "result"}, where `result`
        is the dry run's (the rows as the node computed them when it was sent)."""
        r = self.post("/tx", tx.to_json())
        if tx.kind == "query":
            return r
        self._next_nonce = max(self._next_nonce or 0, tx.nonce + 1)
        if not wait:
            return r
        e = self.wait(r["tx_hash"], timeout)
        out = {k: e[k] for k in ("status", "error", "height", "seq", "tx_hash") if k in e}
        if e["status"] == "ok" and "result" in r.get("dry_run", {}):
            out["result"] = r["dry_run"]["result"]
        return out

    def wait(self, tx_hash: str, timeout: float = 120.0, confirmations: int = 1, poll: float = 0.5) -> dict:
        """The log entry of a transaction once it has `confirmations`. Raises ApiError if the
        node dropped it (never valid, timed out where a block was built, or replaced)."""
        deadline = time.monotonic() + timeout
        while True:
            try:
                st = self.tx_status(tx_hash)
            except ApiError as e:
                if e.code == "not_found":
                    raise ApiError(410, "dropped", f"transaction {tx_hash} is neither in a block nor "
                                                   "in the pool: it will not be included") from None
                raise
            if st["in"] == "block" and st["confirmations"] >= confirmations:
                return st["entry"]
            if time.monotonic() > deadline:
                raise ApiError(504, "timeout", f"transaction {tx_hash} is not in a block after {timeout:.0f} s")
            time.sleep(poll)

    def exec(self, sql: str, wait: bool = False, timeout: float = 120.0, **kw) -> dict:
        return self.send(self.build("exec", sql, **kw), wait, timeout)

    def query(self, sql: str, **kw) -> dict:
        return self.send(self.build("query", sql, **kw))

    def transfer(self, to: bytes | str, amount: int, wait: bool = False, timeout: float = 120.0,
                 **kw) -> dict:
        to_pub = unhex(to) if isinstance(to, str) else to
        return self.send(self.build("transfer", to_pub=to_pub, amount=amount, **kw), wait, timeout)

    def faucet(self, to: bytes | str | None = None, wait: bool = False, timeout: float = 120.0) -> dict:
        """Ask the node's faucet for credits for `to` (default: this client's key)."""
        to_pub = unhex(to) if isinstance(to, str) else (to or self.key.pub)
        r = self.post("/faucet", {"pub": to_pub.hex()})
        return self.wait(r["tx_hash"], timeout) if wait else r

    # mining ----------------------------------------------------------------------------------

    def template(self, miner_pub: bytes) -> dict:
        return self.get("/mining/template", miner_pub=miner_pub.hex())

    def submit_block(self, block_hash: str, nonce: int) -> dict:
        return self.post("/mining/submit", {"block_hash": block_hash, "nonce": nonce})


def parse_sse(lines: Iterable[str]) -> Iterator[tuple[str, dict]]:
    """Server-Sent Events from their lines: (event, JSON data) for each one. Comment lines
    (pings) and fields other than event and data are skipped."""
    event, data = None, []
    for line in lines:
        line = line.rstrip("\r")
        if line == "":
            if event is not None or data:
                yield event or "message", json.loads("\n".join(data) or "{}")
            event, data = None, []
        elif line.startswith(":"):
            continue
        else:
            name, _, value = line.partition(":")
            value = value.removeprefix(" ")
            if name == "event":
                event = value
            elif name == "data":
                data.append(value)

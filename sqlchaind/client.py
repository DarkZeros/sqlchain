"""Client for a node's API: builds, signs and sends transactions, reads the chain.

    c = Client("http://127.0.0.1:8400", Key.from_mnemonic(index=1))
    c.exec("CREATE TABLE notes(body text)")
    c.query("SELECT * FROM notes")          # paid read, served by this node
    c.read("SELECT count(*) FROM ledger")   # free read, if the node allows it
    c.transfer(other_pub, 1000)
"""

from __future__ import annotations

import os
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
            if "fee_to" not in kw and st.get("node_pub"):
                kw["fee_to"] = bytes.fromhex(st["node_pub"])     # paid to the node that serves it
            if nonce is None:
                nonce = int.from_bytes(os.urandom(7), "big")   # any unused value
        elif nonce is None:
            nonce = max(acc["next_nonce"], self._next_nonce or 0)
        for k in ("fee_to", "to_pub"):
            if isinstance(kw.get(k), str):
                kw[k] = unhex(kw[k])
        return Tx(kind, acc["id"], nonce, fee, payload, **kw).sign(self.key, self.chain_id)

    def send(self, tx: Tx) -> dict:
        r = self.post("/tx", tx.to_json())
        if tx.kind != "query":
            self._next_nonce = max(self._next_nonce or 0, tx.nonce + 1)
        return r

    def exec(self, sql: str, **kw) -> dict:
        return self.send(self.build("exec", sql, **kw))

    def query(self, sql: str, **kw) -> dict:
        return self.send(self.build("query", sql, **kw))

    def transfer(self, to: bytes | str, amount: int, **kw) -> dict:
        to_pub = unhex(to) if isinstance(to, str) else to
        return self.send(self.build("transfer", to_pub=to_pub, amount=amount, **kw))

    # mining ----------------------------------------------------------------------------------

    def template(self) -> dict:
        return self.get("/mining/template")

    def submit_block(self, height: int, miner_pub: bytes, nonce: int) -> dict:
        return self.post("/mining/submit", {"height": height, "miner_pub": miner_pub.hex(), "nonce": nonce})

"""Faucet (T81): a node option that sends credits to new accounts on request.

    python -m sqlchaind node … --faucet-key-file faucet.key --faucet-amount 1000000000 \\
                               --faucet-per-minute 10000000000

`POST /faucet {"pub": "<33-byte key, hex>"}` makes the node sign a transfer of `amount` credits
from the faucet's key to that key (creating its account) and pool it, as a wallet would. The
answer is the pooled transfer: {"status": "pending", "tx_hash", "amount"}; GET /tx/{tx_hash}
tells when a block includes it.

Limits:
- at most `per_minute` credits a minute, over all requests (a token bucket: it refills at that
  rate, and holds at most one minute's worth);
- one request per key per hour, and none for a key that can already spend `amount`;
- at most PER_ADDRESS_HOUR requests per hour from one client address.

The faucet's key needs credits: mine to it (`sqlchaind miner --key-file faucet.key`), or send it
some. It may be the node's own key, which collects the node's fees.
"""

from __future__ import annotations

import logging
import math
import threading
import time
from collections import deque

from .db import Chain, ChainError
from .keys import Key, valid_pub
from .tx import Tx

log = logging.getLogger("sqlchaind.faucet")

PUB_COOLDOWN = 3600.0
PER_ADDRESS_HOUR = 20


class Faucet:
    def __init__(self, chain: Chain, key: Key, amount: int, per_minute: int, clock=time.monotonic):
        if amount <= 0:
            raise ValueError("the faucet amount must be positive")
        if per_minute < amount:
            raise ValueError("the faucet's credits per minute must be at least its amount")
        self.chain, self.key, self.amount, self.per_minute = chain, key, amount, per_minute
        self.pub = key.pub
        self.clock = clock
        self.tokens = float(per_minute)
        self.updated = clock()
        self._funded: dict[bytes, float] = {}
        self._by_address: dict[str, deque[float]] = {}
        self._lock = threading.Lock()

    def _refill(self, now: float) -> None:
        self.tokens = min(float(self.per_minute), self.tokens + (now - self.updated) * self.per_minute / 60)
        self.updated = now
        for pub in [p for p, t in self._funded.items() if now - t >= PUB_COOLDOWN]:
            del self._funded[pub]
        for addr in list(self._by_address):
            q = self._by_address[addr]
            while q and now - q[0] >= 3600:
                q.popleft()
            if not q:
                del self._by_address[addr]

    def info(self) -> dict:
        with self._lock:
            self._refill(self.clock())
            return {"pub": self.pub.hex(), "amount": self.amount, "per_minute": self.per_minute,
                    "available": int(self.tokens)}

    def fund(self, pub: bytes, address: str) -> dict:
        if not valid_pub(pub):
            raise ChainError("SQ001", "pub must be a compressed secp256k1 public key (33 bytes, hex)")
        if pub == self.pub:
            raise ChainError("SQ001", "the faucet does not send credits to itself")
        with self._lock:
            now = self.clock()
            self._refill(now)
            if pub in self._funded:
                wait = PUB_COOLDOWN - (now - self._funded[pub])
                raise ChainError("rate_limited", f"this key got credits from the faucet less than an hour "
                                                 f"ago; try again in {math.ceil(wait / 60)} min")
            recent = self._by_address.get(address, ())
            if len(recent) >= PER_ADDRESS_HOUR:
                raise ChainError("rate_limited", "too many faucet requests from this address; try again later")
            if self.tokens < self.amount:
                wait = (self.amount - self.tokens) * 60 / self.per_minute
                raise ChainError("rate_limited", f"the faucet gives at most {self.per_minute} credits a "
                                                 f"minute; try again in {math.ceil(wait)} s")
            st = self.chain.status()
            open_height = st["open_height"]
            them = self._account(pub)
            if them is not None and self._spendable(them, open_height) >= self.amount:
                raise ChainError("rate_limited", "this account already has credits")
            me = self._account(self.pub)
            if me is None:
                raise ChainError("faucet_empty", "the faucet's key has no account yet")
            pooled = self.chain.rows(
                "SELECT nonce, tx FROM node.mempool WHERE acc_id = %s AND kind <> 'query'", me["id"])
            nonce = me["nonce"] + 1
            used = {r["nonce"] for r in pooled}
            while nonce in used:                  # the next nonce no pooled transaction holds
                nonce += 1
            committed = sum(int(r["tx"].get("amount") or 0) + int(r["tx"].get("fee") or 0) for r in pooled)
            fee = st["config"]["min_fee_transfer"]
            if self._spendable(me, open_height) - committed < self.amount + fee:
                raise ChainError("faucet_empty", "the faucet has run out of credits")
            tx = Tx("transfer", me["id"], nonce, fee, to_pub=pub, amount=self.amount)
            r = self.chain.call("submit_tx", tx.sign(self.key, bytes.fromhex(st["chain_id"])).to_json())
            self.tokens -= self.amount
            self._funded[pub] = now
            self._by_address.setdefault(address, deque()).append(now)
        log.info("faucet: %d credits to %s (%s), tx %s", self.amount, pub.hex(), address, r["tx_hash"])
        return {"status": "pending", "tx_hash": r["tx_hash"], "amount": self.amount, "to_pub": pub.hex()}

    def _account(self, pub: bytes) -> dict | None:
        rows = self.chain.rows("SELECT id, credits, nonce, rent_per_block, rent_paid_height "
                               "FROM sqlchain.ledger WHERE pub = %s", pub)
        return rows[0] if rows else None

    @staticmethod
    def _spendable(a: dict, open_height: int) -> int:
        return max(0, a["credits"] - max(0, open_height - 1 - a["rent_paid_height"]) * a["rent_per_block"])

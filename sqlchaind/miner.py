"""Miner (T37): template → proof of work on several cores → submit, in a loop against a
producer's API. Run with `python -m sqlchaind miner --api URL --key-index N`.

The work: find a nonce such that sha256(block_hash || ledger_hash || miner_pub || nonce) has
`difficulty` leading zero bits; the coinbase pays the miner_pub. Each worker scans its own
nonce range; the template is checked every `poll` seconds and the search restarts when the
block was mined by someone else.
"""

from __future__ import annotations

import hashlib
import logging
import multiprocessing as mp
import os
import struct
import time

from .client import ApiError, Client

log = logging.getLogger("sqlchaind.miner")

CHUNK = 1 << 16


def search(prefix: bytes, difficulty: int, start: int, step: int, found, stop) -> None:
    """Worker: scan nonces start, start + step, … until one is found or `stop` is set."""
    base = hashlib.sha256(prefix)
    target = 1 << (256 - difficulty)
    pack = struct.Struct(">q").pack
    nonce = start
    while not stop.is_set():
        for _ in range(CHUNK):
            h = base.copy()
            h.update(pack(nonce))
            if int.from_bytes(h.digest(), "big") < target:
                found.put(nonce)
                return
            nonce += step
            if nonce >= 1 << 63:
                return


def solve(block_hash: bytes, ledger_hash: bytes, miner_pub: bytes, difficulty: int,
          workers: int = 1, is_stale=None, poll: float = 1.0) -> int | None:
    """Find a nonce with `workers` processes. Returns None if `is_stale()` becomes true first."""
    prefix = block_hash + ledger_hash + miner_pub
    if workers <= 1 and is_stale is None:
        found = _Box()
        search(prefix, difficulty, 0, 1, found, _Never())
        return found.value
    # Not "fork": copying a process that has threads (an API server, a test) can deadlock.
    ctx = mp.get_context("spawn" if os.name == "nt" else "forkserver")
    found, stop = ctx.Queue(), ctx.Event()
    seed = int.from_bytes(os.urandom(4), "big") << 24    # different miners scan different ranges
    procs = [ctx.Process(target=search, args=(prefix, difficulty, seed + i, workers, found, stop), daemon=True)
             for i in range(workers)]
    for p in procs:
        p.start()
    try:
        while True:
            try:
                return found.get(timeout=poll)
            except Exception:                    # queue.Empty
                if is_stale is not None and is_stale():
                    return None
    finally:
        stop.set()
        for p in procs:
            p.join(timeout=2)
            if p.is_alive():
                p.terminate()


class Miner:
    def __init__(self, client: Client, miner_pub: bytes, workers: int = 1, poll: float = 1.0):
        self.client, self.miner_pub, self.workers, self.poll = client, miner_pub, workers, poll
        self.mined = 0

    def mine_one(self) -> dict | None:
        """Mine the current template; None if it went stale (mined by someone else)."""
        t = self.client.template()
        started = time.time()

        def stale() -> bool:
            try:
                return self.client.template()["height"] != t["height"]
            except Exception:
                return False

        nonce = solve(bytes.fromhex(t["block_hash"]), bytes.fromhex(t["ledger_hash"]), self.miner_pub,
                      t["difficulty"], self.workers, stale, self.poll)
        if nonce is None:
            log.info("block %s was mined elsewhere", t["height"])
            return None
        try:
            r = self.client.submit_block(t["height"], self.miner_pub, nonce)
        except ApiError as e:
            log.warning("block %s refused: %s", t["height"], e)
            return None
        self.mined += 1
        log.info("mined block %s (difficulty %s, %d entries) in %.1fs", t["height"], t["difficulty"],
                 t["n_entries"], time.time() - started)
        return r

    def run(self, blocks: int | None = None) -> None:
        while blocks is None or self.mined < blocks:
            try:
                self.mine_one()
            except (ApiError, OSError) as e:
                log.warning("%s; retrying in 5 s", e)
                time.sleep(5)
            except Exception as e:                   # httpx errors
                log.warning("%s; retrying in 5 s", e)
                time.sleep(5)


class _Box:
    """A queue stand-in for the single-process search."""
    value = None

    def put(self, v):
        self.value = v


class _Never:
    def is_set(self):
        return False

"""Miner (T37): template → proof of work on several cores → submit, in a loop against a node's
API. Run with `python -m sqlchaind miner --api URL --key-index N`.

The work: find a nonce such that sha256(block_hash || nonce) is below 2^256 / difficulty, which
takes `difficulty` hashes on average.
The node built the block (its key signs the header and gets its share of the fees); the coinbase
pays the block reward to the miner's key. The template is polled every `poll` seconds: when the
node hands out another one (a new tip, new transactions), the search starts over on it.
"""

from __future__ import annotations

import hashlib
import logging
import multiprocessing as mp
import os
import struct
import threading
import time

from .client import ApiError, Client
from .tx import pow_target

log = logging.getLogger("sqlchaind.miner")

CHUNK = 1 << 16


def search(prefix: bytes, difficulty: int, start: int, step: int, found, stop) -> None:
    """Worker: scan nonces start, start + step, … until one is found or `stop` is set."""
    base = hashlib.sha256(prefix)
    target = pow_target(difficulty)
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


def solve(block_hash: bytes, difficulty: int, workers: int = 1, is_stale=None,
          poll: float = 1.0) -> int | None:
    """Find a nonce, in this process or in `workers` processes. Returns None if `is_stale()`
    becomes true first (it is asked every `poll` seconds)."""
    seed = int.from_bytes(os.urandom(4), "big") << 24    # different miners scan different ranges
    if workers <= 1:
        return _search_here(block_hash, difficulty, seed, is_stale, poll)
    # Not "fork": copying a process that has threads (an API server, a test) can deadlock.
    ctx = mp.get_context("spawn" if os.name == "nt" else "forkserver")
    found, stop = ctx.Queue(), ctx.Event()
    procs = [ctx.Process(target=search, args=(block_hash, difficulty, seed + i, workers, found, stop), daemon=True)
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


def _search_here(prefix: bytes, difficulty: int, start: int, is_stale, poll: float) -> int | None:
    found, last = _Box(), time.monotonic()
    nonce = start
    while True:
        search(prefix, difficulty, nonce, 1, found, _Once())
        if found.value is not None:
            return found.value
        nonce += CHUNK
        if is_stale is not None and time.monotonic() - last >= poll:
            last = time.monotonic()
            if is_stale():
                return None


class Miner:
    def __init__(self, client: Client, miner_pub: bytes, workers: int = 1, poll: float = 1.0):
        self.client, self.miner_pub, self.workers, self.poll = client, miner_pub, workers, poll
        self.mined = 0

    def mine_one(self) -> dict | None:
        """Mine the node's current template; None if it was replaced before a nonce was found."""
        t = self.client.template(self.miner_pub)
        started = time.time()

        def stale() -> bool:
            try:
                return self.client.template(self.miner_pub)["block_hash"] != t["block_hash"]
            except Exception:
                return False

        nonce = solve(bytes.fromhex(t["block_hash"]), t["difficulty"], self.workers, stale, self.poll)
        if nonce is None:
            log.debug("template for block %s replaced", t["height"])
            return None
        try:
            r = self.client.submit_block(t["block_hash"], nonce)
        except ApiError as e:
            log.warning("block %s refused: %s", t["height"], e)
            return None
        self.mined += 1
        log.info("mined block %s (difficulty %s, %d entries) in %.1fs", t["height"], t["difficulty"],
                 t["n_entries"], time.time() - started)
        return r

    def run(self, blocks: int | None = None, stop: threading.Event | None = None) -> None:
        while (blocks is None or self.mined < blocks) and not (stop and stop.is_set()):
            try:
                self.mine_one()
            except Exception as e:                   # API errors, httpx errors, OSError
                log.warning("%s; retrying in 5 s", e)
                (stop or threading.Event()).wait(5)


class _Box:
    """A queue stand-in for the single-process search."""
    value = None

    def put(self, v):
        self.value = v


class _Once:
    """Lets search() scan one chunk."""

    def __init__(self):
        self.calls = 0

    def is_set(self):
        self.calls += 1
        return self.calls > 1

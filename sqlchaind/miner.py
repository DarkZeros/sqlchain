"""Miner (T37): template → proof of work → submit, in a loop against a node's API. Run with
`python -m sqlchaind miner --api URL --key-index N`.

The work: find a nonce such that sha256(block_hash || nonce) is below 2^256 / difficulty, which
takes `difficulty` hashes on average.
The node built the block (its key signs the header and gets its share of the fees); the coinbase
pays the block reward to the miner's key. The template is polled every `poll` seconds: when the
node hands out another one (a new tip, new transactions), the search starts over on it.

The search runs in the compiled code of powsearch.c when a C compiler is available (about 20 MH/s
per core with AVX2), in `workers` threads. Otherwise it falls back to Python (under 1 MH/s per
core), in `workers` processes. A `Throttle` keeps a miner light: at most `rate` hashes per second,
or a share of each worker's core (`cpu`).
"""

from __future__ import annotations

import hashlib
import logging
import multiprocessing as mp
import os
import queue
import struct
import threading
import time
from dataclasses import dataclass

from . import powsearch
from .client import ApiError, Client
from .tx import pow_target

log = logging.getLogger("sqlchaind.miner")

CHUNK = 1 << 16          # nonces per round of the Python search
REGION = 1 << 44         # nonces each native worker owns (days of work at 20 MH/s)
SLICE = 0.025            # seconds of native search between checks for a stop or a pause


@dataclass
class Throttle:
    """How hard to mine. `rate`: at most this many hashes per second, over all workers. `cpu`:
    the share (0 < cpu <= 1) of its core each worker may use. Both may be given."""

    rate: float | None = None
    cpu: float | None = None

    def __post_init__(self):
        if self.rate is not None and self.rate <= 0:
            raise ValueError("rate must be positive")
        if self.cpu is not None and not 0 < self.cpu <= 1:
            raise ValueError("cpu must be in (0, 1]")

    def pause(self, hashes: int, busy: float, workers: int) -> float:
        """Seconds a worker sleeps after `hashes` hashes that took `busy` seconds."""
        wait = 0.0
        if self.rate:
            wait = max(wait, hashes * workers / self.rate - busy)
        if self.cpu and self.cpu < 1:
            wait = max(wait, busy * (1 - self.cpu) / self.cpu)
        return wait

    def max_chunk(self, workers: int) -> int | None:
        """The most nonces a worker hashes between pauses, so that it pauses at least twice a
        second instead of sleeping for long."""
        return max(1, int(self.rate / workers / 2)) if self.rate else None


class HashMeter:
    """Hashes counted by the workers; `rate()` is the hash rate over the last `window` seconds."""

    def __init__(self, window: float = 30.0):
        self.window = window
        self.total = 0
        self._marks: list[tuple[float, int]] = [(time.monotonic(), 0)]
        self._lock = threading.Lock()

    def add(self, n: int) -> None:
        with self._lock:
            self.total += n
            now = time.monotonic()
            if now - self._marks[-1][0] >= 1:
                self._marks.append((now, self.total))
                while len(self._marks) > 2 and now - self._marks[1][0] > self.window:
                    self._marks.pop(0)

    def rate(self) -> float:
        with self._lock:
            t0, n0 = self._marks[0]
            dt = time.monotonic() - t0
            return (self.total - n0) / dt if dt > 0 else 0.0


def python_chunk(throttle: Throttle | None, workers: int) -> int:
    """Nonces a Python worker hashes between checks for a stop or a pause."""
    return min(CHUNK, (throttle.max_chunk(workers) if throttle else None) or CHUNK)


def search(prefix: bytes, difficulty: int, start: int, step: int, found, stop,
           throttle: Throttle | None = None, workers: int = 1, counter=None) -> None:
    """Python worker: scan nonces start, start + step, … until one is found or `stop` is set.
    `counter` (a shared integer) counts the hashes."""
    base = hashlib.sha256(prefix)
    target = pow_target(difficulty)
    pack = struct.Struct(">q").pack
    nonce = start
    chunk = python_chunk(throttle, workers)
    while not stop.is_set():
        t0 = time.perf_counter()
        for _ in range(chunk):
            h = base.copy()
            h.update(pack(nonce))
            if int.from_bytes(h.digest(), "big") < target:
                found.put(nonce)
                return
            nonce += step
            if nonce >= powsearch.MAX_NONCE:
                return
        if counter is not None:
            with counter.get_lock():
                counter.value += chunk
        if throttle is not None:
            wait = throttle.pause(chunk, time.perf_counter() - t0, workers)
            if wait > 0:
                time.sleep(wait)


def solve(block_hash: bytes, difficulty: int, workers: int = 1, is_stale=None, poll: float = 1.0,
          throttle: Throttle | None = None, meter: HashMeter | None = None,
          native: bool | None = None) -> int | None:
    """Find a nonce, with `workers` threads (native search) or processes (Python). Returns None
    if `is_stale()` becomes true first (it is asked every `poll` seconds). `native`: None uses the
    compiled search when it is available, False never does."""
    seed = int.from_bytes(os.urandom(7), "big")          # different miners scan different ranges
    lib = powsearch.load() if native is not False else None
    if native and lib is None:
        raise RuntimeError("the native search is not available")
    if lib is not None:
        return _solve_native(lib, block_hash, difficulty, max(1, workers), seed, is_stale, poll, throttle, meter)
    seed <<= 4
    if workers <= 1:
        return _search_here(block_hash, difficulty, seed, is_stale, poll, throttle, meter)
    # Not "fork": copying a process that has threads (an API server, a test) can deadlock.
    ctx = mp.get_context("spawn" if os.name == "nt" else "forkserver")
    found, stop, counter = ctx.Queue(), ctx.Event(), ctx.Value("q", 0)
    procs = [ctx.Process(target=search, args=(block_hash, difficulty, seed + i, workers, found, stop,
                                              throttle, workers, counter), daemon=True)
             for i in range(workers)]
    for p in procs:
        p.start()
    counted = 0

    def count() -> None:
        nonlocal counted
        if meter is not None:
            n = counter.value
            meter.add(n - counted)
            counted = n

    try:
        while True:
            try:
                return found.get(timeout=poll)
            except Exception:                    # queue.Empty
                count()
                if is_stale is not None and is_stale():
                    return None
    finally:
        stop.set()
        for p in procs:
            p.join(timeout=2)
            if p.is_alive():
                p.terminate()


def _solve_native(lib: powsearch.Native, block_hash: bytes, difficulty: int, workers: int, seed: int,
                  is_stale, poll: float, throttle: Throttle | None, meter: HashMeter | None) -> int | None:
    target = pow_target(difficulty)
    found: queue.Queue[int] = queue.Queue()
    stop = threading.Event()
    cap = throttle.max_chunk(workers) if throttle else None

    def work(i: int) -> None:
        nonce, end = seed + i * REGION, seed + (i + 1) * REGION
        chunk = 1 << 14
        while not stop.is_set() and nonce < end:
            n = min(chunk, end - nonce)
            t0 = time.perf_counter()
            r = lib.search(block_hash, target, nonce, n)
            busy = time.perf_counter() - t0
            if meter is not None:
                meter.add(n if r is None else r - nonce + 1)
            if r is not None:
                found.put(r)
                stop.set()
                return
            nonce += n
            # About SLICE seconds per call: quick to stop, cheap to call.
            chunk = max(1 << 10, min(1 << 26, int(n * SLICE / max(busy, 1e-6))))
            if cap:
                chunk = min(chunk, cap)
            if throttle is not None:
                wait = throttle.pause(n, busy, workers)
                if wait > 0:
                    stop.wait(wait)

    threads = [threading.Thread(target=work, args=(i,), daemon=True, name=f"pow{i}") for i in range(workers)]
    for t in threads:
        t.start()
    try:
        while True:
            try:
                return found.get(timeout=poll)
            except queue.Empty:
                if not any(t.is_alive() for t in threads):
                    return None                  # every region scanned (never in practice)
                if is_stale is not None and is_stale():
                    return None
    finally:
        stop.set()
        for t in threads:
            t.join(timeout=2)


def _search_here(prefix: bytes, difficulty: int, start: int, is_stale, poll: float,
                 throttle: Throttle | None, meter: HashMeter | None) -> int | None:
    found, last = _Box(), time.monotonic()
    nonce = start
    chunk = python_chunk(throttle, 1)
    while True:
        search(prefix, difficulty, nonce, 1, found, _Once(), throttle)
        if found.value is not None:
            if meter is not None:
                meter.add(found.value - nonce + 1)
            return found.value
        if meter is not None:
            meter.add(chunk)
        nonce += chunk
        if is_stale is not None and time.monotonic() - last >= poll:
            last = time.monotonic()
            if is_stale():
                return None


def benchmark(seconds: float = 3.0, workers: int = 1, native: bool | None = None,
              throttle: Throttle | None = None) -> float:
    """Hashes per second of this machine's search (nothing is found: the target is 0)."""
    meter = HashMeter(window=seconds + 1)
    end = time.monotonic() + seconds
    # Difficulty 2^256 makes the target 1: practically never met, so the search runs until stale.
    solve(hashlib.sha256(b"benchmark").digest(), 1 << 256, workers, lambda: time.monotonic() >= end,
          poll=0.1, throttle=throttle, meter=meter, native=native)
    return meter.total / seconds


def describe_rate(h: float) -> str:
    for unit, scale in (("GH/s", 1e9), ("MH/s", 1e6), ("kH/s", 1e3)):
        if h >= scale:
            return f"{h / scale:.1f} {unit}"
    return f"{h:.0f} H/s"


class Miner:
    def __init__(self, client: Client, miner_pub: bytes, workers: int = 1, poll: float = 1.0,
                 throttle: Throttle | None = None, native: bool | None = None, report_every: float = 60.0):
        self.client, self.miner_pub, self.workers, self.poll = client, miner_pub, workers, poll
        self.throttle, self.native = throttle, native
        self.meter = HashMeter()
        self.mined = 0
        self.report_every = report_every
        self._reported = time.monotonic()

    def mine_one(self) -> dict | None:
        """Mine the node's current template; None if it was replaced before a nonce was found."""
        t = self.client.template(self.miner_pub)
        started = time.time()

        def stale() -> bool:
            if time.monotonic() - self._reported >= self.report_every:
                self._reported = time.monotonic()
                log.info("hashing at %s on block %s (difficulty %s)", describe_rate(self.meter.rate()),
                         t["height"], t["difficulty"])
            try:
                return self.client.template(self.miner_pub)["block_hash"] != t["block_hash"]
            except Exception:
                return False

        nonce = solve(bytes.fromhex(t["block_hash"]), t["difficulty"], self.workers, stale, self.poll,
                      self.throttle, self.meter, self.native)
        if nonce is None:
            log.debug("template for block %s replaced", t["height"])
            return None
        try:
            r = self.client.submit_block(t["block_hash"], nonce)
        except ApiError as e:
            log.warning("block %s refused: %s", t["height"], e)
            return None
        self.mined += 1
        log.info("mined block %s (difficulty %s, %d entries) in %.1fs at %s", t["height"], t["difficulty"],
                 t["n_entries"], time.time() - started, describe_rate(self.meter.rate()))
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

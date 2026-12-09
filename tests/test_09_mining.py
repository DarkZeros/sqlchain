"""The miner's proof-of-work search: the compiled search (sqlchaind/powsearch.c) hashes and finds
nonces exactly as the Python one does; without a compiler, or turned off, the miner falls back
to Python; the throttle (--rate, --cpu) holds; the command line reads hash rates."""

import hashlib
import struct
import subprocess
import sys
import time

import pytest

from conftest import ROOT
from sqlchaind import powsearch
from sqlchaind.__main__ import hash_rate
from sqlchaind.miner import HashMeter, Throttle, benchmark, solve
from sqlchaind.tx import meets_difficulty, pow_hash

PREFIX = hashlib.sha256(b"test_09_mining").digest()


def py_hash(prefix: bytes, nonce: int) -> bytes:
    return hashlib.sha256(prefix + struct.pack(">q", nonce)).digest()


def first_below(prefix: bytes, target: int, start: int, count: int) -> int | None:
    return next((n for n in range(start, start + count)
                 if int.from_bytes(py_hash(prefix, n), "big") < target), None)


@pytest.fixture(scope="module")
def native():
    lib = powsearch.load()
    if lib is None:
        pytest.skip("no C compiler: the native search cannot be built here")
    return lib


@pytest.fixture
def fresh_loader(monkeypatch, tmp_path):
    """powsearch.load() as on a new machine: nothing built or loaded yet, an empty cache."""
    monkeypatch.setattr(powsearch, "_loaded", False)
    monkeypatch.setenv("XDG_CACHE_HOME", str(tmp_path))
    yield
    powsearch._loaded = False


def test_native_hash_is_sha256_of_prefix_and_nonce(native):
    for nonce in (0, 1, 255, 256, (1 << 32) - 1, 1 << 32, (1 << 32) + 1, (1 << 62) + 12345,
                  (1 << 63) - 1, -1, -(1 << 63)):
        assert native.hash(PREFIX, nonce) == py_hash(PREFIX, nonce), nonce
    # The same as the chain's own definition of a block's proof of work.
    assert native.hash(PREFIX, 42) == pow_hash(PREFIX, 42)


@pytest.mark.parametrize("start", [0, 5, (1 << 32) - 300, (1 << 40) + 3])
def test_native_search_finds_the_first_nonce(native, start):
    """The lowest nonce in the range that meets the target, as a scan in Python finds it; the
    ranges include one across 2^32 (the carry into the nonce's upper word)."""
    target = (1 << 256) // 500
    count = 20_000
    assert native.search(PREFIX, target, start, count) == first_below(PREFIX, target, start, count)


def test_native_search_range_and_limits(native):
    target = (1 << 256) // 500
    want = first_below(PREFIX, target, 0, 20_000)
    assert native.search(PREFIX, target, 0, want) is None            # the range ends just before it
    assert native.search(PREFIX, target, 0, want + 1) == want
    assert native.search(PREFIX, 1 << 256, 77, 10) == 77             # every hash meets it
    assert native.search(PREFIX, 0, 0, 10_000) is None               # none does
    with pytest.raises(ValueError):
        native.search(PREFIX, target, (1 << 63) - 5, 100)            # past the largest nonce


def test_solve_finds_valid_nonces_native_and_python(native):
    for use_native, workers in ((True, 1), (True, 3), (False, 1)):
        h = hashlib.sha256(f"block {use_native} {workers}".encode()).digest()
        nonce = solve(h, 5000, workers=workers, native=use_native)
        assert nonce is not None and meets_difficulty(pow_hash(h, nonce), 5000)


def test_native_turned_off_falls_back_to_python(fresh_loader, monkeypatch):
    monkeypatch.setenv("SQLCHAIN_NATIVE_MINER", "0")
    assert powsearch.load() is None
    with pytest.raises(RuntimeError):
        solve(PREFIX, 10, native=True)                                 # asked for, not available
    nonce = solve(PREFIX, 1000)                                        # Python, silently
    assert meets_difficulty(pow_hash(PREFIX, nonce), 1000)


def test_no_compiler_falls_back_to_python(fresh_loader, monkeypatch, tmp_path):
    monkeypatch.setenv("CC", str(tmp_path / "no-such-cc"))
    assert powsearch.load() is None
    nonce = solve(PREFIX, 1000)
    assert meets_difficulty(pow_hash(PREFIX, nonce), 1000)


def test_a_bad_build_is_refused(fresh_loader, monkeypatch, native):
    """A library that hashes differently from hashlib is not used."""
    monkeypatch.setattr(powsearch.Native, "hash", lambda self, prefix, nonce: bytes(32))
    assert powsearch.load() is None


def test_build_is_cached(fresh_loader, native):
    first = powsearch._build()
    mtime = first.stat().st_mtime_ns
    assert powsearch._build() == first and first.stat().st_mtime_ns == mtime


def test_throttle_rate(native):
    """--rate: at most that many hashes a second, over all workers (native threads; the Python
    search in this process, whose chunks the rate also caps)."""
    for use_native, workers, rate in ((True, 2, 300_000), (False, 1, 20_000)):
        h = benchmark(1.5, workers=workers, native=use_native, throttle=Throttle(rate=rate))
        assert 0.4 * rate < h < 1.25 * rate, (use_native, h)


def test_throttle_cpu_share():
    """--cpu: a worker sleeps (1 - cpu) / cpu of the time it hashed."""
    t = Throttle(cpu=0.25)
    assert t.pause(1000, 0.1, 1) == pytest.approx(0.3)
    assert Throttle(rate=1000).pause(500, 0.1, 2) == pytest.approx(0.9)   # 500 × 2 workers at 1000/s
    assert Throttle(rate=1000, cpu=0.5).pause(10, 0.2, 1) == pytest.approx(0.2)
    assert Throttle(rate=1000).max_chunk(2) == 250
    for bad in ({"rate": 0}, {"cpu": 0}, {"cpu": 1.5}):
        with pytest.raises(ValueError):
            Throttle(**bad)


def test_cpu_share_lowers_the_rate(native):
    full = benchmark(1.0, native=True)
    quarter = benchmark(1.5, native=True, throttle=Throttle(cpu=0.25))
    assert quarter < 0.5 * full


def test_hash_meter():
    m = HashMeter(window=5)
    m.add(1000)
    time.sleep(0.2)
    assert 0 < m.rate() <= 1000 / 0.2 + 1 and m.total == 1000


def test_hash_rate_argument():
    assert hash_rate("500") == 500 and hash_rate("500k") == 500_000
    assert hash_rate("2M") == 2_000_000 and hash_rate("1.5G") == 1.5e9 and hash_rate("3 MH/s") == 3e6
    for bad in ("fast", "-1k", "0"):
        with pytest.raises(Exception):
            hash_rate(bad)


def test_miner_benchmark_command():
    r = subprocess.run([sys.executable, "-m", "sqlchaind", "miner", "--benchmark", "--rate", "200k"],
                       cwd=ROOT, capture_output=True, text=True, timeout=60)
    assert r.returncode == 0, r.stderr
    assert "H/s" in r.stdout

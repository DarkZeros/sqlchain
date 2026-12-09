"""Fast proof-of-work search: powsearch.c, compiled on first use and called through ctypes.

The C search hashes 8 nonces at a time with vector instructions and reuses the work that is the
same for every nonce (docs in powsearch.c). One core does roughly 20 MH/s with AVX2, against
under 1 MH/s for the Python loop in miner.py. ctypes releases the GIL during the call, so threads
search in parallel.

The library is built with the system's C compiler (`cc`, or $CC) for the CPU it runs on
(-march=native) and kept in ~/.cache/sqlchain (or $XDG_CACHE_HOME/sqlchain), under a name that
changes with the source, the compiler and the machine. It is checked against hashlib before use.
Without a compiler, or with SQLCHAIN_NATIVE_MINER=0, `load()` returns None and the miner uses
Python.
"""

from __future__ import annotations

import ctypes
import hashlib
import logging
import os
import platform
import shutil
import struct
import subprocess
import tempfile
import threading
from pathlib import Path

log = logging.getLogger("sqlchaind.powsearch")

SOURCE = Path(__file__).with_name("powsearch.c")
MAX_NONCE = 1 << 63

_lock = threading.Lock()
_loaded: "Native | None | bool" = False         # False: not tried yet


class Native:
    """The compiled search."""

    def __init__(self, path: Path):
        lib = ctypes.CDLL(str(path))
        lib.sqlchain_pow_search.restype = ctypes.c_int64
        lib.sqlchain_pow_search.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_int64, ctypes.c_int64]
        lib.sqlchain_pow_hash.restype = None
        lib.sqlchain_pow_hash.argtypes = [ctypes.c_char_p, ctypes.c_int64, ctypes.c_char_p]
        lib.sqlchain_pow_lanes.restype = ctypes.c_int
        self.path, self._lib = path, lib
        self.lanes = lib.sqlchain_pow_lanes()

    def search(self, prefix: bytes, target: int, start: int, count: int) -> int | None:
        """The first nonce in start .. start + count - 1 with sha256(prefix || nonce) < target."""
        if len(prefix) != 32:
            raise ValueError("prefix must be 32 bytes")
        if not 0 <= start or start + count + self.lanes > MAX_NONCE or count <= 0:
            raise ValueError("nonce range out of bounds")
        if target >= 1 << 256:                  # difficulty 1: every hash is below 2^256
            return start
        n = self._lib.sqlchain_pow_search(prefix, target.to_bytes(32, "big"), start, count)
        return None if n < 0 else n

    def hash(self, prefix: bytes, nonce: int) -> bytes:
        out = ctypes.create_string_buffer(32)
        self._lib.sqlchain_pow_hash(prefix, nonce, out)
        return out.raw


def load() -> Native | None:
    """The native search, built if needed; None if it is turned off or cannot be built."""
    global _loaded
    with _lock:
        if _loaded is False:
            _loaded = None
            if os.environ.get("SQLCHAIN_NATIVE_MINER", "1") != "0":
                try:
                    _loaded = _check(Native(_build()))
                except Exception as e:                   # no compiler, a failed build or check
                    log.warning("native proof-of-work search unavailable (%s); using Python", e)
        return _loaded


def cache_dir() -> Path:
    base = os.environ.get("XDG_CACHE_HOME") or os.path.join(os.path.expanduser("~"), ".cache")
    return Path(base) / "sqlchain"


def _compiler() -> str:
    cc = os.environ.get("CC") or shutil.which("cc") or shutil.which("gcc") or shutil.which("clang")
    if not cc:
        raise RuntimeError("no C compiler (cc, gcc or clang)")
    return cc


def _build() -> Path:
    cc = _compiler()
    src = SOURCE.read_bytes()
    version = subprocess.run([cc, "--version"], capture_output=True, text=True).stdout
    cpu = ""
    try:                                          # -march=native depends on the CPU
        cpu = next(line for line in Path("/proc/cpuinfo").read_text().splitlines() if line.startswith("flags"))
    except (OSError, StopIteration):
        pass
    key = hashlib.sha256(src + version.encode() + platform.machine().encode() + cpu.encode()).hexdigest()[:16]
    out = cache_dir() / f"powsearch-{key}.so"
    if out.exists():
        return out
    out.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=out.parent, suffix=".so")
    os.close(fd)
    try:
        errors = ""
        for arch in (["-march=native"], []):      # some compilers do not know -march=native
            r = subprocess.run([cc, "-O3", *arch, "-shared", "-fPIC", "-o", tmp, str(SOURCE)],
                               capture_output=True, text=True)
            if r.returncode == 0:
                os.replace(tmp, out)              # atomic: other miners may build it at the same time
                log.info("built the native proof-of-work search: %s", out)
                return out
            errors = r.stderr.strip()[-500:]
        raise RuntimeError(f"{cc} failed: {errors}")
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)


def _check(native: Native) -> Native:
    """Refuse a library that does not hash as hashlib does, or misses an easy nonce."""
    prefix = hashlib.sha256(b"SQLCHAIN/powsearch/check").digest()
    for nonce in (0, 1, 7, (1 << 32) - 1, 1 << 32, (1 << 62) + 12345):
        if native.hash(prefix, nonce) != hashlib.sha256(prefix + struct.pack(">q", nonce)).digest():
            raise RuntimeError("the compiled search hashes differently from hashlib")
    target = -(-(1 << 256) // 1000)
    want = next(n for n in range(1 << 20)
                if int.from_bytes(hashlib.sha256(prefix + struct.pack(">q", n)).digest(), "big") < target)
    if native.search(prefix, target, 0, 1 << 20) != want:
        raise RuntimeError("the compiled search missed a valid nonce")
    return native

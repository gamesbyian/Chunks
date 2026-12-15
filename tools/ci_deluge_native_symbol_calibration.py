#!/usr/bin/env python3
"""Calibrate private, bounded native symbolization without a real daemon crash."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import unittest

HEADER = b"Current thread's C stack trace (most recent call first):"
FRAME = re.compile(rb'  Binary file "([^"\r\n]{1,500})", at ([A-Za-z0-9_.$@]{0,500})([+-])0x([0-9a-f]{1,16}) \[0x[0-9a-f]{1,16}\]')
MAX_TRACE = 128 * 1024
MARKERS = {b"chunks_calibration_enter": "exported-marker",
           b"chunks_calibration_inner": "private-marker"}
C_SOURCE = """
#include <signal.h>
static __attribute__((noinline)) void chunks_calibration_inner(void) {
    raise(SIGSEGV);
}
__attribute__((visibility("default"),noinline))
void chunks_calibration_enter(void) { chunks_calibration_inner(); }
"""
CHILD = """
import ctypes, faulthandler, resource, sys
resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
faulthandler.enable()
ctypes.CDLL(sys.argv[1]).chunks_calibration_enter()
raise SystemExit(3)
"""

def require(condition, message):
    if not condition:
        raise ValueError(message)

def classify(raw, expected_path, status, resolve):
    """Only exact owned module frames; never emit paths, offsets or symbol text."""
    empty = {"state": "unavailable", "markers": [], "anonymous_frames": 0}
    if status != -signal.SIGSEGV or len(raw) > MAX_TRACE:
        return empty
    lines = raw.splitlines()
    fatal = [i for i, row in enumerate(lines) if row == b"Fatal Python error: Segmentation fault"]
    heads = [i for i, row in enumerate(lines) if row == HEADER]
    if len(fatal) != 1 or len(heads) != 1 or fatal[0] >= heads[0]:
        return empty
    markers = set()
    own = anonymous = 0
    for row in lines[heads[0]+1:heads[0]+101]:
        # Keep the documented contiguous frame block. An unknown module is
        # still a frame, but must never provide a path to the symbolizer.
        if not row.startswith(b"  Binary file "):
            break
        match = FRAME.fullmatch(row)
        if not match or match[1] != expected_path:
            continue
        own += 1
        symbol, sign, offset = match[2], match[3], match[4]
        if not symbol and sign == b"+":
            anonymous += 1
            symbol = resolve(int(offset, 16))
        if symbol in MARKERS:
            markers.add(MARKERS[symbol])
    return {"state": "observed" if own else "unavailable",
            "markers": sorted(markers), "anonymous_frames": anonymous}

def command(args, timeout=30):
    return subprocess.run(args, check=True, timeout=timeout, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL).stdout

def run_calibration():
    require(sys.platform == "linux" and os.environ.get("GITHUB_ACTIONS") == "true",
            "hosted disposable Linux only")
    require(sys.version_info >= (3, 14), "CPython native stack unavailable")
    require(command(["git", "rev-parse", "HEAD"]).decode().strip() == os.environ["GITHUB_SHA"],
            "source identity mismatch")
    receipt = {"schema": 1, "source_sha": os.environ["GITHUB_SHA"],
               "source_tree": command(["git", "rev-parse", "HEAD^{tree}"]).decode().strip(),
               "run_id": os.environ["GITHUB_RUN_ID"], "attempt": os.environ["GITHUB_RUN_ATTEMPT"],
               "python": list(sys.version_info[:2]), "arms": {}}
    with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as tmp:
        root = Path(tmp)
        src = root / "calibration.c"
        src.write_text(C_SOURCE)
        full = root / "debug.so"
        stripped = root / "stripped.so"
        command(["cc", "-shared", "-fPIC", "-g", "-O0", "-fno-omit-frame-pointer",
                 "-fno-optimize-sibling-calls", "-o", str(full), str(src)])
        command(["objcopy", "--strip-all", str(full), str(stripped)])
        for arm, library in (("debug", full), ("stripped", stripped)):
            log = root / (arm + ".log")
            with log.open("wb") as stream:
                child = subprocess.run([sys.executable, "-c", CHILD, str(library)],
                                       stdout=subprocess.DEVNULL, stderr=stream,
                                       timeout=15, check=False)
            require(log.stat().st_size <= MAX_TRACE, "native trace exceeds bound")
            def resolve(offset):
                result = command(["addr2line", "-f", "-e", str(library), hex(offset)], timeout=5)
                return result.splitlines()[0] if result.splitlines() else b""
            observed = classify(log.read_bytes(), os.fsencode(library), child.returncode, resolve)
            require(child.returncode == -signal.SIGSEGV, "owned signal outcome unavailable")
            require(observed["state"] == "observed" and observed["anonymous_frames"] > 0,
                    "owned native frames unavailable")
            expected = ["exported-marker", "private-marker"] if arm == "debug" else ["exported-marker"]
            require(observed["markers"] == expected, "native symbol discrimination failed")
            receipt["arms"][arm] = {"signal_exit": 139,
                "elf_sha256": hashlib.sha256(library.read_bytes()).hexdigest(), **observed}
    print("CHUNKS_NATIVE_SYMBOL_CALIBRATION:", json.dumps(receipt, sort_keys=True))

def distro_probe():
    # A capability census, not a crash. Read the exact imported distro
    # binding and its package-owned native dependency; publish no symbol names.
    require(sys.platform == "linux" and os.environ.get("GITHUB_ACTIONS") == "true",
            "hosted disposable Linux only")
    require(command(["git", "rev-parse", "HEAD"]).decode().strip() == os.environ["GITHUB_SHA"],
            "source identity mismatch")
    import libtorrent
    binding = Path(libtorrent.__file__).resolve()
    require(binding.is_file() and binding.is_relative_to(Path("/usr/lib/python3/dist-packages")),
            "unexpected binding origin")
    package = "libtorrent-rasterbar2.0t64"
    native = [Path(x).resolve() for x in command(["dpkg-query", "-L", package]).decode().splitlines()
              if re.search(r"/libtorrent-rasterbar\.so\.[0-9.]+$", x) and Path(x).is_file()]
    require(len(set(native)) == 1, "native package identity ambiguous")
    lib = native[0]
    linkage = command(["ldd", str(binding)]).decode()
    linked = [Path(m[1]).resolve() for line in linkage.splitlines()
              if (m := re.match(r"\s*libtorrent-rasterbar\.so\.[0-9.]+ => (/\S+) ", line))]
    require(linked == [lib], "binding native linkage mismatch")
    def inventory(path):
        symbols = command(["nm", "-D", "-C", "--defined-only", str(path)])
        return {"sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                "exported_wait_for_alert": bool(re.search(
                    rb"(?m)^[0-9a-f]+ [A-Za-z] libtorrent::session_handle::wait_for_alert\(", symbols))}
    versions = {}
    for name in ("python3-libtorrent", package):
        version = command(["dpkg-query", "-W", "-f=${Version}", name]).decode().strip()
        require(re.fullmatch(r"[A-Za-z0-9.+:~_-]{1,128}", version), "package identity unavailable")
        versions[name] = version
    require(re.fullmatch(r"2\.0\.[0-9]+(?:\.[0-9]+)*", libtorrent.version), "unexpected runtime")
    print("CHUNKS_NATIVE_SYMBOL_DISTRO:", json.dumps({
        "source_sha": os.environ["GITHUB_SHA"], "source_tree": command(
            ["git", "rev-parse", "HEAD^{tree}"]).decode().strip(),
        "run_id": os.environ["GITHUB_RUN_ID"], "attempt": os.environ["GITHUB_RUN_ATTEMPT"],
        "runtime_version": libtorrent.version, "packages": versions,
        "binding": inventory(binding), "native": inventory(lib)}, sort_keys=True))

class Controls(unittest.TestCase):
    path = b"/fixture/lib.so"
    header = b"Fatal Python error: Segmentation fault\n" + HEADER + b"\n"
    def frame(self, symbol, path=None):
        return b'  Binary file "' + (path or self.path) + b'", at ' + symbol + b'+0x123 [0x456]\n'
    def test_owned_exported_and_resolved(self):
        raw = self.header + self.frame(b"chunks_calibration_enter") + self.frame(b"")
        result = classify(raw, self.path, -signal.SIGSEGV,
                          lambda offset: b"chunks_calibration_inner" if offset == 0x123 else b"")
        self.assertEqual(result["markers"], ["exported-marker", "private-marker"])
        self.assertEqual(result["anonymous_frames"], 1)
    def test_stripped_and_unowned(self):
        raw = self.header + self.frame(b"", b"/unowned/private.so") + self.frame(b"")
        offsets = []
        result = classify(raw, self.path, -signal.SIGSEGV, lambda x: offsets.append(x) or b"??")
        self.assertEqual(offsets, [0x123])
        self.assertEqual(result["markers"], [])
    def test_wrong_exit_or_duplicate_header(self):
        raw = self.header + self.frame(b"chunks_calibration_enter")
        for payload, status in [(raw, 0), (raw + self.header, -signal.SIGSEGV),
                                (HEADER + b"\n" + raw, -signal.SIGSEGV)]:
            self.assertEqual(classify(payload, self.path, status, lambda x: b"")["state"], "unavailable")
    def test_bound_and_noncontiguous(self):
        raw = self.header + self.frame(b"unknown") * 100 + self.frame(b"chunks_calibration_enter")
        self.assertEqual(classify(raw, self.path, -signal.SIGSEGV, lambda x: b"")["markers"], [])
        raw = self.header + b"unrelated content\n" + self.frame(b"chunks_calibration_enter")
        self.assertEqual(classify(raw, self.path, -signal.SIGSEGV, lambda x: b"")["state"], "unavailable")

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("self-test", "calibrate", "distro"))
    mode = parser.parse_args().mode
    if mode == "self-test":
        unittest.main(argv=[sys.argv[0]])
    else:
        try:
            (run_calibration if mode == "calibrate" else distro_probe)()
        except (ValueError, OSError, subprocess.SubprocessError, KeyError, ImportError):
            raise SystemExit("CHUNKS_NATIVE_SYMBOL: unavailable or failed discrimination") from None

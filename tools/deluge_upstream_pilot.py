#!/usr/bin/env python3
"""Bounded evidence for a disposable distro/upstream Deluge comparison."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import unittest

RELEASE_SHA = "892cb75c06318e2420de0faf9f63a908069d3d237676e2459fd30abe0cb3b1bf"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def mapped_binding(maps, expected, upstream):
    # Never publish a process map, pointer, file path, or arbitrary log text.
    paths = set()
    for row in maps.splitlines():
        fields = row.split(maxsplit=5)
        if len(fields) == 6 and fields[5].startswith("/"):
            paths.add(fields[5])
    modules = {p for p in paths if re.search(r"/libtorrent(?:\.[A-Za-z0-9_-]+)*\.so$", p)}
    native = {p for p in paths if "/libtorrent-rasterbar.so" in p}
    return modules == {expected} and (not native if upstream else bool(native))


def owned_pid(raw, fixture):
    marker = rb"CHUNKS_DELUGE_PROCESS_START: fixture=" + fixture.encode() + rb" pid=([1-9][0-9]{0,8}) epoch=[1-9][0-9]{9}"
    rows = [m[1] for line in raw.splitlines() if (m := re.fullmatch(marker, line))]
    require(len(rows) == 1, "exact daemon start unavailable")
    return int(rows[0])


def run(arm):
    require(os.environ.get("GITHUB_ACTIONS") == "true", "hosted comparison only")
    temp = Path(os.environ["RUNNER_TEMP"]).resolve()
    root = temp / "interop"
    prefix = temp / "chunks-deluge-upstream-2.0.13"
    upstream = arm == "upstream"
    env = dict(os.environ, PYTHONNOUSERSITE="1")
    env.pop("PYTHONPATH", None)
    env.pop("LD_LIBRARY_PATH", None)
    if upstream:
        module_dir = Path((prefix / "module-dir").read_text().strip()).resolve()
        require(module_dir.is_relative_to(prefix / "prefix"), "unexpected binding prefix")
        env["PYTHONPATH"] = str(module_dir)
    raw = subprocess.check_output(
        ["/usr/bin/python3", "-c",
         "import json,libtorrent; print(json.dumps([libtorrent.version,libtorrent.__file__]))"],
        text=True, env=env, timeout=15)
    version, path = json.loads(raw)
    module = Path(path).resolve()
    expected_version = "2.0.13" if upstream else "2.0.12"
    require(re.fullmatch(re.escape(expected_version) + r"(?:\.[0-9]+)*", version),
            "unexpected runtime version")
    require(module.is_file(), "runtime binding unavailable")
    require(module.is_relative_to(prefix / "prefix") if upstream
            else module.is_relative_to(Path("/usr/lib/python3/dist-packages")),
            "unexpected module origin")
    pids = []
    for fixture in ("de", "de2"):
        with (root / (fixture + "-process.log")).open("rb") as stream:
            pid = owned_pid(stream.read(4096), fixture)
        require(pid not in pids, "ambiguous daemon identity")
        pids.append(pid)
        maps = Path("/proc") / str(pid) / "maps"
        require(mapped_binding(maps.read_text(), str(module), upstream),
                "daemon did not map the exact expected binding")
    source = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True, timeout=5).strip()
    require(source == os.environ["GITHUB_SHA"], "source mismatch")
    packages = {}
    for name in ("deluged", "deluge-web", "python3-libtorrent"):
        value = subprocess.check_output(["dpkg-query", "-W", "-f=${Version}", name],
                                        text=True, timeout=5).strip()
        require(re.fullmatch(r"[A-Za-z0-9.+:~_-]{1,128}", value), "package version unavailable")
        packages[name] = value
    require(packages == {"deluged": "2.2.1~dev0+20250824-3",
                         "deluge-web": "2.2.1~dev0+20250824-3",
                         "python3-libtorrent": "2.0.12-1"}, "comparison distro changed")
    receipt = {
        "diagnostic_only": True, "arm": arm, "source_sha": source,
        "source_tree": subprocess.check_output(["git", "rev-parse", "HEAD^{tree}"],
                                                text=True, timeout=5).strip(),
        "run_id": os.environ["GITHUB_RUN_ID"], "attempt": os.environ["GITHUB_RUN_ATTEMPT"],
        "packages": packages, "runtime_version": version,
        "binding_sha256": hashlib.sha256(module.read_bytes()).hexdigest(),
        "exact_daemon_mappings": len(pids),
        "release_archive_sha256": RELEASE_SHA if upstream else None,
        "static_native_in_binding": upstream,
    }
    out = temp / "chunks-deluge-upstream-pilot"
    out.mkdir()
    (out / "runtime.json").write_text(json.dumps(receipt, sort_keys=True) + "\n")
    print("CHUNKS_DELUGE_UPSTREAM_RUNTIME:", json.dumps(receipt, sort_keys=True))


class MappingControls(unittest.TestCase):
    def test_exact_module_and_native_linkage(self):
        prefix = "/fixture/libtorrent.cpython-314-x86_64-linux-gnu.so"
        distro = "/usr/lib/python3/dist-packages/libtorrent.cpython-314-x86_64-linux-gnu.so"
        native = "/usr/lib/x86_64-linux-gnu/libtorrent-rasterbar.so.2.0"
        def maps(*paths):
            return "\n".join("123-456 r-xp 0000 00:00 1 " + path for path in paths)
        self.assertTrue(mapped_binding(maps(prefix), prefix, True))
        self.assertFalse(mapped_binding(maps(prefix, native), prefix, True))
        self.assertFalse(mapped_binding(maps(distro), prefix, True))
        self.assertFalse(mapped_binding(maps(prefix, distro), prefix, True))
        self.assertFalse(mapped_binding(maps(prefix + " (deleted)"), prefix, True))
        self.assertTrue(mapped_binding(maps(distro, native), distro, False))
        self.assertFalse(mapped_binding(maps(distro), distro, False))

    def test_daemon_marker_identity(self):
        first = b"CHUNKS_DELUGE_PROCESS_START: fixture=de pid=42 epoch=1797275061\n"
        second = b"CHUNKS_DELUGE_PROCESS_START: fixture=de2 pid=43 epoch=1797275061\n"
        self.assertEqual(42, owned_pid(first + second, "de"))
        self.assertEqual(43, owned_pid(first + second, "de2"))
        with self.assertRaises(ValueError):
            owned_pid(first * 2, "de")
        with self.assertRaises(ValueError):
            owned_pid(second, "de")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("arm", choices=("distro", "upstream", "self-test"))
    args = p.parse_args()
    if args.arm == "self-test":
        unittest.main(argv=["deluge_upstream_pilot"], exit=True)
    else:
        try:
            run(args.arm)
        except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
            raise SystemExit("CHUNKS_DELUGE_UPSTREAM: invalid or unavailable runtime evidence")

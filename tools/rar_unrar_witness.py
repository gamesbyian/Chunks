#!/usr/bin/env python3
"""Disposable host/Android-shell synthetic fixture probe, not a user-data extraction path."""
import argparse
import hashlib
from pathlib import Path
import resource
import re
import shlex
import subprocess
import tempfile
import time

EXPECTED = "05abc6df769ec4637bcb82ddc1b5514d910d62502b40c1336aa15436405e2696"
INPUT_HASHES = (
    "4cc78dae7289d222afae0c28a1e186c59dba7298cf49e7cfa25ad57230a054f7",
    "a5cd28ebb8b985e7c43f99d510e7cdf244b813f2b67e4702761e016eee8c216c",
)


def limits():
    resource.setrlimit(resource.RLIMIT_AS, (1024 * 1024 * 1024,) * 2)
    resource.setrlimit(resource.RLIMIT_CPU, (15, 16))
    resource.setrlimit(resource.RLIMIT_FSIZE, (0, 0))
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))


def adb(*args, timeout=20, check=True):
    try:
        return subprocess.run(["adb", *args], capture_output=True, timeout=timeout, check=check)
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as failure:
        failure.add_note(f"ADB stderr (first 1000 bytes): {(failure.stderr or b'')[:1000]!r}")
        raise


def shell(*args, check=True, timeout=20):
    # No PTY: the callback writes binary bytes, and shell v2 preserves exit status.
    return adb("shell", "-T", shlex.join(args), check=check, timeout=timeout)


def android_file_sha256(path):
    result = shell("sha256sum", path).stdout
    digest = re.fullmatch(rb"([0-9a-f]{64}) [ *]" + re.escape(path.encode("ascii")) + rb"\n", result)
    if digest is None:
        raise RuntimeError("invalid staged Android executable digest")
    return digest[1].decode("ascii")


def android_failure_snapshot():
    # Sample before cleanup and emulator-runner teardown. Never wait for a device
    # to come back or use a successful diagnostic as a substitute for readback.
    for args in (("get-state",), ("shell", "-T", "getprop sys.boot_completed"),
                 ("logcat", "-b", "crash", "-d", "-t", "40")):
        try:
            result = adb(*args, timeout=3, check=False)
            print(f"CHUNKS_UNRAR_ADB: {args!r} exit={result.returncode} "
                  f"stdout={result.stdout[:4000]!r} stderr={result.stderr[:1000]!r}", flush=True)
        except (OSError, subprocess.TimeoutExpired) as failure:
            print(f"CHUNKS_UNRAR_ADB: {args!r} {failure} "
                  f"stderr={getattr(failure, 'stderr', b'') or b''!r}", flush=True)


def await_android_transport():
    # Emulator booted can precede a short ADB disconnect. Require a stable
    # read-only window before dispatch; an interruption inside any witness
    # still fails that exact case and preserves the first error.
    deadline = time.monotonic() + 18
    consecutive = 0
    failed_samples = 0
    while time.monotonic() < deadline:
        try:
            state = adb("get-state", check=False, timeout=1)
            boot = (shell("getprop", "sys.boot_completed", check=False, timeout=1)
                    if state.returncode == 0 and state.stdout.strip() == b"device" else None)
            ready = boot is not None and boot.returncode == 0 and boot.stdout.strip() == b"1"
        except (OSError, subprocess.TimeoutExpired):
            ready = False
        if ready:
            consecutive += 1
            if consecutive == 6:
                print(f"CHUNKS_UNRAR_ADB_READY: consecutive={consecutive} "
                      f"failed_samples={failed_samples}", flush=True)
                return
        else:
            consecutive = 0
            failed_samples += 1
        time.sleep(1)
    android_failure_snapshot()
    raise RuntimeError(f"ADB did not stabilize before witness dispatch; failed_samples={failed_samples}")


def run_android(program, directory, budget, expected_files, label):
    remote = shell("mktemp", "-d", "/data/local/tmp/chunks-unrar-XXXXXXXX").stdout.decode("ascii").strip()
    if not re.fullmatch(r"/data/local/tmp/chunks-unrar-[A-Za-z0-9]{8}", remote):
        raise RuntimeError("unexpected disposable remote root")
    failure = None
    try:
        executable = remote + "/witness"
        adb("push", str(program.resolve()), executable)
        shell("chmod", "700", executable)
        for name in expected_files:
            adb("push", str(directory / name), remote + "/" + name)
        expected = sorted(["witness", *expected_files])
        if sorted(shell("ls", "-1A", remote).stdout.decode("ascii").splitlines()) != expected:
            raise RuntimeError("unexpected staged Android fixture inventory")
        # Hash the staged binary in the guest. Both checks still cover every
        # byte without streaming the executable over ADB for each fixture.
        expected_digest = hashlib.sha256(program.read_bytes()).hexdigest()
        if android_file_sha256(executable) != expected_digest:
            raise RuntimeError("staged Android executable differs")
        result = shell(executable, remote, str(budget), check=False, timeout=22)
        if result.returncode not in (0, 3):
            raise RuntimeError(f"unexpected decoder exit {result.returncode}; "
                               f"stderr={result.stderr[:1000]!r}")
        if sorted(shell("ls", "-1A", remote).stdout.decode("ascii").splitlines()) != expected:
            raise RuntimeError("decoder produced unexpected Android files")
        if android_file_sha256(executable) != expected_digest or any(
                shell("cat", remote + "/" + name).stdout != data for name, data in expected_files.items()):
            raise RuntimeError("decoder modified staged Android inputs")
        return result
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        failure = error
        failure.add_note(f"Android shell witness case: {label}")
        android_failure_snapshot()
        raise
    finally:
        # Only the verified mktemp root, never a caller-supplied path.
        try:
            shell("rm", "-rf", remote)
        except (OSError, subprocess.SubprocessError) as cleanup:
            if failure is None:
                cleanup.add_note(f"Android shell witness case: {label}; cleanup failed")
                android_failure_snapshot()
                raise
            failure.add_note(f"Android shell cleanup also failed: {cleanup}")
            for note in getattr(cleanup, "__notes__", ()):
                failure.add_note(note)


def main(root, program, android=False):
    volumes = [(root / f"Verified.part{i}.rar").read_bytes() for i in (1, 2)]
    if tuple(hashlib.sha256(v).hexdigest() for v in volumes) != INPUT_HASHES:
        raise RuntimeError("incorrect fixture bytes")
    changed = bytearray(volumes[1])
    changed[len(changed) // 2] ^= 0x40
    cases = (
        ("positive", volumes, 1048),
        ("missing_last", volumes[:1], 1048),
        ("reversed", volumes[::-1], 1048),
        ("duplicate", [volumes[0], volumes[0]], 1048),
        ("corrupt", [volumes[0], bytes(changed)], 1048),
        ("truncated", [volumes[0], volumes[1][:-64]], 1048),
        ("budget", volumes, 1047),
    )
    if android:
        await_android_transport()
    for label, inputs, budget in cases:
        with tempfile.TemporaryDirectory(prefix="chunks-unrar-probe-") as tmp:
            directory = Path(tmp)
            expected_files = {f"Verified.part{i}.rar": v for i, v in enumerate(inputs, 1)}
            for name, data in expected_files.items():
                (directory / name).write_bytes(data)
            result = (run_android(program, directory, budget, expected_files, label) if android else
                      subprocess.run([str(program.resolve()), str(directory), str(budget)],
                                     cwd=directory, capture_output=True, timeout=20,
                                     preexec_fn=limits))
            if {p.name: p.read_bytes() for p in directory.iterdir()} != expected_files:
                raise RuntimeError("decoder modified staged inputs or produced unexpected files")
            if label == "positive":
                if result.returncode != 0 or len(result.stdout) != 1048 or \
                        hashlib.sha256(result.stdout).hexdigest() != EXPECTED:
                    raise RuntimeError(f"positive decode failed: {result.returncode} {result.stderr[:500]!r}")
                print("CHUNKS_UNRAR: actual_bytes=1048 sha256=" + EXPECTED, flush=True)
            else:
                if result.returncode != 3 or result.stdout:
                    raise RuntimeError(f"{label} did not refuse cleanly: {result.returncode} {result.stderr[:500]!r}")
                print(f"CHUNKS_UNRAR: {label}=refused", flush=True)
    print("CHUNKS_UNRAR: PASS transport=" + ("android-shell" if android else "host"), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("fixture_root", type=Path)
    parser.add_argument("program", type=Path)
    parser.add_argument("--android", action="store_true")
    args = parser.parse_args()
    main(args.fixture_root, args.program, args.android)

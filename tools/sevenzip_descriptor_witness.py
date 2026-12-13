"""Fixture-only host and Android qualification of the 7-Zip C reader."""
import argparse
from contextlib import ExitStack
import hashlib
import os
from pathlib import Path
import random
import re
import shlex
import subprocess
import tempfile

from rar_unrar_witness import android_failure_snapshot, android_file_sha256, await_android_transport, limits


def sha(data):
    return hashlib.sha256(data).hexdigest()


def payload(seed):
    block = random.Random(seed).randbytes(91000)
    return block + b"Chunks synthetic 7z multipart witness\n" * 16000 + block


def generate(root, encoder):
    root.mkdir()
    for label, seed in (("main", 23057), ("other", 23058)):
        directory = root / label
        directory.mkdir()
        (directory / "payload.bin").write_bytes(payload(seed))
        archives = [("Clear", [])]
        if label == "main":
            archives += [
                ("EncryptedData", ["-pfixture-public"]),
                ("EncryptedHeaders", ["-pfixture-public", "-mhe=on"]),
            ]
        for name, flags in archives:
            subprocess.run([encoder, "a", "-t7z", "-m0=lzma2", "-ms=off", "-mmt=1",
                            "-v32768b", *flags, name + ".7z", "payload.bin"],
                           cwd=directory, check=True, stdout=subprocess.DEVNULL, timeout=20)


def fixtures(root):
    def read(subdir, name):
        paths = sorted((root / subdir).glob(name + ".7z.*"))
        if [path.suffix for path in paths] != [".001", ".002", ".003"]:
            raise RuntimeError("expected three exact volume files")
        return tuple(path.read_bytes() for path in paths)

    good = read("main", "Clear")
    bad = bytearray(good[1])
    bad[len(bad) // 2] ^= 0x40
    return (
        ("positive", good),
        ("missing", (*good[:2], None)),
        ("reversed", (good[1], good[0], good[2])),
        ("mixed", (good[0], read("other", "Clear")[1], good[2])),
        ("corrupt", (good[0], bytes(bad), good[2])),
        ("duplicate", good),
        ("named", good),
        ("writable", good),
        ("budget", good),
        ("memory", good),
        ("encrypted_data", read("main", "EncryptedData")),
        ("encrypted_headers", read("main", "EncryptedHeaders")),
        ("repeat", good),
    )


def run_host(program, label, volumes, budget):
    with ExitStack() as scope:
        fds = []
        for index, volume in enumerate(volumes):
            if volume is None:
                fds.append(-1)
                continue
            file = scope.enter_context(tempfile.NamedTemporaryFile() if label == "named" and index == 0
                                       else tempfile.TemporaryFile())
            file.write(volume)
            file.flush()
            fd = os.open(f"/proc/self/fd/{file.fileno()}", os.O_RDWR if label == "writable" and index == 0
                         else os.O_RDONLY)
            scope.callback(os.close, fd)
            fds.append(fd)
        supplied = fds.copy()
        if label == "duplicate":
            supplied[1] = supplied[0]
        result = subprocess.run([str(program), budget, *map(str, supplied)], pass_fds=tuple(fd for fd in fds if fd >= 0),
                                capture_output=True, timeout=20, preexec_fn=limits)
        for fd, original in zip(fds, volumes):
            if original is not None and os.pread(fd, len(original) + 1, 0) != original:
                raise RuntimeError("witness modified a staged source")
        return result.returncode, result.stdout, result.stderr


def adb(*args, check=True):
    return subprocess.run(["adb", *args], check=check, timeout=25, capture_output=True)


def run_android(program, label, volumes, budget):
    remote = adb("shell", "mktemp -d /data/local/tmp/chunks-sevenzip-XXXXXX").stdout.decode().strip()
    if not re.fullmatch(r"/data/local/tmp/chunks-sevenzip-[A-Za-z0-9]+", remote):
        raise RuntimeError("unexpected Android staging directory")
    primary = None
    try:
        exe = remote + "/witness"
        adb("push", str(program), exe)
        adb("shell", "chmod", "700", exe)
        expected_digest = sha(program.read_bytes())
        if android_file_sha256(exe) != expected_digest:
            raise RuntimeError("Android staged executable identity")
        fds, readbacks, redirects, shell, expected = [], [], [], [], []
        with tempfile.TemporaryDirectory(prefix="chunks-sevenzip-android-") as directory:
            for index, volume in enumerate(volumes):
                if volume is None:
                    fds.append(-1)
                    continue
                fd = index + 3
                source = Path(directory) / str(index)
                source.write_bytes(volume)
                target = remote + "/source" + str(index)
                adb("push", str(source), target)
                inherited = index + 6
                operator = "<>" if label == "writable" and index == 0 else "<"
                shell.append(f"exec {inherited}{operator}{shlex.quote(target)} || exit 91")
                # A fresh description opened before unlink is independent of the
                # decoder's offsets and needs no /proc descriptor-path reopening.
                shell.append(f"exec {fd}<{shlex.quote(target)} || exit 91")
                # Android mksh keeps exec-opened nonstandard descriptors
                # close-on-exec. Attach distinct dup2 targets to this command.
                redirects.append(f"{fd}<&{inherited}")
                if label != "named" or index != 0:
                    shell.append("rm " + shlex.quote(target) + " || exit 92")
                fds.append(fd)
                readbacks.append(fd)
                expected.append(sha(volume))
        supplied = fds.copy()
        if label == "duplicate":
            supplied[1] = supplied[0]
        shell += [shlex.join([exe, budget, *map(str, supplied)]) + " " + " ".join(redirects), "rc=$?"]
        shell += [f"sha256sum <&{fd} >&2 || exit 93" for fd in readbacks]
        shell.append("exit $rc")
        result = adb("shell", "-T", "\n".join(shell), check=False)
        if result.returncode not in (0, 3):
            error = result.stderr.lower()
            reason = next((name for token, name in (
                (b"permission denied", "permission-denied"),
                (b"no such file", "missing-file"),
                (b"device offline", "device-offline"),
            ) if token in error), "unclassified")
            raise RuntimeError(
                f"Android attempt failed for {label}, status={result.returncode}, "
                f"reason={reason}, stdout_bytes={len(result.stdout)}"
            )
        if android_file_sha256(exe) != expected_digest:
            raise RuntimeError("Android staged executable changed")
        lines = result.stderr.decode(errors="replace").splitlines()
        hash_line = re.compile(r"[0-9a-f]{64}\s+-")
        hashes = [line.split()[0] for line in lines if hash_line.fullmatch(line)]
        if hashes != expected:
            raise RuntimeError(f"Android source readback or transport failed for {label}, status={result.returncode}")
        return result.returncode, result.stdout, "\n".join(line for line in lines
            if not hash_line.fullmatch(line)).encode()
    except Exception as error:
        primary = error
        error.add_note(f"Android 7-Zip shell witness case: {label}")
        android_failure_snapshot()
        raise
    finally:
        try:
            adb("shell", "rm", "-rf", remote)
        except Exception as cleanup:
            if primary is None:
                raise
            primary.add_note(
                f"Android fixture cleanup also failed: {type(cleanup).__name__} "
                f"status={getattr(cleanup, 'returncode', 'unavailable')}"
            )


def verify(program, root, android):
    expected = payload(23057)
    if len(expected) != 790000:
        raise RuntimeError("independent byte oracle changed")
    if android:
        await_android_transport()
    transport = run_android if android else run_host
    admission = {"missing": "descriptor-number", "duplicate": "descriptor-alias",
                 "named": "descriptor-linked", "writable": "descriptor-access"}
    refusal = re.compile(
        rb"CHUNKS_7ZIP_REFUSED: phase=(?:admission result=descriptor-[a-z]+|"
        rb"(?:header|manifest|decode) result=[0-9]+ volumes_mask=[0-7])\s*"
    )
    originals = {path: sha(path.read_bytes()) for path in root.glob("*/*.7z.*")}
    for label, volumes in fixtures(root):
        budget = {"budget": "789999", "memory": "small-memory-control"}.get(label, "790000")
        status, decoded, diagnostic = transport(program, label, volumes, budget)
        if label in ("positive", "repeat"):
            parsed = re.fullmatch(
                rb"CHUNKS_7ZIP_NATIVE: all_descriptors_read=true peak_allocated_bytes=([0-9]+)\s*", diagnostic
            )
            if status != 0 or decoded != expected or not parsed or not 790000 <= int(parsed[1]) <= 8 * 1024 * 1024:
                observed = diagnostic.decode().strip() if refusal.fullmatch(diagnostic) else "unclassified"
                raise RuntimeError(
                    f"wrong decoded bytes or receipt: {label}, status={status}, "
                    f"stdout_bytes={len(decoded)}, {observed}"
                )
            print(f"CHUNKS_7ZIP: {label} bytes=790000 sha256={sha(expected)} "
                  f"peak_allocated_bytes={int(parsed[1])} source_bytes=verified", flush=True)
        elif status != 3 or decoded or not refusal.fullmatch(diagnostic):
            raise RuntimeError(f"refusal missing or transport interrupted: {label}, status={status}")
        else:
            expected_admission = admission.get(label)
            if expected_admission:
                if diagnostic.strip() != f"CHUNKS_7ZIP_REFUSED: phase=admission result={expected_admission}".encode():
                    raise RuntimeError(f"wrong admission refusal for {label}: {diagnostic.decode().strip()}")
            elif b"phase=admission" in diagnostic:
                raise RuntimeError(f"decoder was not reached for {label}: {diagnostic.decode().strip()}")
            print(f"CHUNKS_7ZIP: {label}=refused source_bytes=verified", flush=True)
    if any(sha(path.read_bytes()) != checksum for path, checksum in originals.items()):
        raise RuntimeError("original fixture bytes changed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("program", type=Path)
    parser.add_argument("fixture_root", type=Path)
    parser.add_argument("--android", action="store_true")
    parser.add_argument("--generate-with", help="Create the fixture roster in a new fixture directory")
    args = parser.parse_args()
    if args.generate_with:
        generate(args.fixture_root, args.generate_with)
    verify(args.program.resolve(), args.fixture_root, args.android)

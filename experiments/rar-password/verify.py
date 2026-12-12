"""Fixed-input host experiment. Supply the patched decoder build and fixture directory."""
import hashlib
import os
from pathlib import Path
import signal
import subprocess
import sys
from tempfile import TemporaryDirectory

HERE = Path(__file__).resolve().parent
TOOLS = HERE.parents[1] / "tools"
sys.path.insert(0, str(TOOLS))
from rar_unrar_fd_witness import require, sealed_reader

VOLUMES = (
    "f6608e36847c5e642abee59ba3cf8c0f198b57ed", "1020dd0f908ec335946707a0a95c7aedba2cf384",
    "b8fd5df8d7fe78f52104c511edd500f7b35815b9", "af28c7ecd2f6fe17fb1898b0b4397ee9de4bfa77",
    "fb371b432d85aaaf0d8bedf9a842fc0ce75a2f50", "9aa12437ead6f3d154a778a131aec19180cfb745",
)
ORIGINALS = ("f9927df2084cab00e7b6e0810b5dde1a1f570d2b", "be62f03a66484cc567c5e2b383bd88a2d14746e1",
             "0ade1c90c57ac8b21b7566a1c2b8d87373a6a431")


def blob(data):
    return hashlib.sha1(f"blob {len(data)}\0".encode("ascii") + data).hexdigest()


def run(exe, parts, mode, label, success=False, kind=None):
    inputs = []
    try:
        for part in parts:
            inputs.append(sealed_reader(part) if part else -1)
        args = [exe, mode, *map(str, inputs)]
        if kind:
            args.append(kind)
        result = subprocess.run(args, capture_output=True, timeout=20,
                                pass_fds=[fd for fd in inputs if fd != -1])
        for fd, part in zip(inputs, parts):
            if fd != -1:
                require(os.pread(fd, len(part) + 1, 0) == part, "input changed")
        if not success:
            expected = -signal.SIGKILL if mode == "interrupt" else 3
            require(result.returncode == expected and not result.stdout, label + " did not refuse cleanly")
        elif kind:
            expected = "".join(f"{i:03d}\n" for i in range(512)).encode("ascii")
            require(result.returncode == 0 and result.stdout == expected * 2, "incorrect RAR5 text")
        else:
            data = result.stdout
            require(result.returncode == 0 and len(data) == 100926, "incomplete decode")
            require(blob(data[:15498]) == "4b03df75a9d422e6e92279dea26b0a84b5bf098e", "unexpected text bytes")
            files = (data[:15498].replace(b"\r\n", b"\n"), data[15498:60554], data[60554:])
            require(tuple(map(blob, files)) == ORIGINALS, "independent upstream file mismatch")
        print("CHUNKS_ENCRYPTED_RAR5_" + kind if kind else "CHUNKS_ENCRYPTED_RAR4", label, "verified" if success else "refused")
    finally:
        for fd in inputs:
            if fd != -1:
                os.close(fd)


def main(build, fixtures, rar5=None):
    parts = [(fixtures / f"Rar.EncryptedParts.part{i:02d}.rar").read_bytes() for i in range(1, 7)]
    require(tuple(map(blob, parts)) == VOLUMES, "incorrect encrypted test volumes")
    with TemporaryDirectory() as temp:
        harness = Path(temp) / "probe.cpp"
        exe = Path(temp) / "probe"
        source = (TOOLS / "rar_unrar_fd_witness.cpp").read_text()
        require(source.count("int main(") == 1, "unexpected descriptor witness")
        harness.write_text(source.replace("int main(", "int originalFdMain(") + "\n" + (HERE / "probe.cpp").read_text())
        subprocess.run(["c++", "-std=c++11", "-D_UNIX", "-I", build, "-I", TOOLS, harness,
                        build / "libunrar.a", "-pthread", "-o", exe], check=True)
        run(exe, parts, "absent", "missing-password")
        run(exe, parts, "incorrect", "wrong-password")
        run(exe, parts[:2] + [None] + parts[3:], "published", "missing-third-volume")
        run(exe, parts[:2] + [parts[3], parts[2]] + parts[4:], "published", "reordered-volumes")
        run(exe, parts, "interrupt", "child-loss-before-release")
        run(exe, parts, "published", "published-password", success=True)


        if rar5 is not None:
            for kind, name, pin in (
                ("headers", "rar5-hpsw.rar", "ed6d2f1b4bfb7555897312f8687b6026bb2ed432"),
                ("files", "rar5-psw.rar", "f01e63aac6e3f899cf30c505fcf50bef46e44154"),
            ):
                data = (rar5 / name).read_bytes()
                require(blob(data) == pin and data.startswith(b"Rar!\x1a\x07\x01\x00"), "incorrect RAR5 fixture")
                for mode in ("absent", "incorrect", "interrupt", "published"):
                    run(exe, [data], mode, mode, success=mode == "published", kind=kind)


if __name__ == "__main__":
    main(*(Path(arg).resolve() for arg in sys.argv[1:]))

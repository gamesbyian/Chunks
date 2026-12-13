"""Offline O225 binding audit. Run from a clean checkout with JDK 17+ and GNU nm."""
import argparse
from collections import Counter
import hashlib
from pathlib import Path
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
JAR_SHA = "f3cc58c318c7bcb680c9e20fd69695dd149602f33ccd953f932790dc771a4e35"
ASSETS = {
    "arm64-v8a": ("android-arm64", "android_arm64_v8a_sha256"),
    "x86_64": ("android-x86_64", "android_x86_64_sha256"),
    "host": ("linux-x86_64", "linux_x86_64_sha256"),
}


def verify(data, digest, name):
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f"Unexpected SHA-256 for {name}")


def compare(symbols, expected, abi):
    if not expected or Counter(symbols) != Counter(expected):
        raise ValueError(f"{abi} JNI mismatch: missing {sorted(set(expected) - set(symbols))[:5]}, "
                         f"extra {sorted(set(symbols) - set(expected))[:5]}. Check duplicates too.")


def run(args, work):
    pins = dict(line.split("=", 1) for line in
                (ROOT / "app/native/libtorrent4j-native.properties").read_text().splitlines()
                if "=" in line and not line.startswith("#"))
    jar = work / "binding.jar"
    jar.write_bytes(args.jar.read_bytes())
    verify(jar.read_bytes(), JAR_SHA, "libtorrent4j 2.1.0-39")
    exports = {}
    for abi, (suffix, key) in ASSETS.items():
        name = f"libtorrent4j-{suffix}.so"
        path = work / (abi + ".so")
        path.write_bytes((args.assets / name).read_bytes())
        verify(path.read_bytes(), pins[key], name)
        raw = subprocess.check_output(["nm", "-D", "--defined-only", str(path)], text=True)
        exports[abi] = [line.split()[-1] for line in raw.splitlines()
                        if line.split() and line.split()[-1].startswith("Java_")]
    if args.apk:
        print("apk-sha256\t" + hashlib.sha256(args.apk.read_bytes()).hexdigest())
        with zipfile.ZipFile(args.apk) as apk:
            names = [name for name in apk.namelist() if name.endswith("/libtorrent4j.so")]
            required = {f"lib/{abi}/libtorrent4j.so": key for abi, (_, key) in ASSETS.items() if abi != "host"}
            if sorted(names) != sorted(required):
                raise ValueError("Unexpected, duplicate or missing APK engines")
            for name, key in required.items():
                verify(apk.read(name), pins[key], name)
    compiler = ["java", "-jar", str(args.ecj), "-17"] if args.ecj else ["javac", "--release", "17"]
    subprocess.run([*compiler, "-cp", str(jar), "-d", str(work), str(HERE / "NativeSurface.java")], check=True)
    rows = subprocess.check_output(["java", "-Xrs", f"-Dlibtorrent4j.jni.path={work}/host.so",
                                    "-cp", f"{work}:{jar}", "NativeSurface", str(jar)], text=True).splitlines()
    expected = [line.split("\t")[1] for line in rows if line.startswith("jni\t")]
    for abi, symbols in exports.items():
        compare(symbols, expected, abi)
    for line in rows:
        if line.startswith("setting\t") and "_setting_internal\t" in line:
            continue
        print(line)
    if args.certificate:
        subprocess.run([*compiler, "-cp", str(jar), "-d", str(work), str(HERE / "CertificateTorrent.java")], check=True)
        subprocess.run(["bash", str(HERE / "fixture.sh")], cwd=work, check=True)
        result = subprocess.run(["java", "-Xrs", "-Dlibtorrent4j.jni.path=" + str(work / "host.so"),
                                 "-cp", f"{work}:{jar}", "CertificateTorrent", str(HERE / "ssl_peer.py")],
                                cwd=work, timeout=80,
                                check=True, text=True, stdout=subprocess.PIPE)
        for line in result.stdout.splitlines():
            print("certificate\t" + line)
    print("verification\t" + ("apk-and-assets" if args.apk else "assets-only"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("assets", type=Path)
    parser.add_argument("--certificate", action="store_true", help="Run disposable loopback SSL peer checks")
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--ecj", type=Path, help="Trusted local Eclipse compiler instead of javac")
    with tempfile.TemporaryDirectory() as directory:
        run(parser.parse_args(), Path(directory))

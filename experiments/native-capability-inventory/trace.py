"""Compare direct packaged engine references with inventory.py output for the same APK."""
import argparse
from collections import Counter
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
LIBRARIES = {
    "dexlib2-2.5.2.jar": "5a5c8982d8bd7d6e3bb1a0713049e3c78b719ec32b20f6b619885cec30a0dd61",
    "guava-33.5.0-jre.jar": "1e301f0c52ac248b0b14fdc3d12283c77252d4d6f48521d572e7d8c4c2cc4ac7",
}
SETTING = re.compile(r"Lorg/libtorrent4j/swig/settings_pack\$(bool_types|int_types|string_types);->(\w+):L")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def metric_names(inventory):
    rows = [line.split("\t") for line in inventory if line.startswith("metric\t")]
    if not rows or any(len(row) != 4 or not re.fullmatch(r"\w+[.]\w+", row[1], re.ASCII)
                       or row[3] not in ("0", "1") for row in rows):
        raise ValueError("Invalid metric inventory")
    names = [row[1] for row in rows]
    if len(set(names)) != len(rows) or {row[2] for row in rows} != set(map(str, range(len(rows)))):
        raise ValueError("Duplicate metric or incomplete index range")
    return names


def metric_usage(inventory, trace):
    names = dict.fromkeys(metric_names(inventory), "unobserved")
    rows = [line.split("\t") for line in trace if line.startswith("metric-site\t")]
    if [line for line in trace if line.startswith("metric-summary\t")] != [
            f"metric-summary\t{len(names)}\t{len(rows)}"]:
        raise ValueError("Incomplete metric scan")
    for row in rows:
        if (len(row) != 9 or row[1] not in ("app", "other") or row[-1] not in names
                or row[-2] not in ("const-string", "const-string/jumbo")):
            raise ValueError("Unexpected metric site")
        if row[1] == "app":
            names[row[-1]] = "literal"
    return [f"metric-use\t{name}\t{status}" for name, status in names.items()]


def classify(inventory, trace, apk, count):
    if inventory[-1:] != ["verification\tapk-and-assets"] or [f"apk-sha256\t{apk}"] != [
            line for line in inventory if line.startswith("apk-sha256\t")]:
        raise ValueError("Require successful inventory of this exact APK")
    symbols = Counter(line.split("\t")[1] for line in inventory if line.startswith("jni\t"))
    packaged = Counter(line.split("\t")[1] for line in trace if line.startswith("packaged-jni\t"))
    if not symbols or symbols != packaged or any(value != 1 for value in symbols.values()):
        raise ValueError("Packaged native declaration mismatch")
    sites = [line.split("\t") for line in trace if line.startswith("site\t")]
    summary = trace[-1].split("\t")
    if (not sites or any(len(site) != 9 for site in sites) or len(summary) != 4 or summary[0] != "dex-summary"
            or int(summary[1]) != count or int(summary[3]) != len(sites)):
        raise ValueError("Incomplete DEX scan")
    direct = {row[-1] for row in sites if row[1] == "app"}
    indirect = {field for kind, method, field in (line.split("\t") for line in trace if line.startswith("accessor\t"))
                if method in direct}
    labels = {}
    for targets, status in [(indirect, "called-wrapper"), (direct, "direct")]:
        for target in targets:
            if match := SETTING.match(target):
                labels[match.groups()] = status
    output = metric_usage(inventory, trace)
    for line in inventory:
        parts = line.split("\t")
        if parts[0] == "setting":
            key = tuple(parts[1:3])
            output.append("setting-use\t" + "\t".join(key) + "\t" + labels.pop(key, "unobserved"))
        elif parts[0] == "flag":
            owner, name = parts[1].rsplit(".", 1)
            prefix = "L" + owner.replace(".", "/") + ";->" + name + ":"
            status = "direct" if any(ref.startswith(prefix) for ref in direct) else "unobserved"
            output.append(f"flag-use\t{parts[1]}\t{status}")
    if labels:
        raise ValueError(f"Setting references outside inventory: {sorted(labels)}")
    return sorted(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("inventory", type=Path)
    parser.add_argument("libraries", type=Path)
    parser.add_argument("--ecj", type=Path)
    args = parser.parse_args()
    for name, pin in LIBRARIES.items():
        if digest(args.libraries / name) != pin:
            raise ValueError(f"Unexpected SHA-256 for {name}")
    inventory = args.inventory.read_text().splitlines()
    apk = digest(args.apk)
    with zipfile.ZipFile(args.apk) as archive:
        dex = [name for name in archive.namelist() if re.fullmatch(r"classes\d*\.dex", name)]
        if set(dex) != {"classes.dex"} | {f"classes{i}.dex" for i in range(2, len(dex) + 1)}:
            raise ValueError("Missing, duplicate or unexpected root DEX")
    with tempfile.TemporaryDirectory() as work:
        cp = os.pathsep.join(str(args.libraries / name) for name in LIBRARIES)
        compiler = ["java", "-jar", str(args.ecj), "-17"] if args.ecj else ["javac", "--release", "17"]
        subprocess.run([*compiler, "-proc:none", "-cp", cp, "-d", work, str(HERE / "PackagedCallers.java")], check=True)
        rows = subprocess.check_output(["java", "-Xmx1g", "-cp", work + os.pathsep + cp, "PackagedCallers",
                                        str(args.apk), *metric_names(inventory)], text=True).splitlines()
    if digest(args.apk) != apk:
        raise ValueError("APK changed during scan")
    result = classify(inventory, rows, apk, len(dex))
    for row in rows:
        if not row.startswith("packaged-jni\t"):
            print(row)
    for row in result:
        print(row)
    print("verified-apk\t" + apk)


if __name__ == "__main__":
    main()

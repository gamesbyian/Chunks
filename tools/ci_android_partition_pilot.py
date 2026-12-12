#!/usr/bin/env python3
"""CI-R12: diagnostic-only two/three-shard comparison using one exact APK pair.

The ordinary native runner and acceptance workflow are untouched. Generate
a scratch-only variant from the reviewed runner blob, with just the count
guard and picker ownership changed for three guests. Both arms add identical
installed-byte proof. Refuse runner drift rather than guessing a new patch.
"""
from __future__ import annotations

import argparse
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

BASE_RUNNER = Path("tools/native_add_prebuilt.sh")
BASE_BLOB = "df1b567baa417730c96118a5d7bc72c8fed86272"
COUNTS = (2, 3)
HEX40 = re.compile(r"[a-f0-9]{40}")
HEX64 = re.compile(r"[a-f0-9]{64}")
GUEST_STEP = "Run native partition from exact-source installed APKs"
BUILD_STEP = "Compile and freeze the single exact debug APK pair"
PROOF = r'''
# Pilot-only, identical byte verification on each guest immediately after install.
for role in app test; do
  pkg=io.github.gamesbyian.chunks
  if [[ "$role" == test ]]; then pkg="$pkg.test"; fi
  path="$(timeout 15s adb shell pm path "$pkg" | tr -d '\r\n')"
  [[ "$path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]]
  proof="$(timeout --kill-after=5s 120s bash tools/verify_installed_apk_bytes.sh \
    "$dir/chunks-$role.apk" "${path#package:}" "$RUNNER_TEMP/chunks-partition-pulled.apk")"
  printf '%s %s\n' "$role" "$proof" >> "$CHUNKS_PARTITION_PROOF_DIR/installed-identity.txt"
done
'''


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def replace_once(source, old, new):
    require(source.count(old) == 1, "reviewed runner anchor differs")
    return source.replace(old, new, 1)


def generate(raw, count):
    require(type(count) is int and count in COUNTS, "unsupported partition count")
    blob = hashlib.sha1(b"blob " + str(len(raw)).encode() + b"\0" + raw).hexdigest()
    require(blob == BASE_BLOB, "reviewed runner blob changed; review pilot again")
    source = raw.decode("utf-8")
    install = 'adb install -r -t "$dir/chunks-test.apk"\n'
    source = replace_once(source, install, install + PROOF)
    if count == 3:
        source = replace_once(source, "(( count == 2 && index < count )) || exit 2",
                              "(( count == 3 && index < count )) || exit 2")
        source = replace_once(source, "picker_class=io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest",
                              "if (( index < 2 )); then\n"
                              "picker_class=io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest")
        source = replace_once(source,
                              "# Same disposable emulator and exact APKs, no replay.",
                              "fi\n# Same disposable emulator and exact APKs, no replay.")
    return source.encode("utf-8")


def read_json(path):
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 16 * 1024 * 1024,
            "missing or oversized receipt")
    def unique(pairs):
        out = {}
        for key, value in pairs:
            require(key not in out, "duplicate JSON key")
            out[key] = value
        return out
    return json.loads(path.read_text(), object_pairs_hook=unique)


def digest_cases(data, sha, run, attempt, index):
    require(data.get("schema_version") == 1 and data.get("source_sha") == sha
            and data.get("run_id") == run and data.get("run_attempt") == attempt
            and data.get("suite") == f"api35-native-add-shard-{index}"
            and data.get("reported_job_status") == "success"
            and data.get("evidence_executed") is True
            and not data.get("invalid_reports")
            and data.get("test_identity_coverage_complete") is True,
            "missing or invalid exact attempt receipt")
    junit = data["junit"]
    cases = data["test_cases"]
    require(isinstance(cases, list) and len(cases) == junit["tests"]
            and len(cases) == data.get("test_identity_count")
            and junit["failed"] == 0 and junit["reports"] > 0
            and junit["executed"] > 0 and junit["executed"] + junit["skipped"] == len(cases),
            "incomplete or unexecuted inventory")
    result = {}
    for row in cases:
        ident, outcome = row["id_sha256"], row["outcome"]
        require(isinstance(ident, str) and HEX64.fullmatch(ident)
                and outcome in ("passed", "skipped") and ident not in result,
                "invalid, failed or duplicate test")
        result[ident] = outcome
    require(sum(v == "skipped" for v in result.values()) == junit["skipped"],
            "inconsistent skip inventory")
    return result


def union(parts):
    result = {}
    for part in parts:
        require(not result.keys() & part.keys(), "overlapping shard cases")
        result.update(part)
    return result


def parity(reference, candidate):
    before, after = union(reference), union(candidate)
    require(before and before == after, "missing, extra, or changed test outcomes")
    return {"cases": len(before), "executed": sum(v == "passed" for v in before.values()),
            "skipped": sum(v == "skipped" for v in before.values()), "inventory_matched": True}


def seconds(start, end):
    a, b = [datetime.fromisoformat(s.replace("Z", "+00:00")) for s in (start, end)]
    result = (b - a).total_seconds()
    require(result >= 0, "invalid runner interval")
    return result


def jobs_for(data, run, attempt, reviewed_head):
    require(data["total_count"] == len(data["jobs"]), "incomplete current attempt job inventory")
    wanted = {"partition-build": BUILD_STEP}
    wanted.update({f"partition-{n}-{i}": GUEST_STEP for n in COUNTS for i in range(n)})
    result = {}
    for job in data["jobs"]:
        name = job.get("name")
        if name not in wanted:
            continue
        require(name not in result and job.get("run_id") == int(run)
                and job.get("run_attempt") == int(attempt)
                and job.get("head_sha") == reviewed_head
                and job.get("status") == "completed" and job.get("conclusion") == "success"
                and type(job.get("runner_id")) is int and job["runner_id"] > 0,
                "missing or stale successful job")
        steps = [s for s in job["steps"] if s.get("name") == wanted[name]]
        require(len(steps) == 1 and steps[0].get("conclusion") == "success",
                "required job step did not execute")
        result[name] = {"job_id": job["id"], "start": job["started_at"], "end": job["completed_at"],
                        "runner_seconds": seconds(job["started_at"], job["completed_at"]),
                        "witness_step_seconds": seconds(steps[0]["started_at"], steps[0]["completed_at"])}
    require(result.keys() == wanted.keys(), "missing current attempt jobs")
    return result


def compare(root, live, *, sha, tree, run, attempt, reviewed_head, app, test):
    require(all(HEX40.fullmatch(s) for s in (sha, tree, reviewed_head))
            and all(HEX64.fullmatch(s) for s in (app, test))
            and run.isdecimal() and int(run) > 0 and attempt.isdecimal() and int(attempt) > 0,
            "invalid expected identity")
    jobs = jobs_for(live, run, attempt, reviewed_head)
    base = BASE_RUNNER.read_bytes()
    expected_names = {f"chunks-android-partition-{attempt}-{n}-{i}"
                      for n in COUNTS for i in range(n)}
    require(root.is_dir() and not root.is_symlink()
            and {p.name for p in root.iterdir()} == expected_names, "wrong artifact inventory")
    inventories, native, measurements = {}, {}, {}
    with tempfile.TemporaryDirectory() as temp:
        for count in COUNTS:
            staged = Path(temp) / str(count)
            staged.mkdir()
            inventories[count] = []
            for index in range(count):
                folder = root / f"chunks-android-partition-{attempt}-{count}-{index}"
                require(folder.is_dir() and not folder.is_symlink(), "indirect artifact")
                for name, expected in (
                    ("source-sha", sha), ("source-tree", tree),
                    ("runner-sha256", hashlib.sha256(generate(base, count)).hexdigest()),
                ):
                    path = folder / name
                    require(path.is_file() and not path.is_symlink()
                            and path.read_text().strip() == expected, "wrong source or runner")
                identity = folder / "installed-identity.txt"
                require(identity.is_file() and not identity.is_symlink(), "missing installed proof")
                lines = identity.read_text().splitlines()
                require(len(lines) == 2, "incomplete installed proof")
                for line, role, expected in zip(lines, ("app", "test"), (app, test)):
                    require(re.fullmatch(role + r" CHUNKS_INSTALLED_APK: matched size_bytes=[1-9][0-9]* sha256="
                                         + expected, line), "installed bytes differ from producer")
                digest = read_json(folder / "digest.json")
                inventories[count].append(digest_cases(digest, sha, run, attempt, index))
                receipt_dir = staged / f"chunks-native-add-receipt-shard-{index}"
                receipt_dir.mkdir()
                shutil.copyfile(folder / "digest.json", receipt_dir / "digest.json")
                images = staged / f"chunks-native-add-atlas-shard-{index}"
                images.mkdir()
                source_images = folder / "screenshots"
                # Artifact upload omits empty directories. An individual guest
                # need not produce PNGs; the existing aggregate verifier still
                # requires every mandatory real screenshot across the arm.
                if source_images.exists() or source_images.is_symlink():
                    require(source_images.is_dir() and not source_images.is_symlink(), "invalid screenshot directory")
                    for path in source_images.iterdir():
                        require(path.is_file() and not path.is_symlink() and path.suffix == ".png",
                                "indirect or unexpected screenshot")
                        shutil.copyfile(path, images / path.name)
            # Both configurations must pass the existing independent witness,
            # coverage, skip budget and PNG verifier before comparing exact identities.
            subprocess.run([sys.executable, "tools/verify_native_add_shards.py", "--artifacts", str(staged),
                            "--shards", str(count), "--sha", sha], check=True)
            native[count] = read_json(staged / "native-add-acceptance.json")
            group = [jobs[f"partition-{count}-{i}"] for i in range(count)]
            measurements[count] = {
                "runner_seconds": sum(j["runner_seconds"] for j in group),
                "wall_from_first_guest_start_seconds": seconds(min(j["start"] for j in group),
                                                                max(j["end"] for j in group)),
                "start_skew_seconds": seconds(min(j["start"] for j in group), max(j["start"] for j in group)),
                "guests": group,
            }
    return {"schema": 1, "diagnostic_only": True, "source_sha": sha, "source_tree": tree,
            "run_id": run, "run_attempt": attempt, "app_sha256": app, "test_sha256": test,
            "inventory": parity(inventories[2], inventories[3]), "native_acceptance": native,
            "measurement": measurements, "shared_build": jobs["partition-build"],
            "comparison_job_cost_included": False, "concurrent_arms": True}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    sub = p.add_subparsers(dest="command", required=True)
    g = sub.add_parser("generate")
    g.add_argument("--count", type=int, required=True)
    g.add_argument("--output", type=Path, required=True)
    c = sub.add_parser("compare")
    c.add_argument("--artifacts", type=Path, required=True)
    c.add_argument("--jobs", type=Path, required=True)
    c.add_argument("--output", type=Path, required=True)
    args = p.parse_args()
    try:
        if args.command == "generate":
            with args.output.open("xb") as out:
                out.write(generate(BASE_RUNNER.read_bytes(), args.count))
        else:
            result = compare(
                args.artifacts, read_json(args.jobs), sha=os.environ["GITHUB_SHA"],
                tree=subprocess.check_output(["git", "rev-parse", "HEAD^{tree}"], text=True).strip(),
                run=os.environ["GITHUB_RUN_ID"], attempt=os.environ["GITHUB_RUN_ATTEMPT"],
                reviewed_head=os.environ["CHUNKS_REVIEWED_HEAD"],
                app=os.environ["CHUNKS_EXPECTED_APP_SHA256"], test=os.environ["CHUNKS_EXPECTED_TEST_SHA256"])
            with args.output.open("x", encoding="utf-8") as out:
                json.dump(result, out, sort_keys=True)
                out.write("\n")
            print("CHUNKS_ANDROID_PARTITION: " + json.dumps(result, sort_keys=True))
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError):
        print("CHUNKS_ANDROID_PARTITION: rejected missing, stale, incompatible or failed evidence",
              file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

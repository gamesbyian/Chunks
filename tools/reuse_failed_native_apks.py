#!/usr/bin/env python3
"""Verify a successful debug producer from a failed same-repository native run."""
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
from zipfile import ZipFile

SHA = re.compile(r"[0-9a-f]{40}")
DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
RUN_ID = re.compile(r"[1-9][0-9]{0,19}")
NATIVE_WORKFLOW = ".github/workflows/native-add-instrumentation.yml"
OUTPUTS = {
    "app.apk": "app/build/outputs/apk/debug/app-debug.apk",
    "test.apk": "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
}
LIMITS = dict.fromkeys(OUTPUTS, 256 * 1024 * 1024) | {
    "source-sha": 41, "source-tree": 41, "SHA256SUMS": 512,
}


class RejectedEvidence(ValueError):
    pass


def require(ok, reason):
    if not ok:
        raise RejectedEvidence(reason)


def api(path):
    return json.loads(subprocess.check_output(["gh", "api", path]))


def complete(payload, key):
    rows = payload[key]
    require(len(rows) == payload["total_count"], "incomplete Actions inventory")
    return rows


def select(run, jobs, artifacts, repo_id, run_id, attempt):
    require(run["id"] == run_id and run["run_attempt"] == attempt
            and run["repository"]["id"] == run["head_repository"]["id"] == repo_id
            and run["path"] == NATIVE_WORKFLOW and run["event"] in {"pull_request", "workflow_dispatch"}
            and run["status"] == "completed" and run["conclusion"] == "failure"
            and SHA.fullmatch(run["head_sha"]), "expected a failed same-repository native attempt")
    same_attempt = [j for j in jobs if j["run_id"] == run_id and j["run_attempt"] == attempt
                    and j["status"] == "completed"]
    build = [j for j in same_attempt if j["name"] == "build-once"]
    require(len(build) == 1 and build[0]["conclusion"] == "success", "missing successful producer job")
    for name in ("Compile immutable installed debug app/test APK pair once", "Run actions/upload-artifact@v4"):
        require([s["conclusion"] for s in build[0]["steps"] if s["name"] == name] == ["success"],
                "producer did not compile and upload")
    failed_shards = [j for j in same_attempt if j["conclusion"] == "failure"
                     and re.fullmatch(r"add-review-device-test \([01]\)", j["name"])]
    require(failed_shards, "missing failed native shard")
    shard = failed_shards[0]["name"][-2]

    def artifact(name):
        matches = [a for a in artifacts if a["name"] == name]
        require(len(matches) == 1, "missing or duplicate attempt artifact")
        a = matches[0]
        origin = a["workflow_run"]
        require(a["expired"] is False and DIGEST.fullmatch(a["digest"])
                and origin["repository_id"] == origin["head_repository_id"] == repo_id
                and origin["id"] == run_id and origin["head_sha"] == run["head_sha"],
                "wrong artifact provenance")
        return a

    return (build[0]["id"], artifact(f"chunks-shared-debug-apks-attempt-{attempt}"),
            artifact(f"chunks-native-add-receipt-shard-{shard}-attempt-{attempt}"), shard)


def read_archive(path, limits, staging):
    with ZipFile(path) as archive:
        members = archive.infolist()
        require(len(members) == len(limits) and {m.filename for m in members} == set(limits),
                "unexpected ZIP member inventory")
        for member in members:
            mode = stat.S_IFMT(member.external_attr >> 16)
            require(mode in {0, stat.S_IFREG} and 0 < member.file_size <= limits[member.filename],
                    "unsafe ZIP member")
        staging.mkdir()
        sums = {}
        for member in members:
            digest = hashlib.sha256()
            with archive.open(member) as source, (staging / member.filename).open("xb") as output:
                for block in iter(lambda: source.read(1024 * 1024), b""):
                    digest.update(block)
                    output.write(block)
                require(output.tell() == member.file_size, "incomplete ZIP member")
            sums[member.filename] = digest.hexdigest()
        return sums


def download(repo, artifact, limits, staging):
    with tempfile.TemporaryFile() as archive:
        subprocess.run(["gh", "api", f"repos/{repo}/actions/artifacts/{artifact['id']}/zip"],
                       stdout=archive, check=True)
        archive.seek(0)
        require("sha256:" + hashlib.file_digest(archive, "sha256").hexdigest() == artifact["digest"],
                "downloaded ZIP digest mismatch")
        return read_archive(archive, limits, staging)


def verify_pair(pair, sums, shard, commit, run, run_id, attempt, source, shard_suite):
    tree = commit["tree"]["sha"]
    require(commit["sha"] == source and SHA.fullmatch(tree), "wrong Git commit or tree")
    parents = [p["sha"] for p in commit["parents"]]
    require((run["event"] == "workflow_dispatch" and run["head_sha"] == source)
            or (run["event"] == "pull_request" and len(parents) == 2 and parents[1] == run["head_sha"]),
            "tested commit does not belong to the producer")
    require(shard["source_sha"] == source and str(shard["run_id"]) == str(run_id)
            and str(shard["run_attempt"]) == str(attempt) and shard["suite"] == shard_suite
            and shard["reported_job_status"] == "failure", "wrong failed shard receipt")
    require((pair / "source-sha").read_bytes() == (source + "\n").encode()
            and (pair / "source-tree").read_bytes() == (tree + "\n").encode(), "wrong APK source or tree")
    sums = {name: sums[name] for name in OUTPUTS}
    require((pair / "SHA256SUMS").read_bytes() == "".join(f"{value}  {name}\n" for name, value in sums.items()).encode(),
            "APK member digest mismatch")
    return tree, sums


def main(run_text, attempt_text, source):
    require(RUN_ID.fullmatch(run_text) and re.fullmatch(r"[1-9][0-9]{0,4}", attempt_text)
            and SHA.fullmatch(source), "invalid producer coordinates")
    run_id, attempt = int(run_text), int(attempt_text)
    repo = os.environ["GITHUB_REPOSITORY"]
    repo_id = int(os.environ["GITHUB_REPOSITORY_ID"])
    root = f"repos/{repo}/actions/runs/{run_id}"
    require(api(root)["run_attempt"] == attempt, "producer attempt is stale")
    run = api(f"{root}/attempts/{attempt}")
    build, apk, receipt, shard_number = select(
        run, complete(api(f"{root}/attempts/{attempt}/jobs?per_page=100"), "jobs"),
                                 complete(api(f"{root}/artifacts?per_page=100"), "artifacts"),
                                 repo_id, run_id, attempt)
    # Keep the staged APKs on the same filesystem as their final debug paths.
    build_dir = Path("app/build")
    build_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=build_dir, prefix="diagnostic-restore-") as directory:
        staging = Path(directory)
        shard_path = staging / "shard"
        download(repo, receipt, {"digest.json": 2 * 1024 * 1024}, shard_path)
        shard = json.loads((shard_path / "digest.json").read_bytes())
        pair = staging / "apks"
        sums = download(repo, apk, LIMITS, pair)
        shard_suite = f"api35-native-add-shard-{shard_number}"
        tree, sums = verify_pair(pair, sums, shard, api(f"repos/{repo}/git/commits/{source}"), run,
                                 run_id, attempt, source, shard_suite)
        with ExitStack() as rollback:
            for name, destination in OUTPUTS.items():
                output = Path(destination)
                output.parent.mkdir(parents=True, exist_ok=True)
                # The on-disk proof must precede publication. A hard link
                # publishes without a second copy or replacing an existing APK.
                os.link(pair / name, output)
                rollback.callback(output.unlink)
            proof = {"run": run_id, "attempt": attempt, "job": build, "artifact": apk["id"],
                     "archive_sha256": apk["digest"], "shard_artifact": receipt["id"],
                     "producer_conclusion": "success", "qualification_conclusion": "failure",
                     "variant": "debug", "source": source, "tree": tree, "apk_sha256": sums}
            (Path(os.environ["RUNNER_TEMP"]) / "failed-native-producer.json").write_text(
                json.dumps(proof, sort_keys=True) + "\n")
            rollback.pop_all()
    print(f"CHUNKS_DIAGNOSTIC_PRODUCER: run={run_id} attempt={attempt} job={build} source={source} build_skipped=true")


if __name__ == "__main__":
    try:
        main(*sys.argv[1:])
    except RejectedEvidence as error:
        sys.exit(f"Failed native APK reuse refused: {error}")
    except (OSError, KeyError, TypeError, ValueError, subprocess.SubprocessError):
        sys.exit("Failed native APK reuse could not read required evidence")

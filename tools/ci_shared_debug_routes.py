#!/usr/bin/env python3
"""Preserve existing per-lane PR paths inside one shared debug APK workflow.

GitHub still applies the outer union path filter. Inside it, classify the
complete PR file set; stale, incomplete or ambiguous metadata selects all
lanes rather than skipping a required test. No API mutations.
"""
from __future__ import annotations

import json
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "tools/ci_shared_debug_routes.json"
LANES = ("native", "protocol", "combined", "remove", "api29", "resume", "owned_documents", "native_delete")
CROSS_SEED_PATH = "app/src/main/java/io/github/gamesbyian/chunks/LocalCrossSeedComparison.kt"
ASSEMBLED_SCOPE_PREFIX = "CI-INTEGRATION-SCOPE:"
ASSEMBLED_SCOPE_MARKER = ASSEMBLED_SCOPE_PREFIX + " assembled"
ASSEMBLED_LANES = frozenset({"native", "combined", "remove", "api29"})


def load_routes(path=MANIFEST):
    data = json.loads(Path(path).read_text())
    if data.get("schema") != "chunks-shared-debug-route-v1" or set(data["lanes"]) != set(LANES):
        raise ValueError("Unknown shared debug route contract")
    for patterns in [data["common"], *data["lanes"].values()]:
        if not isinstance(patterns, list) or not patterns or len(set(patterns)) != len(patterns):
            raise ValueError("Missing or duplicate route patterns")
        for item in patterns:
            if not isinstance(item, str):
                raise ValueError("Invalid path pattern")
            pattern = item.removeprefix("!")
            literal = pattern.removesuffix("/**")
            if (not literal or literal.startswith("/") or ".." in Path(literal).parts
                    or not re.fullmatch(r"[A-Za-z0-9_./*-]+", literal)
                    or ("*" in literal and ("*" in str(Path(literal).parent) or literal.count("*") != 1))):
                raise ValueError("Unsupported shared debug route glob")
    if any(p.startswith("!") for p in data["common"]):
        raise ValueError("Shared control paths cannot be negative")
    return data


def matches(pattern, path):
    if pattern.endswith("/**"):
        return path.startswith(pattern[:-2])
    if "*" in pattern:
        return re.fullmatch(re.escape(pattern).replace(r"\*", "[^/]*"), path) is not None
    return path == pattern


def matches_ordered(patterns, paths):
    for path in paths:
        selected = False
        for pattern in patterns:
            if matches(pattern.removeprefix("!"), path):
                selected = not pattern.startswith("!")
        if selected:
            return True
    return False


def select_paths(routes, paths):
    if matches_ordered(routes["common"], paths):
        return set(LANES)
    return {lane for lane in LANES if matches_ordered(routes["lanes"][lane], paths)}


def route_patterns(routes, lane):
    return [*routes["lanes"][lane], *routes["common"]]


def union_patterns(routes):
    # Current per-lane negative globs do not mask a positive from the other
    # lane: the offline contract explicitly tests every literal/broad witness.
    return list(dict.fromkeys([*(p for lane in LANES for p in routes["lanes"][lane]), *routes["common"]]))


def get_json(path):
    result = subprocess.run(["gh", "api", "--method", "GET", path],
                            capture_output=True, text=True, check=True, timeout=30)
    return json.loads(result.stdout)


def assembled_scope(pr):
    """One explicit additive opt-in, fixed before readiness; never a gate waiver.

    Body text is untrusted metadata. Do not interpret arbitrary arguments or
    echo it. A malformed or duplicate directive leaves the extra scope
    uncertain. Verified paths still determine the specialist witnesses.
    """
    body = pr.get("body")
    if body is None:
        return False
    if not isinstance(body, str):
        return None
    directives = [line for line in body.splitlines()
                  if line.strip().startswith(ASSEMBLED_SCOPE_PREFIX)]
    if not directives:
        return False
    if directives != [ASSEMBLED_SCOPE_MARKER]:
        return None
    return True


def identity(pr):
    count = pr["changed_files"]
    if type(count) is not int or not 1 <= count <= 3000:
        raise ValueError("Incomplete/oversized changed-file set")
    head, base = pr["head"]["sha"], pr["base"]["sha"]
    if not all(isinstance(x, str) and re.fullmatch(r"[0-9a-f]{40}", x) for x in (head, base)):
        raise ValueError("Invalid PR source identity")
    return head, base, count


def pr_paths_and_scope(repo, event, fetch=get_json):
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo):
        raise ValueError("Invalid repository")
    number = event["number"]
    if type(number) is not int or number < 1:
        raise ValueError("Invalid PR number")
    original = event["pull_request"]
    expected = identity(original)
    endpoint = f"repos/{repo}/pulls/{number}"
    before = fetch(endpoint)
    if identity(before) != expected:
        raise ValueError("PR moved before route observation")
    count = expected[2]
    paths, seen = set(), set()
    for page in range(1, (count + 99) // 100 + 1):
        records = fetch(f"{endpoint}/files?per_page=100&page={page}")
        if not isinstance(records, list) or len(records) != min(100, count - len(seen)):
            raise ValueError("Incomplete PR files page")
        for entry in records:
            filename = entry["filename"]
            if not isinstance(filename, str) or not filename or filename in seen:
                raise ValueError("Invalid or repeated PR file")
            seen.add(filename)
            paths.add(filename)
            previous = entry.get("previous_filename")
            if previous is not None:
                if not isinstance(previous, str) or not previous:
                    raise ValueError("Invalid renamed source")
                paths.add(previous)
    after = fetch(endpoint)
    if len(seen) != count or identity(after) != expected:
        raise ValueError("PR changed during route observation")
    scopes = {assembled_scope(pr) for pr in (original, before, after)}
    return paths, scopes.pop() if len(scopes) == 1 else None


def pr_paths(repo, event, fetch=get_json):
    return pr_paths_and_scope(repo, event, fetch)[0]


def choose(routes, event_name, scope, event=None, repo=None, fetch=get_json):
    if event_name == "schedule":
        return set(LANES), "scheduled-checkpoint"
    if event_name == "workflow_dispatch":
        if scope == "cross-seed":
            return {"cross_seed"}, "manual"
        if scope not in (*LANES, "both", "all"):
            raise ValueError("Invalid manual scope")
        return (set(LANES) if scope == "all" else {"native", "protocol"} if scope == "both" else {scope}), "manual"
    if event_name != "pull_request":
        raise ValueError("Unexpected shared debug event")
    try:
        paths, assembled = pr_paths_and_scope(repo, event, fetch)
        selected = select_paths(routes, paths)
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError):
        return set(LANES), "conservative-incomplete-pr-metadata"
    exact_cross_seed = selected == {"native"} and paths == {CROSS_SEED_PATH}
    cross_seed_harness = "tools/installed_cross_seed.sh" in paths
    if assembled is not False:
        # A valid marker adds companions. Ambiguous scope retains all regular
        # lanes as well as the specialist identified by the verified paths.
        extra = ASSEMBLED_LANES if assembled else set(LANES)
        reason = "assembled-integration-pr-files" if assembled else "conservative-ambiguous-integration-scope"
        selected = (selected or set(LANES)) | extra
        if exact_cross_seed or cross_seed_harness:
            selected.add("cross_seed")
        if exact_cross_seed:
            reason += "-with-exact-cross-seed"
        return selected, reason
    if exact_cross_seed:
        return {"cross_seed"}, "exact-cross-seed-pr-files"
    # Changes to the executable focused runner must qualify the runner itself,
    # in addition to all existing regression routes. Never use the pilot
    # receipt as a substitute for the isolated-feature acceptance gate.
    if cross_seed_harness:
        return (selected or set(LANES)) | {"cross_seed"}, "cross-seed-harness-validation"
    return (selected, "exact-pr-files") if selected else (set(LANES), "conservative-unmatched-dispatch")


def require_reviewed_resume_tree(selected, event_name, event, checkout=ROOT):
    """Fail early only when the existing resume source gate applies.

    The two installed resume consumers still independently check the exact
    source tree and APK digest. Do not weaken their gate, choose fewer lanes,
    or treat missing identity as success. A stale base that changes the
    synthetic merge tree makes this complete selected campaign unqualified.
    """
    if event_name != "pull_request" or "resume" not in selected:
        return
    try:
        head = event["pull_request"]["head"]["sha"]
        if not isinstance(head, str) or not re.fullmatch(r"[0-9a-f]{40}", head):
            raise ValueError("Invalid reviewed head")

        def git(*args):
            return subprocess.run(["git", *args], cwd=checkout, capture_output=True,
                                  text=True, check=True, timeout=30).stdout.strip()

        git("fetch", "--no-tags", "--depth=1", "origin", head)
        if git("rev-parse", "FETCH_HEAD") != head:
            raise ValueError("Wrong fetched commit")
        if git("rev-parse", "FETCH_HEAD^{tree}") != git("rev-parse", "HEAD^{tree}"):
            raise ValueError("Different reviewed tree")
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError):
        raise ValueError("Resume source preflight could not confirm exact reviewed head tree; reconcile before allocation") from None
    print("CHUNKS_SHARED_DEBUG_RESUME_TREE: exact reviewed tree matched")


def main():
    routes = load_routes()
    event_name = os.environ["GITHUB_EVENT_NAME"]
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    selected, reason = choose(routes, event_name, os.environ.get("CHUNKS_SCOPE") or "native",
                              event, os.environ["GITHUB_REPOSITORY"])
    # Before publishing lane outputs: a failed selector must not allocate the
    # shared build or installed jobs for a source tree resume will reject.
    require_reviewed_resume_tree(selected, event_name, event)
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        for lane in (*LANES, "cross_seed"):
            output.write(f"{lane}={'true' if lane in selected else 'false'}\n")
        focused = reason == "exact-cross-seed-pr-files" or reason.endswith("-with-exact-cross-seed")
        output.write(f"cross_seed_focused={'true' if focused else 'false'}\n")
    print("CHUNKS_SHARED_DEBUG_ROUTE:", reason, ",".join(sorted(selected)))


if __name__ == "__main__":
    main()

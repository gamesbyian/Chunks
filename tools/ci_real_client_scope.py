#!/usr/bin/env python3
"""Select a disposable interop family only for a verified, exclusive PR diff."""
import json
import os
from pathlib import Path
import subprocess

from tools.ci_shared_debug_routes import get_json, pr_paths

APP = "app/src/main/java/io/github/gamesbyian/chunks/"
TESTS = "app/src/test/java/io/github/gamesbyian/chunks/"
FAMILIES = {
    "clients": {
        APP + "rpc/QBittorrentClient.kt",
        APP + "rpc/QBittorrentReadOnlyRpc.kt",
        TESTS + "QBittorrentPeerBanInteropTest.kt",
    },
    "prowlarr": {
        APP + "discovery/ProwlarrConnect.kt",
        APP + "ServiceHttp.kt",
        TESTS + "discovery/ProwlarrInteropTest.kt",
        "tools/interop/start_prowlarr.sh",
        "tools/interop/fake_torznab.py",
    },
}


def choose(event_name, requested, event, repo, fetch=get_json):
    if event_name == "schedule":
        return "full"
    if event_name == "workflow_dispatch":
        if requested not in {"full", *FAMILIES}:
            raise ValueError("Invalid manual interop scope")
        return requested
    if event_name != "pull_request":
        raise ValueError("Unexpected interop event")
    try:
        paths = pr_paths(repo, event, fetch)
    except (KeyError, OSError, TypeError, ValueError, subprocess.SubprocessError):
        return "full"
    # Changing this executable scope controller requires an actual hosted
    # proof of all three modes. Ordinary feature PRs still run one scope.
    if "tools/ci_real_client_scope.py" in paths:
        return "pilot"
    return next((scope for scope, owned in FAMILIES.items() if paths and paths <= owned), "full")


def campaign(scope):
    if scope == "pilot":
        return ["full", "clients", "prowlarr"]
    if scope not in {"full", *FAMILIES}:
        raise ValueError("Invalid interop campaign")
    return [scope]


def main():
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    scope = choose(os.environ["GITHUB_EVENT_NAME"], os.environ["REQUESTED_INTEROP_SCOPE"], event,
                   os.environ["GITHUB_REPOSITORY"])
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        output.write(f"scope={scope}\n")
        output.write("scopes=" + json.dumps(campaign(scope), separators=(",", ":")) + "\n")
    print(f"CHUNKS_REAL_CLIENT_SCOPE: {scope}")


if __name__ == "__main__":
    main()

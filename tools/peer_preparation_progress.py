#!/usr/bin/env python3
"""Bounded, secret-free status of the disposable real-peer fixture preparation.

Only fixed phase/fixture/category labels, bounded numbers and run identity are
persisted; source URLs, metainfo, credentials, paths and native alerts are never logged.
This is diagnostic only and cannot qualify a source or authorize an Add.
"""
import argparse
import json
import http.client
import os
import re
import socket
import ssl
import time
import urllib.error
from pathlib import Path

PHASES = frozenset(("publisher-metainfo", "debian-index", "debian-checksums",
                    "debian-metainfo", "debian-verify", "publisher-prefix",
                    "native-piece-check", "source-verified"))
FIXTURES = frozenset(("magnet", "magnet2", "magnet3", "magnet4", "magnet5", "magnet0", "all"))
NAME = "PREPARATION-PROGRESS.json"


def write_progress(root: Path, phase: str, fixture: str) -> bool:
    if phase not in PHASES or fixture not in FIXTURES:
        raise ValueError("Unrecognized fixture preparation milestone")
    try:
        temp = root / ".PREPARATION-PROGRESS.tmp"
        temp.write_text(json.dumps({"phase": phase, "fixture": fixture}) + "\n",
                        encoding="ascii")
        temp.replace(root / NAME)
        return True
    except OSError:
        # Best-effort diagnostics must never turn a valid source into a false red.
        return False


def read_progress(root: Path):
    try:
        path = root / NAME
        if path.stat().st_size > 200:
            return None
        data = json.loads(path.read_text(encoding="ascii"))
        if not isinstance(data, dict) or set(data) != {"phase", "fixture"}:
            return None
        if data["phase"] in PHASES and data["fixture"] in FIXTURES:
            return data["phase"], data["fixture"]
    except (OSError, ValueError, UnicodeError, TypeError, KeyError):
        pass
    return None


# The failure marker also acts as the existing workflow's preparation-abort
# sentinel. Neither it nor the retry marker can authorize source acceptance.
_EVENT_NAMES = {"failure": "PREPARATION-FAILURE.json", "retry": "PREPARATION-RETRY.json"}
_CATEGORIES = frozenset(("http", "timeout", "connection", "temporary-dns",
                         "incomplete-read", "tls", "transport", "validation", "io", "other"))
_RETRY_HTTP = frozenset((408, 429, 500, 502, 503, 504))
_RETRY_TRANSPORT = frozenset(("timeout", "connection", "temporary-dns", "incomplete-read"))


def failure_kind(error):
    """No exception strings, bodies, hosts, paths or arbitrary class names."""
    if isinstance(error, urllib.error.HTTPError):
        code = error.code
        return ("http", code) if type(code) is int and 100 <= code <= 599 else ("other", None)
    reason = error.reason if isinstance(error, urllib.error.URLError) else error
    if isinstance(reason, ssl.SSLError):
        return "tls", None
    if isinstance(reason, TimeoutError):
        return "timeout", None
    if isinstance(reason, (ConnectionResetError, ConnectionAbortedError)):
        return "connection", None
    if isinstance(reason, socket.gaierror) and reason.errno == socket.EAI_AGAIN:
        return "temporary-dns", None
    if isinstance(reason, http.client.IncompleteRead):
        return "incomplete-read", None
    if isinstance(error, urllib.error.URLError):
        return "transport", None
    if isinstance(error, ValueError):
        return "validation", None
    if isinstance(error, OSError):
        return "io", None
    return "other", None


def metadata_retry_delay(error):
    category, status = failure_kind(error)
    if category in _RETRY_TRANSPORT:
        return 10
    if category != "http" or status not in _RETRY_HTTP:
        return None
    # Respect a server's explicit backoff. If it exceeds this bounded
    # preparation budget, or is not a numeric delay, remain red.
    after = error.headers.get("Retry-After") if error.headers is not None else None
    if after is not None:
        if not isinstance(after, str) or not re.fullmatch(r"[0-9]{1,3}", after):
            return None
        seconds = int(after)
        return max(5, seconds) if seconds <= 30 else None
    return 30 if status == 429 else 10


def write_event(root, kind, error, env, delay=None):
    name = _EVENT_NAMES[kind]
    phase, fixture = read_progress(root) or ("unavailable", "unavailable")
    category, status = failure_kind(error)
    data = {"source_sha": env.get("GITHUB_SHA"), "run_id": env.get("GITHUB_RUN_ID"),
            "run_attempt": env.get("GITHUB_RUN_ATTEMPT"), "kind": kind,
            "phase": phase, "fixture": fixture, "category": category,
            "http_status": status, "retry_delay_seconds": delay}
    try:
        temp = root / ("." + name + ".tmp")
        temp.write_text(json.dumps(data) + "\n", encoding="ascii")
        temp.replace(root / name)
        return True
    except (OSError, UnicodeError):
        return False


def read_event(root, kind, env):
    """Only the current run's bounded, typed diagnostic may be published."""
    try:
        path = root / _EVENT_NAMES[kind]
        if path.stat().st_size > 1024:
            return None
        data = json.loads(path.read_text(encoding="ascii"))
        keys = {"source_sha", "run_id", "run_attempt", "kind", "phase", "fixture",
                "category", "http_status", "retry_delay_seconds"}
        if not isinstance(data, dict) or set(data) != keys or data["kind"] != kind:
            return None
        for key, env_key, pattern in (
                ("source_sha", "GITHUB_SHA", r"[0-9a-f]{40}"),
                ("run_id", "GITHUB_RUN_ID", r"[1-9][0-9]{0,19}"),
                ("run_attempt", "GITHUB_RUN_ATTEMPT", r"[1-9][0-9]{0,9}")):
            if (not isinstance(data[key], str) or not re.fullmatch(pattern, data[key])
                    or data[key] != env.get(env_key)):
                return None
        if (data["phase"] not in PHASES | {"unavailable"}
                or data["fixture"] not in FIXTURES | {"unavailable"}
                or data["category"] not in _CATEGORIES):
            return None
        if (data["phase"] == "unavailable") != (data["fixture"] == "unavailable"):
            return None
        status, delay = data["http_status"], data["retry_delay_seconds"]
        if data["category"] == "http":
            if type(status) is not int or not 100 <= status <= 599:
                return None
        elif status is not None:
            return None
        if kind == "retry":
            if (type(delay) is not int or not 5 <= delay <= 30
                    or not (data["category"] in _RETRY_TRANSPORT or status in _RETRY_HTTP)):
                return None
            if data["phase"] not in ("debian-index", "debian-checksums", "debian-metainfo"):
                return None
        elif delay is not None:
            return None
        return data
    except (OSError, ValueError, UnicodeError, TypeError, KeyError):
        return None


class DebianMetadataReader:
    """One read-only retry across the entire Debian preparation, not per URL."""

    def __init__(self, root, fetch, env, sleep=time.sleep):
        self.root, self.fetch, self.env, self.sleep = root, fetch, env, sleep
        self.used = False

    def __call__(self, url, cap):
        try:
            return self.fetch(url, cap)
        except Exception as error:
            delay = metadata_retry_delay(error)
            if self.used or delay is None:
                raise
            if (not write_event(self.root, "retry", error, self.env, delay)
                    or read_event(self.root, "retry", self.env) is None):
                raise
            self.used = True
            self.sleep(delay)
            # Same original approved source, response cap and validation path.
            # Do not replay validation or mutate any torrent/Android state.
            return self.fetch(url, cap)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    args = parser.parse_args()
    state = read_progress(args.root)
    if state is None:
        print("CHUNKS_PEER_PREPARATION: milestone=unavailable")
    else:
        print(f"CHUNKS_PEER_PREPARATION: phase={state[0]} fixture={state[1]}")
    for kind in ("retry", "failure"):
        event = read_event(args.root, kind, os.environ)
        if event is not None:
            print("CHUNKS_PEER_PREPARATION_EVENT:", json.dumps(event, sort_keys=True))


if __name__ == "__main__":
    main()

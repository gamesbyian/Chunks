#!/usr/bin/env python3
"""Fail when third_party/aya/src/main is not exactly the git tree that third_party/aya/PIN.md names."""
import hashlib, re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent / "third_party/aya"


def git(kind, data):
    return hashlib.sha1(f"{kind} {len(data)}\0".encode() + data).digest()


def tree(folder):
    rows = []
    for path in folder.iterdir():
        name = path.name.encode()
        if path.is_dir():
            rows.append((name + b"/", b"40000 " + name + b"\0" + tree(path)))
        else:
            rows.append((name, b"100644 " + name + b"\0" + git("blob", path.read_bytes())))
    return git("tree", b"".join(row for _, row in sorted(rows)))


wanted = re.search(r"Git tree of `aya/src/main`: `([0-9a-f]{40})`", (ROOT / "PIN.md").read_text()).group(1)
found = tree(ROOT / "src/main").hex()
if found != wanted:
    raise SystemExit(f"third_party/aya/src/main is {found}, not the pinned {wanted}")
print("AYA matches its pin")

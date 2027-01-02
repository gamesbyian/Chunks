#!/usr/bin/env python3
"""Fail when a workflow that can hold a credential runs an action that its author can change later.

A workflow holds a credential when it reads a secret, passes secrets on, or may write to this repository or ask for an
identity token. Every action in it, and in the local actions and workflows it calls, must name a full commit.
"""
import re, sys
from pathlib import Path

CREDENTIAL = re.compile(r"\$\{\{(?:(?!\}\}).)*\bsecrets\s*[.\[]|^\s*secrets:|^\s*(?:id-token|contents|packages|actions|pull-requests|issues):\s*write\b"
                        r"|^\s*permissions:\s*write-all\b", re.M)
USES = re.compile(r"^\s*(?:-\s*)?uses:\s*['\"]?([^\s'\"#]+)", re.M)
COMMIT = re.compile(r"[^@]+@[0-9a-f]{40}")


def unpinned(root):
    """{file: [movable uses]} for every credentialed workflow and whatever it calls locally."""
    def source(path):
        return "\n".join("" if line.lstrip().startswith("#") else line for line in path.read_text(encoding="utf-8").splitlines())

    workflows = sorted((root / ".github/workflows").glob("*.y*ml"))
    wanted = [path for path in workflows if CREDENTIAL.search(source(path))]
    seen, found = set(), {}
    while wanted:
        path = wanted.pop()
        if path in seen:
            continue
        seen.add(path)
        for used in USES.findall(source(path)):
            if used.startswith("./"):
                local = root / used
                wanted.append(local if local.suffix in (".yml", ".yaml") else
                              next(file for file in (local / "action.yml", local / "action.yaml") if file.exists()))
            elif not (COMMIT.fullmatch(used) or re.fullmatch(r"docker://[^@]+@sha256:[0-9a-f]{64}", used)):
                found.setdefault(str(path.relative_to(root)), []).append(used)
    return found


if __name__ == "__main__":
    problems = unpinned(Path(__file__).resolve().parent.parent)
    for name, uses in sorted(problems.items()):
        print(f"{name}: {', '.join(sorted(set(uses)))}")
    if problems:
        sys.exit("Name a full commit, with the version in a comment, for each action above.")
    print("Credentialed workflows name exact action commits")

#!/usr/bin/env python3
"""Offline audit for documentation-validation event path filters.

The docs lane intentionally watches its own tooling and CI contract files.
Check PR/push symmetry and targets so a future agent cannot silently drop a
necessary path or add a dead/misleading filter.
"""
from __future__ import annotations

import glob
from pathlib import Path
import re


EVENT = re.compile(r"^  (push|pull_request):(?:\s*#.*)?$")
PATHS = re.compile(r"^    paths(?:-ignore)?:[ \t]*([&*][\w-]+)?[ \t]*$")
ITEM = re.compile(r"""^      - ['"]([^'"]+)['"]\s*$""")


def event_filters(text: str, event: str) -> list[str]:
    """Read a documentation event's literal path list or its shared YAML sequence."""
    filters: dict[str, list[str]] = {}
    anchors: dict[str, list[str]] = {}
    active_event = None
    active_paths = None
    for line in text.splitlines():
        event_match = EVENT.fullmatch(line)
        if event_match:
            active_event = event_match.group(1)
            active_paths = None
            continue
        if line and not line.startswith((" ", "#")):
            active_event = None
        if active_event is None:
            continue
        scope_match = PATHS.fullmatch(line)
        if scope_match:
            reference = scope_match.group(1)
            if reference and reference.startswith("*"):
                filters[active_event] = anchors.get(reference[1:], [])
                active_paths = None
            else:
                active_paths = filters[active_event] = []
                if reference:
                    anchors[reference[1:]] = active_paths
            continue
        if line.startswith("    ") and not line.startswith("      ") and line.strip() and not line.lstrip().startswith("#"):
            active_paths = None
        if active_paths is not None:
            item = ITEM.fullmatch(line)
            if item:
                active_paths.append(item.group(1))
    return filters.get(event, [])


def problems(text: str, root: Path) -> list[str]:
    errors: list[str] = []
    lists = {event: event_filters(text, event) for event in ("push", "pull_request")}
    for event, entries in lists.items():
        if not entries:
            errors.append(f"{event}: no documentation validation path filters")
            continue
        duplicates = sorted({p for p in entries if entries.count(p) > 1})
        if duplicates:
            errors.append(f"{event}: {len(duplicates)} duplicated path filter(s)")
        for path in entries:
            pattern = path.removeprefix("!")
            if not pattern or pattern.startswith("/") or ".." in Path(pattern).parts:
                errors.append(f"{event}: invalid path filter")
                continue
            if not glob.glob(str(root / pattern), recursive=True):
                # Emit only a generic count, not arbitrary user-controlled
                # filenames or paths, into a public CI summary.
                errors.append(f"{event}: unmatched path filter")
    if lists["push"] != lists["pull_request"]:
        errors.append("push and pull_request docs filters differ")
    return errors


def main() -> int:
    root = Path(__file__).resolve().parents[1]
    workflow = root / ".github/workflows/documentation-validation.yml"
    try:
        errors = problems(workflow.read_text(encoding="utf-8"), root)
    except OSError:
        print("Documentation dispatch contract: cannot read workflow")
        return 2
    if errors:
        for item in sorted(set(errors)):
            print("Documentation dispatch contract:", item)
        return 1
    print("Documentation dispatch contract: symmetric, unique, valid paths")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

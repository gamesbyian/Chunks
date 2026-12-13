#!/usr/bin/env python3
"""Find source traffic census omissions before hosted Android setup."""
import json
from pathlib import Path
import re
import sys


ROOT = Path(__file__).resolve().parents[1]


def check_sources(root: Path, policy: dict) -> list[str]:
    if not root.is_dir():
        return ["Kotlin source root is missing"]

    primitive = re.compile(policy["primitive"])
    found = {}
    for path in sorted(root.rglob("*.kt")):
        for line_no, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if line.lstrip().startswith(("//", "*")):
                continue
            if primitive.search(line):
                found[path.relative_to(root).as_posix()] = line_no
                break

    engine = policy["native_engine"]
    classified = set(policy["classified"]) - {engine}
    literal_only = set(policy["literal_only"])
    expected = classified | literal_only
    problems = [
        f"{path}:{found[path]}: unclassified network path. Review the traffic class and proxy coverage declarations."
        for path in sorted(found.keys() - expected)
    ]
    problems.extend(f"{path}: census entry has no remaining primitive" for path in sorted(expected - found.keys()))
    engine_path = root / engine
    if (policy["classified"].get(engine) != "PEERS" or not engine_path.is_file()
            or "org.libtorrent4j" not in engine_path.read_text(encoding="utf-8")):
        problems.append(f"{engine}: native traffic owner is missing from the census")
    return problems


def main() -> int:
    policy = json.loads((ROOT / "tools/network_traffic_census.json").read_text(encoding="utf-8"))
    problems = check_sources(ROOT / "app/src/main/java/io/github/gamesbyian/chunks", policy)
    if problems:
        print("\n".join(problems), file=sys.stderr)
        return 1
    print("Network traffic census source paths verified")
    return 0


if __name__ == "__main__":
    sys.exit(main())

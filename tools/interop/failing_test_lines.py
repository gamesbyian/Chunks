"""Print each failing JVM test with its exception type and this app's own stack lines, never the message.

Lines a test itself printed as CHUNKS_DIAGNOSTIC are repeated; they must already be free of private data.
"""
import pathlib
import re
import sys
import xml.etree.ElementTree as ElementTree


def failing_lines(report):
    root = ElementTree.parse(report).getroot()
    for output in root.iter("system-out"):
        yield from (line[:1000] for line in (output.text or "").splitlines() if line.startswith("CHUNKS_DIAGNOSTIC:"))
    for case in root.iter("testcase"):
        for kind in ("failure", "error"):
            for failure in case.findall(kind):
                frames = re.findall(r"^\s*at (?:\S*/)?io\.github\.gamesbyian\.chunks\.\S*\((\w+\.kt:\d+)\)",
                                    failure.text or "", re.MULTILINE)
                exception = (failure.get("type") or "").rsplit(".", 1)[-1]
                yield f"{case.get('classname')}.{case.get('name')}: {exception} at {', '.join(frames[:6]) or 'no app frame'}"


if __name__ == "__main__":
    for path in sorted(pathlib.Path(sys.argv[1]).glob("TEST-*.xml")):
        for line in failing_lines(path):
            print("CHUNKS_FAILED_TEST:", line)

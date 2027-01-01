"""Which installed tests can skip themselves, read from their Kotlin source.

A test is gated when it, a helper it calls in the same file, or a @Before method
makes a JUnit assumption. Used to keep tools/native_add_skips.json complete.
"""
from pathlib import Path
import re

ASSUME = re.compile(r"\b(?:Assume\.)?assume(?:True|False|NotNull|NoException|That)\s*\(")
FUNCTION = re.compile(r"^([ \t]*)((?:@[^\n]*[ \t]+)?(?:(?:private|internal|override|inline|suspend)[ \t]+)*"
                      r"fun[ \t]+(?:<[^>\n]*>[ \t]*)?(?:[\w.<>?]+\.)?`?(\w+)`?[ \t]*\()", re.M)
CLASS = re.compile(r"^(?:\w+[ \t]+)*class[ \t]+(\w+)", re.M)


def _functions(source):
    """(class name, function name, annotations, body) for each function of a class."""
    classes = [(m.start(), m.group(1)) for m in CLASS.finditer(source)]
    starts = []
    for match in FUNCTION.finditer(source):
        owner = [name for at, name in classes if at < match.start()]
        # Only members one level in. A local function belongs to the test that holds it.
        if owner and len(match.group(1).expandtabs(4)) == 4:
            starts.append((match, owner[-1]))
    for index, (match, owner) in enumerate(starts):
        end = starts[index + 1][0].start() if index + 1 < len(starts) else len(source)
        before = source[:match.start()].split("\n")[:-1]
        marks = match.group(2)
        while before and before[-1].strip().startswith("@"):
            marks += "\n" + before.pop()
        yield owner, match.group(3), marks, source[match.end():end]


def installed_tests(root):
    """Map 'package.Class#method' to whether the test can skip itself."""
    found = {}
    for path in sorted(Path(root).rglob("*.kt")):
        source = path.read_text(encoding="utf-8")
        package = re.search(r"^package (\S+)", source, re.M)
        functions = list(_functions(source))
        gated = {name for _, name, _, body in functions if ASSUME.search(body)}
        grew = True
        while grew:
            calls = re.compile(r"\b(?:" + "|".join(map(re.escape, sorted(gated))) + r")\b\s*[({<]") if gated else None
            more = {name for _, name, _, body in functions if calls and calls.search(body)} - gated
            gated |= more
            grew = bool(more)
        before = {owner for owner, name, marks, _ in functions if "@Before" in marks and name in gated}
        for owner, name, marks, _ in functions:
            if re.search(r"@Test\b", marks):
                found[f"{package.group(1)}.{owner}#{name}"] = name in gated or owner in before
    return found

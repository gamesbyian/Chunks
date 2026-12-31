#!/usr/bin/env python3
"""Write app/src/main/assets/language/catalog.json from the tr(…) and message(…) calls in the Kotlin sources.

  build_language_catalog.py          write the catalog
  build_language_catalog.py --check  fail when the committed catalog differs, or when a call cannot be read

An id has one English text everywhere, and both are literals. See docs/LANGUAGE-PACK-FORMAT.md.
"""
import hashlib, json, re, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "app/src/main/java/io/github/gamesbyian/chunks"
CATALOG = ROOT / "app/src/main/assets/language/catalog.json"
CALL = re.compile(r'(?<![\w.])(tr|message)\(\s*(?=")')
LITERAL = re.compile(r'"((?:[^"\\\n]|\\.)*)"')
ESCAPES = {"n": "\n", "t": "\t", "r": "\r", "b": "\b", '"': '"', "'": "'", "\\": "\\", "$": "$"}


# Text that a server, a certificate reader or a journal of Chunks reads. Written in another language it would break them.
MACHINE = re.compile(r"<\?xml|-----BEGIN|(?!HTTP)[A-Z][A-Z0-9]{3,}(?: \{\w+\}){1,2}$|[\w-]+=\{\w+\} |(?:token|Bearer|Basic|Digest) \{\w+\}$")

# Everyday screens come first, so that a first partial translation covers what people see most.
EVERYDAY = re.compile(r"(Chunks\w*|App\w*|Add\w*|Options\w*|OfflineHelp|ContextHelp|Combined\w*|Transfer\w*|SettingsRegistry|Settings\w*|"
                      r"Interface\w*|MainActivity|WhatsNew\w*|Navigation\w*|Details\w*|Naming\w*|AutoNaming|Connection\w*|QuickFilter\w*|"
                      r"SaveFile|Verified\w*|LocalEngineScreen|LocalEngineParts|Local(?:Transfer|Details|Add)\w*|l10n/.*|exports/.*|privacy/.*|model/.*)")
DEVICE_SCREENS = re.compile(r"(Local|Delivery|Folder|Multi|Batch|Media|Snapshot|Space|Torrent|Completion|seeding/|Seeding)")
DEVICE_WORK = re.compile(r"(engine|storage|snapshots|create)/")
OTHER = re.compile(r"(discovery|media)/")


def part(id_, areas):
    first = areas[0]
    if id_.startswith("common.") or EVERYDAY.fullmatch(first):
        return 0
    return 1 if DEVICE_SCREENS.match(first) else 2 if DEVICE_WORK.match(first) else 4 if OTHER.match(first) else 3


def text(raw, where):
    def one(m):
        if m.group(1):
            return chr(int(m.group(1), 16))
        if m.group(2) not in ESCAPES:
            raise SystemExit(f"{where}: unknown escape \\{m.group(2)}")
        return ESCAPES[m.group(2)]
    if re.search(r"(?<!\\)(?:\\\\)*\$[A-Za-z_{]", raw):
        raise SystemExit(f"{where}: a message is not a literal: {raw[:80]}")
    # Surrogate pairs written as two escapes become one character.
    return re.sub(r"\\(?:u([0-9a-fA-F]{4})|(.))", one, raw).encode("utf-16", "surrogatepass").decode("utf-16")


def literals(source, at, where):
    """The "…" + "…" expression at a position, and where it ends."""
    parts = []
    while True:
        m = LITERAL.match(source, at)
        if not m:
            raise SystemExit(f"{where}: a message is not a literal")
        parts.append(text(m.group(1), where))
        more = re.compile(r"\s*\+\s*").match(source, m.end())
        if not more:
            return "".join(parts), m.end()
        at = more.end()


def collect():
    found, problems = {}, []
    for path in sorted(SOURCE.rglob("*.kt")):
        source = path.read_text(encoding="utf-8")
        if "l10n" not in source or path.name == "Localization.kt":
            continue
        name = path.relative_to(SOURCE).as_posix().removesuffix(".kt")
        for call in CALL.finditer(source):
            where = f"{name}.kt:{source.count(chr(10), 0, call.start()) + 1}"
            id_match = LITERAL.match(source, call.end())
            comma = re.compile(r",\s*").match(source, id_match.end())
            if not comma or not re.fullmatch(r"[a-z0-9_]{1,60}(\.[a-z0-9_]{1,80}){1,3}", id_match.group(1)):
                problems.append(f"{where}: {id_match.group(1)!r} is not a message id")
                continue
            english, end = literals(source, comma.end(), where)
            if MACHINE.match(english):
                problems.append(f"{where}: {id_match.group(1)} is read by a machine, so it must stay a plain literal")
            rest = source[end:].lstrip()
            if call.group(1) == "message":
                takes = False
            else:
                takes = rest.startswith(",") and not rest[1:].lstrip().startswith(")")
            before = source[max(0, call.start() - 40):call.start()]
            spoken = bool(re.search(r"(contentDescription|stateDescription|onClickLabel|paneTitle)\s*=\s*$", before))
            row = found.setdefault(id_match.group(1), {"english": english, "areas": [], "takes": takes, "spoken": True})
            if row["english"] != english or row["takes"] != takes:
                problems.append(f"{where}: {id_match.group(1)} has another English text elsewhere")
            row["spoken"] &= spoken
            if name not in row["areas"]:
                row["areas"].append(name)
    if problems:
        raise SystemExit("\n".join(problems))
    return found


def render(found):
    ids = sorted(found)
    digest = hashlib.sha256("\n".join(f"{i}\t{found[i]['english']}" for i in ids).encode()).hexdigest()[:12]
    lines = []
    for i in ids:
        row = found[i]
        area = ", ".join(row["areas"][:3]) + (f" and {len(row['areas']) - 3} more" if len(row["areas"]) > 3 else "")
        fields = [row["english"], area + (" (spoken)" if row["spoken"] else ""), part(i, row["areas"])] + ([1] if row["takes"] else [])
        lines.append(f"{json.dumps(i)}:{json.dumps(fields, ensure_ascii=False, separators=(',', ':'))}")
    return '{"catalog":"en-' + digest + '","messages":{\n' + ",\n".join(lines) + "\n}}\n"


def main():
    found = collect()
    wanted = render(found)
    if "--check" in sys.argv:
        if not CATALOG.exists() or CATALOG.read_text(encoding="utf-8") != wanted:
            raise SystemExit("The language catalog is not current. Run tools/build_language_catalog.py.")
        print("language catalog is current")
        return
    CATALOG.parent.mkdir(parents=True, exist_ok=True)
    CATALOG.write_text(wanted, encoding="utf-8")
    sizes = [0] * 5
    for row_id, row in found.items():
        sizes[part(row_id, row["areas"])] += len(json.dumps([row_id, row["english"], row["areas"][0]], ensure_ascii=False).encode()) + 4
    print(f"{len(found)} messages, {len(wanted.encode()) // 1024} KiB, parts of {', '.join(str(size // 1024) for size in sizes)} KiB")


main()

#!/usr/bin/env python3
"""Check archive instrumentation's direct app Kotlin links before booting Android."""
import argparse
from pathlib import Path
import re
import subprocess

APP_PREFIX = 'io/github/gamesbyian/chunks/'
ARCHIVE_CASES = ('LocalArchiveInventoryInstrumentedTest*.class', 'IsolatedArchiveDecodeWitness*.class')
CONSTANT_REF = re.compile(
    r'(?:Methodref|Fieldref|InterfaceMethodref)\s+[^\n]+?//\s+('
    + APP_PREFIX + r'[^. ]+)\.([^:]+):([^\n ]+)'
)
DEX_FIELD = re.compile(r"^\s+(Class descriptor|name|type)\s*: '([^']*)'", re.MULTILINE)
BYTECODE_ACCESS = re.compile(
    r'^\s*\d+:\s+(invokestatic|invokevirtual|invokespecial|invokeinterface|getstatic|putstatic|getfield|putfield)'
    r'\s+[^\n]+?//\s+(?:InterfaceMethod|Method|Field)\s+('
    + APP_PREFIX + r'[^. ]+)\.([^:]+):([^\n ]+)', re.MULTILINE
)
DEX_ACCESS = re.compile(
    r"^\s+type\s*: '[^']*'\s*\n\s+access\s*:\s*0x[\da-fA-F]+\s+\(([^)]*)\)", re.MULTILINE
)
WORKER_LINK = (APP_PREFIX + 'LocalRarWorkerService', 'decodeStage', '(ZJ[II[B)Ljava/lang/String;')


def app_links(bytecode: str, app_classes: Path) -> set[tuple[str, str, str]]:
    return {(owner, name.strip('"'), descriptor)
            for owner, name, descriptor in CONSTANT_REF.findall(bytecode)
            if (app_classes / (owner + '.class')).is_file()}


def dex_links(dexdump: str) -> dict[tuple[str, str, str], bool | None]:
    links = {}
    owner, member = None, None
    for row in DEX_FIELD.finditer(dexdump):
        label, value = row.groups()
        if label == 'Class descriptor':
            owner, member = value.removeprefix('L').removesuffix(';'), None
        elif label == 'name':
            member = value
        elif owner and member and owner.startswith(APP_PREFIX):
            access = DEX_ACCESS.match(dexdump, row.start())
            links[(owner, member, value)] = None if access is None else 'STATIC' in access[1].split()
    return links


def missing_links(bytecode: str, dexdump: str, app_classes: Path) -> tuple[int, list[tuple[str, str, str]]]:
    expected = app_links(bytecode, app_classes)
    if not expected:
        raise ValueError('No archive instrumentation links found')
    expected.add(WORKER_LINK)
    available = dex_links(dexdump)
    missing = expected - available.keys()
    for opcode, owner, name, descriptor in BYTECODE_ACCESS.findall(bytecode):
        key = owner, name.strip('"'), descriptor
        if key in expected and available.get(key) is not opcode.endswith('static'):
            missing.add(key)
    return len(expected), sorted(missing)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--javap', required=True)
    parser.add_argument('--dexdump', required=True)
    parser.add_argument('--app-classes', required=True, type=Path)
    parser.add_argument('--test-classes', required=True, type=Path)
    parser.add_argument('--apk', required=True, type=Path)
    args = parser.parse_args()
    cases = []
    for pattern in ARCHIVE_CASES:
        found = sorted((args.test_classes / APP_PREFIX).glob(pattern))
        if not found:
            parser.error(f'Missing compiled archive case: {pattern}')
        cases.extend(found)
    bytecode = subprocess.check_output([args.javap, '-p', '-verbose', *cases], text=True)
    dump = subprocess.check_output([args.dexdump, args.apk], text=True, errors='replace')
    count, missing = missing_links(bytecode, dump, args.app_classes)
    print(f'CHUNKS_ARCHIVE_QA_LINKAGE: classes={len(cases)} links={count} missing={len(missing)}')
    for owner, name, descriptor in missing:
        print(f'CHUNKS_ARCHIVE_QA_LINKAGE: missing {owner}.{name}:{descriptor}')
    return int(bool(missing))


if __name__ == '__main__':
    raise SystemExit(main())

#!/usr/bin/env python3
"""Check archive instrumentation's direct app Kotlin links before booting Android."""
import argparse
from collections.abc import Iterable
from pathlib import Path
import re
import subprocess

APP_PREFIX = 'io/github/gamesbyian/chunks/'
ARCHIVE_CASES = ('LocalArchiveInventoryInstrumentedTest*.class', 'IsolatedArchiveDecodeWitness*.class')
CONSTANT_REF = re.compile(
    r'(?:Methodref|Fieldref|InterfaceMethodref)\s+[^\n]+?//\s+('
    + APP_PREFIX + r'[^. ]+)\.([^:]+):([^\n ]+)'
)
DEX_FIELD = re.compile(r"^\s+(Class descriptor|name|type)\s*: '([^']*)'")
BYTECODE_ACCESS = re.compile(
    r'^\s*\d+:\s+(invokestatic|invokevirtual|invokespecial|invokeinterface|getstatic|putstatic|getfield|putfield)'
    r'\s+[^\n]+?//\s+(?:InterfaceMethod|Method|Field)\s+('
    + APP_PREFIX + r'[^. ]+)\.([^:]+):([^\n ]+)', re.MULTILINE
)
DEX_ACCESS = re.compile(r"^\s+access\s*:\s*0x[\da-fA-F]+\s+\(([^)]*)\)")
WORKER_LINK = (APP_PREFIX + 'LocalRarWorkerService', 'decodeStage', '(ZJ[II[B)Ljava/lang/String;')


def app_links(bytecode: str, app_classes: Path) -> set[tuple[str, str, str]]:
    return {(owner, name.strip('"'), descriptor)
            for owner, name, descriptor in CONSTANT_REF.findall(bytecode)
            if (app_classes / (owner + '.class')).is_file()}


def dex_links(lines: Iterable[str], expected: set[tuple[str, str, str]]) -> dict[tuple[str, str, str], bool | None]:
    links = {}
    owner, member, pending = None, None, None
    for line in lines:
        if not line.strip():
            continue
        if pending is not None:
            access = DEX_ACCESS.match(line)
            if access is not None:
                links[pending] = 'STATIC' in access[1].split()
            pending = None
        row = DEX_FIELD.match(line)
        if row is None:
            continue
        label, value = row.groups()
        if label == 'Class descriptor':
            owner, member = value.removeprefix('L').removesuffix(';'), None
        elif label == 'name':
            member = value
        else:
            key = (owner, member, value)
            if key in expected:
                links[key] = None
                pending = key
    return links


def missing_links(bytecode: str, dex_lines: Iterable[str], app_classes: Path) -> tuple[int, list[tuple[str, str, str]]]:
    expected = app_links(bytecode, app_classes)
    if not expected:
        raise ValueError('No archive instrumentation links found')
    expected.add(WORKER_LINK)
    available = dex_links(dex_lines, expected)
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
    command = [args.dexdump, args.apk]
    with subprocess.Popen(command, stdout=subprocess.PIPE, text=True, errors='replace') as dump:
        assert dump.stdout is not None
        count, missing = missing_links(bytecode, dump.stdout, args.app_classes)
        if status := dump.wait():
            raise subprocess.CalledProcessError(status, command)
    print(f'CHUNKS_ARCHIVE_QA_LINKAGE: classes={len(cases)} links={count} missing={len(missing)}')
    for owner, name, descriptor in missing:
        print(f'CHUNKS_ARCHIVE_QA_LINKAGE: missing {owner}.{name}:{descriptor}')
    return int(bool(missing))


if __name__ == '__main__':
    raise SystemExit(main())

#!/usr/bin/env bash
# Usage: qualify.sh /absolute/path/to/7zz /absolute/path/to/JDK /absolute/path/to/pinned-jars
set -euo pipefail
sevenzip=$(realpath "$1")
jdk=$(realpath "$2")
jars=$(realpath "$3")
source_probe=$(realpath "$(dirname "$0")/SevenZProbe.java")
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
cd "$scratch"

printf 'Chunks deterministic 7z fixture ©\n' > payload.txt
ln -s payload.txt link.txt
# Public synthetic test password only. A production password must not appear in argv or logs.
test_password=public-synthetic-witness
"$sevenzip" a -t7z -m0=lzma2 -md=64k -mmt=1 plain.7z payload.txt >/dev/null
"$sevenzip" a -t7z -m0=lzma2 -md=64k -mmt=1 -mhe=on -p"$test_password" encrypted.7z payload.txt >/dev/null
"$sevenzip" a -t7z -snl -mmt=1 link.7z link.txt >/dev/null
head -c 10 plain.7z > truncated.7z
python3 -c 'import random,sys; sys.stdout.buffer.write(random.Random(9).randbytes(24000))' > split.bin
"$sevenzip" a -t7z -m0=lzma2 -md=64k -mmt=1 -mhe=on -p"$test_password" -v10k split.7z split.bin >/dev/null
before=$(sha256sum -- *.7z split.7z.* payload.txt split.bin)
expected=$(sha256sum payload.txt | cut -d' ' -f1)
split_expected=$(sha256sum split.bin | cut -d' ' -f1)
probe() { "$jdk/bin/java" -cp "$jars/*" "$source_probe" "$@"; }
test "$(probe plain.7z payload.txt 4096)" = "$expected"
test "$(CHUNKS_7Z_FIXTURE_PASSWORD="$test_password" probe encrypted.7z payload.txt 4096)" = "$expected"
test "$(CHUNKS_7Z_FIXTURE_PASSWORD="$test_password" probe split.7z.001 split.bin 24000 split.7z.002 split.7z.003)" = "$split_expected"
refuse() {
    if probe "$@" >check.stdout 2>check.stderr || test -s check.stdout; then
        printf '%s\n' "Unexpected digest for $1" >&2
        exit 1
    fi
}
CHUNKS_7Z_FIXTURE_PASSWORD=wrong-synthetic-value refuse encrypted.7z payload.txt 4096
refuse truncated.7z payload.txt 4096
refuse link.7z link.txt 4096
refuse plain.7z payload.txt 4
CHUNKS_7Z_FIXTURE_PASSWORD="$test_password" refuse split.7z.001 split.bin 24000 split.7z.002
CHUNKS_7Z_FIXTURE_PASSWORD="$test_password" refuse split.7z.001 split.bin 24000 split.7z.003 split.7z.002
CHUNKS_7Z_FIXTURE_PASSWORD=wrong-synthetic-value refuse split.7z.001 split.bin 24000 split.7z.002 split.7z.003
test "$(sha256sum -- *.7z split.7z.* payload.txt split.bin)" = "$before"
printf '%s\n' '7z ordinary, AES header-encrypted and split encrypted members matched synthetic bytes; wrong passwords, missing/reordered volumes, truncation, symlink and byte-limit controls refused.'

#!/usr/bin/env bash
set -euo pipefail
compiler="${1:?C compiler}"
root="${2:?pinned 7-Zip source}"
output="${3:?output executable}"
test "$(git -C "$root" rev-parse HEAD)" = d3296e39e1f1f92c7b41c0c3848e65640428d42d
"$compiler" -std=c11 -O2 -Wall -Wextra -Werror -I "$root/C" \
  -c tools/sevenzip_descriptor_witness.c -o "$output.o"
"$compiler" -std=c11 -O2 -DZ7_PPMD_SUPPORT -DZ7_EXTRACT_ONLY "$output.o" \
  "$root"/C/{Bcj2,Bra,Bra86,BraIA64,CpuArch,Delta,Lzma2Dec,LzmaDec,Ppmd7,Ppmd7Dec,7zCrc,7zCrcOpt,7zArcIn,7zBuf,7zBuf2,7zDec,7zStream}.c \
  -o "$output"

#!/usr/bin/env bash
# Reproduce the app-owned descriptor-only UnRAR binaries for the supported Android ABIs.
set -euo pipefail

root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
unrar_commit=cacdcb8cbe1813b6151e3f92f2ccec7afe4d6a41
ndk_version=27.3.13750724

case "${1:-}" in
    build) [[ $# -eq 4 ]] ;;
    link) [[ $# -eq 5 ]] ;;
    *) echo 'Usage: build_rar_worker_overlay.sh build NDK UNRAR_CHECKOUT NEW_OVERLAY' >&2
       echo '   or: build_rar_worker_overlay.sh link NDK PREPARED_SOURCE OVERLAY ABI' >&2
       exit 2 ;;
esac

kit="$(realpath "$2")"
grep -Fxq "Pkg.Revision = $ndk_version" "$kit/source.properties"
bin="$kit/toolchains/llvm/prebuilt/linux-x86_64/bin"
source="$(realpath "$3")"
test ! -L "$4"
destination="$(realpath -m "$4")"

clang_for() {
    case "$1" in
        x86_64) printf '%s\n' "$bin/x86_64-linux-android29-clang++" ;;
        arm64-v8a) printf '%s\n' "$bin/aarch64-linux-android29-clang++" ;;
        *) echo 'Unknown archive worker ABI' >&2; return 2 ;;
    esac
}

link_worker() {
    local abi="$1" input="$2" overlay="$3" cxx out
    cxx="$(clang_for "$abi")"
    out="$overlay/lib/$abi/libchunks_rar_worker.so"
    mkdir -p "$(dirname "$out")"
    test ! -e "$out"
    test ! -L "$out"
    cd "$root"
    "$cxx" -std=c++11 -D_UNIX -DCHUNKS_UNRAR_JNI -DCHUNKS_APP_RAR_WORKER \
        -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections -shared -I "$input" \
        tools/rar_unrar_fd_witness.cpp "$input/libunrar.a" -pthread -static-libstdc++ \
        -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,--no-undefined -Wl,-z,max-page-size=16384 -o "$out"
    "$bin/llvm-readelf" -h -d "$out"
    test "$("$bin/llvm-nm" -D --defined-only "$out" | awk '/Java_/ { print $NF }')" = \
        Java_io_github_gamesbyian_chunks_LocalRarWorkerService_decodeStage
    "$bin/llvm-readelf" -l "$out" | awk '
        $1 == "LOAD" { loads++; if ($NF != "0x4000") incompatible = 1 }
        END { if (!loads || incompatible) exit 1 }
    '
    sha256sum "$out"
}

if [[ "$1" == link ]]; then
    link_worker "$5" "$source" "$destination"
    exit
fi

test ! -e "$destination"
test ! -L "$destination"
scratch="$(mktemp -d "${destination}.build.XXXXXX")"
trap 'rm -rf -- "$scratch"' EXIT
prepared="$scratch/source"
overlay="$scratch/overlay"
mkdir -p "$prepared" "$overlay/assets"
git -C "$source" archive "$unrar_commit" | tar -x -C "$prepared"
python3 "$root/tools/patch_unrar_fd_source.py" "$prepared"
cp "$prepared/license.txt" "$overlay/assets/unrar-worker-LICENSE.txt"
for abi in x86_64 arm64-v8a; do
    make -C "$prepared" clean
    make -C "$prepared" -j2 lib CXX="$(clang_for "$abi")" AR="$bin/llvm-ar" \
        CXXFLAGS='-O2 -std=c++11 -fPIC -Wno-logical-op-parentheses -Wno-switch -Wno-dangling-else' \
        LDFLAGS='-pthread -static-libstdc++'
    link_worker "$abi" "$prepared" "$overlay"
done
mv --no-clobber -T -- "$overlay" "$destination"
test ! -e "$overlay"
printf 'CHUNKS_RAR_WORKER_OVERLAY: upstream=%s ndk=%s abis=2\n' "$unrar_commit" "$ndk_version"

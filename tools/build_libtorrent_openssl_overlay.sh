#!/usr/bin/env bash
# Reproduce the two Android JNI libraries for release qualification only.
set -euo pipefail

if (( $# != 6 )); then
    echo 'Usage: build_libtorrent_openssl_overlay.sh NDK LIBTORRENT4J OPENSSL BOOST_TARBALL STOCK_APK NEW_OUTPUT' >&2
    exit 2
fi

map_patch="${CHUNKS_LIBTORRENT_RESUME_MAP_PATCH:-}"
if [[ -n "$map_patch" ]]; then
    printf '%s  %s\n' 56de58bb483b46b8457e87ceb95cede4a85aaecaff212fb91cb729d074e58828 "$map_patch" |
        sha256sum --check
    map_patch="$(realpath "$map_patch")"
fi
ndk="$(realpath "$1")"
wrapper="$(realpath "$2")"
openssl="$(realpath "$3")"
boost_tar="$(realpath "$4")"
stock="$(realpath "$5")"
test ! -L "$6"
output="$(realpath -m "$6")"
test ! -e "$output"
test ! -L "$output"

wrapper_commit=da7d2403f06a0939bc2c51a88e67a6c4a85512ef
openssl_commit=45e844fa2a14ec92d146bd8f5778ac130b6625fb
native_commit=24a3adf35d3e689bde700371337aad61b160bafa

test "$(git -C "$wrapper" rev-parse HEAD)" = "$wrapper_commit"
test "$(git -C "$openssl" rev-parse HEAD)" = "$openssl_commit"
test "$(git -C "$wrapper/swig/deps/libtorrent" rev-parse HEAD)" = "$native_commit"
status="$(git -C "$wrapper" submodule status --recursive)"
if grep -qE '^[-+U]' <<<"$status"; then
    echo 'Refusing missing or changed upstream submodule revisions' >&2
    exit 1
fi
grep -Fxq 'Pkg.Revision = 29.0.14206865' "$ndk/source.properties"
printf '%s  %s\n' 5e93d582aff26868d581a52ae78c7d8edf3f3064742c6e77901a1f18a437eea9 "$boost_tar" | sha256sum --check
command -v cmake >/dev/null

scratch="$(mktemp -d "${output}.build.XXXXXX")"
trap 'rm -rf -- "$scratch"' EXIT
mkdir "$scratch/wrapper" "$scratch/openssl" "$scratch/overlay"
git -C "$wrapper" archive "$wrapper_commit" | tar -x -C "$scratch/wrapper"
export CHUNKS_WRAPPER_ARCHIVE="$scratch/wrapper"
git -C "$wrapper" submodule foreach --quiet --recursive '
    set -e
    test "$(git rev-parse HEAD)" = "$sha1"
    directory="$CHUNKS_WRAPPER_ARCHIVE/$displaypath"
    mkdir -p "$directory"
    git archive -o "$directory/submodule.tar" "$sha1"
    tar -xf "$directory/submodule.tar" -C "$directory"
    rm "$directory/submodule.tar"
'
git -C "$openssl" archive "$openssl_commit" | tar -x -C "$scratch/openssl"
tar -xzf "$boost_tar" -C "$scratch"
export BOOST_ROOT="$scratch/boost_1_90_0"
(cd "$BOOST_ROOT" && ./bootstrap.sh)

export ANDROID_TOOLCHAIN="$ndk/toolchains/llvm/prebuilt/linux-x86_64"
bin="$ANDROID_TOOLCHAIN/bin"
export AR="$bin/llvm-ar" LD="$bin/ld" RANLIB="$bin/llvm-ranlib"
export LIBTORRENT_ROOT="$scratch/wrapper/swig/deps/libtorrent"

if [[ -n "$map_patch" ]]; then
    # Only a research caller supplying the pinned patch changes the native tree.
    (cd "$LIBTORRENT_ROOT" && git apply --check "$map_patch" && git apply "$map_patch")
fi

for abi in x86_64 arm64-v8a; do
    case "$abi" in
        x86_64) clang=x86_64; triple=x86_64-linux-android28; configure=linux-x86_64; machine="Advanced Micro Devices X86-64"; arch=() ;;
        arm64-v8a) clang=arm64; triple=aarch64-linux-android28; configure=linux-aarch64; machine=AArch64; arch=(-march=armv8-a+crypto) ;;
    esac
    export CC="$bin/$triple-clang" CXX="$bin/$triple-clang++" OPENSSL_ROOT="$scratch/ssl-$abi"
    mkdir "$scratch/ssl-build-$abi"
    (
        cd "$scratch/ssl-build-$abi"
        "$scratch/openssl/Configure" "$configure" no-deprecated no-shared no-makedepend \
            no-static-engine no-stdio no-posix-io no-threads no-ui-console no-zlib no-zlib-dynamic \
            -fno-strict-aliasing -fvisibility=hidden -O3 "${arch[@]}" -fPIC --prefix="$OPENSSL_ROOT" --libdir=lib
        make -j2 build_libs
        make -j2 install_dev
    )
    (
        cd "$scratch/wrapper/swig"
        "$BOOST_ROOT/b2" -j2 --user-config="config/android-$clang-config.jam" variant=release \
            "toolset=clang-$clang" target-os=android "location=bin/android/$abi"
    )
    for build in "$LIBTORRENT_ROOT/deps/libdatachannel/deps/usrsctp/build-release" \
            "$LIBTORRENT_ROOT/deps/libdatachannel/deps/libjuice/build-openssl-release"; do
        mv -T "$build" "$build.$abi"
    done

    mkdir -p "$scratch/overlay/lib/$abi"
    library="$scratch/overlay/lib/$abi/libtorrent4j.so"
    baseline="$scratch/stock-$abi.so"
    "$bin/llvm-strip" --strip-unneeded -x -o "$library" "$scratch/wrapper/swig/bin/android/$abi/libtorrent4j.so"
    unzip -p "$stock" "lib/$abi/libtorrent4j.so" > "$baseline"
    "$bin/llvm-strings" "$baseline" | awk '/^OpenSSL 3\.5\.5 / { found++ } END { if (!found) exit 1 }'
    "$bin/llvm-strings" "$library" | awk '/^OpenSSL 3\.5\.9 / { print; found++ } END { if (!found) exit 1 }'
    "$bin/llvm-readelf" -l "$library" | awk '$1 == "LOAD" { seen++; if ($NF != "0x4000") bad = 1 } END { if (!seen || bad) exit 1 }'
    for variant in "$baseline" "$library"; do
        "$bin/llvm-readelf" -h "$variant" | awk '/Machine:/ { print }' > "$variant.machine"
        "$bin/llvm-readelf" -d "$variant" | awk '/NEEDED/ { print $NF }' | LC_ALL=C sort > "$variant.deps"
        "$bin/llvm-nm" -D --defined-only "$variant" | awk '$NF ~ /^(Java_org_libtorrent4j_swig_|JNI_OnLoad$)/ { print $NF }' | LC_ALL=C sort > "$variant.jni"
    done
    for proof in machine deps jni; do
        diff -u "$baseline.$proof" "$library.$proof"
        rm "$library.$proof"
    done
    printf 'CHUNKS_OPENSSL_ANDROID_ABI: abi=%s jni_symbols=%s\n' "$abi" "$(wc -l < "$baseline.jni")"
    test "$(wc -l < "$baseline.jni")" = 3659
    grep -Fq "$machine" "$baseline.machine"
    test -s "$baseline.deps"
done
(
    cd "$scratch/overlay"
    sha256sum lib/*/libtorrent4j.so | tee SHA256SUMS
)
cp "$scratch/openssl/LICENSE.txt" "$scratch/overlay/OpenSSL-LICENSE.txt"
mv --no-clobber -T -- "$scratch/overlay" "$output"
test ! -e "$scratch/overlay"
printf 'CHUNKS_OPENSSL_ANDROID_OVERLAY: wrapper=%s native=%s openssl=%s\n' "$wrapper_commit" "$native_commit" "$openssl_commit"

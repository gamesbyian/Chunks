# Local mapped-file resume on Linux and Android JNI

The published libtorrent4j 2.1.0-39 Linux JNI drops the torrent root when it saves a file renamed inside that root. This probe runs the same two-member v1 torrent against the Maven JNI and a candidate assembled from the pinned wrapper and native source. Both binaries must pass the outside-root control within the selected Place. The stock JNI must then fail at the exact saved path for the inside-root case. The candidate must pass both cases, including cold recheck and refusal of a same-size, same-mtime byte change in the shared piece.

The upstream resume fix takes the torrent's file roster when exporting a map. The unchanged wrapper still calls a parameterless accessor. The compatibility patch preserves that legacy accessor's raw-path behavior for the wrapper. Engine resume serialization uses the contextual overload. The historical stock-app control read serialized `add_torrent_params` and refused per-file maps. Current Local reattachment and restore use the app's independently verified registration and mapped payload admission described in the recovery contract. [Upstream fix](https://github.com/arvidn/libtorrent/commit/4cadfa614026b253a59fd56c5a810eb0d5a08443) · [Pinned binding](https://github.com/aldenml/libtorrent4j/tree/da7d2403f06a0939bc2c51a88e67a6c4a85512ef) · [Recovery contract](../../docs/TRANSFER-FILE-RECOVERY.md) · [Tracking issue](https://github.com/gamesbyian/Chunks/issues/7)

## Host reproduction

Use disposable checkouts of libtorrent at `24a3adf35d3e689bde700371337aad61b160bafa` and libtorrent4j at `da7d2403f06a0939bc2c51a88e67a6c4a85512ef`. Fetch the upstream fix and initialize libtorrent's pinned `deps/try_signal`. Set the paths in the commands below to absolute paths. The host build used GNU 14.2, Boost 1.83 headers, OpenSSL 3.5.7, CMake 3.31 and JDK 17. The fixture uses loopback only.

```bash
# probe is this directory and root is a fresh build directory.
set -euo pipefail
test "$(git -C "$native" rev-parse HEAD)" = 24a3adf35d3e689bde700371337aad61b160bafa
test "$(git -C "$wrapper" rev-parse HEAD)" = da7d2403f06a0939bc2c51a88e67a6c4a85512ef
git -C "$native" diff 4cadfa614026b253a59fd56c5a810eb0d5a08443^ 4cadfa614026b253a59fd56c5a810eb0d5a08443 -- \
  include/libtorrent/file_storage.hpp src/file_storage.cpp src/torrent.cpp test/test_file_storage.cpp |
  git -C "$native" apply
git -C "$native" apply --unidiff-zero "$probe/binding-compatibility.patch"
test "$(git -C "$native" diff --full-index --binary --no-ext-diff | sha256sum | cut -d ' ' -f 1)" = \
  56de58bb483b46b8457e87ceb95cede4a85aaecaff212fb91cb729d074e58828

cmake -S "$native" -B "$root/native-build" -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_CXX_FLAGS_RELEASE='-O1 -DNDEBUG' -DBoost_NO_BOOST_CMAKE=ON \
  -DBOOST_INCLUDEDIR="$boost_headers" -Dbuild_tests=ON -Dwebtorrent=OFF
cmake --build "$root/native-build" --target test_file_storage -j 4
ctest --test-dir "$root/native-build" --output-on-failure -R '^test_file_storage$'

g++ -std=c++17 -O0 -fPIC -c -DTORRENT_ABI_VERSION=2 -DTORRENT_LINKING_SHARED \
  -DTORRENT_USE_RTC=0 -DTORRENT_USE_OPENSSL -DTORRENT_USE_LIBCRYPTO -DTORRENT_SSL_PEERS \
  -DBOOST_ASIO_NO_DEPRECATED -D_FILE_OFFSET_BITS=64 \
  -I "$native/include" -I "$boost_headers" -I "$wrapper/swig" \
  "$wrapper/swig/libtorrent_jni.cpp" -o "$root/swig-jni.o"
find "$root/native-build/CMakeFiles/torrent-rasterbar.dir" -name '*.o' -print0 |
  sort -z | xargs -0 ar crs "$root/libtorrent-rasterbar-pic.a"
g++ -shared "$root/swig-jni.o" "$root/libtorrent-rasterbar-pic.a" \
  -Wl,--no-undefined -lssl -lcrypto -pthread -o "$root/libtorrent4j.so"

# java_jar and linux_jar are the published libtorrent4j and libtorrent4j-linux 2.1.0-39 JARs.
unzip -p "$linux_jar" lib/x86_64/libtorrent4j.so > "$root/libtorrent4j-stock.so"
for lib in "$root/libtorrent4j.so" "$root/libtorrent4j-stock.so"; do
  nm -D --defined-only "$lib" |
    awk '$NF ~ /^(Java_org_libtorrent4j_swig_|JNI_OnLoad$)/ { print $NF }' |
    LC_ALL=C sort > "$lib.symbols"
done
diff -u "$root/libtorrent4j-stock.so.symbols" "$root/libtorrent4j.so.symbols"

"$jdk/bin/javac" -d "$root" -cp "$java_jar" "$probe/MappedResumeJniWitness.java"
run_probe() {
  local fixture
  fixture=$(mktemp -d "$root/places.XXXXXX") || return
  LD_PRELOAD="$jdk/lib/libjsig.so" "$jdk/bin/java" -Dlibtorrent4j.jni.path="$1" \
    -cp "$root:$java_jar" MappedResumeJniWitness "$fixture"
}
run_probe "$root/libtorrent4j.so" | tee "$root/candidate.log"
grep -F 'path=Series/Nested/renamed.bin' "$root/candidate.log"
stock_result=0
run_probe "$root/libtorrent4j-stock.so" > "$root/stock.log" 2>&1 || stock_result=$?
test "$stock_result" -eq 1
grep -F 'path=Archive/renamed.bin' "$root/stock.log"
grep -F 'Exported mapping mismatch for Series/Nested/renamed.bin. Got Nested/renamed.bin' "$root/stock.log"
```

## Observed results

The two binaries exported identical sets of 3,659 JNI symbols. The stock JNI exported `Series/Nested/renamed.bin` as `Nested/renamed.bin`. The candidate saved and decoded both complete paths and restored both exact registrations stopped. Recheck observed 1,000,000 ppm, then 672,326 ppm after the same-size, same-mtime corruption. The check confirmed that only the shared piece failed and the renamed source stayed at its mapped path. The upstream file-storage tests also passed with the compatibility patch.

| Artifact | SHA-256 |
| --- | --- |
| Maven x86-64 JNI | `e0221f211189489c2c8676693b7575232dc7c284d0ef4111823da6d8b84e20e4` |
| Candidate x86-64 JNI | `0fb6aa6fcafa7948fce357b2ad987b822600e04d501030017dbc00c74410a995` |
| Java witness | `8ab7f51e92d83192a2c3b6e8c88cdf5b5e45cd1b7616b54b3b90f6875c923fbe` |

The Linux x86-64 probe used WebTorrent disabled. The Android builds below retain the wrapper's WebTorrent configuration.

## Android native build and ART probe

The [hosted qualification](../../.github/workflows/mapped-resume-android.yml) prepares the pinned patch, builds both ABIs and retains the stock and patched x86-64 ART logs. It independently compares the installed stock and overlay app APKs and requires the same cold mapped-resume refusal in both. The app, instrumentation and overlay share a throwaway debug signer, verified before the native build and again before installation. The [prior run](https://github.com/gamesbyian/Chunks/actions/runs/47894235167) passed the native build and standalone ART checks, then stopped when APK signing could not find the assumed runner debug keystore.

The ARM64 APK entry receives compile and ABI verification. An ARM64 Android guest remains necessary for runtime proof. Google's public SDK lists ARM64 guest images and macOS ARM64 host binaries, while its Linux emulator binaries are x86-64. GitHub's macOS ARM64 runners do not support nested virtualization. The Linux ARM64 Cuttlefish route requires a KVM-capable host, and the current Cloud workspace has no `/dev/kvm`. [Android SDK metadata](https://dl.google.com/android/repository/repository2-3.xml) · [GitHub ARM64 runner limits](https://docs.github.com/en/actions/reference/runners/github-hosted-runners#limitations-for-arm64-macos-runners) · [Cuttlefish prerequisites](https://github.com/google/android-cuttlefish#download-and-install-debian-packages)

The original `2deafb09edbc28469346e5cce48c500e79f2e8eb9b933711d63b6734a03c118a` digest is reproducible with `git diff --binary --abbrev=9`. Git chose a different default abbreviation length in the [first hosted attempt](https://github.com/gamesbyian/Chunks/actions/runs/47888860893). Use full index IDs to identify the exact same file changes across Git clones.

Prepare the same native patch as above in a separate checkout and set `CHUNKS_LIBTORRENT_RESUME_MAP_PATCH` to the absolute path of its full-index diff. The [overlay build](../../tools/build_libtorrent_openssl_overlay.sh) checks the patch digest and applies it in its disposable native source archive. Use its six arguments with recursively pinned wrapper and OpenSSL checkouts, NDK r29, the Boost 1.90.0 tarball, a stock Android APK and a fresh output directory. The tested stock APK supplied the published `libtorrent4j-android-{arm64,x86_64}` 2.1.0-39 JNI libraries.

Both Android ABIs passed the release script's matching 3,659 JNI exports, ELF machine, dynamic dependencies and 16 KiB load alignment checks. The stock library reported OpenSSL 3.5.5. The experiment libraries use the pinned OpenSSL 3.5.9 overlay at `45e844fa2a14ec92d146bd8f5778ac130b6625fb`.

| Android artifact | SHA-256 |
| --- | --- |
| x86-64 stock JNI | `5c48c09033912792451ebe8d0c495b9655ce44c921bed8c78b2e08a7c1d6a399` |
| x86-64 candidate JNI | `1dbd5e777d51c38030b6d5b068e3f9b8898601fbd3c452abc0ef739220264504` |
| ARM64 candidate JNI | `8dbd24bac8c94c1353f26311d27fb83c4aae97315b5dd1a3ef66f0d97a33ffa5` |
| DEX witness JAR | `defc66bc89235bc0983c6475ec60ce0b39aba06afa3be05e2304402803557c06` |

Compile the Java witness with `javac --release 11`, package the class in a JAR, then run D8 with `--release --min-api 35 --lib "$android_jar"` on the witness JAR and published libtorrent4j Java JAR. The observed run used Android Build Tools 36.0.0 and the API 37 compilation library. Push the DEX JAR and each x86-64 JNI library in its own directory within a disposable `/data/local/tmp` fixture on an API 35 Android guest. Verify their SHA-256 digests in the guest. Create separate empty Place directories, then run `dalvikvm64 -Djava.library.path="$jni_dir" -cp "$witness_jar" MappedResumeJniWitness "$place"` once per library.

On x86-64 API 35 ART, the stock library passed `Archive/renamed.bin` and exited 1 after exporting `Nested/renamed.bin` for the `Series/Nested/renamed.bin` case. The candidate saved and decoded both exact paths, restored both stopped, reached 1,000,000 ppm on cold recheck and fell to 672,326 ppm after the same-size, same-mtime shared-piece corruption.

The `reattach` witness uses a POSIX session and supplies the reviewed file-index path in `add_torrent_params` before native registration. The engine performs no rename. The stock Linux outside-root control verified both files, cold-restored stopped, and still exposed the declared name through `TorrentHandle.torrentFile().files()`. Native Delete removed both effective payload names. The original name held an unchanged unrelated canary of the same size. The matching alert still reported `ENOTEMPTY` because the canary kept the directory occupied. Preserve that native failure and the independent absence evidence. The stock nested mapping again exported `Nested/renamed.bin` and failed the persistence gate. The hosted candidate also runs this mode on both layouts.

A separately debug-signed lab APK replaced both JNI entries in the `47056ea98e188bf194b41b571f7822c8290ee09d` build. A byte comparison verified both overlay libraries and every other non-signature entry. The APK passed signature, 16 KiB ZIP alignment and native notice checks. After installation on x86-64 API 29, Android read back SHA-256 `79e880014731138d95ae8f312e469ecf666bb7051a96e22ea48971c12879859f`. The installed manifest case seeded a real two-file Local torrent and passed with a strict single-case AndroidJUnitRunner receipt. This exercises the candidate JNI through the ordinary Local app route. The mapped-path result above comes from the standalone API 35 ART fixture. This experiment's standalone ART result covers x86-64. Its APK substitution and ABI checks do not replace the current app's installed reattachment, reservation and exact readback evidence.

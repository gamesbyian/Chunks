# BEP 52 sparse resume reader on Linux JNI

The pinned libtorrent4j 2.1.0-39 reader discards empty mask and verified-leaf slots when decoding resume data. A file that has a piece layer can then lose its mask when an earlier short file or padding entry has no mask. The full info hashes survive. Re-exporting the reference v2 and hybrid fixtures fails with native error 215 because the piece layer no longer reconstructs. The reader-only backport keeps the two sparse vectors indexed to the native file roster. [Upstream fix](https://github.com/arvidn/libtorrent/commit/0b2b36488abcc50c4e1d37b42932b7eb13c1e630) · [E1 architecture](../../docs/PROTOCOL-AND-CLIENT-EXPANSION.md#identity-registration-and-persistence)

## Reproduce

Follow the pinned source and wrapper procedure for mapped resume. Verify the native commit and patch digest, then apply [the sparse resume reader patch](sparse-resume-reader.patch) alone with `git apply --unidiff-zero`. Check the resulting full-index diff against the digest below. Build `torrent-rasterbar` and use its object files in the same wrapper link. The host build used GNU 14.2, Boost 1.90, OpenSSL 3.5.7, CMake 3.31.10 and WebTorrent disabled. The upstream writer-side padding change is outside this reader candidate. [Host build procedure](https://github.com/gamesbyian/Chunks/blob/b5330013e37074a696904c5ca1473cad6865d768/experiments/libtorrent-resume-map/README.md#host-reproduction)

From the Chunks root, supply a Kotlin 2.2.10 compiler and the published libtorrent4j Java JAR. Add the Kotlin standard library to the runtime classpath. Use separate JVMs for the published Linux JNI and candidate and keep native signal chaining for the loopback run.

```bash
set -euo pipefail
src=app/src/main/java/io/github/gamesbyian/chunks
classes=$(mktemp -d)
kotlinc -classpath "$java_jar" -d "$classes" \
  "$src/model/TorrentIdentity.kt" "$src/rpc/TorrentMetainfoReader.kt" \
  "$src/rpc/TorrentV2Layout.kt" "$src/engine/LocalResumeIdentity.kt" \
  experiments/libtorrent-bep52-resume/Bep52ResumeJniWitness.kt
run_probe() {
    LD_PRELOAD="$jdk/lib/libjsig.so" "$jdk/bin/java" -Dlibtorrent4j.jni.path="$1" \
      -cp "$classes:$java_jar:$kotlin_stdlib" io.github.gamesbyian.chunks.rpc.Bep52ResumeJniWitnessKt "$2"
}
run_probe "$stock_jni" stock
run_probe "$candidate_jni" candidate
```

The witness uses the BEP 52 reference fixtures in [test resources](../../app/src/test/resources/bep52/). It independently validates the retained piece layers and full digests after native resume decode and export. The candidate also transfers 65,540 bytes in each v1, v2 and hybrid fixture over loopback, reads exact downloaded bytes, reopens the registration stopped and performs a native recheck. It then changes one byte while retaining the file size and modification time and requires the stopped recheck to detect the corruption.

## Host evidence and boundaries

| Input or artifact | SHA-256 |
| --- | --- |
| Linux x86-64 Maven JNI | `e0221f211189489c2c8676693b7575232dc7c284d0ef4111823da6d8b84e20e4` |
| Reader-only candidate JNI | `13a40cd2efdd77ee33a77615cc2fe9111177a4d250bb46deaf851e5dd0b38a41` |
| Reader patch in this repository | `9a4617e17dd39f6b4371b5d7814baab32c5968506cd2e5891d60ad19afc8723b` |
| Full-index reader diff | `6c0bf32c3f4d4b11b5f67bd226c97c139aaa6d6cbbacc782605c25f74b287d4f` |

Both libraries exposed the same 3,659 JNI symbol names. Stock refused sparse layer export for both BEP 52 formats. The candidate re-exported both definitions. Each of the three peer journeys restored with 1,000,000 ppm on stopped recheck and rechecked to 500,030 ppm after the byte change. Qualify the required Android ABIs and app-level persistence separately before replacing shipping JNI or enabling v2/hybrid Add. Keep the verified original definition and piece layers available independently of transient native state. [E1 integration](https://github.com/gamesbyian/Chunks/pull/2496)

# Host probe for bounded 7z reads

This experiment tests a candidate decoder for the Local-only 7z requirement in [Storage and extraction](../../docs/STORAGE-AND-EXTRACTION.md). It opens a read-only seekable channel over a single archive or up to eight explicitly ordered same-base volumes. It selects one exact nonempty regular member from the decoded header and streams it to an independent SHA-256 comparison. The probe writes neither a joined archive nor decoded files. Missing Unix type evidence, symlinks, directories, multiple entries, missing CRC and an over-budget expansion are refused here.

## Reproduce on a disposable Linux host

Use Java 17, Python 3.9 or later, the executable `usr/lib/7zip/7zz` extracted from the [Debian 7-Zip package](https://deb.debian.org/debian/pool/main/7/7zip/), and a directory containing the four pinned jars. Check SHA-256 before executing any artifact.

| Artifact | SHA-256 |
| --- | --- |
| `7zip-standalone_25.01+dfsg-1~deb13u2_amd64.deb` | `7cd1563a6bf989c97aa8c12266cf892c1821eb737aeb9bba28d8e7f6613bd495` |
| `commons-compress-1.28.0.jar` | `e1522945218456f3649a39bc4afd70ce4bd466221519dba7d378f2141a4642ca` |
| `commons-io-2.20.0.jar` | `df90bba0fe3cb586b7f164e78fe8f8f4da3f2dd5c27fa645f888100ccc25dd72` |
| `commons-lang3-3.18.0.jar` | `4eeeae8d20c078abb64b015ec158add383ac581571cddc45c68f0c9ae0230720` |
| `xz-1.10.jar` | `95c63c1a55b22dd6453890a419cc1a640f790bbf7d8ae82db1e30aefefb08888` |

```sh
bash experiments/7z-descriptor-probe/qualify.sh /path/to/7zz /path/to/jdk17 /path/to/jars
```

On Java 17 and Debian 13, ordinary LZMA2, AES header-encrypted and three-volume AES header-encrypted inputs matched independent payload hashes. Wrong passwords, omitted and reordered volumes, truncation, a real Unix symlink entry and an expanded-byte limit below the member size all refused without returning a digest. The archives, volume files and original payloads kept their input hashes. The test used a 1 MiB aggregate input bound, a decoder-reported 32 MiB memory limit and a separate streamed output limit. Decoder limits still require process containment and resource measurements with broader inputs.

Android compatibility, isolated descriptor transport, cancellation and memory containment, secure interactive password handling, format breadth, output manifests and owned publication/recovery remain open. Java 17 source-file execution and the synthetic CLI password handling are fixture techniques. No production dependencies or extraction behavior change.

## Isolated Linux process witness

`qualify-contained.sh` generates the same encrypted three-volume fixture and runs the decoder in pinned Debian 13 with Docker networking disabled. The container verifies its 128 MiB cgroup memory and 48-process limits before running Java. It has a read-only root and fixture mount, a bounded temporary filesystem, no Linux capabilities and a wall-clock timeout. It matched the source digest, refused the wrong password without a digest and preserved every fixture input. This measures host containment for one bounded member. Android process isolation and containment under broader hostile inputs remain open.

```sh
bash experiments/7z-descriptor-probe/qualify-contained.sh /path/to/7zz /path/to/jdk17 /path/to/jars
```

## API 29 DEX feasibility

Build-tools 36.0.0 R8 shrank the same probe and its four pinned jars against the Android 29 SDK. Java 11 bytecode was used for the probe. The DEX with volume handling was 85,232 bytes with SHA-256 `e0c072963b830fc225619f6743be8b23180f3b6ab16d757196ac0dd1209439cf`.

```sh
bash experiments/7z-descriptor-probe/shrink-api29.sh /path/to/jdk17 /path/to/Android/SDK /path/to/jars
```

This exercise measures the reachable decoder footprint and checks missing class resolution with the minimum API library. It leaves Android execution, isolated service transport, memory enforcement, and production license and notice packaging open.

The three pinned Apache Commons jars carry separate Apache License 2.0 LICENSE and NOTICE files. XZ for Java publishes 0BSD in its versioned Maven metadata. The shrink command emits DEX only, so production packaging still needs to collect the applicable notices from the pinned inputs. [XZ for Java 1.10 metadata](https://repo.maven.apache.org/maven2/org/tukaani/xz/1.10/xz-1.10.pom)

## Android runtime witness

The existing descriptor qualification workflow also runs the pinned Java decoder DEX on the disposable API 35 emulator. It compares the SHA-256 of 24,000 decoded bytes from three encrypted volumes, checks wrong-password, missing-volume, reordered-volume and output-limit refusals, and independently compares all inputs before and after. This shell test exercises Android runtime compatibility. The isolated APK witness sends the fixture password and exactly three anonymous read-only descriptors over Binder to a non-exported isolated service. The parent checks the worker has a separate UID and process, verifies the digest and confirms the original descriptors retain their bytes. Wrong password, missing volumes and writable inputs must refuse. Interactive password review, cancellation, resource enforcement beyond bounded decoding and owned publication remain separate.

```sh
bash experiments/7z-descriptor-probe/shrink-api29.sh /path/to/jdk /path/to/Android/SDK /path/to/jars /tmp/sevenzip-commons.dex
bash experiments/7z-descriptor-probe/qualify-android.sh /tmp/sevenzip-commons.dex /path/to/7z
```

# O051 encrypted multipart decoder qualification

Host experiment for [#70](https://github.com/gamesbyian/Chunks/issues/70).
Use the [SharpCompress test fixture](https://github.com/adamhathcock/sharpcompress/blob/510a67b9dbac6b325e0670ff1ae977d6f5fe945b/tests/SharpCompress.Test/Rar/RarArchiveTests.cs#L115-L120)
and its published test password only. The upstream library test expects
an unsupported-format exception. Here the reader is the pinned UnRAR
decoder. The six RAR4 volumes and the three independent original Git
blob identities come from that exact [MIT-licensed checkout](https://github.com/adamhathcock/sharpcompress/blob/510a67b9dbac6b325e0670ff1ae977d6f5fe945b/LICENSE.txt).
Keep its license with the checkout. No input archive or output payload
is included here.

On Linux, from the repo root with clean upstream checkouts, Python with
memfd sealing support and a C++ compiler, run the following.

```sh
set -eu
test "$(git -C "$SHARPCOMPRESS" rev-parse HEAD)" = 510a67b9dbac6b325e0670ff1ae977d6f5fe945b
work=$(mktemp -d)
git -C "$UNRAR" archive cacdcb8cbe1813b6151e3f92f2ccec7afe4d6a41 | tar -xC "$work"
python3 tools/patch_unrar_fd_source.py "$work"
make -C "$work" -j2 lib
python3 experiments/rar-password/verify.py "$work" "$SHARPCOMPRESS/tests/TestArchives/Archives"
```

On December 12 the public fixture password produced all 100,926 bytes.
The text member matched its exact observed bytes and the upstream original
after CRLF normalization. The other two matched the original blobs directly.
Missing password, incorrect password, missing third volume and swapped third
and fourth volumes all refused without releasing output. Terminating the disposable
child after decoding two members released no bytes. A new, independently
authorized full read succeeded from the original volumes. All supplied sealed
inputs were checked after each attempt. Only the fixed five member records
are accepted. No directory is created or member executed. The child uses
RAR_TEST and returns complete bytes through an anonymous pipe only after
every volume transition and member is verified.

**Android remains unqualified.** The manual worker now accepts passwords for
a supported file manifest. This multipart fixture has Cyrillic names and
explicit directory records outside that manifest. Do not relax that manifest for this fixture. Next
establish a separately reviewed Unicode and directory namespace policy,
and verify Android missing-volume, interruption and recovery behavior.
The manual flow clears its password field after submission and on background,
cancels manual work when stopped, and requests a new password for publication.
The automatic path has no password source. Installed encrypted multipart RAR5 still needs a redistributable fixture.

## Single-volume RAR5 password checks

A second, optional checkout is [rarfile at d2f7df6f](https://github.com/markokr/rarfile/tree/d2f7df6fc843dae356fd6b0a85971dc36fd6e757)
with its [license](https://github.com/markokr/rarfile/blob/d2f7df6fc843dae356fd6b0a85971dc36fd6e757/LICENSE).
Use the same patched build as above.

```sh
test "$(git -C "$RARFILE" rev-parse HEAD)" = d2f7df6fc843dae356fd6b0a85971dc36fd6e757
python3 experiments/rar-password/verify.py "$work" "$SHARPCOMPRESS/tests/TestArchives/Archives" "$RARFILE/test/files"
```

The driver pins the Git blobs and RAR5 signature for `rar5-hpsw.rar`
(encrypted headers) and `rar5-psw.rar` (encrypted files with visible headers).
Only the public fixture password from the upstream tests is used. The two
regular files must each equal the independently generated lines 000 through
511 with LF endings. On December 12 each case refused missing and incorrect
passwords, released no output on child death after the first decoded member,
then delivered the exact 4,096 bytes from unchanged sealed input. These are
single volumes. The surveyed rarfile, SharpCompress, junrar and libarchive
fixture names did not establish a combined RAR5 multipart password case.
Retain that separate requirement and the installed worker checks above.

### Manual worker regression fixtures

The [libarchive password matrix](https://github.com/libarchive/libarchive/blob/aba38f91424b9736383bd53be8f8ff57c33ccb73/libarchive/test/test_read_format_rar_encryption.c#L29-L34)
specifies four independent 18-byte documents per archive. On December 13 the
descriptor worker decoded the exact 72 bytes on the host for RAR4 and RAR5
with encrypted filenames, solid compression, and both together. Missing
and wrong passwords failed. The two ordinary variants need distinct passwords
for two members and refused a partial result. The installed test stages just
the solid RAR4 case with encrypted names and the RAR4 mixed-password negative,
pinned by SHA-256 with the upstream notices. The APK under test excludes all
fixture assets. Neither single-volume case establishes multipart encryption.

## Encrypted multipart RAR5 through the app JNI entrypoint

The optional Linux test uses the [upstream four-volume regression cases](https://github.com/sgmihai/rar-stream/blob/6eda609663b1a70757ba207d11be92a68eaa56e6/rar-access/src/lib.rs#L671-L734)
with the published test password only. The repository declares MIT or
Apache-2.0 for the library. That declaration does not establish permission
to redistribute the enclosed third-party document. Use only authorized
local inputs. No automatic download, upload, fixture asset or persistent
decoded file is part of this experiment.

Use the patched PIC build above and a Linux JDK with `JAVA_HOME` set.
Set `RAR_STREAM_INPUTS` to the directory containing the eight matching volumes.

```sh
set -eu
driver=experiments/rar-password
mkdir -p "$work/driver"
"$JAVA_HOME/bin/javac" -d "$work/driver" "$driver/LocalRarWorkerService.java"
c++ -std=c++11 -fPIC -shared -D_UNIX -DCHUNKS_UNRAR_JNI -DCHUNKS_APP_RAR_WORKER \
    -I "$work" -I "$JAVA_HOME/include" -I "$JAVA_HOME/include/linux" -include sys/resource.h \
    tools/rar_unrar_fd_witness.cpp "$work/libunrar.a" -pthread -Wl,--no-undefined -o "$work/app-jni.so"
PATH="$JAVA_HOME/bin:$PATH" python3 "$driver/multipart_jni.py" "$work/app-jni.so" "$work/driver" "$RAR_STREAM_INPUTS"
```

On December 13 the plain control and encrypted set each yielded
3,168,649 identical bytes and one matching SHA-256 manifest. The earlier
worker rejected even the control because of punctuation and spaces.
Missing or incorrect passwords returned no manifest. Missing and reordered
volumes left private staged bytes but no manifest, even when the staged
length reached the expected size. Killing the child during staging left
no manifest. A fresh child succeeded on the same sealed sources and all
eight inputs matched their original Git blobs. This covers the native
entrypoint on Linux. No file was published. Android Binder, ARM64, provider
recovery, manual publication of this document type and signed release are
outside this evidence.

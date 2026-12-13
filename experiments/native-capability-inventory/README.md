# Offline engine surface and disposable certificate transfer

Run from this directory on Linux x86_64 with GNU nm, Python 3, JDK 17+ and
OpenSSL 3. The optional `--ecj` compiler accepts a trusted local Eclipse
compiler JAR on a JRE. Use the Maven Central `org.libtorrent4j:libtorrent4j:2.1.0-39`
JAR and the three unrenamed .so files from the [pinned native release](https://github.com/gamesbyian/Chunks/releases/tag/libtorrent4j-native-2.1.0-39-openssl-3.5.10-r1).
No network download is built in.

```sh
python3 inventory.py /path/libtorrent4j-2.1.0-39.jar /path/assets > inventory.tsv
python3 inventory.py /path/libtorrent4j-2.1.0-39.jar /path/assets --certificate --apk /path/app.apk > witness.tsv
```

Use only a successful exit and final verification row. The default verifies
assets only. With an APK, require both engine entries exactly once and verify
their bytes against the same pins. This does not verify signing or source.
A JNI name match does not establish behavior or a matching native signature.
Public declarations include generated SWIG APIs. Flag rows are the named
fields of public Flags wrappers. Settings omit internal maxima. Metrics come
from the pinned host runtime and are checked against its own index resolver.
This is not a classification of all settings, extensions or app callers.

The optional certificate case creates temporary test keys, two signed peers,
a self-signed unrelated peer and deterministic bytes in a private directory.
It opens loopback SSL TCP sessions only. The negative case requires a sender
certificate verification error and no received pieces. The positive case
requires two verified pieces and exact file contents. No trackers, user
certificates, installation or Android credentials are involved. The script
cleans its temporary directory on normal exit and exceptions.

The same command runs an independent Python TLS and BEP 3 receiver before
the two libtorrent recipients. It checks the fixture issuer in the encoded
info dictionary, sends the SHA-1 info hash as SNI, validates the issuer and
pins the exact seeder leaf before sending the handshake. The SSL torrent's
SNI is a routing value. This fixture uses no public DNS identity. It
requires the same v1 identity in the response and requests two blocks
after unchoking. Both piece hashes and all 17,000 deterministic bytes
must match. The receiver then serves those verified blocks back on a
separate loopback connection with mutual TLS. It checks SNI, recipient
leaf, torrent handshake and both requests. A new libtorrent instance
must have both pieces and read back the exact file in a clean directory.
This is two-way Linux host evidence with a purpose-built peer. Android
key custody, installed authentication, renewal and revocation, and an
independent production client are still open. No production certificate control is enabled.

## Trace the packaged callers

Use a trusted unshrunk Chunks debug APK. Check the run, source tree, artifact
digest and APK checksum independently. Supply two offline Java classpath
dependencies from Maven Central, `org.smali:dexlib2:2.5.2` and
`com.google.guava:guava:33.5.0-jre`. Keep the original JAR names in a
dedicated directory. The tool checks both hashes before compilation.
These dependencies are confined to the offline experiment.

```sh
python3 inventory.py /path/libtorrent4j-2.1.0-39.jar /path/assets --apk /path/app.apk > surface.tsv
python3 trace.py /path/app.apk surface.tsv /path/jars > trace.tsv
python3 -m unittest discover -s . -p test_trace.py
```

Both commands accept the same optional `--ecj` argument. Require successful
exits and matching final verification rows. The trace compares the complete
native declaration name set with the matching inventory. It scans each
root DEX using the named, non-obfuscated packages. Each site records scope,
DEX, source filename, caller descriptor, debug line if present, code-unit
offset, opcode and target descriptor. Synthetic classes can lack a source.
Inspect `accessor` rows for setting fields accessed by the exact binding
method called by the app. The per-key join prioritizes direct references
over these one-hop references. Flag rows cover direct named field references.

Unobserved means neither of the checked paths identified a reference. It
cannot establish absence of native defaults, numeric or inlined constants,
dynamic dispatch, reflection, callback registration, JNI calls into Java,
transitive methods or actual execution. Use a separate mapping audit for R8.

The scanner also matches exact metric names from the same verified surface
against non-binding DEX const-string and const-string/jumbo instructions.
It passes only those names to the scanner and emits no unrelated string
values. Each metric-site records the same location as a site row. The
metric-summary counts inventory names and matching instructions. The
metric-use rows label a name literal only for a match inside Chunks.
Matches in other packages remain visible as sites. These names come from
the pinned host runtime. Neither a literal nor its absence proves what an
Android session returns, whether the code runs or what the user sees.

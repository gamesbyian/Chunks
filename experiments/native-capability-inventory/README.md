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
cleans its temporary directory on normal exit and exceptions. This is
same-engine host feasibility, with Android and cross-client testing still open.

# Deluge stopped queue and torrent identity witness

Run `bash experiments/remote-client-expansion/deluge/run.sh` on a disposable Docker host. The pinned Debian 13 base installs signed Deluge 2.2.0-1 packages and python3-libtorrent 2.0.11-1. Fixture execution has no Docker networking, shared download directory or external accounts. The Web UI authenticates over container loopback and switches to the explicitly registered daemon.

Three generated v1 torrents are added paused. The fixture verifies contiguous queue positions, moves the last exact native ID to the front and back, and independently confirms that the remaining order, job states, reported directories and bytes match. A separate v2-only fixture verifies that the Web UI returns a 40-character truncated ID and no full v1 or v2 infohash in its torrent status reply. That gate is a dependency for reviewed product writes on Deluge 2.2.0.

The separate manual Android runtime scope `reviewed-deluge-queue` creates
three private v1 jobs on a fresh loopback-only 2.2.0 daemon. Only this scope
runs `admission_fixture.py`. It uses one download, one seed and two overall
slots with slow jobs counted. Details must queue and hold the third job, then
stop the first and remove only the second registration before starting the
third. The host checks both survivors, original seed bytes and limits.
Run only on disposable guests. The piece-report scope keeps its original
read-only contract and does not receive admission authorization.

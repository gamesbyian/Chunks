# Deluge stopped queue and torrent identity witness

Run `bash experiments/remote-client-expansion/deluge/run.sh` on a disposable Docker host. The pinned Debian 13 base installs signed Deluge 2.2.0-1 packages and python3-libtorrent 2.0.11-1. Fixture execution has no Docker networking, shared download directory or external accounts. The Web UI authenticates over container loopback and switches to the explicitly registered daemon.

Three generated v1 torrents are added paused. The fixture verifies contiguous queue positions, moves the last exact native ID to the front and back, and independently confirms that the remaining order, job states, reported directories and bytes match. A separate v2-only fixture verifies that the Web UI returns a 40-character truncated ID and no full v1 or v2 infohash in its torrent status reply. That gate is a dependency for reviewed product writes on Deluge 2.2.0.

The selected, WebUI-authenticated daemon also exposes complete reported torrent topics through `core.get_magnet_uri`. The fixture compares independently computed v1 and v2 digests without printing stored magnet parameters. Pure v2 and hybrid queue keys remain truncated v2 locators. The four native move commands preserve every stopped v1 row and the marker bytes. An anonymous magnet read is refused.

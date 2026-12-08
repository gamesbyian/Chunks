# Reproducible client feasibility witnesses

These are host experiments for [native queue ordering](../../docs/TECHNICAL-COMPLETENESS-REQUIREMENTS.md) and [additional client qualification](../../docs/PROTOCOL-AND-CLIENT-EXPANSION.md). The checks use deterministic synthetic torrents, private temporary state and loopback only. Docker witnesses use `--network none` with zero published ports. They require Python 3, the pinned inputs below, Docker for the two JVM/WebUI candidates, and Java 17 for BiglyBT. No installer is needed to extract the Debian packages. Verify hashes before use and run each experiment on a disposable Linux host.

## aria2

Extract these Debian amd64 packages with `dpkg-deb -x FILE ROOT` into one directory. Use [Debian's aria2 pool](https://deb.debian.org/debian/pool/main/a/aria2/) and [c-ares pool](https://deb.debian.org/debian/pool/main/c/c-ares/).

| Package | SHA-256 |
| --- | --- |
| `aria2_1.37.0+debian-3_amd64.deb` | `e8898ce04a1555165d27f34c9b6212d7087caf5efe62d875fe04bc81042e7da1` |
| `libaria2-0_1.37.0+debian-3_amd64.deb` | `fd1b3e6483befa637b2303cb8be992386d6d4238916cd20bf06d6c7589ac6680` |
| `libcares2_1.34.9-1~deb13u1_amd64.deb` | `acbe0ab2f6e5b41aabf9e03b6a65ca3fb0d48aeccc4550c418e3349b3008360a` |

```sh
LD_LIBRARY_PATH="$ROOT/usr/lib/x86_64-linux-gnu" \
  python3 aria2_queue_witness.py "$ROOT/usr/bin/aria2c"
```

Observed on Debian 13 with aria2 1.37.0. Unauthenticated JSON-RPC read refused. Stopped Add produced a GID distinct from the independently computed v1 infohash. Three jobs were read back in native order, one stopped job moved to the top, and session Remove preserved the selected preexisting payload bytes and an unrelated file. Start and Stop were verified on a distinct job in the empty synthetic swarm. The first run learned that removing a waiting job can return an exact-GID absent error immediately rather than a retained `removed` result. An active or queued Add can have different lifecycle semantics. Peer download, seeding, pause of a magnet metadata job, durable restart and separately authorized data deletion require their own witnesses.

## BiglyBT

Download `GitHub_BiglyBT.jar` from [v4.2.0.0](https://github.com/BiglySoftware/BiglyBT/releases/tag/v4.2.0.0) (SHA-256 `c7fc16ec2ae9c60c331318d79f1fde25e7cce4421b469ef1ef120aaeb3cb384a`) and the [XMWebUI 1.3.3 plugin](https://files.biglybt.com/plugins/xmwebui_1.3.3.zip) (SHA-256 `94a2653484c891be318c97c05df2ac10da66fefbdb82a79d2b5a955a558ae3ba`). The witness validates both hashes before staging a disposable profile. It uses the same pinned Linux userspace as the BitComet witness and overrides its entrypoint with Java.

```sh
python3 webui_fixture_probe.py bigly /path/to/GitHub_BiglyBT.jar /path/to/xmwebui_1.3.3.zip /path/to/jdk-17
```

Observed a 401 without credentials, a 409 session challenge after authentication, and successful legacy `session-get` and JSON-RPC 2.0 `session_get` replies. Two paused Adds returned the independently computed hashes, and the full roster corroborated their stopped state and shared Place. The lowercase-hash Remove received success with an unchanged roster. On the same pinned version, Remove by the unique numeric ID in the freshly read exact-hash row removed only the reviewed session. Independent reads confirmed the bystander's row and both preexisting files were unchanged with `delete-local-data=false`. These results cover the fixture and leave queue order, live peer transfer and restart open. BiglyBT's upstream repository documents its GPL licensing. Review the plugin and any distributed fixture components before redistribution.

## BitComet

The [vendor guide](https://wiki.bitcomet.com/bitcomet-installation-guide-for-linux/) links the WebUI-only image. The `v2.23.0` tag resolved to `wxhere/bitcomet-webui@sha256:e056736c9c402331ec4ac403060ec6e9a9eac712aa310ecde84e98cef1eeb5b4`. The `v2.23.1` image tag returned manifest unknown. The [vendor's v2.23.1 amd64 Debian package](https://download.bitcomet.com/linux/x86_64/BitComet-2.23.1-x86_64.deb) was available (SHA-256 `74f5380902a8a5d24a50190af19c7d740743dd9b4955dad9737763db1da90847`). It contains `bitcometd`, which exposes `--runtime_test`, `--non_singleton`, `--profile`, and explicit WebUI and BitTorrent ports.

```sh
python3 webui_fixture_probe.py bitcomet
```

Observed a 401 without credentials, a local authenticated redirect and protected HTML task-list and statistics reads. The task list also refused the wrong password. The beta landing page is served, but its JSON task-list route returned `APP_ACCESS_DISABLED` inside HTTP 200 with and without the legacy Basic credentials. The pinned fixture therefore proves legacy read access and explicit JSON capability refusal. A supported way to enable token-authenticated app access, exact torrent results and writes still needs qualification. Use vendor-distributed packages and review proprietary distribution terms before deriving or publishing an image.

## Transmission native queue

The companion `transmission_queue_witness.py` ran against Debian 13's `transmission-daemon_4.1.0~beta2+dfsg-3+deb13u2_amd64.deb` (SHA-256 `db6e54f92bddd94cd226a4b7e1fbe59e1ec7f52ca15a4d0cc6d5f4dc32954aa3`). Install or extract its matching runtime libraries (`libnatpmp1`, `libminiupnpc18`, `libb64-0d`), then run `python3 transmission_queue_witness.py /path/to/transmission-daemon`.

The exact-hash top and bottom operations changed the selected stopped job's position. Bystanders retained relative order, ID, stopped state, Place and payload bytes. The daemon acknowledged the absent-hash call and did nothing, so acknowledgment cannot prove a job moved. This proves stopped native semantics on that version. A Chunks writer still needs exact owner admission, reviewed global order, bystander checks, one dispatch and uncertainty reconciliation before enabling writes.

One fresh daemon used `TZ=Pacific/Kiritimati` to exercise a custom-day alternate-speed window that excluded the current UTC time of day. A second daemon used a fixed offset to read between midnight and 01:00 without changing the host clock. Its 23:00–01:00 schedule activated for the previous day's bit and turned off for the current day's bit. Fresh RPC readback confirmed each saved window and the unchanged stopped rosters.

The optional `--faketime` path uses the `libfaketime.so.1` extracted from [Debian's libfaketime package](https://deb.debian.org/debian/pool/main/f/faketime/), `libfaketime_0.9.10+2024-06-05+gba9ed5b2-0.6_amd64.deb` (SHA-256 `4ecb98d7f6149e4c297a5946c4fa231a1b794d203053962e295dd3a18a47f269`). The offset applies only to fresh fixture daemons in `America/New_York`. The fixture checks each daemon's recorded torrent-add time against that simulated instant. On either side of the spring jump, the absent 02:15–02:45 interval was off and the spanning 01:15–03:45 window was on. Both fall-back occurrences of 01:30 were active in a 01:15–01:45 window. The initial simulation failed the stopped-roster assertion with files dated in the daemon's future. The fixture now aligns those file timestamps and confirms the stopped roster before continuing. The results cover native schedule evaluation at those instants. Android editing, other clients' DST rules and temporary override expiry remain separate evidence.

```sh
python3 transmission_queue_witness.py /path/to/transmission-daemon --faketime /path/to/libfaketime.so.1
```

## qBittorrent native queue

The [official qBittorrent image](https://hub.docker.com/r/qbittorrentofficial/qbittorrent-nox) resolved to `qbittorrentofficial/qbittorrent-nox@sha256:e1f616788e97894585e831da5a104aa09c6d91526fd00d5d931fff047dc3d8bf` and reported v5.3.1. The fixed image runs with Docker networking disabled, a fresh config, and an ephemeral downloads directory. The probe uses the temporary WebUI credential in memory. It observes HTTP 403 without a session, then HTTP 204 and the exact `QBT_SID_8080` cookie after sign-in.

```sh
python3 qbittorrent_queue_witness.py
```

The fixture verifies queueing enabled, independently identifies three stopped incomplete torrents, and checks their full native order after exact-hash top and bottom operations. An initial immediate read returned the old order after acknowledgement. Bounded readback then observed both resulting orders. The absent-hash call left the complete roster unchanged. Relative order, identities, stopped state, directory, progress and an unrelated file survived the operations. This proves the pinned daemon's stopped download queue. A Chunks writer, live-job ordering, and other releases still need separate qualification.

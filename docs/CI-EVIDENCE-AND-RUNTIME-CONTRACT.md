# CI evidence and runtime contract

**Active owner direction (2026-12-15):** [Accelerated functional development](ACCELERATED-DEVELOPMENT.md) governs intermediate integration, evidence timing, dispatch and testing. The full product requirements and final qualification below remain binding for the finished app; execute their comprehensive evidence at consolidated checkpoints/hardening rather than automatically per ordinary PR. Retain affected safety tests and truthful evidence.

## Required acceptance tiers

Green unit tests never prove that an installed Chunks APK transfers live data. Preserve separate evidence for offline unit tests, real disposable rTorrent and Android emulator tests, protected live Seedhost exact-infohash tests, and owner-installed physical device/OEM tests.

Every completed test run must produce exact source SHA and run ID, acceptance tier, expected and actual test count, per-test outcomes and timings, last safe checkpoint, bounded failure class, per-transfer received/verified-byte proof and exact cleanup status. Missing reports, cancelled tests, partial JUnit data and all-skipped results must fail closed. A partially positive test in an overall-red run remains valid only at the narrower proven tier.

Do not expose credentials, authentication headers, cookie tokens, tracker passkeys, user paths or unfiltered stack traces. Use hashed test-case identities, allowlisted state labels, and public/synthetic infohashes only. Publish JSON receipts for red and green runs whenever the runner remains operational.

## Android native Add timing and full coverage

Last accepted unsharded [run 41367486529](https://github.com/gamesbyian/Chunks/actions/runs/41367486529) took 29.1 minutes, with a 3.7-minute build and 22.6-minute connected test. Its Android runner console announced 362 total tests, but the authoritative JUnit report contained **334 cases: 306 executed and 28 skipped**. These quantities must not be conflated.

The standard native Add workflow runs the whole suite across two independent API35 emulators. Each shard uploads its per-case outcomes and counts plus real PNG captures. The [verifier](../tools/verify_native_add_shards.py) requires the exact tested SHA, complete nonoverlapping receipt identities, at least 334 reported JUnit cases and 306 executed cases, both nonempty passing shards, and every required native witness and real capture in the current manifest. The ceiling is 34 skips outside the verifier's explicit opt-in identity sets. The report retains total skips separately, including the cases that require independent specialist workflows. A skip never counts as an executed case or satisfies a required witness. Preserve the separate 200%-font acceptance tier.

The performance goal remains **less than 25 minutes end-to-end** including setup and aggregation. Measure actual workflow elapsed time separately from summed runner time. For example, the accepted #2799 aggregate reports 579 executed cases, 78 total skips, ten mandatory witnesses and 25 real PNGs. The verifier independently checks the skip allowance and coverage. [Accepted aggregate](https://github.com/gamesbyian/Chunks/actions/runs/49059205341/artifacts/16654002363)

## Real magnet metadata and peer evidence

The protected rTorrent path must separately verify approved host/profile, exact hash registration, original metainfo name and size, started and active flags, connected peers, real per-hash received bytes and independently verified pieces, Stop/Start, session-only Remove and unchanged unrelated inventory. A successful RPC ACK, positive placeholder size or started flag is insufficient.

For synthetic real-peer BEP9 controls, the runner sends only a magnet in the rTorrent RPC; a real libtorrent seeder must supply metadata and verified payload pieces over peer transport. Capture independent runner-ready, preflight, seed-ready, Add, metadata, bytes, cleanup and inventory-restored/uncertain stages, surviving failed JVM reporting when possible. If Add may have applied after an ambiguous ACK, preserve the synthetic hash and perform read-only reconciliation, never replay the mutation blindly.

The already accepted installed .torrent transfer result from [41363266446](https://github.com/gamesbyian/Chunks/actions/runs/41363266446) should not be needlessly repeated. The magnet APK acceptance remains blocked. Consult [REAL-TRANSFER-ACCEPTANCE.md](REAL-TRANSFER-ACCEPTANCE.md) and [issue #4](https://github.com/gamesbyian/Chunks/issues/4).

## Practical speed rules

Run cheap negative controls before SDK/emulator allocation. Avoid redundant builds on documentation-only and Python-only changes. Split full cases across runners instead of dropping tests. Use a known metadata-serving real peer for controlled magnet diagnosis when public swarm peers are absent. Every red run must preserve its first missing proof and last confirmed state; restrict the next test to unresolved hypotheses.

For a strict AndroidJUnitRunner receipt, collect test milestones independently of the case-status stream. A custom `sendStatus(0, …)` packet without a test identity invalidates the receipt even when the Android run reports `OK`. A dedicated logcat tag with fixed allowed markers keeps both the milestones and the original, strict testcase proof. Preserve a passing testcase's actual milestones and the failed overall receipt when these disagree. [Native and API29 evidence](https://github.com/gamesbyian/Chunks/pull/2481#issuecomment-7489878521) · [qBittorrent evidence](https://github.com/gamesbyian/Chunks/pull/2476#issuecomment-7490059264)

Candidate implementation paths: tools/ci_failure_digest.py; tools/verify_native_add_shards.py; tools/parse_real_magnet_peer_receipt.py; tools/seedhost_android_real_transfer_add_once.sh. Do not describe PR-only code as merged.

First two-emulator live CI experiment [41373485946](https://github.com/gamesbyian/Chunks/actions/runs/41373485946) completed in 17.1 minutes. Both physical emulator jobs were green, together reporting 334 JUnit cases, 306 executed, 28 skipped, zero failed. Its aggregate gate was red only because the first verifier mistakenly demanded 362 *executed* cases. PR #1016 corrects this; do not treat the first red combined receipt as accepted until the corrected coordinator passes.

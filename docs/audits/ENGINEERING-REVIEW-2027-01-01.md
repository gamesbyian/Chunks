# Engineering review after the January 2027 maintenance

**Reviewed source:** 2027-01-01, main `faff7b2` (with the architecture slice, #4865) plus Batch 12 item 2. The corrections made from this review were integrated together with item 2. Roadmap item 4 of the [consolidation plan](../V1-ENGINEERING-CONSOLIDATION.md#ordered-implementation-roadmap).

**Not independent, not comprehensive.** The agent that made the January changes wrote this review. It re-counted the findings of the [December 31 review](ENGINEERING-QUALITY-REVIEW-2026-12-31.md) over all production source, read the areas under "Read" below, and measured the engine's transfer list. Everything else keeps its earlier status. An independent reviewer is still worth having before a public release.

## Assessment

The safety core holds up under a second reading. Remote writes are sent once and a lost reply becomes "uncertain"; deliveries never overwrite; snapshot restore saves its intent before it adds anything. No data-loss defect was found in what was read. The weak points are still size and shared boundaries, not behaviour: one 10,000-line engine class, one 2,100-line screen and client-type checks outside the client layer.

No further campaign is recommended. The open items below fit ordinary maintenance.

## Found and corrected

| | Finding | Correction |
|---|---|---|
| R1 | Each row of this device's transfer list asked the engine for a complete status twice, the second time only for its folder. The list is read every second while a transfer screen is open and every two seconds by the service, under the engine lock. | One query. 1,000 stopped transfers, median: 91 ms before, 48 ms after. |
| R2 | Automatic extraction and folder delivery catch failures on their own threads, outside the service's fault record, so a repeated failure left no trace. Extraction also caught only unchecked exceptions; any other would have ended the app. | Both are in the diagnostic summary, extraction as a new step `device.archives`. |
| R3 | Two messages about saved transfers that could not be restored were always English. | In the language catalogue. |
| R4 | The device suite's final check could not pass since #4862 went from two to three shards: two shards ran the same isolated test, and the check refuses a test counted twice. | Each isolated test runs on one shard; a unit test covers any shard count. The check still ends red, now on its skip limit: A7. |

Measured on the build machine, not a phone, with stopped one-file transfers, no peers and the real engine. Treat the ratio as the result, not the milliseconds.

| Transfers | List, before | List with trackers and availability, before | Restart |
|---|---|---|---|
| 100 | 10 ms | 14 ms | 0.5 s |
| 300 | 25 ms | 34 ms | 0.9 s |
| 1,000 | 91 ms | 116 ms | 3.2 s |
| 1,000, after R1 | 48 ms | 80 ms | 2.5 s (single runs, no claim) |

## December 31 findings now

| | Then | Now | Disposition |
|---|---|---|---|
| F1 Regression suite red | 53 failures | The full suite passed at #4862. No scheduled run has happened since; the last, on 2026-12-31, were red | Look at the next scheduled runs |
| F2 Giant composables | 3,662 / 2,698 / 2,205 lines | `LocalEngineScreen` 1,438, `ChunksApp` 1,563, `CombinedTransfersScreen` 2,109, then 1,240 | A1 |
| F3 Engine state | about 37 maps | 21 have declared endings in `LocalRegistrationStates` | File layout has one owner: A2 |
| F4 Client type checks outside `rpc/` | 116 in 34 files | 116 in 36 files | First consumers done: A3 |
| F5 Change lock left held | reproduced | Every site that takes the local lock was read. The screen sites take and release it in one coroutine, or through a launcher that settles it on cancellation | Closed |
| F6 Vanishing failures | 1,564 discarding catches | 1,301; the unattended loops are recorded | R2 closed the two found |
| F7 Flat root package | 713 of 1,234 files | 741 of 1,294 | Move files when touched |
| F8 Preferences | 83 files, 159 commits | 85 files, 151 commits. No lost write with a visible consequence was found among the unchecked ones | When touched |
| F9 Duplicate automation | three orders | One (`ClientAutomation`); rTorrent keeps its own timing | Closed |
| F10 Workflows and tools | 114 / 256 | 106 / 288 | Prefer deleting to adding |
| F11 Resume records read twice | unmeasured | Measured; left alone with reasons in the plan | Closed |
| F12 Two list pollers | unmeasured | Measured above; halved | A4 |
| F15 Wrapper, Lint, dependency verification | absent | Absent at the review; all three now exist | A5 |
| F16 English only | yes | Language packs; R3 | Closed as a design question |

F13 and F14 were not looked at again.

## Remaining, by value

- **A1. `CombinedTransfersScreen`. Done.** Who may be shown, which lists may be read and when a selection ends are in `CombinedAccess`; the one rule for offering Start and Stop is `CombinedCommandGate`; the search, filter and sort are `CombinedViewState`. All three are tested without drawing. The open transfer is its own composable, `CombinedDetailsPane`. The screen function went from 2,109 to 1,240 lines. It needs 233 registers, so its exception from the 255 limit is gone. The list and its selection bar are still in it.
- **A2. `LocalTorrentEngine`. First cut done.** `LocalFileLayouts` decides every step of a reattached, renamed or moved file layout, and what each failure leaves behind; four maps that the engine changed by hand in some 120 places are private to it. Its rules are tested without native code. The engine still does the native work, so the file is only slightly shorter (10,269 lines). Next: recovery, when that code changes for another reason. Do not split the engine into extension files.
- **A3. Client capabilities. First consumers done.** A client now says itself whether its version can review a Start, change its queue order, report pieces or change a transfer's settings. Details, batch Start and the batch queue ask that instead of each listing client types and versions, which removes 26 of 126 type checks outside `rpc/` (counted with a wider pattern than F4). aria2 and BiglyBT still have part-clients for each feature; most other checks reach a feature only one client has.
- **A4. List reads at scale. Done.** Upload-only choices were looked up on disk for every row, now the largest cost outside the engine (about 15%). One look at the folder now answers for the whole list: 0.004 ms instead of 10.4 ms at 1,000 transfers on the build machine. Nothing is cached, so nothing can go stale.
- **A5. Gradle wrapper, Android Lint with a baseline, and dependency verification. Done.** The wrapper downloads Gradle 9.3.1 only if it has the reviewed checksum. Every downloaded library and plugin must match `gradle/verification-metadata.xml`; the checksums were recorded from Google Maven and a Maven Central mirror on 2027-01-01, so they detect a later change, not one from before. Lint runs weekly and when the build files change. It fails on an error that `app/lint-baseline.xml` does not already list. [How to update them](../CI-POLICY.md#build-inputs).
- **A7. Skip limit of the device suite. Done.** The 46 unexplained skips are identified. `tools/native_add_skips.json` names each one with the lane that runs it, and the final check refuses any skip outside that list instead of counting. One case, the large split 7-Zip archive, had no lane at all; shard 2 now runs it.
- **A6. Joined phrases. Done.** Places that joined words with a fixed English "and" or "or" now use one translatable phrase each (`l10n.both`, `l10n.either`).

## Read for this review

- `TransmissionClient`: settings, recovery, queue, sources, and the request and retry code. `DelugeClient`: the request code.
- `SafFolderDelivery` and the main path of `WebDavFolderDelivery`.
- `RemoteStandingCopies`, `StandingFolderDelivery`, `LocalArchiveAutomaticRunner`, the runs of `RemoteFolderCopy` and `LocalFolderDelivery`.
- Client backup restore, single restore through the journal, and the snapshot archive reader.
- Every local change-lock site, every executor, unchecked preference writes, and every file deletion by name.
- The engine's list projection.

Not read again: the qBittorrent, aria2, BiglyBT and rTorrent clients, creation, media, Discover, browser peers and the isolated archive decoders. No phone, battery, memory, drawing or accessibility measurement was made, and this was not a penetration test.

- Development model: Anthropic Claude (identifier not published by this session)
- Agent session: not published

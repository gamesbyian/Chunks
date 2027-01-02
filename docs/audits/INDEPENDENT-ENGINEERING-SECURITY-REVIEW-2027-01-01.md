# Independent engineering and security review after consolidation

**Reviewed revision:** `57e3a13a9b4fdcd6250b697a37861c608ad20c9f`, `main`, 2027-01-02 01:13 UTC. The alpha.9 owner APK was built from `1cfe64e1641c074882b3e1784b3c7edb5ed86fc0`.

**Advisory only.** No application code, test, workflow or policy was changed. Code paths are relative to `app/src/main/java/io/github/gamesbyian/chunks/`, and line numbers refer to the reviewed revision.

**Independence.** The findings in [Appendix A](#appendix-a-findings-recorded-before-reading-earlier-reviews) were committed to this branch as `6bc306c` before any earlier audit, consolidation record or roadmap was opened. `AGENTS.md` and `SECURITY.md` were read first and mention earlier work in passing. I4 was added afterwards: it came from triaging the lint baseline, not from the source review.

**Evidence labels.** *Demonstrated*: established from source, an existing test, or CI records. *Plausible*: a credible concern that needs measurement or reproduction. Nothing was reproduced in a running app. Gradle could not download its dependencies in this environment, so no Kotlin test was run.

## 1. Overall assessment

**Chunks is well engineered where mistakes would cost the user data or credentials, and expensive to change because of how the code is arranged.** It needs no rewrite and no further consolidation campaign. It needs a short list of corrections, one of them important, and a regression signal that people can trust.

| Area | Assessment |
| --- | --- |
| Transport trust and credentials | Strong. No disabled certificate or host-key check was found |
| Remote writes and uncertain results | Strong. Sent once, journaled first, never replayed |
| Destructive operations | Strong, with one guard that is skipped in some conditions (I2) |
| Local persistence | Strong against corruption; weak at recovering from a failed write (I1) |
| Hostile input | Strong. Bounded parsers; RAR and 7z decode in isolated processes |
| Architecture and maintainability | Fair. Good components inside an engine class and screens that are too large |
| Runtime efficiency | Fair. Sensible schedules; nothing has been measured on a phone |
| Supply chain | Good. Checksummed dependencies, reproducible native engine, pinned release actions |
| Regression feedback | Weak, and improving. The first green full JVM night was 2027-01-01; the device suite has no green night on record |

**Security.** No remotely exploitable vulnerability was found in the code that was read. This was a source review. It is not a penetration test or a release certification.

**Future development.** Self-contained features can proceed now. Fix I1 and I2 first if the next work touches saved local transfers or rTorrent removal.

## 2. Findings

| ID | Finding | Evidence | Severity | Benefit | Effort | Regression risk |
| --- | --- | --- | --- | --- | --- | --- |
| I1 | One failed save stops all saving of local transfer state until the app restarts | Demonstrated | **High** | High | S–M | Medium |
| I2 | "Keep files" removal on rTorrent can skip the check for a pending file deletion | Demonstrated gap; rare trigger | **Medium** (irreversible, unlikely) | High | XS | Low |
| I3 | Regression suites are red or unrequired | Demonstrated | **High** (process) | Very high | M | Low |
| I4 | App data can move to a new phone although backup is off | Demonstrated setting; outcome untested | **Medium** | Medium | S | Low |
| I5 | Nothing keeps the phone awake during a screen-off download | Plausible effect | **Medium** until measured | Possibly high | S after measuring | Medium |
| I6 | Every authenticated rTorrent read makes two requests | Demonstrated | Medium–low | Medium | S | Low–medium |
| I7 | Workflows that hold server credentials use movable action versions | Demonstrated | Medium–low | Medium | S | Low |
| I8 | The native engine is one 10,269-line file with one main lock | Demonstrated; contention plausible | Medium | High | L | High |
| I9 | Screens of 900 to 1,560 lines, two above the compiler-hazard threshold | Demonstrated | Medium | Medium | L | Medium |
| I10 | Every source package belongs to one dependency cycle | Demonstrated | Medium–low | Medium | M | Low |
| I11 | A chosen language pack is parsed on the main thread at every process start | Demonstrated; cost unmeasured | Low | Low–medium | S | Low |
| I12 | A shared copy with readable passwords can outlive its one-hour limit | Demonstrated | Low | Low | XS | Low |

Effort: XS is hours, S is days, M is one to two weeks, L is several weeks. All are estimates for one experienced engineer.

### I1. One failed save stops all saving of local transfer state

**What happens.** `engine/LocalResumeDatabase.kt` sets `uncertain = true` when any read or transaction fails (lines 304, 370 and 487). From then on `healthy()` (265) refuses every operation. Only reopening the store clears the flag, and the store is opened only when the engine starts. Production code never closes or restarts the running engine, so the condition lasts until the process ends.

**Consequences, traced in `engine/LocalTorrentEngine.kt`:**

- Progress checkpoints are lost without a message. `settleResumeAlert` discards the exception (978). Downloading continues, and a later process death restores the last saved state. Payload bytes stay on disk and a recheck can recover them.
- Every transfer is reported as having an unresolved identity. `observedIdentity` (10014) calls `boundIdentity`, which also requires a healthy store, and converts the failure to null. Actions that need a current registration then refuse.
- **Remove is refused, with or without files,** because the removal intent cannot be recorded (8319).
- New Adds fail at `canRegister` (2481, 2649).
- The user is not told. `restoreProblems` covers only failures at engine start.

**Why it matters.** The likeliest trigger is a full disk, which is an ordinary event for a torrent app, and the store shares storage with the downloads. The user would be unable to delete downloads inside Chunks at the moment they need the space. The optional low-storage guard reduces the chance but is off by default.

**Evidence.** The existing test `failedTransactionRequiresReconciliationAndKeepsLastCommittedSnapshot` in `LocalResumeDatabaseTest` proves the store-level behavior: after one failed save even a read is refused until reopening. No test covers a full disk, and the whole-app sequence above is traced, not executed.

**Recommendation.** Keep the refusal; it is correct not to guess after an uncertain commit. Add the missing second half:

1. Reopen and reconcile the store in the running process, with backoff, under the engine's existing lock order. Resume writes only after the reopened records are validated.
2. Tell the user that progress is not being saved, and why.
3. Test with a database page limit, covering recovery, Remove and a pending removal intent.

### I2. rTorrent "keep files" removal can skip the pending-deletion check

ruTorrent's erasedata plugin marks a job with `d.custom5`, and its registered hook deletes the files when a marked job is erased. `eraseFromSessionNow` knows this and refuses to erase a marked job, but only when `deletionCapability?.adapter == REGISTERED_ERASE_HOOKS` (`rpc/RTorrentRemote.kt:1550`). The check is skipped when:

- capability discovery has not run on this connection, as in the two Move paths that call `eraseFromSession` directly (`RemoteScreens.kt:1469` and `1832`) and start no discovery themselves;
- discovery failed or was inconclusive;
- the newer plugin endpoint was detected, because that result is returned before the hooks are examined.

A marker can be left behind when an earlier delete-with-files request, from Chunks or another client, set it and then failed to erase the job. A later "keep files" removal or Move would then delete the files. That sequence is uncommon, but it breaks an explicit promise and cannot be undone.

*Inference:* that the newer endpoint uses the same marker follows from the plugin's known design. It was not checked against a live server.

**Recommendation.** Always read `d.custom5` before a session-only erase, whatever discovery found. Refuse on a set marker. Treat an unknown-method fault as "no marker support". The getter is already on the read-only list, so the cost is one extra read. Test each of the three conditions.

### I3. Regression suites are red or unrequired

Scheduled runs on `main`:

| Suite | Record |
| --- | --- |
| Full JVM (`android-check.yml`) | 17 runs: 1 passed, 11 failed, 5 cancelled. The pass is 2027-01-01 at `faff7b2`: 6,970 executed, 0 failed, 337 skipped |
| Installed Android (`native-add-instrumentation.yml`) | **17 runs: none passed** |
| Real-client interop (`real-client-interop.yml`) | Last 12: 7 passed, 5 failed |
| Installed rTorrent magnets | Last 12: 8 passed, 4 failed |
| Minified smoke | Last 12: all passed |

The latest device run is close to green. Its two underlying failures are `ClearableTransferSearchFieldInstrumentedTest#emptyQueryHasNoClearActionAndClearingRestoresEditingAtNarrowLargeText` and one click step of the Deluge installed journey. The other red jobs in that run only report those two. Neither was diagnosed here, so a product fault is not excluded.

Nothing requires a passing check before merge. The only active rule set blocks branch deletion and force-push. A normal pull request compiles the app and runs only the tests its description names (`development-check.yml`). The owner APK route skips the JVM suite and says so in its receipt. No scheduled full run covers the reviewed revision.

That policy suited rapid feature completion. It is a poor fit for the engine and persistence changes that come next.

**Recommendation.** Diagnose the two device failures. Then, as an owner decision, run the JVM suite on pull requests that change `engine/`, `rpc/`, `storage/` or `snapshots/`, and make that check required. Leave other pull requests as they are. The full job takes about 35 minutes.

### I4. App data can move to a new phone although backup is off

The manifest sets `allowBackup="false"` and no `dataExtractionRules`. [Android's guidance](https://developer.android.com/privacy-and-security/risks/backup-leaks) is that on Android 12 and later this setting restricts cloud and ADB backup while still permitting device-to-device migration. `SECURITY.md` describes credentials as protected "with backups disabled".

- **Privacy.** Saved passwords are safe, because their encryption key does not leave the old phone. Resume records, which can contain private tracker addresses, and readable settings are not protected that way.
- **Function.** The new phone would hold credential files it cannot decrypt. `RememberedRemoteProfileRoster` correctly treats them as occupied and refuses to save over them, so the user must clear them first. Local transfer records would arrive without their files.

**Recommendation.** Add extraction rules that exclude all app data from cloud backup and device transfer. If carrying some settings across is wanted, make that a separate product decision; the portable settings file already serves that purpose.

### I5. Nothing keeps the phone awake during a screen-off download

There is no `WAKE_LOCK` permission, wake lock or Wi-Fi lock in the app. `LocalEngineService` is a foreground service, and [Android states](https://developer.android.com/blog/posts/battery-technical-quality-enforcement-is-here-how-to-optimize-common-wake-lock-use-cases) that such a service does not by itself stop the CPU from sleeping when the screen turns off. Downloads may therefore slow or stall on battery with the screen off. Network traffic can wake a phone, so the real effect depends on the device.

**Recommendation.** Measure before changing anything (M1 in section 6). If throughput collapses, hold a partial wake lock only while a transfer is moving data, release it on every exit, and offer a setting. Google Play penalizes excessive wake locks, so an unconditional lock would be wrong. Issue [#569](https://github.com/gamesbyian/Chunks/issues/569) already holds the endurance question but does not name this cause.

### I6. Every authenticated rTorrent read makes two requests

`readRpc` always sends the request without credentials, receives a 401, then sends it again with them (`rpc/RTorrentRemote.kt:3175`, first attempt at 3187). The accepted challenge is kept only for writes. The progress reader asks about once a second while transfers are downloading, so this is two requests a second, and multi-step checks double as well.

**Recommendation.** After one accepted Basic challenge on the same HTTPS endpoint, send credentials first on later reads and return to the challenge path on a 401. Leave Digest and all writes unchanged. The background monitor relies on proof that the server asked for a login (`readAuthenticationEvidence`), so each new connection must still be challenged once.

### I7. Credentialed workflows use movable action versions

27 workflows reference repository secrets. The release workflow pins every action to a commit, which is right. The other 26 use tags such as `actions/checkout@v4`, and several use the third-party `reactivecircus/android-emulator-runner@v2`. A hijacked tag would run beside Seedhost credentials. In the workflows examined, credentials reach only manually dispatched runs, which reduces the exposure. Not every workflow's conditions were checked.

**Recommendation.** Retire the one-shot Seedhost workflows that are finished. Pin actions by commit in those that remain. No new check is needed.

### I8. The native engine has one file and one main lock

`LocalTorrentEngine.kt` has 10,269 lines, 102 `synchronized(this)` blocks and 91 `synchronized(handles)` blocks, plus annotated methods. Most of its rules are essential and well explained. Recent work gave per-transfer state declared endings (`LocalRegistrationStates`) and file layouts one owner (`LocalFileLayouts`). That is the right direction.

Two specific concerns:

- Some setting changes wait for native confirmation while holding the engine lock, for up to two to five seconds depending on the setting (`awaitNativeReadback`, 1902). Start and Stop correctly release it between checks.
- A resume save commits to SQLite with full disk synchronization while holding the `handles` lock on the alert thread (958). Status reads and commands need the same lock. The fence is deliberate: it stops a late save from resurrecting a removed transfer.

UI code mostly reaches the engine through worker threads, so this is a latency concern and not a demonstrated freeze.

**Recommendation.** Measure lock waits (M4). Extract recovery as one owner when that code next changes, and I1 is a natural occasion. Do not split the class by line count.

### I9. Very large screens

`ChunksApp` (1,563 lines), `VerifiedAddScreen` (1,439), `LocalEngineScreen` (1,438), `CombinedTransfersScreen` (1,245) and `SnapshotRestorePreviewPanel` (1,227) combine state, effects and layout. 73 functions exceed 200 lines.

The concrete risk is the compiler fault this project has already met in methods above 255 registers. In the 2027-01-01 debug build `LocalEngineScreen` used 397 registers against a reference of 385, and `ChunksApp` used 288. `CombinedTransfersScreen` used 311 in that build and has since been reduced; its exception is gone from `tools/dex_register_budget.json`. The scanner reports growth in a listed method but does not fail.

**Recommendation.** Continue extracting state owners when a screen changes for another reason, starting with `LocalEngineScreen`. Keep the null-check scan.

### I10. One dependency cycle covers every package

All 21 packages form a single cycle. `model` imports `engine`, `rpc`, `media` and the root package, each of which imports `model`. 745 of 1,306 source files and 58% of the lines are in the root package. The compiler therefore enforces no boundary, and a newcomer cannot tell which layer owns what.

**Recommendation.** Correct direction at the bottom only: move the client-specific code out of `model`, and the few root helpers used by `engine`, `rpc` and `storage` downward. Move other files when they are edited. Do not add Gradle modules yet.

### I11 and I12. Smaller items

- **I11.** `ChunksApplication.onCreate` calls `LanguageStore.load`, which hashes and parses the chosen pack (limit 12 MB) on the main thread, including for background jobs. English users are unaffected. Measure it with a full-size pack; if it is slow, cache a compact form.
- **I12.** `retireSharedSignIns` removes shared files with readable passwords only at app start or the next export, and only if they are over an hour old (`PortableSignIns.kt`). A long-lived process can keep one for days. The copy is in private storage, so exposure is limited. Schedule the removal when the file is created.

## 3. Principal strengths

- **Transport.** `rpc/ClientRpcHttp.kt` follows no redirects and never silently resends a write. `rpc/ClientTrust.kt` scopes a custom certificate to one address and account, and an unreadable choice stops the connection. `PinnedTorrentLinkTransport.kt` checks the address actually connected to, which defeats DNS rebinding. SFTP requires a fingerprint the user supplies, and FTPS refuses to send anything unencrypted.
- **Uncertain writes.** `ProtocolOperationReceiptOwner.kt` records a possible write durably before sending it, and after a crash treats it as unknown. Feed automation uses the same discipline.
- **Deletion.** Remote delete-with-files reads the whole session twice, compares file lists, and refuses on overlap or change (`RTorrentRemote.kt:1663`, `rpc/ClientPayloadOverlap.kt`). Local deletion checks link counts, other transfers, padding files and name aliases before it dispatches.
- **Secrets.** Keystore-sealed rosters fail closed and are never silently replaced. The recovery file uses AES-GCM with 600,000 PBKDF2 rounds and authenticates its header. Credential types redact their text form.
- **Hostile input.** Archive workers are isolated, single-use, time-limited and given read-only descriptors. XML parsers refuse document types. Torrent parsing limits size, depth and node count and hashes the original bytes.
- **Build.** Dependencies are checksum-verified. The native engine is pinned and, by its lock file, reproduced outside CI. Its OpenSSL 3.5.10 was the newest 3.5 release listed on [OpenSSL's page](https://www.openssl-library.org/news/openssl-3.5-notes/) when checked. An unavailable advisory scan counts as a failure.
- **Tests.** 7,322 JVM and 837 device test declarations, including real clients and the real engine.

## 4. Earlier findings against current source

| Earlier finding | Current state |
| --- | --- |
| Nightly suite red (Dec 31 F1, D1, E01) | JVM green once; device suite still red. Open as I3 |
| Giant composables (F2, D2, E02) | Improved; `CombinedTransfersScreen` fell from 2,205 to 1,245 lines. Open as I9 |
| Engine concentration (F3, D7, E13) | Improved state ownership; size unchanged. Open as I8 |
| Client-type checks outside `rpc/` (F4, D3, E03) | Still present: 153 matching lines with a broader pattern than earlier reviews, so the counts are not comparable. Address when a feature needs it |
| Change lock left held (F5) | The shared path now takes and settles the lock through one launcher (`local/LocalActionState.kt`). Closure accepted; not every site was traced again |
| Vanishing background failures (F6, E12) | Recorded in `BackgroundFaults`. The failure in I1 bypasses it, because alert handling discards the exception |
| Flat packages (F7, D11, E17) | Unchanged. Open as I10 |
| Repeated preference stores (F8, E09) | 85 files, 151 `commit()` calls. Mostly deliberate durable writes. Keep; see lint |
| Separate automation orders (F9, E04) | `ClientAutomation` now holds the shared order. Not traced in depth |
| Workflow and document volume (F10, D14, E16) | 106 workflows, 289 tool entries, 245 documents, about 928,000 words. Still excessive |
| Resume records read twice at start (F11, E08) | Present by decision. Agree: integrity is worth the cost |
| Double status query (F12, R1) | Fixed; confirmed in `snapshot` (10025) |
| Wrapper, lint, dependency checks (F15, E15) | Present and working |
| Release not shrunk (A2611-09, D12) | Still optional. Acceptable before public release |
| Exact identity, uncertain removal, network peer (#2025, #2026, #2027) | Closed; the reviewed paths support that |

**Not found in any earlier review consulted:** I1, I2, I4, I5, I11 and I12. The December 31 review lists the resume store only as a strength. Its integrity design deserves that, and its recovery gap was missed.

## 5. Android Lint baseline by significance

207 entries. One needs action; a few deserve a small fix; the rest should stay or wait.

| Group | Count | Judgment |
| --- | --- | --- |
| `DataExtractionRules` | 1 | **Act.** This is I4 |
| `ApplySharedPref` | 40 | **Do not mass-convert.** Most are journals, consents or credentials where a durable write is the point. Lint flags sites that ignore the result. Move a write off the main thread only where it is visible; `TransferMoveControl.kt:404` commits inside a click handler |
| `UsableSpace` | 15 | Low. Free space may be understated because clearable caches are ignored. This errs on the safe side |
| `NonObservableLocale` | 2 | Low. Text may keep the old language until redrawn. Fix when touched |
| `MutableCollectionMutableState` | 2 | No defect. Both replace the list instead of changing it |
| `CustomX509TrustManager` | 1 | **Keep.** An exact certificate pin, with host names still checked |
| `StaticFieldLeak` | 12 | **Keep.** The checked holders store the application context |
| `CommitPrefEdits` | 3 | False positives in the two checked; the edit is committed through a helper |
| `AppLinkUrlError` | 1 | **Keep.** The upper-case `MAGNET` filter is intentional |
| `ObsoleteSdkInt`, `UnusedResources` | 9 | Cosmetic or intentional; the checked version test lets desktop tests run |
| `AutoboxingStateCreation` | 88 | Ignore unless profiling shows a cost |
| Modifier, naming, indentation, screen size | 33 | Style. Screen size matters slightly in split-screen |

## 6. Recommended physical-device measurements

Use the signed candidate on the owner's phone with separate authorization. Record the model, Android version, battery level and build commit, and repeat each case three times.

| ID | Measure | Method | Decides |
| --- | --- | --- | --- |
| M1 | Screen-off download | The same public torrent for 30 minutes: screen on; screen off while charging; screen off on battery. Compare verified bytes and stalls | Whether I5 is real. **Do this first** |
| M2 | Battery and network, idle | Two hours each: no transfers; one seeding transfer; Transfers open on a remote client | Whether the 2-second service tick and 1-second reads are acceptable |
| M3 | Cold start | No transfers, then the largest real local list; with and without a language pack | Start cost, and I11 |
| M4 | Responsiveness under load | Scroll, Start and Stop during a fast download with many transfers; capture a system trace | Whether I8 causes visible waits |
| M5 | Frame smoothness | Scroll Transfers and Details with artwork at normal and 200% text | Whether I9 costs the user anything |
| M6 | Long session | Memory and thread count at the start, after 1 hour and after 8 hours | Retention problems |
| M7 | rTorrent traffic | Requests and data per minute on mobile data before I6, and again after | Value of I6 |

Test a full disk on a disposable emulator, never the owner's phone.

## 7. What should deliberately remain unchanged

- One-send remote writes, double reads before deletion, and the "uncertain" result. They look redundant and are not.
- Refusing to use the resume store after a doubtful commit. I1 adds recovery and must not weaken this.
- `synchronous=EXTRA`, the handle fence around resume saves, and the two-pass check at start.
- Synchronous `commit()` for journals, consents and credentials.
- The custom certificate pin, the user-supplied SFTP fingerprint and the refusal of silent proxy fallback.
- Separate transports for client control, public links and peers. Their trust rules differ.
- Isolated archive workers and the pinned native engine.
- Honest differences between clients. Do not force aria2 or BiglyBT to look like the others.
- One Gradle module, no dependency-injection framework, no database migration for preferences.

## 8. Bounded corrective roadmap

Each stage is a separate owner decision. Stop after any of them.

| Stage | Work | Done when | Effort |
| --- | --- | --- | --- |
| **1. Data safety** | I1 and I2 | A forced full-disk save recovers without a restart, Remove works afterwards, and the user saw a message. A marked job is never erased as "keep files", with or without discovery | About 1 week |
| **2. Trustworthy signal** | I3: fix two device failures; decide on a required JVM check for risky paths | One device night passes, and a deliberately failing test in those paths blocks a merge | About 1 week |
| **3. Small hardening** | I4, I7 and I12 | Extraction rules verified on two emulators; credentialed workflows pinned or retired; the shared password copy expires on time | 2–4 days |
| **4. Measure** | M1 to M7 | Results recorded with the build commit | 1–2 days of device time |
| **5. Only if measured** | I5, I6, I11 and lock waits in I8 | The same measurement improves | By result |
| **Ongoing** | I8, I9 and I10 when the code is touched anyway | No target and no campaign | – |

Stage 1 should precede further work on local recovery or rTorrent removal. Stage 2 should precede any engine restructuring.

## 9. Coverage, uncertainty and outstanding verification

The app has 1,306 Kotlin and Java production files, about 279,000 lines. It was not read line by line.

| Depth | Areas |
| --- | --- |
| **Close reading of the main paths** | Client HTTP and trust; rTorrent reads, erase and delete-with-files; credential roster, sealing and recovery file; resume database; engine alerts, start, removal, status and saving; foreground service; engine holder; operation receipts; private-network rules; torrent-link transport; 7z worker and RAR decoder; FTPS; owned-file replacement; exported activity and payload provider; release, development and nightly workflows; build script |
| **Partial reading** | SFTP, WebDAV folder delivery, ZIP extraction, snapshot container, torrent parser, feed automation, background monitor, language packs, portable sign-ins, media HTTP, release publisher, main Transfers screen, typed-client operations |
| **Brief sampling** | qBittorrent, Transmission, Deluge, aria2 and BiglyBT adapters; Create; browser peer; AYA (vendored, hash-checked) |
| **Scans and counts only** | Most UI panels, media recognition and artwork, Discover screens, seeding-rule logic, privacy-lock screens, most tests, and the remaining workflows and tools |

The scans covered broad catches, threads and scopes, XML parsers, cryptography, TLS overrides, file deletion, preference writes, logging, package imports and function length.

**Checks run:** five existing offline Python test modules (81 tests, all passed); the cancellation inventory, network census and toolchain-pin checks (all passed); the documentation link checker.

**Outstanding verification**

1. Reproduce I1 end to end with a full disk.
2. Confirm I2 against a disposable ruTorrent with each plugin variant, including whether the newer endpoint uses the same marker.
3. Confirm what device transfer carries on a real pair of phones or emulators (I4).
4. Obtain a full JVM run on the current revision. The last green run predates later Batch 12 merges.
5. Review upstream libtorrent defects. One web search found no advisory for the version in use, which is weak evidence; [#2662](https://github.com/gamesbyian/Chunks/issues/2662) remains open.
6. Read the qBittorrent, Transmission and Deluge mutation paths as closely as rTorrent's was read here.

## Appendix A. Findings recorded before reading earlier reviews

Recorded in commit `6bc306c`. The labels F1 to F12 belong to that record and are unrelated to the December 31 labels.

| Record | Became | Record | Became |
| --- | --- | --- | --- |
| F1 resume store latch | I1 | F7 large composables | I9 |
| F2 skipped `custom5` guard | I2 | F8 dependency cycle | I10 |
| F3 red and unrequired suites | I3 | F9 movable action versions | I7 |
| F4 no wake lock | I5 | F10 language pack at start | I11 |
| F5 double reads | I6 | F11 password copy | I12 |
| F6 engine size and locks | I8 | F12 holder lock during restore | Merged into I8; no separate defect shown |

- Development model: Anthropic claude-opus-5-6
- Agent session: not published
- Contributors: none

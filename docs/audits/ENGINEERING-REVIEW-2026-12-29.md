# Chunks independent engineering review (2026-12-29)

Advisory only. No application code was changed.

- Reviewed commit: `21410b5f5f5bc971f402d5fe3b062ca8924b0689` (tree `50f95b5400a733a7283aaeeca4cabf4adc42d9f5`), branch `main`
- Method: source reading, search-based measurements, two repository check scripts, GitHub Actions history. Nothing was built or run on a device, and no tests were executed.
- Coverage is partial. See section 10 before relying on any "no problem found".
- Paths below are relative to `app/src/main/java/io/github/gamesbyian/chunks/` unless they start with another top-level folder.

## 1. Overall assessment

Chunks is **carefully written in the small and poorly shaped in the large**.

At the level of a single operation the code is better than most Android applications: writes are verified by reading back, uncertainty is recorded rather than guessed, cancellation is handled consistently, and security defaults are conservative. At the level of the whole program it is hard to maintain: most code sits in one package, a few functions and one class are thousands of lines long, rTorrent and the other clients are largely handled by parallel paths, and the automated full test run on `main` is not currently working.

Against a professional standard for a five-year codebase: **safety and correctness discipline strong; architecture and maintainability weak; verification health currently poor.** A rewrite is not justified. Incremental consolidation is.

Size of what is being maintained: about 251,000 lines of Kotlin/Java in the app across 1,179 files, about 249,000 lines of unit and device tests, and 116 CI workflows.

## 2. Principal strengths

- **Verified writes and honest uncertainty.** A shared verified-write layer (`ClientOperations.kt`), mutation gates, request fences and a durable receipt journal (`ProtocolOperationReceiptOwner.kt`) avoid blind retries and false success.
- **Little copy-and-paste.** An exact-duplicate scan (10 normalized lines) matched only about 0.16% of lines. Remaining duplication is in design, not text.
- **Cancellation hygiene.** `CancellationException` is rethrown consistently. A search found only two direct suspension sites catching broad `Exception` without handling it (`LocalSftpEntry.kt:133`, `LocalArchiveWorkerSession.kt:45`; both want a manual look). CI has a dedicated check. No `GlobalScope`.
- **Security posture.** Backup disabled, cleartext denied except loopback, redirects disabled on client connections, per-server certificate trust, SSH host-key pinning, redacted credential `toString`, SHA-256-pinned native libraries.
- **Service design.** `LocalEngineService.kt` separates polling from control work, so "stop all" is not queued behind a slow read, and it detects a hung native call.
- **Resume database.** `engine/LocalResumeDatabase.kt` uses SQLite with strict synchronous settings and revision-checked transactions.
- **Extensive tests**, including JVM UI tests, and clear written product contracts.

## 3 and 4. Deficiencies and corrections

Severity: **P0** fix before other work; **P1** high; **P2** worthwhile; **P3** optional.

### D1 (P0). The full test run on `main` is not protecting anything

- All 14 recorded scheduled runs of `android-check.yml` ended in failure (9) or cancellation (5).
- The seven most recent (2026-12-23 to 2026-12-29) stop at "Check Local Device terminology contract", which runs before compile and test. **The full unit suite has therefore not run on a schedule for a week.**
- Reproduced on the reviewed commit: `python3 tools/check_local_terminology.py` reports legacy `Phone` names in nine files (for example `PhoneSpeedRules.kt`, `RemotePolicyLoop.kt`, `TemporarySpeedMode.kt`).
- Earlier scheduled runs did reach the tests and failed: 8 failures (runs 49878676101 and 50322821470) and 16 failure lines (run 51102605387).
- The last successful runs of this workflow that I saw were push runs on 2026-12-20.
- `development-check.yml` does not run the terminology check, and runs JVM tests only for classes named in the PR body, so breakage merges unnoticed.

**Correction:** rename or allow-list the nine files; then run the full suite and fix what fails; move cheap naming/policy checks into the pull-request check (or make them a separate job that cannot block tests); make a red nightly visible to the owner (for example, automatically open or update one issue). Do this before any refactoring, because every later item depends on a trustworthy suite.

### D2 (P1). Very large functions and classes

| Unit | Location | Approx. lines |
| --- | --- | --- |
| `LocalTorrentEngine` (whole file) | `engine/LocalTorrentEngine.kt` | 9,601 |
| `ChunksApp` | `MainActivity.kt:363` | 3,080 |
| `LocalEngineScreen` | `LocalEngineScreen.kt:226` | 3,050 |
| `CombinedTransfersScreen` | `CombinedTransfersScreen.kt:559` | 2,180 |
| `VerifiedAddScreen` | `VerifiedAddScreen.kt:78` | 1,350 |

This is a runtime hazard, not only a readability one. A D8 miscompile in a composable using more than 256 registers crashed the app at launch (#2163); `tools/dex_register_budget.json` now tracks `ChunksApp`, `LocalEngineScreen` and `CombinedTransfersScreen`; and open PR #4012 describes the same witness flagging `ChunksApp` again in a signed release build.

`ChunksApp` holds store construction, session, Add routing, share intake, refresh and disconnect. The reset logic for dropping a remote session appears twice (`detachAuthenticatedRemoteSession` at line 718 and `disconnectCurrentRemote` at line 1082).

**Correction:** move state and actions into plain state-holder classes (a `ViewModel` where it must survive recreation), one concern at a time: remote session, then Add routing, then saved profiles. Composables receive one state object and one actions interface instead of dozens of parameters. No new framework or dependency injection library is needed. Extracting more private composables without moving state will not solve this.

### D3 (P1). rTorrent and the typed clients are two parallel systems

`rpc/RTorrentRemote.kt` (3,466 lines, referenced by 55 files) predates the `rpc/TorrentClient.kt` abstraction and is bridged onto it by `rpc/RTorrentClientAdapter`. Above it there are still separate Add screens (`VerifiedAddScreen`, `ProtocolAddScreen`), policy loops (`RemotePolicyLoop.kt`, `ProtocolPolicyLoop.kt`), seeding ports, saved-profile stores and screens. `RemoteBackendKind` appears 194 times in 38 files.

Cost: a behaviour change often has to be made, and tested, twice.

`TorrentClient` itself has grown to roughly 95 members, many with nullable or throwing defaults, so the compiler does not show what a new client must implement.

**Correction:** make `TorrentClient` plus small capability interfaces (the pattern already used by `ReviewedAdmissionClient` and `ReviewedQueueClient`) the only surface UI and policies see. Converge in this order: policy loop, seeding port, saved-profile roster (with a tested migration), Add screen. Keep rTorrent-only features as capabilities. Write cross-client conformance tests first. Do not force clients to pretend to support what they do not.

### D4 (P1). Local engine polling is repeated and, from the screens, not lifecycle-aware

- `LocalEngineScreen.kt:771` and `CombinedTransfersScreen.kt:3228` each read the full inventory about once a second in a `LaunchedEffect` loop with no `repeatOnLifecycle`. The saved-server loop in the same screen (`CombinedTransfersScreen.kt:949`) does this correctly. The source suggests the local loops keep running while the app is in the background for as long as the process lives.
- `LocalEngineService.kt` separately calls `list()` every two seconds, up to three times per pass (lines 296, 389, 400).
- Each `list()` queries every torrent's native status and enumerates its trackers.
- The service tick also constructs and re-reads several policy stores every two seconds.

**Correction:** one observer owned by the engine or service publishing a `StateFlow`, collected with the lifecycle; a cheap row snapshot for lists and a detailed one only for the open transfer; reuse one reading within a service pass; cache policy stores and invalidate on change. Preserve the existing mutation fence (a reading taken before a command must not confirm it) and the hung-read detection. **Measure CPU and wakeups on a device before and after**; this review did not.

### D5 (P1). Storage and Keystore reads during first composition

`MainActivity.kt:383-389` and neighbouring `remember` blocks call `vault.load()` and `profileRoster.list()` while composing, which decrypts and parses on the main thread. `AGENTS.md` forbids Compose-time I/O. Later code in the same file already uses `withContext(Dispatchers.IO)` for the same calls.

**Correction:** load into the state holder from D2 on an IO dispatcher and render an explicit "loading saved connections" state, keeping the privacy gate closed until it resolves. Startup effect was not measured.

### D6 (P1). Saved artwork choices can be silently discarded

`media/TransferMediaAssignment.kt:106`: if the file cannot be parsed, or is 16 MB or larger, loading fails silently and the store starts empty; the next `put` overwrites the file. These include choices the person made by hand. `MediaFiles.atomicWrite` (`media/MediaQueryCache.kt:65`) does not flush to disk before renaming, and on a failed rename deletes the old file first. Every change also rewrites the whole file.

**Correction:** on load failure keep the unreadable file aside and report it; use `android.util.AtomicFile` (or sync then `ATOMIC_MOVE`); confirm the writes happen off the main thread. Found by reading; not reproduced.

### D7 (P1). The engine holds its lock while sleeping

`LocalTorrentEngine` has 105 `@Synchronized` methods. `setDhtEnabled` (line 1623) is one and can sleep up to five seconds while holding the monitor; route, peer-proxy, start and certificate paths call similar polling readbacks while synchronized. Other synchronized calls wait behind them.

**Correction:** serialize engine commands on one dedicated dispatcher or a command lock, and wait for native readback outside the state lock. Then split the class along its real seams: session settings, torrent registry, add/intake, files and storage, trackers/peers, persistence. Add a concurrency test before moving locks. High regression risk; do it in slices.

### D8 (P2). Background policies bridge to suspend code with `runBlocking`

`seeding/RemoteSeeding.kt` uses `runBlocking` throughout because `SeedingController.EnginePort` (`seeding/SeedingController.kt:29`) is synchronous. In `transfers()`, `details()` and `observe()` there is no parent job, so cancelling the policy loop does not cancel an in-flight read. **Correction:** make the port suspend; the local implementation can use `withContext`. Do this as part of D3.

### D9 (P2). Persistence is hand-built store by store

Dozens of JSON-in-`SharedPreferences` stores (about 34 `*Store.kt` files, about 47 distinct preference names, 173 synchronous `commit()` calls) each define their own versioning and corruption handling. **Correction:** one small versioned-record helper (schema version, migration, "unreadable means fail closed and preserve the bytes") adopted as stores are next touched. Do not migrate everything to Room or DataStore; the benefit does not justify the migration risk. Keep `commit()` where durability is part of a safety guarantee.

Separately, `LocalResumeDatabase` still keeps resume payloads in memory and copies them on read (historical FE-20). Measure with a large library before changing it.

### D10 (P2). HTTP handling is repeated per client

Connections are opened through `ClientTrusts.open` (good), but each protocol then sets its own timeouts (connect timeouts of 5, 7 and 8 seconds, among others), redirect handling and bounded reading, despite `BoundedRead.kt` existing. The `HttpWire` objects inside `*ReadOnlyRpc.kt` files are also what the writing clients use (`rpc/QBittorrentClient.kt:27`, `TransmissionClient.kt:28`, `DelugeClient.kt:56`), so the names mislead a reader auditing writes. **Correction:** one bounded exchange helper with named timeout profiles; rename the wires. Keep `HttpURLConnection` unless measurement shows a problem.

### D11 (P2). Code layout hinders finding things

681 files, about 58% of app code, are flat in the root package; 224 are prefixed `Local`, 65 `Remote`. 125 root files are under 60 lines. **Correction:** move by feature (`add`, `transfers`, `local`, `remote`, `options`, `connections`) as each area is consolidated. Moves only, in their own commits. Update `tools/dex_register_budget.json` and check keep rules, since both use qualified names. A multi-module build is not needed yet.

### D12 (P2). Release builds are not shrunk

`app/build.gradle.kts:84-89` enables minification only with `-Pchunks.releaseShrink=true`, which `release-apk.yml` does not pass. Rules and a smoke workflow already exist. **Correction:** run the minified smoke, then enable it and retain the mapping file. Expect reflection/JNI surprises; test native engine, archive formats and sign-in.

### D13 (P2). Test-only and unused declarations in production

A search found 26 top-level declarations with no production reference; most are used only by tests. Examples: `CombinedTransfersParts.kt:317 combinedRowFacts`, `media/TransferMediaAssignment.kt:178 InMemoryTransferMediaAssignmentStore`, `model/TransferCatalog.kt:151 AddDraft`, `model/MediaPublicationIdentifiers.kt:52`, `storage/RelocationPlanner.kt:41`, `storage/SafCreationCandidate.kt:8`, `snapshots/SnapshotDocumentWriterV1.kt:18`, `LocalZipExtractionPanel.kt:160`. **Correction:** for each, confirm against the outcome register that it is not a planned capability, then delete it with its tests or move fakes to test sources. Member-level dead code was not analyzed.

### D14 (P2). CI and process weight

116 workflows, about 13,400 lines; 28 are manual-only and many are one-off probes and pilots. The historical audit counted 102. **Correction:** keep a short supported set (PR check, nightly qualification, release, minified smoke, provider tests), turn the client matrix into parameters, delete completed one-offs (git history keeps them). Add a Gradle version catalog. I did not see Android lint in the development check; confirm and add it to the nightly if absent.

The repository also carries a very large documentation set (a single register file is over 700 KB). Archive completed handoffs and keep one short current-state document per topic.

### D15 (P3). Smaller items

- UI text is inline; there are no string resources. Only act if translation is wanted, but new screens would be cheaper to start correctly.
- `collectAsStateWithLifecycle` is never used (`collectAsState` 80 times). Adopt it with D4.
- `ClientTrusts` is global mutable state defaulting to "no private trust, no proxy route" until `ChunksApplication` installs it. Fine today. Constructor injection, or failing closed on routes, would remove an ordering trap.
- Check whether closing each rTorrent connection after a request defeats connection reuse. Effect unverified.

## 5. Priority

Effort: S = contained; M = several focused changes; L = multi-stage programme.

| Item | Severity | Benefit | Effort | Regression risk | Depends on |
| --- | --- | --- | --- | --- | --- |
| D1 restore green nightly | P0 | Very high | S to M (unknown test failures) | Low | none |
| D6 artwork store safety | P1 | High | S | Low | D1 |
| D5 startup reads | P1 | Medium | S to M | Medium | D1 |
| D4 shared observation | P1 | High (battery, simplicity) | M | Medium | D1, device measurement |
| D2 state holders | P1 | Very high | L | Medium to high | D1 |
| D3 client convergence | P1 | Very high | L | High | D1, conformance tests, D2 helps |
| D7 engine locks and split | P1 | High | L | High | D1, concurrency tests, D4 helps |
| D8 suspend ports | P2 | Medium | S | Low to medium | part of D3 |
| D12 release shrinking | P2 | Medium | S | Medium | D1, device smoke |
| D13 unused code | P2 | Low to medium | S | Low | D1 |
| D14 CI and docs | P2 | Medium | M | Low | D1 |
| D9, D10 helpers | P2 | Medium | M | Low to medium | opportunistic |
| D11 packages | P2 | Medium | M | Low (mechanical) | best with D2/D3 |

## 6. Simplification and consolidation opportunities

1. One local observation source replaces two screen loops and repeated service reads.
2. One client surface replaces two Add flows, two policy loops, two seeding ports and several profile stores.
3. One versioned-record helper and one HTTP exchange helper replace many local variants.
4. Fewer workflows and fewer historical documents.
5. Removal of the unused declarations in D13.

Complexity that is **essential** and should not be "simplified" away: readback verification, mutation and request fences, privacy gates, identity handling for v1, v2 and hybrid torrents, per-client capability differences, and process-death handling. Complexity that is **accidental**: duplicated client paths, state concentrated in composables, per-store persistence conventions, and accumulated CI and documentation history.

## 7. Readiness for future development

| Change | Today | Why |
| --- | --- | --- |
| Add a torrent client | Moderate to hard | Wire code is separable, but `TorrentClient` is very wide and `RemoteBackendKind` branches are spread across 38 files |
| Add a transfer action | Hard | Local, rTorrent and typed paths each need it |
| Change a main screen | Hard, risky | Thousand-line composables; register-limit crash hazard |
| Add a setting | Moderate | A settings registry exists; store conventions vary |
| Add an integration (feed, metadata, delivery) | Reasonably easy | `discovery`, `media`, `storage` are separate packages (judged from structure only) |
| Change engine behaviour | Hard | One class and one lock |

After D2, D3 and D7, adding a client should mean a wire, a capability set, a conformance-test run and a connection form.

## 8. Leave unchanged

- **Verified-write, receipt and fence behaviour.** Refactor around it; its tests are the specification.
- **Cancellation convention and its CI check.**
- **Credential encryption, certificate and host-key pinning, cleartext and backup policy.** Consolidate callers, not guarantees.
- **SQLite resume store durability settings.**
- **Service thread-lane separation and stopped-on-restore behaviour.**
- **Single Gradle module, manual dependency wiring, `HttpURLConnection`, `org.json`.** No current evidence that replacing them pays for itself.
- **Pinned native libraries with checksum verification**, and the DEX witness checks while large methods exist.
- **Adopted product capabilities and approved UX.** Nothing here proposes removing a feature.

## 9. Roadmap

Each step should be separately mergeable with a green full run.

1. **Restore verification (D1).** Exit: a scheduled full run passes; a red run notifies.
2. **Small safety and hygiene (D6, D5, D13).**
3. **Measure.** On a device with a large library: startup time, CPU and wakeups foreground and background, memory.
4. **One local observer (D4).** Compare with step 3.
5. **Conformance tests across all six remote backends**, then **client convergence** (D3 with D8), one seam at a time.
6. **State holders (D2)**, starting with `ChunksApp` remote session, then Add; move files into feature packages as they are touched (D11).
7. **Engine command serialization, then class split (D7).**
8. **Release shrinking, CI and documentation pruning (D12, D14).** CI pruning can run alongside any step.

Stop adding to the three largest screens in the meantime: new behaviour goes into its own state holder and file.

This is compatible with `docs/V1-ENGINEERING-CONSOLIDATION.md`. The main additions are D1 as an explicit gate, and D5, D6 and the lock-hold finding in D7.

## Status of earlier findings

Only items I rechecked are listed. Anything not listed was not revalidated.

| Finding | Status at this commit |
| --- | --- |
| A2611-02 giant composable | Partly extracted; still present |
| A2611-03 workflow volume | Grown (102 to 116) |
| A2611-04 test-only production code | Some remains (D13; different measure) |
| A2611-05 parallel credential stores | Partly fixed (shared sealed blob) |
| A2611-06 blocking bridges and polling | Present (D4, D8) |
| A2611-07 cancellation | Largely fixed |
| A2611-09 release not shrunk | Present (D12) |
| FE-12 engine/rTorrent concentration | Present |
| FE-14 CI cost, FE-15 documentation drift | Volume concerns remain; cost not measured |
| FE-17 release shrinking | Present |
| FE-20 resume payloads in memory | Present; not measured |

Issue #2026 (FE-04/05, mutation uncertainty) is still open and was not revalidated.

## 10. Coverage and remaining uncertainty

**This was not a line-by-line review of the codebase, and the assignment's systematic coverage is only partly met.**

- **Read in part and traced:** app entry and `ChunksApp`, local engine sections, engine service and holder, screen observation loops, seeding ports, policy loops, client transports, trust and credential storage, artwork assignment storage, build configuration, CI.
- **Measured or searched only, not reviewed for behaviour:** snapshots and restore, create-torrent, discovery, most of media, external delivery storage, privacy gate, domain model, archive extraction, settings screens, browser-peer module, resources, tooling scripts, and almost all test code.
- **Not done:** build, test execution, lint, profiling, device or emulator runs, dependency vulnerability check, accessibility testing.
- **Method limits:** function sizes and the unused-declaration list come from text heuristics. Line numbers refer to the reviewed commit.

Worth a dedicated follow-up: archive extraction and external delivery (untrusted input and file writes), privacy gate correctness, snapshot restore and migration, discovery feed parsing, and test-suite quality and flakiness.

---

Development model: Anthropic claude-sonnet-5-6
Contributors: none

# Independent codebase and engineering quality review

**Reviewed revision: `19bf1a547ffe62d3292666b3da29bf36ecccb28d`** (`main`, committed 2026-12-30 23:54 -06:00). Every path, line and count below refers to that commit unless another SHA is named. `main` advanced during the review; the baseline did not.

Advisory only. This document changes no code, gate, queue or existing record. Production paths are relative to `app/src/main/java/io/github/gamesbyian/chunks/`.

## 1. Overall assessment

Chunks is a careful, capable application with an unusually strong safety core and an application structure that has not kept pace with its features. It does **not** need a rewrite, a new framework or another broad consolidation campaign. It does need a short, bounded set of foundational corrections before unrestricted feature development.

| Area | Assessment |
| --- | --- |
| Data-safety design, persistence of torrent state, network trust | Strong; above typical commercial standard |
| Protocol adapters and shared write/readback workflows | Strong at the bottom, uneven where the UI consumes them |
| Duplication, dead code, dependency restraint | Good |
| Native engine wrapper | Correct in intent, too concentrated to change safely without wide context |
| App shell and main screens | Weak; the principal maintainability problem |
| Package structure and discoverability | Weak |
| Regression testing | Excellent quantity and realism; **not functioning as a safety net** |
| CI, tools and documentation volume | Excessive for the size of the product |

**Is it ready for ordinary feature work?** Not without qualification. Contained work (a provider, a delivery target, a setting on an existing client) can proceed now. Work that touches the app shell, the main Transfers screens, Add, or the native engine should wait for, or be combined with, roadmap stages 0 to 2.

### The five findings that matter most

1. **The full regression suite has not passed on a scheduled `main` run in any of the last 15 nights, and nothing requires it to** (F1).
2. **Three composable functions of 2,205 to 3,662 lines hold most application state and control flow** (F2).
3. **One 9,349-line class owns the whole native engine, with per-transfer truth spread over dozens of maps** (F3).
4. **The common client interface is bypassed: 116 concrete client-type checks in 34 files outside `rpc/`, with three tiers of client support** (F4).
5. **A process-wide change lock can be left permanently held by an ordinary screen teardown** (F5). Small, concrete and worth fixing first.

## 2. Strengths

- **One disciplined write model.** `rpc/ClientSettingEdit.kt` and `rpc/ClientOperations.kt` implement fresh read, one write, independent readback, and distinct Verified, Pending, Uncertain and Refused outcomes without replay. This is the right design for remote control and it is genuinely shared.
- **Durable native state.** `engine/LocalResumeDatabase.kt` has explicit schema migration, checksums, an authority marker that prevents stale state from resurrecting jobs, `synchronous=EXTRA` with a stated reason, and refusal rather than deletion on corruption.
- **Network trust.** Cleartext is limited to loopback; certificate choices are scoped to one account and origin (`rpc/ClientTrust.kt`); `rpc/ClientRpcHttp.kt` disables redirects and silent retries, and joins a cancelled worker before returning. Credential-bearing types redact `toString`.
- **Isolation of hostile input.** RAR and 7z decoding run in isolated processes. Reads are bounded (`rpc/BoundedRead.kt`), with documented API 29 reasoning.
- **Little textual duplication or debris.** A scan for repeated 12-line blocks found about 50 lines in 253,762. It would not detect renamed or restructured copies. There is no `TODO`, `FIXME`, `@Deprecated` or `GlobalScope`, and only 20 of the declarations scanned had no reference in production or tests.
- **Sound catalog algorithms.** `model/UnifiedTransferCatalog.kt` indexes and normalises once per query and sorts stably. No rewrite is warranted.
- **Good lifecycle building blocks.** `RemoteSessionOwner`, `UniversalAddAttemptController`, `LocalScreenInventoryProducer` and `LocalScreenObservationPump` are cohesive, testable owners. They are the model for F2.
- **Restraint in dependencies**, digest-pinned native binaries, and tests against real clients and the real engine: 7,075 JVM and 837 instrumented `@Test` declarations.

## 3. Findings

Classification: **Demonstrated** (established from source, CI records or a reproduction), **Plausible** (a credible concern that is not measured), **Discretionary**.

### Summary

| ID | Finding | Class | Severity | Benefit | Effort | Regression risk | Depends on |
| --- | --- | --- | --- | --- | --- | --- | --- |
| F1 | Regression suite red and not enforced | Demonstrated | Critical | Very high | S–M | Low | – |
| F5 | Change lock can stay held after screen teardown | Demonstrated mechanism | High | High | S | Low | – |
| F2 | State and control flow inside giant composables | Demonstrated | High | Very high | L | Medium–high | F1 |
| F3 | Monolithic native engine owner | Demonstrated | High | High | L | High | F1 |
| F4 | Client abstraction bypassed; uneven client tiers | Demonstrated | High | High | M–L | Medium | F1 |
| F6 | Failures swallowed without a trace | Demonstrated | Medium–high | High | S–M | Low | – |
| F7 | Flat root package and cyclic dependencies | Demonstrated | Medium | High | M | Low | F2 helpful |
| F8 | Fragmented preference persistence; disk commits on the UI thread | Demonstrated | Medium | Medium | M | Medium | F1 |
| F9 | Remote policy logic duplicated and tied to composition | Demonstrated | Medium | Medium–high | M | Medium | F4 |
| F10 | CI, tooling and documentation burden | Demonstrated | Medium | High | M | Low | F1 |
| F11 | Startup reads and hashes every resume record twice | Demonstrated; cost unmeasured | Medium | Medium | S | Low | – |
| F12 | Two independent native inventory pollers | Demonstrated; cost unmeasured | Low–medium | Unknown | M | Medium | Measure first |
| F13 | One setting is declared in many places | Demonstrated | Low–medium | Medium | S–M | Low | – |
| F14 | Superseded, test-only production code | Demonstrated | Low | Low | S | Low | – |
| F15 | Build reproducibility and static analysis gaps | Demonstrated | Low–medium | Medium | S | Low | F1 |
| F16 | All UI text is hard-coded | Demonstrated | Owner decision | Conditional | L | Low | – |

Effort: S is days, M is one to two weeks, L is several weeks of incremental work, all for one experienced engineer.

### F1. The regression suite is not protecting `main`

**Evidence** (GitHub Actions, `android-check.yml`, scheduled runs):

| Nights | Result |
| --- | --- |
| Dec 30 (`e8870ff8`, run 52789807754) | 6,968 tests completed, **53 failed**, 334 skipped, across 32 classes |
| Dec 23 to 29 (seven nights) | Failed at `Check Local Device terminology contract`, a naming lint; **the JVM test step was skipped every night** |
| Dec 19 to 22 and Dec 17 | Cancelled |
| Dec 16 and 18 | JVM test step failed |

- `native-add-instrumentation.yml` failed on all 12 most recent scheduled runs (Dec 19 to 30).
- `real-client-interop.yml` was mixed and failed on Dec 30. `minified-smoke.yml` passed on all 12.
- Pull requests compile by default and run only tests named in the PR body (`.github/workflows/development-check.yml`). The full suite requires `CI-QUALIFICATION=full` in the body (`android-check.yml`).
- The only active branch rule set prevents deletion and force-push. No check is required.

At the baseline the lint already runs last, so it can no longer hide the tests. That ordering fix is correct. The tests on the baseline itself were not run for this review, so its exact failure count is **unknown**.

**Cause of the 53.** They are not 53 separate defects. Nine share one line of `RemoteSessionRecreationTest`, five one line of `LocalOptionsSearchTest`, and four one line of `LocalMagnetDraftCheckTest`. The three setup lines checked at the failing revision (`RemoteSessionRecreationTest:77`, `ConnectionKeyboardFlowTest:73`, `ConnectAdvancedPathTest:51`) click a root navigation control immediately after content is set. `SavedRemoteProfiles.kt` shows "Loading saved connections…" until an asynchronous read completes, so that control does not yet exist. *Inference:* many failures are tests that predate asynchronous loading, not product faults. This was not confirmed by execution. Others, such as `LocalPieceBlocksTest`, need separate diagnosis.

**Why it matters most.** Every other recommendation involves moving working code. A permanently red suite cannot show whether that broke anything, and it teaches contributors to ignore red.

**Recommendation.** Triage to green by root cause. Give tests one shared "app shell is ready" wait. Quarantine only with an owner and a reason. Then run the JVM suite on every production-code PR and make that one check required. The Dec 30 job took 34 minutes; splitting pure JVM tests from Robolectric render tests would give a faster first signal. Keep installed and interop suites nightly, and treat a red night as the first task next day. This uses existing workflows and needs no new gate machinery.

### F2. Three composables are the application

| Function | Lines | Notes |
| --- | --- | --- |
| `LocalEngineScreen` (`LocalEngineScreen.kt:185`) | 3,662 | 63 parameters; 53 `launch` sites and 64 `mutableStateOf` uses in the file |
| `ChunksApp` (`MainActivity.kt:333`) | 2,698 | 53 `mutableStateOf` uses in the file; navigation, Connect, Add routing and policy hosts |
| `CombinedTransfersScreen` (`CombinedTransfersScreen.kt:533`) | 2,205 | 37 parameters; privacy, reads, batches and presentation |

Five more exceed 800 lines: `VerifiedAddScreen` (1,352), `SnapshotRestorePreviewPanel` (1,096), `ProtocolAddScreen` (914), `ConnectionScreen` (863) and `ProtocolClientOperationsPanel` (848).

This has already caused harm. `tools/dex_register_budget.json` tracks exactly the first three functions because they exceed 255 registers, and the workflow comment in `android-check.yml` records that D8 miscompiled a null check in such a function and **the installed app crashed on launch while every JVM test passed**. The project now maintains custom DEX scanners to live with the shape of its own code.

There are practical costs too. Cross-screen rules live in local functions and captured variables (`selectLocalAddTarget`, `releaseVerifiedAttemptsForNewSource`, `addSourceOccupied` in `MainActivity.kt`), so they can only be tested through rendered UI. Changing navigation or Add means understanding dozens of interacting state holders. Because state reads happen in one enormous scope, wide recomposition is *plausible*; it was not measured.

**Recommendation.** Continue the existing `RemoteSessionOwner` pattern. Do not add a navigation library, dependency-injection framework or MVI layer.

1. Extract state owners from `ChunksApp`, one behaviour at a time: navigation and return stack; Connect session; Add source and target selection. Each is a plain class with explicit inputs, held by the existing ViewModels.
2. Replace long parameter lists with a few cohesive state and action types owned by those classes.
3. Split `LocalEngineScreen` by its `LocalPane`: Transfers, Add and Options share a function but are separate screens. This is the best first cut.
4. Move command execution out of composables; the UI requests an operation and observes its outcome.

Stop when each owner can be tested without rendering and no function needs an entry in the register budget. Do not chase a line-count target.

### F3. The native engine has one owner for everything

`LocalTorrentEngine` (`engine/LocalTorrentEngine.kt:633`) is 9,349 lines. It covers session start, proxy and VPN routing, Add, magnets, resume, file mapping and rename, deletion, trackers, web seeds, browser peers, SSL, priorities, previews and statistics. The file has 108 `@Synchronized` uses, 101 `synchronized(this)` blocks and 80 `synchronized(handles)` blocks.

The size is a symptom. The underlying problem is that one transfer's state is spread over about 37 separate maps and sets keyed by hash (from line 702 onward: `checkedFirstStarts`, `pendingVerifiedAdds`, `stoppedVerificationRequests`, `effectiveMaps`, `promotingMaps`, `unresolvedBacking`, `indeterminateLayouts` and others). Valid combinations are implicit, and `close()` clears them by hand. Adding a state means finding every Add, Remove, restore and close path that must maintain it.

The complex rules themselves are largely **essential**: asynchronous native deletion, lost-write detection, identity collisions and alert-thread deadlock are real and well explained in comments. Keep the rules, and change where the state lives.

**Recommendation.** First introduce one internal `Registration` object per native handle that owns its token, metadata state, layout state, pending verification and errors, replacing the parallel maps gradually. Then extract collaborators around state they fully own. Session networking (proxy, route, listen, DHT) and tracker/web-seed editing are the least entangled. Keep one lock order and one public engine. Do not split methods into extension files that still share all private state: that improves line counts and nothing else.

### F4. The client abstraction leaks

`TorrentClient` is a well-documented interface with 96 members. Yet production code outside `rpc/` contains **116 concrete type checks or casts in 34 files**, 19 of them in `ProtocolClientOperationsPanel.kt`, and 46 files outside `rpc/` name individual client kinds. The document comment on `ClientOperations` says it "never branches on backend kind", but lines 84 and 266 check for aria2 classes.

Clients also have three different levels of integration:

1. **Transmission, qBittorrent, Deluge:** the common typed path.
2. **rTorrent:** its own remote type (`RTorrentRemote`, named in 43 files outside `rpc/`), saved roster, row model (`RemoteTransfer`), Add screen, session owner and policy loop, with `RTorrentClientAdapter` bridging to the common interface.
3. **aria2, BiglyBT:** purpose-built partial clients (`AriaStallClient`, `BiglyStallClient`, `BiglyMonitorClient`, separate `AddClient` types) and special branches in each feature.

An additional client therefore cannot be added by implementing one interface. The developer must visit policies, monitoring, Add, batches, settings, snapshots and Details, then discover which tier's conventions apply.

**Recommendation.** Do not force clients to look identical. Instead:

- Use small capability interfaces, as `PeerBindingClient`, `AdvancedSettingsClient` and `ReviewedQueueClient` already do, and resolve them in one place. UI asks for a capability, never for `QBittorrentClient`.
- Move version-specific eligibility (for example `queueOrderVersions`) behind that capability.
- Give aria2 and BiglyBT one complete adapter each with explicit unsupported capabilities, and retire the per-feature partial clients.
- Bring rTorrent's *consumers* onto the common path feature by feature. Keep `RTorrentRemote` as its transport.

Keep the wide base interface for now. Splitting it for its own sake would be churn.

### F5. A screen teardown can leave the change lock held

`performLocalMutation` (`LocalEngineScreen.kt:445`) takes the process-wide `LocalMutationFence` **before** launching a coroutine in the screen's scope, and releases it in a `finally` **inside** that coroutine. If the screen leaves composition before the coroutine is first dispatched, its body never starts and the `finally` never runs. `LocalScreenObservationRevision` (`LocalScreenObservationPump.kt:92`) has no reset. Every later local change would then be refused with "A prior native action needs a fresh confirmed transfer list" until the process restarts.

**Reproduced in isolation** with kotlinx-coroutines 1.6.4 and the same call shape (not in the installed app, which uses 1.10.2):

```text
acquire before launch, DEFAULT (current code) -> fence still latched = true
acquire inside coroutine                      -> fence still latched = false
acquire before launch, ATOMIC                 -> fence still latched = false
```

The window is narrow: a tap followed by rotation or navigation before the next dispatch. The result fails safe, because it blocks changes and does not lose data. The same shape exists for the remote gate in `TransferFilePriorityControl.kt:99` and `RemoteBatchLifecyclePanel.kt:80`; reconnecting resets that gate. `RemoteFinishInOrderPanel.kt:317` already avoids it with `CoroutineStart.UNDISPATCHED`, and most other local call sites acquire inside the coroutine.

**Recommendation.** Provide one `withMutation { }` helper that acquires and releases inside the same coroutine, and use it at every site. Add one test that cancels before dispatch. Results of non-Add local changes are also shown only in screen state, so rotation can lose the message; run them in a retained scope when F2 reaches this code.

### F6. Failures disappear

Production code has 1,564 `catch` clauses that discard a broad exception. Many are correct fail-closed conversions to an explicit outcome. The concern is unattended work. `LocalEngineService.refresh` (`LocalEngineService.kt:295`) chains notices, archive rules, delivery, ordering, seeding, space and data limits, and most failures end in `catch (_: Exception) {}`. `ProtocolPolicyLoop.kt` discards 11. The whole app has six log statements.

If Smart Seeding or a data limit starts failing on a particular device, nothing records it: not for the user, not for a bug report, not for a developer.

**Recommendation.** Add one small in-memory, bounded fault counter: subsystem name, exception class, count, last time. Never record messages, names, paths, addresses or hashes. Call it from background catches and include it in the existing redacted diagnostic share. Structure the service tick as a list of named steps with one shared error boundary. This keeps the privacy guarantees and needs no logging library.

### F7. Packages do not describe the system

713 of 1,234 production source files sit in the root package, 230 of them prefixed `Local`. Ownership is encoded in long filenames. Dependencies also run both ways between most pairs: `model` imports `rpc` and `engine`, both of which import `model`; `engine`, `rpc`, `storage`, `media` and `privacy` all import the root package. Because there is one module, `internal` provides no boundary.

**Recommendation.** Move files by feature as they are touched, for example `transfers`, `add`, `connections`, `local`, `delivery`, `archives`, `settings` and `automation`. Fix direction in the lower layers first: move client-specific adapters out of `model`, and move the few root helpers used by `engine`, `rpc` and `storage` (`RemotePaths`, `MagnetDraftCheck`, `WebTraffic`, `HomeServices`) down.

Do **not** create Gradle modules yet. After the cycles are gone, one pure module for `model` and protocol parsing would be worth considering for build speed and enforcement.

### F8. Preference persistence is repeated by hand

83 files open their own `SharedPreferences`; many define their own JSON codec, lock, revision counter, and handling of failed or unreadable writes. Quality is generally good, but the policy is re-decided each time. There are 159 `commit()` calls. Some run on the UI thread: `CombinedTransfersScreen.kt:641` is called from click callbacks, as are `MainActivity.kt:2595`, `2600` and `2606`. A changed value there performs a synchronous disk write during interaction.

**Recommendation.** Extract one small typed record store (key, codec, lock, revision, verified save, unreadable state), building on `ExactPreferenceRecord` and the pattern in `RemoteInventoryRefreshStore`. Adopt it when stores are next edited. Move the UI-thread commits off the main thread, preserving order. Do not migrate to Room or DataStore wholesale: the data is small, and migration would add risk without a matching benefit.

### F9. Remote automation has two loops and lives in the UI

`RemotePolicyLoop.kt` and `ProtocolPolicyLoop.kt` separately implement a 30-second tick, credential and privacy currency checks, feed intake, completion handoff, stall recovery, timed limits and late routing. `ProtocolPolicyLoop.kt` itself repeats the sequence for aria2/BiglyBT and for typed clients. Both start from `LaunchedEffect` in `ChunksApp` (`MainActivity.kt:1898` and following), while `RemoteBackgroundMonitor` provides a third path for background work.

**Recommendation.** Define an ordered list of policy steps that take an exact client binding, an "owner still current" check and a write lease. Run it from one per-client runner used by both foreground loops and, where consented, the background job. Keep `AutomationGate`. Preserve rTorrent's shared manual-write gate as a lease implementation. Do this after F4 has given aria2 and BiglyBT proper adapters.

### F10. The surrounding machinery is a second product

- 114 workflows (13,219 lines); 42 have names marking them as one-off, pilot, witness, probe, repro or font-study work.
- 256 non-test entries in `tools/`, 107 in `tests/`, plus nine experiment directories, two of which have no reference in workflows, build files, tools or tests.
- 239 Markdown documents under `docs/` containing about 882,000 words, with dated handoffs and histories beside live specifications.
- Three `AGENTS-HISTORY` files in the repository root.

A new maintainer cannot tell quickly what is authoritative. The volume did not prevent F1, and some of it caused F1: a naming lint took down the only full test run.

**Recommendation.** Reduce, and add nothing. Keep roughly a dozen workflows: PR, nightly, interop, release, dependency assurance, documentation, and native and font builds. Delete the rest; Git retains them. Move closed handoffs and histories out of `docs/`. Write one short maintainer guide covering how to build, where features live, the write/readback rule and the lock order.

### F11. Startup verifies every resume record twice

On open, `readStates` (`engine/LocalResumeDatabase.kt:216`) reads every payload and computes its SHA-256. `restore` (`engine/LocalTorrentEngine.kt:9393`) then calls `current(key)` for each record, which reads and hashes the same payload again. Work grows with total resume data (up to 16 MiB per record), and engine start holds the holder and engine locks.

**Recommendation.** Load only metadata in `readStates`, and validate each payload when `current` reads it. Schema upgrades should keep full validation. One corrupt payload currently refuses the whole database; decide explicitly whether to preserve that or isolate the bad record. Measure with a few hundred large torrents before and after; no saving is claimed here.

### F12. Two pollers read the same native inventory

While a transfer screen is visible, `LocalScreenObservationPump` reads the local inventory every second and `LocalEngineService` reads it every two seconds. Each read makes several native calls per transfer under the engine lock. *Plausible* cost with hundreds of transfers; **not measured**. Measure on a mid-range phone with 100 and 1,000 transfers first. If it matters, share one timestamped snapshot, then consider libtorrent's change-only updates (`post_torrent_updates`).

### F13. A setting is declared many times

The peer-tuning value `dhtBytes` appears in seven files: the data class with its apply and readback code, the holder's separate read and write lists, the registry, the preference binding, the change description, and the editor's draft, parser, summary and field. `LocalEngineHolder.kt` lists about 32 tuning keys twice by hand (from line 121 and line 168). A mismatched key would silently lose a value.

**Recommendation.** For this family only, use one descriptor list holding key, range, default, getter, setter and native id, and derive persistence, registry entry and comparison from it. Do not build a universal settings renderer.

### F14. Superseded code kept alive by tests

These have no production caller outside their own declaration:

- `media/TransferMediaController.kt`: `findMoreImages` (1074), public `useCategoryArt` (1372), `importUserImage` (1409), `removeUserImage` (1471), and the poster/banner choice functions (1868 to 1968). The Artwork picker (`applyPicker`, line 1760) appears to supersede most of them.
- `rpc/RTorrentRemote.kt:1339` `loadStoppedViaRuTorrentUpload`, with its upload helper.
- `model/MediaPublicationIdentifiers.kt` and `storage/RelocationPlanner.kt`.

**Recommendation.** For each, confirm that no adopted requirement is waiting to be connected, then connect it or delete it with its tests. In particular, check that the picker lets users undo a chosen banner or image.

### F15. Build and static analysis

- No Gradle wrapper: contributors must install exactly 9.3.1 themselves. Add it.
- No Android Lint, detekt or ktlint run was found, while several custom Python checkers exist. Start with Android Lint and a baseline; it covers API-level, lifecycle and Compose errors.
- No version catalog or Gradle dependency verification. Verification metadata is worthwhile; a catalog is optional with one module.
- Release builds are unshrunk by default, which is documented as deliberate, and a smoke workflow exists. Decide before public release, because R8 behaviour should not change late.

### F16. Text is hard-coded in English

There is no `strings.xml`; about 4,800 `Text("…")` literals are in Kotlin. This is acceptable **if** Chunks will remain English-only. No recorded decision was found in the product, UX, decision or release documents searched. Retrofitting gets more expensive every month, so the owner should decide now. If translation is wanted, extract by feature during F2.

## 4. Essential and accidental complexity

| Keep: inherent to the product | Reduce: a product of development history |
| --- | --- |
| Exact identity across v1, v2 and hybrid torrents | Per-transfer state spread over many maps |
| Uncertain outcomes and no blind replay | About 100 separate `Outcome`/`Result` types, some equivalent |
| File ownership journals and verified deletion | UI code that re-implements lease, launch and settle |
| Per-client version differences | Version and type checks inside screens |
| Privacy revocation during asynchronous work | Repeated currency checks in each loop and panel |
| Android foreground-service limits | Custom scanners that compensate for oversized functions |

## 5. Best simplification opportunities

1. One retained command runner with one `withMutation` path (F5, F2).
2. One `Registration` state object in the engine (F3).
3. One capability lookup, and one complete adapter each for aria2 and BiglyBT (F4).
4. One per-client policy runner (F9).
5. One small preference record store (F8).
6. Removal of most one-off workflows and historical documents (F10).

These should remove code. If a stage only adds layers, stop and reconsider.

## 6. How well does the design accept change?

| Change | Today | After stages 0–3 |
| --- | --- | --- |
| Metadata provider, feed type or delivery target | Good: contained packages and interfaces | Good |
| Setting on an existing remote client | Good: shared edit workflow, several declaration sites | Good |
| Local tuning setting | Fair: about seven files | Good |
| Navigation, Add flow or main list behaviour | Poor: requires most of a multi-thousand-line function | Good |
| Local engine feature affecting transfer lifecycle | Poor: requires knowledge of all state maps and lock order | Fair to good |
| New torrent client | Poor: one adapter plus dozens of consumer edits | Fair to good |

## 7. Deliberately leave alone

- **The write/readback model, Uncertain state and compare-before-write.** Verbose because the risk is real.
- **`LocalResumeDatabase` durability settings and refusal on corruption.** Change only the redundant read (F11).
- **`ClientRpcHttp`, `ClientTrust`, HTTPS-only policy and pinned link transport.**
- **Isolated archive workers and pinned native libraries.**
- **Separate format readers and storage providers.** Their differences are genuine.
- **SharedPreferences and hand-written SQLite as technologies.** The problem is repetition, not the mechanism.
- **Manual dependency construction.** Hilt or Koin would not solve any finding here.
- **The catalog, metainfo parser and browser-peer page.** The browser page is small, isolated and proportionate.
- **Large protocol clients such as `QBittorrentClient`.** Long, but cohesive. Size alone is not a defect.
- **RTorrentRemote's transport and verification logic**, even while its consumers converge.

## 8. Roadmap

| Stage | Work | Done when |
| --- | --- | --- |
| **0. Make change safe** (first) | F1 triage and one required check; F5 fix; Gradle wrapper | JVM suite green for five consecutive nights and required on PRs |
| **1. See failures, clear debris** | F6 fault counter; F11; F14; workflow and document pruning (F10); Android Lint baseline | A background fault appears in the diagnostic share; the maintainer guide exists |
| **2. Take apart the shell** | F2 in order: split `LocalEngineScreen` by pane, then navigation, Connect and Add owners, then Combined; move files into feature packages as they are touched (F7) | No function exceeds 255 registers; owners tested without rendering |
| **3. Finish the client boundary** | F4, then F9 | No concrete client casts in UI; one policy runner |
| **4. Engine state** | F3 `Registration`, then networking and source editing | One place defines and clears a transfer's state |
| **As touched** | F8, F13, remaining F7; F12 only if measurement supports it | – |

Stages 0 and 1 are short. Stages 2 and 3 can overlap with ordinary features in unaffected areas. Stage 4 needs the most care and should be done by one owner at a time. Make each step small, behaviour-preserving and separately merged. Avoid parallel agents restructuring the same three files.

## 9. Deferrable improvements

F8, F12, F13, F14, version catalog, outcome-type consolidation and further modularisation can wait until the relevant code is next modified. F16 needs a decision now, but not necessarily work.

## 10. Coverage and uncertainty

**Covered.** All 1,234 production source files were scanned for size, dependencies, concurrency, persistence, error handling, reachability and duplication. The following were read directly, in full or in substantial part: app startup; `ChunksApp`; the main local and combined screens; engine start, restore, commands, saves, inventory and close; resume storage; foreground service; inventory polling; client interface and shared operations; qBittorrent and rTorrent adapters; HTTP and trust; both policy loops; background monitor; settings; Add submission; media controller; catalog; Gradle, manifest and R8 configuration; the main CI workflows; and the browser-peer documentation and session code. Discovery, delivery, seeding and snapshots were sampled.

**Not covered or not established.**

- The app was not built or run. This environment could not reach the Android and Maven repositories. No CPU, memory, battery, startup or recomposition measurement was made.
- The baseline's own test result is unknown; F1 uses earlier `main` revisions and says so.
- Deluge, Transmission, aria2 and BiglyBT adapters, most snapshot, creation, archive and delivery code, individual tests, and most Python tools were scanned but not read line by line. A local defect there could have been missed.
- Design, accessibility and visual quality were not assessed. Security review was limited to architecture and visible practice; it was not a penetration test.
- Counts come from purpose-written text scanners, not a Kotlin compiler. Treat them as accurate in scale, not to the last unit.

**Worth further investigation:** cause of the instrumented failures; F12 at 1,000 transfers; startup with large resume data; Compose recomposition in Combined; behaviour of long background seeding under Android's data-sync limit.

**Independence.** GitHub Actions run results were consulted as evidence of current test health. No earlier engineering review, consolidation plan or progress record, handoff, issue #687, commit history or PR discussion was read. Two limits should be known: `docs/ARCHITECTURE.md`, a permitted source, contains a December 22 table of duplicated owners that was seen in passing, and `docs/INDEX.md` exposes titles of earlier reviews. Findings here were established separately from source, but F9 and parts of F4 overlap that table's subject matter.

## 11. Conclusion

Chunks is good software inside an application structure that makes it harder to change than it should be. The parts that are hardest to get right, such as data safety, identity, durability and trust, are mostly done well. The weaknesses are concentrated and correctable: an ignored red test suite, three giant screens, one giant engine class and a leaking client boundary.

**Substantial but bounded foundational work remains justified.** Complete stages 0 and 1, then carry out stage 2 alongside contained feature work. After stage 3, Chunks should be treated as an ordinary maintained product, with stage 4 as planned maintenance and no further consolidation campaign.

---

*Reproduction notes.* Schedule history: `gh run list --workflow android-check.yml --event schedule`. Concrete client checks: search `as`, `as?`, `is` and `!is` against the client class names outside `rpc/`. Function sizes: brace matching after removing strings and comments.

- Development model: Anthropic Claude Opus 5.6 (`claude-opus-5-6`)
- Agent session: not exposed as a non-sensitive identifier
- Contributors: none

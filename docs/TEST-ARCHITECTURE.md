# Chunks test architecture

**During functional completion:** prefer behavioral and semantic assertions; exact spelling, capitalization and line anchors are required only if explicitly contractual or executing an exact mutation. The negative-control catalogue schema remains checked offline and stale/multiple source anchors are reported, not unrelated integration blockers. Selected `--run` controls must resolve exactly, execute and restore; `--check-targets` supports consolidated hardening. Actual relevant test failures and unsafe paths remain blockers.

**Active owner direction (2026-12-15):** [Accelerated functional development](ACCELERATED-DEVELOPMENT.md) governs intermediate integration, evidence timing, dispatch and testing. The full product requirements and final qualification below remain binding for the finished app; execute their comprehensive evidence at consolidated checkpoints/hardening rather than automatically per ordinary PR. Retain affected safety tests and truthful evidence.

**Adapter conformance and mutation-lifetime evidence (FE-01–05/08/16):** A fake TorrentClient validates orchestration, not transport identity, completeness, cancellation or file layout. Exercise actual parser/request seams with wrong/mixed/duplicate/malformed rows, legitimate absence, incomplete rTorrent views, cancellation, duplicate file indices and valid paths; assert no downstream write or false confirmation. Include navigation/lock/reconnect and same-hash profiles after dispatch, plus independent real-daemon positives. #9 and #2026 track remaining conformance and mutation work. #2025 closed with the assembled read-observation baseline. R0 still tracks residual duplicate-key, malformed wire and cancellation cases.

Use the relevant test-behavior and fixture requirements below when writing or changing tests. Detailed classification and full acceptance procedures support consolidated review, not routine preflight. Run-level results belong in the owning PR/issue; [QUALITY-LEDGER](QUALITY-LEDGER.md) indexes historical evidence; CI selection and acceptance in [CI-POLICY](CI-POLICY.md); the audit that produced this standard and its history in [the 2026-11-11 audit](archive/TEST-ARCHITECTURE-AUDIT-2026-11-11.md).

**Principle:** a test enforces an enduring product requirement ([PRODUCT](PRODUCT.md), [UX](UX.md), [SECURITY](SECURITY.md)). It is coupled to a literal label, screen count, layout position or screenshot filename **only when that presentation detail is itself the requirement**. A redesign that keeps every requirement must not break a behavioral test; a change that drops a requirement must break something loudly.

## 1. Assertion categories

These categories help choose meaningful tests and diagnose failures. No per-assertion KDoc taxonomy or redundant documentation is required. Document non-obvious test intent when useful, particularly consequential invariants.

| Category | Asserts | Must not depend on | Where it runs |
| --- | --- | --- | --- |
| **Behavioral** | A user-visible outcome and the verified application state behind it: exact source, selected environment/profile, destination, Start preference, consent, operation outcome (requested/acknowledged/verified/refused/uncertain). | Copy, hierarchy, number of screens or taps, control type. | JVM, then installed |
| **Data-integrity** | Identity and persistence: infohash/profile identity, no blind retry, no write on refusal, restore/process-death state, exact-job scope. | Anything visual. | JVM, then real disposable engines |
| **Navigation** | Reaching a capability and returning: one canonical Transfers list, footer roots, Back, deep links, restore. | Screen *names* and titles beyond the stable root ids. | JVM + installed |
| **Accessibility** | Named controls, 48dp-class targets, 200% font, IME, TalkBack semantics, non-colour status, contrast, reduced motion. | Exact wording (assert a non-empty accessible name, not its text). | JVM + installed |
| **Presentation-conformity** | Rendered screen follows owner-approved hierarchy, density, shared components, typography/colour, action grouping, state clarity and visual direction. Reviewer records which actual image and reference were inspected and any deviations. | Capturing an image alone, unapproved pixel-perfect golden, obsolete screen copy or specific coordinates. | Proportionate human/agent review of native/Robolectric captures; targeted structural checks |
| **Visual-regression** | An *approved baseline* image compared pixel-wise. **None exists today.** See section 4. | n/a | n/a until baselines are approved |
| **Evidence-inventory** | That reviewable artifacts (screenshots, receipts, JUnit counts) were produced and are classified. | Meaning of the pixels. It proves a producer exists, not that the screen is right. | Offline contracts |

Literal copy **is** the requirement for: destructive-action and consent wording, uncertain/failed-outcome explanations, privacy and third-party-lookup disclosures, and error text a user must act on. Assert those by the exact message constant or string resource, and say so in the test.

## 2. Writing assertions

1. Find controls with the stable identifiers in `ChunksSemantics` (section 3), then check **state through Compose semantics** (`assertIsEnabled`, `assertIsSelected`, state description). Do not read selected/disabled from wording.
2. Assert the **outcome and state**, not the route: after an Add, assert the verified job identity, destination, Start state and no duplicate write; do not assert that a particular confirmation screen appeared.
3. Never assert screen coordinates or counts of screens/taps. Layout checks are accessibility checks (bounds, overlap, one footer row at 320dp/200%), expressed as relationships.
4. Preserve the strong evidence for source identity, selected environment/profile, destination, Start preference, consent and actual operation outcome. Moving where the UI shows them is allowed; dropping the check is not.
5. A mock, fake or static contract is a fast iteration tool. It never substitutes for the installed or real-engine run the change requires (section 6).

## 3. Stable semantic identifiers

`app/src/main/java/io/github/gamesbyian/chunks/ChunksSemantics.kt` is the only vocabulary. An id names an **enduring capability** (footer roots, Add source, Add submit, Add Start preference, Add-to device/remote choice, Welcome heading and actions).

- Add an id only for a capability a specification requires. Never encode copy, order, environment or a screen name.
- Surfaces that offer the same capability share one id (the Local and remote client Add forms share `ADD_SOURCE_FIELD` and `ADD_SUBMIT`).
- Removing a capability removes its id **and** records its replacement verification (section 5) in the same change. The UI never has to keep an obsolete control for a test's sake.
- `EnduringCapabilityAccessibilityTest` proves each id is reachable, named, touch-sized and, for the Add-to choice, selected through semantics. Extend it when you add an id.

### Compose lazy containers: virtualization contract

Apply this contract to any new or changed `LazyColumn`, `LazyRow`, dynamic list item, and Compose test that interacts with one. Lazy containers compose only nearby items, and can dispose/recreate rows after scroll, conditional insertion, IME movement or refresh. A missing offscreen semantics node is not by itself a missing product capability.

**Production composition**
- Give conditionally inserted, removed, or reordered list items **stable semantic identity** with stable `key` values (and meaningful `contentType` where appropriate). Keys must follow the logical item, not its position, rendered label or list index.
- Hoist business decisions, submitted-intent state, settings loads, and effects that must survive eviction **above disposable lazy items**. Do not assume a row-local `remember`, `rememberSaveable`, or `LaunchedEffect` survives disposal, replacement or a second Add draft. Local presentation state may remain local when losing it is intended.
- Give enduring interactive capabilities a unique, stable `ChunksSemantics` tag and correct accessible state. Do not keep hidden duplicate actionable nodes merely to satisfy tests.

**Test interactions**
- **Find → reveal → re-find → assert → act.** For an offscreen target, locate the intended lazy container by a scoped, stable root selector, use `performScrollToNode(hasTestTag(...))` or an appropriate indexed scroll, then query the target **again**. Never cache `SemanticsNode`/`SemanticsNodeInteraction` across a scroll or recomposition as evidence it is still attached; re-query before interaction. Do not choose the first arbitrary scrolling list when several are present.
- Wait on a bounded **observable condition** for async loading, focus and IME transitions. `waitForIdle()` alone does not settle RPC, disk reads or every external asynchronous state. Diagnose absent versus offscreen versus disabled versus detached versus covered before changing assertions or timing.
- Prefer stable semantic actions for one-shot Add/Remove/Connect actions in long installed journeys when coordinate taps can miss reflowing lazy content. Keep separate installed touch-target/layout evidence for real physical reachability; a semantics click does not establish the finger hit area.
- Use the shared `LazyComposeActions.activateOnce` / `replaceText` (`app/src/sharedTest/`, compiled into both Robolectric JVM tests and installed instrumentation, and pinned by `LazyComposeActionsTest`).
  - **Scroll a target only when exactly one node matches.** `performScrollTo` on a transiently duplicated match throws "found '2' nodes" before any action. That was the installed Connect journey's immediate first-field failure.
  - **A transient second match is waited out.** An ambiguity still present at the deadline fails loudly.
  - **Re-locate only on failures Compose raises while re-fetching the node:** "unattached node", or "Expected exactly '1' node but …". Any failure from a dispatched action propagates and is never retried.
- A stale/detached target may be **re-located using read/scroll-only operations**. Never blindly retry a potentially dispatched Add, Connect, Start, Move or Remove action. Confirm its attempted/verified/uncertain status with independent readback before deciding what is safe next.
- Keep exact consent, selected profile, source, Place, Start and operation-outcome assertions. Never replace a failing meaningful state assertion with existence-only checking, long sleeps, broad exception suppression or retries until green.

**Required regression scenarios for changed lazy forms/lists**
1. Initially offscreen required control: reveal it and verify its semantics, enabled state, accessibility and one intended action at 320dp/200% font scale as appropriate.
2. Scroll the relevant item out of composition and back, then verify choices, disclosure state and pending operation identity remain correct. A test of persistence must actually cause disposal/recomposition rather than merely calling `performScrollToNode`.
3. Insert/remove conditional rows or move between two Add drafts; verify the same logical item retains its state, while the new logical item does not inherit old state. Include IME/focus-induced reflow for input forms.
4. For remote/Local mutating journeys, prove a **single** submission and honest exact-job readback after navigation/recomposition. Distinguish an undispatched tap from an attempted but uncertain remote mutation.

Run focused Compose JVM coverage early, then the impacted installed/native journey on its exact source head under [CI policy](CI-POLICY.md). A repeat pass after a flaky failure is a diagnostic observation, never proof that recycling/state-loss is fixed. When tracing a failure, first establish whether the target was never composed, was disposed between lookup and action, was hit outside its clickable bounds, or actually lost product state.

## 4. Screenshots: evidence vs approved baselines

- **Evidence collection** is automatic: JVM `captureRoboImage` (recorded into `app/build/chunks-visual`) and installed `save()/capture()` PNGs are reviewable artifacts. They are not compared against anything.
- **Approved visual-regression baselines** do not exist: no golden images are committed and Roborazzi runs in record mode. Do not describe any capture as a regression guard. Introducing baselines requires a reviewed approval step and a separate verify task; it is not implied by capturing.
- [`tools/native_atlas_manifest.json`](../tools/native_atlas_manifest.json) classifies **every** installed screenshot producer as `required` (names the capability and the requirement it evidences), `evidence_only` (kept, never gating), or `retired` (records date, reason, requirement and replacement verification). `tools/check_native_atlas_contract.py` fails on an unclassified producer, a required image with no producer, or a retired entry missing its reason or replacement.
- Retire a screen by moving its entry to `retired`; never delete the entry or its requirement. A removed screen needs no screenshot, but its requirement still needs a verifier.

### Presentation acceptance without golden images

For UI-facing work, follow [FEATURE-EXPERIENCE-CONTRACT](FEATURE-EXPERIENCE-CONTRACT.md). Inspect representative rendered states where required by the development risk gates or deliberate experience acceptance, and record material findings and the actual evidence source. Use semantic/layout relationships as automated guards where stable. An image whose producer exists is **evidence inventory**; only inspection of the contents provides presentation-conformity evidence. Do not fail unrelated engine-only PRs for lack of UI screenshots, or claim a visual-review gate runs in CI unless it actually does.

## 5. Deliberate UX change: reconcile before test execution

**Material changed acceptance contracts:** inspect genuinely impacted assertions/fixtures/selectors before costly runs and preserve required product, accessibility, security and failure behavior. Reconcile obsolete expectations directly; a concise note in the owning PR is sufficient. No mandatory change-impact form or reverse-traversal exercise for routine code. Follow [accelerated development](ACCELERATED-DEVELOPMENT.md#development-integration-and-checks) for evidence timing.


For materially changed acceptance contracts, trace affected assertions, fixtures, selectors, producers, consumers and gates to the extent needed. Decide whether existing evidence remains current, needs a rewrite or replacement, is demonstrably superseded, or is blocked by uncertain authority. The classifications are diagnostic aids, not a required form. Preserve accessibility, security, recovery and data integrity oracles even when the presentation changes. A red test alone never authorizes retirement or weakening.

For a small reversible change, review just its affected assertions and consumers. For an accepted UX/identity change, review the dependent test and workflow chain once before selecting expensive installed validation. Record the requirement, disposition and remaining unverified claims in the existing PR; do not require a universal manifest. Static contract checks establish internal evidence consistency only, not that the app or screenshots are correct.

**Concrete cheap gate:** the 200% installed Compose test defines capture names at its savePixels calls. When changing the capture contract or producing installed Compose evidence, run `python3 tools/check_compose_capture_contract.py --preflight` before the affected Android/Gradle work. Its collector calls `--verify-dir` to compare real PNG output to those same test-source names; the workflow does not maintain a second list of retired screens. Exercise its offline hostile cases with `python3 -m unittest discover -s tests -p test_compose_capture_contract.py`. This must still be followed by the installed test for real-behavior claims.

When an intentional UX change has affected test assertions:

1. Identify the requirement the test enforced (trace it before touching the test).
2. Decide: still required, restated, or genuinely retired by a recorded product decision ([DECISIONS](DECISIONS.md), [UX](UX.md)).
3. Re-express a still-required behavior against the new UI with stable ids/semantics. Do not delete, loosen or `@Ignore` an assertion to turn CI green.
4. Record the mapping in the PR and, for a retired screen or assertion, in the manifest or the table below.

Current requirement → replacement verification (source-first Universal Add, #1643):

| Former assertion | Requirement | Replacement verification |
| --- | --- | --- |
| Separate "Review Add" then "Confirm: add then start" screens | One explicit Add action is the only submission; no second write path; no blind retry | Tests click `ADD_SUBMIT` once and assert the single ticket/outcome; real-peer journey asserts the registered job |
| Full infohash on the confirmation card | The exact source identity is visible before Add | Inline `Infohash:` and `Destination:` asserted in `VerifiedAddScreenAtlasTest` and `MainActivityRealMagnetJourney` before submit |
| "On the connected server" / "On this device" destination gateway | Add target is explicit and non-mutating | `ADD_TARGET_DEVICE` selected by default; `ADD_TARGET_REMOTE` only for the authenticated profile |
| `add-confirmation-real-compose.png` required | A capture of the Add form with source and destination | `add-source-and-destination-real-compose.png` (manifest `retired` entry) |
| `Source: Magnet link` card text | In the disposable controlled-peer journey, a fetched publisher `.torrent` must not remain the submitted source | In that mode, the installed `MainActivityRealMagnetJourney` asserts registered identity, tracker list and BEP9 peer evidence after Add; require a successful exact-source receipt for the selected entry mode, rather than inferring it from this test description |
| Catalog search on a fresh install (`FooterImeInstalledInstrumentedTest`) | Footer stays reachable through a real soft keyboard; a typed draft survives Activity recreation | Exercised on `ADD_SOURCE_FIELD`, reached from the Welcome by `FOOTER_ADD` (the Welcome deliberately has no search, #1512) |
| "Create torrent" heading (`MainActivitySafeRouteRestoreInstrumentedTest`) | Create opens from offline tools and is not restored after recreation | Asserted on the current heading "Make it shareable." |
| "Server settings" on Connections (`ChunksMainActivityAtlasTest`) | Connections identifies the verified server | "Connected ·" on canonical Connections |
| "All environments" chip click (`LocalAddHiddenInCombinedInstrumentedTest`) | Canonical Transfers shows every environment before the hidden-Add notice is judged | Footer `FOOTER_TRANSFERS`; the scope chip is pressed only when more than one environment exists |
| "Start another Add" only (real-peer journey) | A retained result offers one acknowledgement that begins a fresh review without resending Add/Start | The exact button label for the reported server state (verified, session confirmed, or registered with Start unverified) |
| Transfers row literal name (real-peer journey) | Transfers shows the original metadata name for the exact job | The row's accessible name `Details for <name> on <environment>`; also exposed a product defect (stale pre-metadata name), fixed by re-reading on the Transfers root |
| "Payload size and progress pending metadata" (real-peer journey, legacy queue copy) | A peerless magnet is shown as metadata-pending without invented progress; a resolved job no longer is | Canonical compact row: "Fetching metadata" present and no "100% ·"/"Sharing ·" while pending; "Fetching metadata" absent after metadata (the old negative check had become vacuous) |

<a id="6-installed-device-and-end-to-end-evidence-is-mandatory"></a>
## 6. Installed-device and end-to-end evidence for applicable risk and final acceptance

Robolectric tests without an explicit SDK use API 35, which Foundation prefetches and verifies on Java 17. Use an explicit `@Config` for required API 29 or multi-API JVM coverage. Keep separate installed API and release witnesses for the actual Android runtime.

Compilation, JVM/Robolectric, mocks, static contracts and screenshot inventories do **not** substitute for execution of the relevant installed journey. For deliberate assembled/final qualification of shared Add, navigation, persistence, remote RPC and operation-gating changes, retain the installed native shards, R8, API29, real disposable two-server and, for Add/source changes, the real-peer Add lifecycle on the exact commit. During functional completion, select only applicable changed-risk witnesses and retain all required consequential safety proof ([CI-POLICY](CI-POLICY.md), [REAL-TRANSFER-ACCEPTANCE](REAL-TRANSFER-ACCEPTANCE.md)). Emulator results are not physical-device, OEM, Doze or protected-host evidence.

## 7. Classifying a red or missing result

Report each result as exactly one of:

| Class | Meaning | Evidence required to claim it |
| --- | --- | --- |
| **Product failure** | The product violates a requirement. | The failing behavior reproduced and the requirement named. |
| **Test-contract drift** | The product is right; the test encodes a superseded presentation. | The recorded UX decision plus the reconciled assertion (section 5). |
| **Environment/dependency** | Setup, network, registry, emulator or runner failed before the assertion ran. | The failing setup step; say the assertion did not run. |
| **Not executed** | Skipped, cancelled, path-filtered, draft or never reported. | The check name and state. It is **not a pass**. |

`python3 tools/pr_acceptance_report.py --sha <exact commit> --profile integration` prints each required gate as passed/failed/not-executed/pending/not-reported and exits non-zero unless every gate passed on that commit. It labels a failure *environment/dependency* only from a setup-looking failing step; otherwise it says "needs diagnosis" because product failure versus drift needs a human. Gates and profiles live in [`tools/acceptance_gates.json`](../tools/acceptance_gates.json). Waivers need `--waive GATE=REASON` and are echoed.

An intermittent installed failure that also reproduces on `main` is recorded as an open defect in the ledger. A single green rerun does not close it.

## 8. Draft pull requests and exact-commit acceptance

Draft PRs deliberately skip expensive native, R8 and installed-magnet jobs; skipped is never passed. Ordinary development merges use the risk-proportionate route and do not require this full acceptance profile. For deliberate assembled/final qualification:

1. Mark the PR ready with `CI-QUALIFICATION=full` where applicable or dispatch the required exact-source workflows.
2. Run the acceptance report on that exact SHA with the right profile (`integration`; `integration-real-peer` for Add/source/remote-Add changes).
3. Treat evidence from an older head, a parent PR, or a different mode (`source=magnet` versus `source=https`) as not covering this commit.
4. A stacked child is accepted only against its own head; its parent's green does not qualify it.

## 9. Known gaps

- Roughly 2,600 JVM and installed assertions still locate controls by literal text; only the footer, Add, Welcome and Add-target lookups use stable ids. Convert opportunistically when a test is touched for a requirement-driven change, not in a mass rewrite.
- Installed helpers (`MainActivityRealMagnetJourney.click("…")`, the atlas `native_visual_atlas.py` first-launch text lists) still use literal text; they cannot be changed or verified without an emulator run. `testTagsAsResourceId` is not enabled, so UIAutomator hierarchies cannot yet carry the stable ids.
- The first-launch atlas check asserts the *absence* of chrome by its copy; absence ids for search/batch/filter chrome do not exist.
- No approved visual-regression baselines (section 4).
- The acceptance report cannot decide product failure versus test drift automatically.

## 10. Test fixture ownership and teardown

Treat process-wide fixtures as resources owned by the test that creates or borrows them. Register each resource as soon as the test acquires it. Retire resources before deleting backing files, and preserve the original failure alongside any teardown failure. Use an independently observable readback at the same boundary.

| Shared state | Owner and readback |
| --- | --- |
| Native sessions, listeners and handles | JVM `NativeEngineFixtures` registers an engine before startup and retires engines in reverse order. The closed engine must return a zero listener port and no inventory. The injected setup failure binds a real listener first, then verifies a new connection is refused after retirement. Anonymous-mode fixtures own each engine and the loopback tracker. Installed peer fixtures verify exact engine and listener retirement. Installed service cases verify removal of the exact native registration, service retirement and notification absence. [JVM fault injection](https://github.com/gamesbyian/Chunks/pull/2792#issuecomment-7665050619) · [Anonymous fixture](https://github.com/gamesbyian/Chunks/pull/2754) · [Installed peer fixture](https://github.com/gamesbyian/Chunks/pull/2776#issuecomment-7663881612) · [Installed service](https://github.com/gamesbyian/Chunks/pull/2750) |
| Mutation fences and operation receipts | Bare Details fixtures use `LocalFixtureReadback` to supply the command owner's fence with a complete exact native inventory after dispatch and before closing the engine. The accepted observation must be at the current fence revision. Keep received or unresolved product operations durable for tests that intentionally cross process death. [Held Details boundary](https://github.com/gamesbyian/Chunks/pull/2747) · [Retained receipts](https://github.com/gamesbyian/Chunks/pull/2107) |
| Clipboard, accessibility and lifecycle | `InformationClipboardInstrumentedTest` clears only its registered clipboard generation. Its later-generation control verifies identical text can belong to a different writer. Restore the exact prior `UiAutomation.serviceInfo.flags`. The foreground service timeout fixture verifies retirement of the service, its notifications and its exact native registrations while preserving the phase-A receipt for cold restore. [Installed controls](https://github.com/gamesbyian/Chunks/pull/2758) |
| Compose and Robolectric configuration | Own width, font scale and fake repositories in the test class or method. Combined's 320dp/200% fixture waits for the exact stable row identity after the privacy read, then makes the original scroll assertion. The held-read control distinguishes an absent row from an unreachable composed row. The predecessor footer fixture waits for its exact row key in the lazy inventory, then makes its original single scroll and requires the row to be visible. [Combined fixture](https://github.com/gamesbyian/Chunks/pull/2772) · [Ordered worker](https://github.com/gamesbyian/Chunks/pull/2800#issuecomment-7664874602) · [Foundation](https://github.com/gamesbyian/Chunks/pull/2800#issuecomment-7665302171) |
| External picker | Retire the watched-folder selection and verify that its scheduled job is absent from both Android's pending-job API and the scheduler readback. Release and verify removal of the exact unused persisted grant before deleting the disposable directory. Preserve the real picker, user confirmation and grant revocation. [Watched-folder owner](https://github.com/gamesbyian/Chunks/pull/2776#issuecomment-7663881612) |
| Public releases | Select the exact class `io.github.gamesbyian.chunks.create.GiteaReleaseInteropTest` in the development workflow to run both live journeys. [The fixture](../tools/run_gitea_release_fixture.py) owns a pinned Gitea container on loopback port 3300, generates temporary accounts, requires one passing report per journey and removes its container by ID on exit. |
| Media worker and provider | Close each registered media session, cancel its owning coroutine scope, release the simulated provider response and join the owner. The held-call negative exposes an active child at the fixture's teardown boundary. [Media worker control](https://github.com/gamesbyian/Chunks/pull/2786) |
| Files, preferences, and journals | Use a disposable exact root and restore only preferences the test owns. The installed Local Add fixture restores the prior recent Place only if the current value matches its observed write. A value that matches neither the prior value nor the fixture's write stays intact and fails teardown. Read back registration and file or provider identity before retiring the owned row. Keep cold publication, process-death and interrupted-removal journals intact until their recovery assertion runs. [Recent Place control](https://github.com/gamesbyian/Chunks/pull/2799#issuecomment-7665217270) · [Downloads fixture](https://github.com/gamesbyian/Chunks/pull/2758) · [Verified provider and APK paths](https://github.com/gamesbyian/Chunks/pull/2741) |

An owner negative should leave the real fixture resource active and expose it at the owning postcondition. After observing that failure, retire the resource and verify the healthy boundary. Check [CI-R09](WORK-QUEUE.md#ci-reliability-hardening-campaign) and the live campaign for remaining ownership changes and their exact and ordinary qualification. [Campaign census and live evidence](https://github.com/gamesbyian/Chunks/issues/2716)

The large-v2, pending-magnet and tracker fixtures retire their exact prior native owner before reopening persisted state in the same JVM. The WebSeed fixture verifies native retirement at teardown. The installed archive fixture keeps its live session and waits for the exact removed native handle to drain before one replacement Add. The standalone archive fixture retains its owned backing when native retirement is unconfirmed. The Plex control injects a publication deletion failure and verifies that native retirement, listener closure and scratch cleanup have finished before the failure is reported. The Local Place screen checks that the requesting caller is still active before publishing. A held preference-read control checks cancellation and the succeeding active caller. [Native fixtures](https://github.com/gamesbyian/Chunks/pull/2805#issuecomment-7666341277) · [Installed archive replacement](https://github.com/gamesbyian/Chunks/pull/2803#issuecomment-7666172436) · [Archive backing and Plex teardown](https://github.com/gamesbyian/Chunks/pull/2823#issuecomment-7669698673) · [Held resolver red](https://github.com/gamesbyian/Chunks/actions/runs/49060721313/artifacts/16654350189) · [Held resolver pass](https://github.com/gamesbyian/Chunks/actions/runs/49061413670/artifacts/16654386067)


CI-R09 finite ownership census is dispositioned in [#2716](https://github.com/gamesbyian/Chunks/issues/2716#issuecomment-7688156873). Preserve the native and remote fixture-owner retirement and independently verified ratio/time-seeding control boundaries in [#2850](https://github.com/gamesbyian/Chunks/pull/2850) and [#2852](https://github.com/gamesbyian/Chunks/pull/2852). An unexpected unretired exact job or listener fails the owning teardown; do not clear unrelated state or erase a genuine red. Recurrence opens the corresponding incident, not a separate product gate.

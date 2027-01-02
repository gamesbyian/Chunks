# Universal Add: interchangeable clients, one user experience

**Newcomer usability (2027-01-01):** [N2/N3/NU01 and NT02/NT03](../NEWCOMER-USABILITY.md) provide a plain-language source/Place/sharing summary and one optional real example prefilled in this same Add. No new gateway, forced tutorial, hidden Start, authority change or speculative path/permission. Keep ordinary Add direct and preserve verified defaults, draft, exact readback and existing safety review.

**Owner-approved extension 2027-01-01 (FI12):** [Intelligent destination suggestions](../FUNCTIONAL-COMPLETENESS-AND-INTELLIGENT-USABILITY.md) extend the existing shared Save to picker, retaining source/target/file/Start/Place authority and normal default Add without mandatory selection. Use known exact-client context and rank reasoned suggestions; no inferred write permission, silent destination change, separate Add or extra submit.

**Owner-authorized implementation convergence (2026-12-22):** UniversalAddForm/UniversalAddSubmission/UniversalAddAttemptController already own common UI and one-shot execution. Converge draft preparation and verified registration settlement now split among LocalEngineScreen, VerifiedAddScreen and ProtocolAddScreen, especially original-document authority, alias/media, selected files, seeding/order, Place and Start. Extend retained owner and typed adapter rather than recreate the form/coordinator; preserve real readback and separate scoped consent (O001/O004/O005/O010/O011/O128/O130/O135). See the [existing-owner convergence map](../ARCHITECTURE.md#converge-existing-product-owners-during-functional-completion-2026-12-22); this clarifies implementation of the same existing requirements, not new release scope.

**Forensic ownership follow-through (FE-06/07/18; #1844):** Shared submission and continuation already exist; trace and converge remaining draft preparation, screen fallback and attempt lifetime ownership without another coordinator. Preserve exact client/account generation, explicit source/Place/Start and read-only post-write uncertainty; no automatic replay or secret-bearing persistence after process death. Coordinate active account-fence work #2019 and preserve five-client/physical proof.

**Owner decision:** 2026-11-16, binding. **Status:** implementation in progress. This is the canonical cross-client Add behavior contract and supersedes any implication in older per-engine notes that local Add and remote Add may use different user journeys. Refer to [Add destination and outcome](ADD-DESTINATION-AND-OUTCOME.md) for the compact layout, [source intake](../ADD-SOURCE-INTAKE.md) for Android entry points, [architecture](../ARCHITECTURE.md) for engine adapters, and [real-transfer acceptance](../REAL-TRANSFER-ACCEPTANCE.md) for evidence.

## Principle and boundaries

A **client is a destination with capabilities**, not a separate Add UX. A person must not need to learn different steps, form arrangements, completion requirements, or navigation paths for Local and rTorrent. The same rule will cover future qBittorrent/Transmission/etc. adapters. Engine-specific differences are permitted **beneath** the common contract for storage permissions, XML-RPC transport, metadata availability, exact hash identity, file-priority support, true Start semantics and verification cost. Never simulate a remote success because local can return faster.

The **single Add surface** owns source intake, client selection, destination, optional file selections, Start when added, media enrichment preference, one Add submit button and one stable-position outcome region. The same exact client identifier and expected torrent hash accompany the entire attempt. Source/Place/Start changes after review invalidate prior authorization. An Add action happens only from the explicit person's tap and is never retried automatically after the write boundary.

Client labels are **Local** and saved connection names (Wood, etc). Avoid protocol and server endpoint strings in ordinary UI. A source can come from a magnet, HTTPS link, document picker, Android Share/Open With or clipboard. A client-specific unavailable capability should be explained in place rather than rerouting to a different form.

## Canonical visual sequence

1. **Review**: source (or a validated .torrent), destination client, exact Save to location, Start, files to download and shared optional controls. Changing the client changes available destination choices, not the screen or submission semantics.
2. **Submit**: tap **Add transfer** once. Preserve exact client and hash, issue one authorized native/RPC mutation, and render the same **Adding to [client]** status. Disable duplicate submission for that ticket.
3. **Observation**: render an inline **Checking [client]** or **Added to [client]** receipt according to the common evidence states. Registration, reviewed Place, requested Start, payload progress and media identification are separate facts. A native positive registration receipt may be surfaced immediately; RPC acceptance alone is not authoritative success.
4. **Continuation**: the user can reach the canonical Transfers page without an extra remote-only confirmation ceremony. Safe read-only verification may continue beyond the Add screen using an app-owned, process-continuous attempt coordinator. Never cancel a request in flight just to improve navigation; never background-retry a write. Keep an unresolved attempt visible and recoverable in the correct client's transfer context.
5. **Completion**: if exact hash/Place/requested Start is verified, show **Added to [client]** and **View transfer** bound to that exact client+hash. In any ambiguous result, show a truthful receipt and **Check status** read-only action. Proven no-write refusals allow deliberate re-review; uncertain writes never enable a second submission until the existing ticket is explicitly resolved.

### Shared receipt states

| Stage | Heading | Truthful meaning | Available user action |
|---|---|---|---|
| Reviewed | Add transfer | No mutation has occurred | Edit and submit once |
| Submitting | Adding to [client] | This ticket may be entering the write boundary | Navigate safely where supported; no duplicate Add |
| Registered, final checks pending | Added to [client] | Only this submission's new registration has reliable positive provenance | View exact job when independently locatable; await/check Place and Start |
| Verified | Added to [client] | This Add's exact hash, reviewed Place and requested Start state were independently verified | View transfer; start another reviewed Add |
| Session confirmed, origin unknown | Confirmed on [client] | Exact job/Place/Start exists, but cannot attribute original Add after lost ACK | Explicitly acknowledge then start another Add |
| Registered but Start unverified | Transfer registered on [client] | Exact hash and Place exist; requested Start remains unknown | Explicitly acknowledge; inspect before independently starting |
| Unconfirmed/ambiguous | Couldn't confirm Add on [client] | Write may have applied and the result cannot safely be inferred | Read-only status check, no automatic resubmission |
| Known no-write | No new Add on [client] | Refused before the write boundary or already present | Explain reason, correct and deliberately review again |

**Do not conflate:** remote RPC acknowledgement with verified admission; local native token with a fully verified Start; registered magnet placeholder with metadata/payload availability; exact job existence with attribution to a specific submitted command; no entry in rTorrent's main view with absence from its session; completed hash checks with positive downloaded peer bytes. Read-only getters must use the original principal, numbered route, environment and expected hash. Stale readback must never override newer evidence.

### Surface requirements

- **Evidence-first receipt precedence**: verified, exact-session-confirmed, Start-unverified and proven no-write states take priority over a stale Compose busy/submitting flag. A general client busy flag with no authorized ticket cannot display "Adding." This only changes presentation; it never grants permission for a retry.
- **One status location**, no duplicated remote "Adding" and "operation outcome" cards. Headline and supporting text should be supplied by shared, engine-neutral status projection. Engine-specific diagnostics are subordinate expandable details.
- **No blocking success ceremony**: a routine remote Add shouldn't force the user to wait on the Add screen for repeated RPC polls while Local immediately navigates. Observations can continue in a safe lifecycle owner. An incomplete attempt never masquerades as a finished transfer.
- The current stable footer remains **Transfers | Add | Connections | Options**. Client selection must not modify the Transfers visibility filter. The Add screen should not remain selected after returning to Transfers.
- 48dp-minimum primary touch targets, TalkBack live-announcement on state changes, accessible exact target names, and visible actions on a 412dp-wide handset. Respect reduced motion.
- A failed/unavailable location, authentication or client capability should be explained in the shared form. A verified destination remains independently scoped and must never be guessed from another client's last-used Place.
- Source-file Keep/Archive/Delete follows the global policy and is applied only after verified *new* registration; do not silently delete after an ambiguous result.
- Keep all private source bytes, magnet tracker tokens, endpoint secrets and credentials out of logs, saved state, status text and documents.

## Integration finish line and execution ownership

**Stop treating parity as an unbounded series of presentation fixes.** The final acceptance target is one app-owned exact-client ticket/controller and one capability-driven Add route. The Local and rTorrent engine adapters retain their distinct native/RPC proofs, but they must not own duplicate forms, submission/navigation policy or independently mutable shared draft state. A UI-equivalence claim requires the same installed review/submit/observe/continue journey against each client. Do not close parity after shared headings, matching cards or this retained-scope correction alone.

**Retained-scope milestone merged (#1843, 2026-11-17, main `da1308d`):** both production Add routes now select one `LocalAddAttemptOwner.viewModelScope` through `UniversalAddExecutionScope`; the Local magnet and `.torrent` native mutation coroutines outlive Add-route disposal just as remote RPC submissions do. All other Local mutations stay screen-scoped. Nine exact-head workflows passed, including the complete native Add verifier after an unchanged-source retry of an initially failing unrelated Connections/IME test. Preserve that older failure as historical evidence. Native list/readback observation still depends on the Local screen's poller. No process-death, owner Pixel or installed navigation-equivalence proof is claimed.

**Shared admission milestone merged (#1845, 2026-11-17, main `35349a3`):** `UniversalAddAdmission` now owns capability-bound review → explicit approval → existing engine mutation-gate acquisition → immutable one-shot ticket for both Local and authenticated rTorrent. Seven exact-head workflows passed: Android/JVM, R8, native Add, installed remote magnet lifecycle and disposable remove/data, API29 shared Downloads and docs. Tests cover exact client account, freshness, refusal, one-ticket and duplicate-write fences. The original native/RPC writers, readback, source lifecycle and no-replay latches are unchanged. **This is control-path convergence, not yet a unified retained readback controller or form.** Local still freezes a verified `.torrent` intent after an off-UI source check, while remote builds it at the explicit tap. Finish that architecture and test the same installed journey for both clients before closing parity.

**Protocol clients join the shared path (#1888–#1889 and the adapter follow-up, 2026-11-19).** The Transmission/qBittorrent/Deluge Add path now uses the same pieces as Local and rTorrent:
- **Attempt ownership:** `ProtocolAddAttempt` lives in the app-owned `LocalAddAttemptOwner`, beside the Local and rTorrent attempts. A recreation-kept receipt is proven installed on all three real clients.
- **Admission:** Adds pass `UniversalAddCoordinator` + `UniversalAddAdmission` with `UniversalAddTarget.ProtocolClient`.
- **Ticket execution:** `rpc/ProtocolUniversalAddAdapter` executes the ticket through `ClientOperations` and records positive provenance only for a verified single write.
- **Receipt:** the screen renders the shared `UniversalAddReceiptCard`.

A blind second write after an uncertain protocol Add is now prevented, with an executed negative control.

**One execution/observation lifecycle (#1895, merged `b24980b`, 2026-11-19).** Every client's Add now runs through the same app-owned path:
- **Contract:** `model/UniversalAddLifecycle.kt` defines `UniversalAddExecutor` (one write per ticket), `UniversalAddWriteBoundary`, `UniversalAddSettlement` and the read-only `UniversalAddObserver`.
- **Settlement rules:** `UniversalAddLifecycle.run` settles the shared coordinator identically for every engine:
  - a result or failure before the boundary is a known no-write;
  - a failure or cancellation after the boundary keeps the attempted-write fence;
  - only executor-supplied exact-session evidence verifies the Add;
  - nothing is retried.
- **Owner:** `UniversalAddAttemptController`, held as `LocalAddAttemptOwner.attempts`, owns the retained coroutine. It allows one in-flight write and one in-flight read-only recheck per exact client.
- **Executors:** `LocalNativeAddExecutor` (native magnet and `.torrent`, recording this Add's native token), `RTorrentAddExecutor` (the existing stopped-first/priority and Place-readback steps) and `ProtocolAddExecutor`. The engine writers themselves are unchanged.
- **Check status:** protocol Adds gain a read-only **Check status** (`ProtocolAddObserver`, `ChunksSemantics.ADD_CHECK_STATUS`). It can confirm an exact landed job (Found on [client]) without attributing or resending it.

**Local readback joins the shared observer (2026-11-19, branch after #1901).** `LocalNativeAddObserver` is Local's `UniversalAddObserver`: one fence-checked, JNI-safe native list read gives the existing exact hash / reviewed Place / payload Start / this-Add native-token evidence. `UniversalAddAttemptController.followUp` keeps observing an unresolved ticket read-only from the app-owned scope (bounded schedule; never overlapping a write or a manual Check status; stopping once the ticket is resolved or replaced), so verification continues after leaving Add or recreation. Local and protocol Adds pass their observer to the shared run; Local gains the same read-only **Check status**. The Local screen only explains each new phase once.

**One source-first intake and observer for all five clients (2026-11-19, follow-up batch).**
- `UniversalAddSourceSection` is the one **Torrent source** block (field "Magnet or torrent link", **Open .torrent**, **Paste link**, HTTPS link review fetched only on tap, magnet check) in every client body. It owns no state and starts no IO; each body keeps its proven source precedence, stale-fetch witness and one-Add fences.
- Transmission/qBittorrent/Deluge gained HTTPS `.torrent` links (fetched and validated on the device, never by the client), Paste and the canonical `MagnetDraftCheck` (base32 normalized to hex).
- `OriginalSourceRetirement` applies the global original-`.torrent` Keep/Archive/Delete policy after a verified NEW registration for rTorrent **and** the protocol clients (previously not applied to protocol Adds at all). Uncertain results keep the original; Delete stays a separately confirmed request.
- `RTorrentAddObserver` composes rTorrent's existing read-only Recheck evidence as a `UniversalAddObserver`; every client's unresolved write now gets the same app-owned follow-up.
- Protocol display names: each Transmission/qBittorrent/Deluge profile has its own `ProtocolAliasScope` (exact client identity), so Combined shows and renames its transfers' Chunks names, and an Add-time name is saved only after a verified NEW registration (#1903 had withdrawn the field while it was silently dropped).

**Shared submit and capabilities (follow-up, 2026-11-19).** `UniversalAddSubmission.admitAndLaunch` is the one post-tap step for rTorrent and protocol Adds: shared admission, a `freeze` callback recording the reviewed state against the minted ticket and returning its single executor, then exactly one launch with its read-only follow-up; it reports `Launched`, `Refused` (and whether the caller's gate was taken) or `ClientBusy`. `UniversalAddClientCapabilities` decides what the form offers per client. Display names now work for every client (protocol names under each profile's exact `ProtocolAliasScope`), and job-only Copy/Move carries the Chunks name to the target without overwriting one already there.

**Local on the same step.** Local's magnet and `.torrent` Adds now use `UniversalAddSubmission.admitAndRun`: the identical admission and freeze (Place bound to the minted ticket before any write), awaited inside the native mutation lane that already holds the process-wide native gate. The separate `authorizeLocalTicket` admission is gone, so all five clients pass through one admission and one freeze contract.

**Shared form (merged 2026-11-20).** `UniversalAddForm` owns the source → exact client → Save to → Start → file choices → artwork and optional settings → one submit → status order across all five clients. rTorrent keeps lazy scrolling and its folder browser, Local keeps Android Place validation and storage/recovery review, and Transmission, qBittorrent and Deluge show the priorities supported by the authenticated session. The existing app-owned submission and observation controller decides what may write or settle and serializes the explicit status check with scheduled readback for each exact client. View transfer enters canonical Transfers by exact client and hash, with a temporary lookup held in RAM independently of manual search. The original document prompt and its in-flight action stay with the retained attempt and still require separate consent. [#1912](https://github.com/gamesbyian/Chunks/pull/1912)

An unresolved protocol write cannot clear its ticket through Start another Add. Exact-session acknowledgment permits a separate review and never asserts new registration. Protocol default-folder observations must match the reviewed folder before reporting a verified Add. The installed Local, rTorrent and protocol journeys use the same semantic submission, receipt and continuation checks where their evidence permits them. Track executed exact-source evidence in the quality ledger. The full negative matrix and physical Pixel, provider and TalkBack gates remain open until executed.

Transmission, qBittorrent and Deluge reread the reviewed default folder before saving an artwork opt-out or sending Add. A changed or unavailable default requires a fresh review. Stopped-first registration must match the reviewed folder before applying file choices, and the executor checks the folder again before sending Start. [#1916](https://github.com/gamesbyian/Chunks/pull/1916)

**Transfers receipt (merged 2026-11-20).** Canonical Transfers displays the same retained receipt in the exact client's visible scope. Local, authenticated rTorrent and protocol-client privacy decisions also govern the receipt. Review Add returns to that exact attempt without writing or clearing it. The receipt projects the existing frozen key and evidence and stays in memory. [#1913](https://github.com/gamesbyian/Chunks/pull/1913)

## Implementation ownership: converge incrementally

**Current baseline at adoption:** `UniversalAddCoordinator` in `model/UniversalAddCoordinator.kt` already owns source/target/Place intent, review, one-shot submission ticket, readback fence, exact-session reconciliation and acknowledgment states. `LocalUniversalAddAdapter` and `RemoteUniversalAddAdapter` bridge real different engines correctly. However, `LocalEngineScreen` and `VerifiedAddScreen` still independently own large Add orchestration, outcome presentation and navigation paths. This separation is the owner-observed UX discrepancy.

1. **Shared presentation and regression model (first slice).** Introduce a pure mapping of existing coordinator phases plus *positive* registration evidence to canonical receipt stages, headings and explanatory text. Use it from both Local and remote screens. Unit-test Local/rTorrent equivalence and lost ACK vs positive provenance. Keep existing engine execution and retry fences untouched.
2. **Shared Add journey state owner (next slice).** Move the Add operation/lifecycle out of individual Compose screen coroutine scopes into one app-owned `UniversalAddAttemptController` or equivalent. It owns a stable client+hash ticket, attempt events, cancellable read-only observations, bounded scheduling and the shared outcome stream. Local and remote adapters implement the same submission/result interface; no new engine writer. Preserve process-death uncertainty and never serialize private metainfo.

   **Incremental lifetime milestone:** the existing `LocalAddAttemptOwner` ViewModel retains the remote account-specific attempt session, and supplies a `viewModelScope` to an authorized remote Add rather than the disposable Activity/Compose scope. This preserves already-sent requests across Add/Transfers navigation and configuration recreation while the ViewModel stays alive. Clearing it cancels the coroutine; process death still loses this in-RAM ticket and **must never** automatically resubmit a prior RPC. This is partial lifecycle ownership, not the eventual shared Local/remote attempt controller or source-safe process recovery. Validate actual Activity rotation/readback and protected remote behaviour separately from ViewModelStore unit tests.
3. **Shared composable and navigation (after controller).** Replace independent source/form/status implementations with one Universal Add route and scoped client destination subcomponents. Submit once, navigate uniformly, and keep readback running where safe. Respect per-client capabilities without separate client-specific user journeys. Remove obsolete standalone local/remote Add screens only after their real input/edge behavior is proven ported.
4. **Contract and evidence consolidation.** Replace duplicate local/remote screen assertions and stale screenshots *before* running the final batch. Exercise the same test matrix against local libtorrent, a real authenticated rTorrent profile and at least one additional profile identity. Prove positive paths and negative/timeout/no-blind-retry handling on PR-head and installed APK; report physical device acceptance separately.

### Required equivalence/acceptance matrix

- Magnet and `.torrent` input, including Android Open With, Share and clipboard, with exact client and original-source continuity across navigation and Activity recreation.
- Local and remote default/custom Places, remote browse/new folder when supported, safe local folder checks, and correct global original-file policy.
- Start selected and unselected, metadata-pending magnets, a multi-file torrent with skipped files, and optional Finish in Order.
- Immediate positive native registration, ordinary rTorrent registration after ACK, delayed server appearance, and server hidden-view job.
- Duplicate existing hash, stale inventory, changed target/Place, expired login, no-write refusal, lost ACK, timeout during mutation, out-of-order readbacks, and process death.
- Consistent UI receipt stages and navigation for both engines, including TalkBack and smaller handsets, without creating unauthorized duplicate Adds.
- No false positive downloads/peers, no attribution of an existing job after a lost ACK, no automatic Start to repair an uncertain state, no leak of credentials/magnet private tokens, and no clearing an unresolved ticket merely because the user leaves Add.

**Acceptance rule:** pure/unit/Compose mock tests can qualify status wiring but do **not** establish end-to-end parity. Complete only after installed local and actual protected/disposable rTorrent user journeys prove the same experience. Record partial implementation honestly in [quality ledger](../QUALITY-LEDGER.md) and [spec coverage](../SPEC-COVERAGE.md); do not report the overall refactor as shipped merely because projection tests pass.

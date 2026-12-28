# Android release-candidate acceptance checklist

**Owner direction 2026-12-09 — one specification, one completion gate.** Every adopted Android product requirement, including C1, E1–E4, the 58 advanced IDs, specialist workflows and cross-cutting contracts, belongs to the same deliverable. Labels/dates are historical or work-package identifiers only. Rank work by safety, dependency, shared-owner leverage, available qualification resources and efficient delivery; use one deduplicated outcome denominator and one release gate. Preserve only expressly authorized deferrals and evidenced intrinsic capability limitations with truthful fallback. Candidate-specific feasibility conditions remain binding; unsupported protocols are not presumed supportable. See [DECISIONS](DECISIONS.md#d-one-specification-one-completion-gate-20261209-owner-binding).

**Forensic release gates (pending):** Resolve and qualify applicable #2025/#2026/#2027 identity, uncertainty/deletion and source-peer safety before release. Inspect actual signed/minified candidate and packaged native ABIs, compare measured size/runtime and retain device/real-client proof; QA minified smoke alone does not qualify release configuration. FE-17 is investigation, not proof of removable dependencies/ABIs. Preserve existing physical/privacy gates; atlas deferred.

**Purpose:** one stable **go/no-go gate**, not an alternative feature backlog. Use [WORK-QUEUE](WORK-QUEUE.md) to dispatch remaining work, [TECHNICAL-COMPLETENESS-LEDGER](TECHNICAL-COMPLETENESS-LEDGER.md) for implemented-versus-missing status, [SPEC-COVERAGE](SPEC-COVERAGE.md) for requirement-to-test obligations and [QUALITY-LEDGER](QUALITY-LEDGER.md) for immutable executed receipts. This checklist does not itself declare any test passed.

**Repository governance verification:** On the 2026-11-21 read, the public branch endpoint reported `main.protected=false` and an active ruleset exposed deletion/non-fast-forward restrictions, but no visible required-status rule. A fresh 2026-11-24 read on `1046dbb5` still reported `protected=false`. Classic branch-protection inspection returned HTTP 403, and the only listed GitHub environment was `github-pages`. This is an **unverified release governance gate**, tracked in [#10](https://github.com/gamesbyian/Chunks/issues/10), not permission to presume no other rules exist or to silently waive source-exact checks. An authorized administrator must verify configured effective rules, PR-only merges and required status contexts. Required checks must be always-emitted or otherwise explicitly resolved for docs-only/path-filtered PRs; do not require absent optional jobs.

## Making the test candidate

Only after the owner authorizes testing:

1. Freeze `main` and write down its full commit. No pull request may merge until testing ends, or the candidate is made again.
2. Run [Publish Chunks installable Android debug APK](../.github/workflows/publish-debug-apk.yml) on `main`. It refuses any other branch, runs the JVM tests, checks the version stamp and publishes `chunks-debug.apk`, `chunks-preview.apk` and `CHUNKS-BUILD-SHA256.txt` in a prerelease named after the commit. Use `chunks-preview.apk` for exploring on the owner's phone: it installs beside the normal app.
3. For upgrade and signing checks, run [Build signed Chunks release APK](../.github/workflows/release-apk.yml) on the same commit. It also publishes a prerelease, so it needs the owner's word too.
4. Compare the commit and SHA-256 with the receipt before each installation, and record both with every result.

Both workflows last ran successfully on 2026-11-16. Neither has run on the current source, so the first run is itself a check.

## Release identity

Capture in the final release receipt, before publishing:

- [ ] Exact frozen `main` commit SHA, Git tree SHA, release version/application ID, Gradle/Android plugin/JDK, native engine/libtorrent version, signed signing-certificate fingerprint and intended compatible Android API range.
- [ ] Build-produced APK bytes, SHA-256 and install-provenance; independently pull and hash the **actual installed** APK from the same exact candidate (or record a physical/device-specific gap). Never substitute a test APK, artifact ZIP or historical SHA.
- [ ] Main branch review/protection rules and applicable exact-source required checks are verified with authorized administrative access. No release based only on a PR head's green suite or on branch `protected` boolean.
- [ ] Current open PRs are integrated or explicitly excluded without unmerged release dependencies. Re-run applicable checks invalidated by integration. Freeze new features for the release candidate.

## Stop-ship correctness and safety

All apply regardless of cosmetic readiness:

- [ ] Add uses one reviewed source, selected Local or exact remote profile, destination, Start choice and one write. Duplicate/timeout/401/hidden/stale/out-of-order reads cannot cause blind retry, cross-client Add or invented success. Both stopped and started requests observed on real peers.
- [ ] Local engine passes stopped-magnet/payload verification, partial-file/foreign-content collision guards, interrupted process/resume, actual byte/piece rehash, and completed/download transitions without unsafe resume or indefinite check.
- [ ] All supported remote engines, including established rTorrent, Transmission, qBittorrent and Deluge plus qualified adopted candidates, pass supported read/write and exact-profile separation across authentications/daemon variants. Unsupported operations fail closed with visible reasons, not approximate emulation.
- [ ] Move/Copy transfers **jobs only**; data deletion and source retirement require separate explicit permission and independent exact-file coverage. Wrong-target, shared-file, denied-account, denied-path and lost-ACK controls assert **no destructive write**.
- [ ] Network/privacy/credential invariants: private trackers/magnet URLs and authenticators absent from CI/logs, default-online artwork behavior gated by user consent and persisted OFF, encrypted saved credentials, no background provider calls without authorization.
- [ ] Source-file Keep/Archive/Delete, remote folder browsing, default folder and verified-typed creation tested with grants, malformed and restricted providers; disabled unsafe ZIP/library writers remain disabled unless independently proven safe.

- [ ] Third-party assurance per [SECURITY](SECURITY.md#third-party-dependency-and-vendored-code-assurance): source- and artifact-bound inventory/SBOM (including embedded native components and optional workers), fresh advisory and upstream defect review, applicable corrections and tested mitigations, provenance/patch ledger and explicit residual risk dispositions. Confirmed reachable critical/high vulnerabilities, unresolved material applicability/provenance and unmitigated destructive/data-integrity defects hold release; no scanner-only acceptance.

## Required functional integration

- [ ] For the full approved Android release, every required [detailed product requirement](TECHNICAL-COMPLETENESS-REQUIREMENTS.md), including all 58 advanced IDs, C1, E1–E4, specialist and cross-cutting outcomes, has a source-linked disposition: accepted, proven intrinsically capability-limited with truthful fallback, or explicitly owner-deferred. No undisposed/partial/acceptance-pending required item is silently treated as complete. Any narrower daily-use preview is explicitly non-final; no separate product-completion scope.
- [ ] Local and each qualified remote client: Connect where applicable → Transfers → source-first Add file/magnet/HTTPS/Share/Open With → Place/Start choice → observed transfer → Details → file-priority/Finish in Order where supported → Stop/Start → session-only Remove and separate opt-in data removal.
- [ ] Exact-client scoped and All Transfers share row/details/colour/name semantics and preserve search, list position, navigation and saved sessions; offline/locked accounts never mutate silently.
- [ ] Smart Seeding priority, ratio, upload and tracker rules have tested effective outcomes, supported engine-specific actions and authoritative handling of disconnected/unknown/uncertain states.
- [ ] Smart Routing ordered rules and opt-in behavior are verified on different client types, including later metadata, disabled rules, unavailable targets and job-only Move scope; unsupported automation is explicitly limited, not silently claimed.
- [ ] Portable snapshots export/restore only known safe definitions; interrupted journal recovery and provider errors do not replay a possibly accepted Add. Mark remote/physical provider limits explicitly.
- [ ] Settings, artwork identity/manual overrides and cache maintain their correct global/per-client/per-job ownership, persistence and privacy boundaries after process death and source replacement.

- [ ] [Native engine controls](NATIVE-ENGINE-CAPABILITIES.md) (O214–O225 plus extended existing F outcomes): complete the exact packaged ABI/JNI inventory and qualify meaningful controls or evidence-backed intrinsic limitations. Verify independent download and seed limits, each supported unlimited/disabled setting, optional simultaneous total cap, completed-download transition into a full seed queue and actual native per-category admission. Full-queue Start tests select one, many, all and surplus, mixed Pause/Stop/Return/Remove/Remove & delete data, separate destructive consent, shared/target payload refusal, independent session and payload readback, all reviewed dispositions, no unselected changes, actual capacity, native order, persistence, policy/race/uncertainty/cancel negatives and accessible selection. Prove operating modes, discovery/trackers/web seeds, statistics, metadata/certificates, privacy and advanced settings by actual native/real-peer effect and no safety regression. No raw verification bypass, no wrapper-only support claim.

## Testing and experience tiers

- [ ] Affected JVM/Gradle checks, Android foundation, R8 minified smoke and native Add API29/API35 shards/verifier pass on the release source. Keep original red/flaky receipts and exact test counts; no empty or skipped acceptance.
- [ ] Real disposable peers/demons verify bytes and piece hashes, not only RPC ACK or a row flag. Protected Seedhost tests use approved scoped credentials and safe redacted receipts.
- [x] Job Move from Local to Transmission passes with the two on separate addresses. Done 2026-12-26 with Transmission 4.0.5 ([#3967](https://github.com/gamesbyian/Chunks/pull/3967)): `tools/interop/separate_transmission.sh <empty dir> <test command>` runs `LocalCrossClientInteropTest.transmission*` with Transmission in its own network namespace. On loopback the download half still times out, because Transmission never dials a 127.0.0.0/8 peer. The hosted run does not include this class. This is no phone or real-network result.
- [ ] Physical Android handset testing covers external .torrent via Files/Downloads/Drive, cold/warm/rotation/process death, navigation, unreadable/offline states, 320/412dp or representative screen widths, 200% font and TalkBack. Emulator != physical acceptance.
- [ ] FGS/Doze/VPN/wifi-to-cellular and API29/35 restore/storage permissions checked where relevant; distinguish unavailable OEM endurance observations as explicit release holds.
- [ ] Coordinated final approved Transfers/Add/Connections/Details/Options UI inspected from **actual installed captures** for correct hierarchy, artwork aspect ratio, 48dp-class targets, focus/IME/footer; a screenshot artifact alone is not visual approval.

## Distribution and exit decision

- [ ] Manual release-signing workflow succeeds with a persistent authorized key and pinned certificate; signature, package/version, artifact hash, repeatable provenance, changelog and immutable release assets verified.
- [ ] Critical failed/missing gates: **HOLD**, assign a concrete repro and source-exact owner. A capability-limited operation may be explicitly scoped out only if product contract allows a safe visible refusal, and owner accepts the release boundary.
- [ ] Publish one final release PR/issue receipt linked from the [evidence index](QUALITY-LEDGER.md), recording accepted, pending, blocked, deferred and physical-owner-acceptance items separately; do not replace evidence with this checklist's unchecked boxes.

## Subsequent owner-directed UX acceptance

- [ ] [Activity Strip](UX.md#owner-approved-activity-strip-2026-12-26): verify truthful artwork activity and terminal outcomes, idle collapse, concurrent status expansion, privacy and accessible non-obstructive layout. Implemented 2026-12-27 with JVM behavior and render tests; owner acceptance on a device is open. This is a pre-release acceptance item, not a new scoring denominator.
- [ ] [Everyday-use refinements](UX.md#everyday-use-refinements-owner-2026-12-27): continuity across app switching, removal and refresh, artwork picker, provisional artwork, compact Details and unified Collections. Implemented 2026-12-27 with JVM behavior and render tests; still to check on a device: real app switching and document-picker return, live provider results (including The Odyssey, 2026), and removal on live clients.
- [ ] [Live progress](UX.md#everyday-use-refinements-owner-2026-12-27) and [observed chunks](TRANSFER-PROGRESS-CHUNKS.md#owner-revision--2026-12-27-observed-variable-width-chunks): implemented 2026-12-28 with JVM behavior, cadence and render tests; still to check on a device: cadence and battery use with live clients, and the look of the bar and its [irregular outline](TRANSFER-PROGRESS-CHUNKS.md#owner-revision--2026-12-28-irregular-geometry) during a real download.
- [ ] [Add Transfer](UX.md#universal-add-source-first-single-screen-form-binding) refinement and [Transfer Details](UX.md#everyday-use-refinements-owner-2026-12-27) page and its parts, which unfold in place (seventh batch), implemented 2026-12-28 with JVM behavior and render tests; still to check on a device: opening files and links from other apps, the keyboard with the fixed Add button, and Details with live clients.
- [ ] [Transfer cards](UX.md#transfer-cards-2026-12-28) and [moulded buttons](design/ROOT-HEADERS-AND-CONTROL-GEOMETRY.md#moulded-buttons-owner-direction-2026-12-27): implemented 2026-12-28 with JVM behavior and render tests; still to check on a device: swiping, TalkBack actions, Back to the same place in a long list and the overall look.
- [ ] [Filter window and selection](UX.md#transfers-toolbar-filter-window-and-selection-2026-12-28), [colours, ratios and finish times](UX.md#colours-ratios-and-finish-times-2026-12-28) and [going back](UX.md#going-back-2026-12-28): implemented 2026-12-28 with JVM behavior and render tests; still to check on a device: the Back gesture from Connections and other screens opened from Options, TalkBack in the filter window, and chosen colours in both themes.
- [ ] [Connections](UX.md#connections-2026-12-28) as a client list with one settings page for each client: implemented 2026-12-28 with JVM behavior and render tests; still to check on a device: TalkBack order, the local network page on Android 17, and turning background checks on and off.
- [ ] [Opening files](UX.md#opening-files-2026-12-28) and [web folders](EXTERNAL-FILE-ACCESS.md#implemented-file-opening-and-web-folders-2026-12-28): implemented 2026-12-28 with JVM fixture and render tests; still to check on a device, with separate authorization: a completed MKV from a real seedbox opened in VLC, seeking to the middle and the end, "Always use" with real apps, and a film on this device played past ten minutes.
- [ ] [Saved passwords are used, never shown](SECURITY.md#connection-and-credentials): implemented 2026-12-28 with JVM tests on a loopback server; still to check on a device: a torrent opened after idle and after process death, an edited saved client, a refused login, and the Android confirmation before a recovery file, cancelled and without a screen lock.

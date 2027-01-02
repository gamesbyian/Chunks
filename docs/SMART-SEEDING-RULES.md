# Smart Seeding Rules and Seeding Groups

**Newcomer usability (2027-01-01):** [N3/NT03/NT04/NT07](NEWCOMER-USABILITY.md) requires first actual sharing and effective rule consequences explained in existing Add/Start review and Details, including upload during download, sharing after completion, ratio semantics and scoped stop. No beginner-specific rule, invented tracker requirement, automatic deletion or default change.

**Owner-authorized implementation convergence (2026-12-22):** Keep existing rule evaluation/precedence and enforcement owners; converge shared authorization/tick/observed/readback orchestration of RemotePolicyLoop and ProtocolPolicyLoop when completing actual applicable policy and pre-Start group parity. Preserve native capability differences and exact lease/uncertainty; no new parallel seeding scheduler. See the [existing-owner convergence map](ARCHITECTURE.md#converge-existing-product-owners-during-functional-completion-2026-12-22); this clarifies implementation of the same existing requirements, not new release scope.

**Forensic policy-runtime follow-through (FE-10; #415/#567):** Bind remote policy observation/execution to authenticated connection generation, not profile ID alone; re-evaluate on replacement/reconnect. Inactive/inapplicable policies must not trigger unnecessary rule-specific reads. Measure request counts before changing cadence; retain coherent arbitration of Smart Seeding and Finish in Order, independent readback, no repeated uncertain writes and real backend proof. Pending investigation, not evidence of a wrong-account write.

> **Authority:** binding feature-level product/interaction contract for ratio, duration and upload speed policy. [PRODUCT](PRODUCT.md) owns the user promise; [UX](UX.md) owns common screen behavior; [UNIFIED-ENVIRONMENTS](UNIFIED-ENVIRONMENTS.md) owns scope. This is a planned feature, not proof of implementation.

## Environment colour in rule scope presentation

The rule list/editor, Add match explanation, effective-policy preview and every **Applies to** summary MUST render each environment's visible name in its persistent, user-customizable nonblack/nonwhite Chunks palette colour, independently for every named environment in multi-scope sentences. Retain textual names, accessible contrast and clear capability/status labels even without colour. Environment colour follows stable profile identity, while rule applicability remains independently controlled by explicit environment IDs; the currently selected combined Transfers view never alters applicability. See [UNIFIED-ENVIRONMENTS](UNIFIED-ENVIRONMENTS.md).


## Intent and user model

A user can express ordinary intentions without learning rTorrent ratio group syntax: "All torrents from IPTorrents seed indefinitely; everything else seeds to ratio 1.00 and uploads at no more than 24 KiB/s." Settings are understandable, previewable and accessible at Add, as well as automatic intake and transfer details. A **Seeding Group** is a named Chunks policy preset plus optional matching rules, not a Collection (semantic organization), Place (filesystem location), tracker category or rTorrent-internal group. Groups never move or rename backing data.

Every configured environment (phone or named rTorrent profile) offers the same vocabulary and flow. Policy definitions can be reusable across environments, but assignment and execution are **per exact environment** with capability checks and independently scoped limits. A user may opt into sharing a template with several environments after preview, not silently.

## Policy semantics

- **Ratio goal** is uploaded bytes divided by downloaded bytes using explicitly identified engine counters. Choose never stop due to ratio, stop once ratio reaches N (e.g., 1.00), or inherit an environment default. Show current ratio and attribution. Counter resets, imported partially completed data, differing engines, zero denominators and unknown historical upload must not masquerade as verified ratio compliance.
- **Seeding duration** is independent: unlimited, at least/at most an explicit duration, or until a date where supported. Define start as completed/download-to-seed transition and preserve timestamp provenance across restarts when available.
- **Upload speed limit** is independent: unlimited or a maximum expressed in readable KiB/s or MiB/s, with optional advanced units. A speed cap NEVER means stop at a ratio. Clarify whether 24 kbps (kilobits/s, ~3 kB/s) or 24 kB/s (~192 kbps) is intended; present units explicitly. Do not automatically reinterpret or silently round.
- **Conditions combine visibly:** "stop when any condition is met", "stop only when all conditions are met", or "seed for at least X, then stop at ratio Y" with accessible natural-language preview. Duration/ratio combinations may be logically impossible or unachievable; warn and keep a predictable fallback. Never equate completed download with stop-sharing permission.
- **What stop means:** stop or pause seeding job only, without removing the job or deleting files. Distinguish end-of-sharing stop from queue/scheduler pauses, tracker errors and disconnected remote clients. Don't promise upload traffic if no peers request pieces.
- **Rate limit granularity:** transfer-level and genuine engine-supported shared-group budget must be distinct; "24 KiB/s per transfer" differs from "24 KiB/s total across group". Don't implement a shared group cap as independent per-torrent caps without explaining the difference.
- **Defaults and overrides:** an environment's default seeding group applies in absence of a matching rule. A transfer can have one effective seeding policy, derived from deterministic matching or explicit override. Individual settings can override group fields only with clear inherited/custom indications. Manual overrides survive later tracker updates and background rescans unless the user expressly chooses to resume automation.
- **Safe defaults:** do not delete files or auto-remove jobs on ratio attainment; no silent policy changes on existing transfers. Consider private tracker rules and minimum seed times: clearly warn where a selected policy might conflict with tracker obligations, but never infer or promise satisfaction of site requirements.

## Effective-policy inspection and conflict reasoning (MF31)

The separate [effective-policy explanation contract](EFFECTIVE-POLICY-EXPLANATIONS.md) adds deterministic, **read-only** precedence traces, explicit conflicts, per-field effective sources and scope-aware impact preview. It **does not change** this document's winning-rule ordering or auto-intake fallbacks. Group budgets, global caps and external tracker expectations remain separate from per-transfer resolved policy. A preview cannot establish engine enforcement; only exact-environment readback can satisfy an optional [Task policy milestone](TASK-OUTCOMES-AND-CONTINUITY.md).

## Matching and rule engine

- Rules support tracker hostname/domain and optional verified announce URL patterns, source/import channel, private metadata flag, tags selected by the user, and environment/profile; expert matching can grow later. Tracker identity is established from parsed tracker metadata and normalized hosts, never guessed from torrent name. Avoid generic substring matching (e.g., deceptive hosts containing a known brand). Support multiple trackers and magnet tracker updates; show every matched criterion and reason.
- A user can name a rule "IPTorrents" while configuring its **exact match conditions**; do not presume that a human label alone authenticates tracker identity. Do not expose full private announce URLs, passkeys, credentials, or infohashes in logs, analytics, summaries or diagnostics.
- Ordering: explicit per-transfer manual override > highest-priority matching rule > per-environment default. Tied priority is settled deterministically by saved rule order, with conflicting rules flagged and previewed. Catch-all default always exists. Matching is local/offline and never requires a tracker API, account, scraping, or third-party discovery.
- User may choose **assign suggested group**, **automatically apply verified matches**, or **always ask** in interactive Add; bulk imports can select automatic assignment separately. Unknown identity is "pending evaluation": use a safe, disclosed fallback and re-evaluate after metadata changes; don't secretly switch indefinite seeding to ratio-limited behavior for an already active transfer. Provide a rule-match preview, evaluation history and "Why this group?".
- Re-evaluation policy is configurable (add only, until complete, ongoing), but manual overrides are sticky. Any subsequent automatic change that reduces an active sharing commitment must be disclosed according to user consent and policy; no silent rule-based mass stop.
- Matching precedence must avoid treating public trackers incidentally embedded in a private torrent as authoritative origin; ambiguity gets a review-required result when safe automated classification is impossible.

## Add and intake: equal prominence

On every Add flow (magnet, .torrent open/share, clipboard, file picker, create/share wizard, Android resolver, cross-engine Copy/Move Transfer), show **Destination environment**, **Save to**, **Sharing: Automatic / [resolved group] · Change**, and **Start after Add** as compact, readable, readily available summaries in the primary review area. **The user is not required to choose or understand a group.** Resolve the existing environment default or automatically matched group where the rules, metadata, permissions and enforcement support it; show the actual effective duration/ratio/upload consequences in ordinary language without requiring an editor visit. **Auto-detect**, manual group selection and **Customize this transfer** remain immediately accessible beside the summary; full technical limits are one additional step away. If matching is pending, say what is provisional and which safe policy applies until verified metadata arrives. If enforcement cannot be assured and the policy matters to consent, retain a stopped/held job and show an actionable explanation; never silently replace a skipped choice with an unlimited or incorrect commitment. Later changes are available from the transfer itself, including the difference between changing one transfer and changing future defaults. No forced group-creation wizard and no hidden later obligation to revisit the Add form. The shared [intelligent default and nondecision UX](UX.md#visible-options-automatic-defaults-and-nondecision-continuity-binding-owner-direction-2026-10-30) governs this presentation.

Magnets often lack complete metadata: label matching "checking trackers" or "needs metadata"; preserve explicit Add intent, only activate verified/safe policy, and revisit matching when data arrives. Applying a policy should be staged before auto-start when supported: exact environment/hash assignment, resolved destination and capability validation, successful add readback, policy verification, then start. If guaranteed pre-start enforcement is unavailable, hold stopped and offer a clear retry/explicit continue-without-policy choice. Unknown command results require read-only reconciliation, never blind retries.

## Unattended and automatic intake

Provide an **Apply Smart Seeding Rules to automatically added transfers** opt-in, independent from **auto-add** and **auto-start** toggles. Explicitly explain that Chunks must be able to evaluate and enforce policy for unattended operation. For each auto-add source, record actual environment, source, matched rule or fallback, effective limits, verification state and decision to start/hold. When matching is pending or policy cannot be enforced, use a user-selected safe fallback: hold stopped and notify (recommended), or start with an explicitly accepted documented fallback; never silently start an unlimited seed because the intended cap failed. Allow dry-run on sample torrents and a "test rules" preview before enabling unattended automation.

Changes to rules default to future transfers only. An explicit "Apply to existing transfers" batch action must show matching jobs, environments, old/new effective policies, possible seeding interruptions and per-profile capabilities before consent. Provide Undo/reversal where engine state allows, recording partial/uncertain results truthfully.

## Legacy server assignment safety on exact-account upgrade (2026-10-31)

A saved seeding rule predating exact authenticated rTorrent principal identities may contain the old trimmed-account environment ID. For example, legacy authentication name `" alice "` hashes to the same old ID as today's distinct exact name `"alice"`. A matching hex ID is **not** authorization to migrate a rule, inherited default, or `includeFutureEnvironments` wildcard to a different server principal.

Until each affected mapping is explicitly reviewed by the user, the decoder must quarantine **all** unmarked legacy non-phone bindings, even when their IDs appear to match the roster; disable legacy future-environment wildcard applicability; keep explicit phone memberships and phone defaults active; and retain the old remote rule IDs, known-environment memberships, future flags and per-server default policy values in an inactive, bounded archive. Normal edits must never silently discard that archive or use it for local/remote execution. The user can choose exact current servers again using the existing rule editor; old identity strings are historical evidence only. Display a friendly, accessible notice without suggesting that a server-side rule is already enforced.

New writes carry an explicit exact-principal identity-scheme marker. Unknown schemes and corrupt records remain unreadable and may only be replaced with informed user consent. Migrations must be idempotent, survive process restart, avoid tracker/passkey exposure, and prove a whitespace-principal hash collision in a regression test. Quarantine is a protective interim implementation, **not** a finished rule-by-rule migration/rebind wizard or evidence of live rTorrent seeding-rule enforcement. #810 owns account acceptance, and #568 native writer safety remains independent.

## Rule names and explicit environment scope

- Each new rule receives an **automatically generated, human-friendly, editable name**, derived from its intent, such as "IPTorrents · Seed forever", "Other trackers · Ratio 1.00", or "Low-speed sharing · 24 KiB/s". The name is a presentation convenience, **never** a condition used to match torrents. Show a live suggested name while authoring, allow a one-tap rename, and let users keep or restore the generated suggestion. Once manually edited, later rule-condition changes must not silently overwrite the custom name. Duplicate names are permitted if identifiable via scope and details; warn if ambiguity would be confusing. Avoid including tracker passkeys, full private announce URLs, secrets or sensitive paths in generated names. If detection is uncertain, use neutral, accurate wording instead of inventing a tracker identity.
- Every rule list row, editor, preview and confirmation shows **Applies to** with named environments: **On phone**, each individually named rTorrent profile, and an explicit **All selected environments** summary when multiple are chosen. An accessible multi-select lets users choose one, several, or all configured environments, with a clear default at creation. Never let a rule silently affect every profile just because it is stored at the application level. Show the selected scope even for a single enabled environment where future profile additions could change expectations.
- "All current environments" and "All current and future environments" are different choices. New remote profiles must not inherit potentially disruptive rules unless the user expressly opts into future-environment inclusion. Disabling a profile preserves its selected membership without remotely mutating it, and the editor identifies it as unavailable/disabled. Deleting a profile asks whether to remove its orphaned rule membership while retaining rules used elsewhere.
- The group/rule editor shows a read-only **effective policy per selected environment** preview, including which engine features are verified, unsupported, pending, inherited or overridden. Selection changes never instantly mutate live transfers; **Save rule** updates its future-add definition, while **Apply to existing transfers** is a separate scoped, reviewed operation. A shared rule may therefore be applicable in one environment but not enforceable in another; show that distinction and provide per-environment exclusions instead of silently claiming parity.
- Persist a stable rule ID independent of the editable display name. Environment membership is keyed by immutable environment/profile IDs, never by user-editable profile names. Renaming a rule or server never changes rule precedence, past assignment, matching or existing transfer identity.
- In Add, display the effective rule and group only for the currently selected destination environment, recomputing the matching preview if the user changes environment. If the manually selected rule does not apply to the newly selected environment, visibly request a compatible selection or auto-detection rather than carrying forward an invalid policy.

**Policy boundary:** Seeding-group ratio, duration and upload cap meaning/precedence belong to this contract. Optional **download** scheduling, network/battery prerequisites, queue slots, stall/watchdog behavior, quotas and source retrieval belong to [INTAKE-QUEUE-AND-POLICIES](INTAKE-QUEUE-AND-POLICIES.md). The shared Add review combines both summaries for the exact selected environment without silently applying either to unrelated profiles.

## Transfer details and control surfaces

Show a compact group name and effective stop/rate summary in transfer details with "Why this rule?", quick override, reassign, pause, and detailed metrics. Transfer lists can filter by seeding group, source tracker, ratio goal, paused-by-rule status and compliance/enforcement state. Batch assignment follows exact-hash and environment scope safety. Settings use a single visual rule builder (When / Then / Exceptions) with examples, a natural-language summary and a nontechnical mode; experts may inspect full criteria and order.

UI distinguishes rule **selected**, **applied to Chunks**, **acknowledged by engine**, **verified active** and **unsupported/offline/uncertain**. Never claim a stopped transfer is still actively seeding, or that a rule is enforced merely because it was saved.

## Local activation epoch integrity

The Local controller's first-enabled timestamp is an immutable eligibility
boundary: transfers predating activation are not retroactively managed. If
the persisted epoch is unreadable, has a wrong storage type or is otherwise
invalid, automatic rule enforcement **must fail closed before enumerating
transfers or sending an engine command**. Preserve the original stored value
for explicit recovery; do not invent a fresh activation timestamp and risk
changing policy for existing transfers. An absent epoch may be committed only
once, before the first eligible controller poll. A failed commit never grants
authority to enforce rules. This boundary is independent of the per-transfer
automatic Stop write-ahead journal.

## At-most-once automatic stop and recovery

The Android Local controller persists a stop-attempt marker **before** issuing any automatic Pause. A successful engine confirmation is recorded separately as `stoppedByRule`; an attempted-but-unconfirmed Pause remains explicitly uncertain, not a verified stopped state. On foreground-service restart, Activity recreation or a lost engine acknowledgment, a retained marker blocks a second automatic Pause for that exact local transfer. An intentional manual resume is not overridden by another rule tick. An automatically retryable stop after uncertainty would be dangerous because the first Pause may already have occurred.

If the write-ahead preference commit fails, Chunks must not send Pause. If the engine call fails, throws, loses its response or the confirmed result cannot be persisted, Chunks preserves the attempted marker and does not retry in the background. The user may inspect the transfer and use ordinary explicit Stop/Start operations; no automatically re-armed controller is authorized by a later inventory observation. Old assignments without the new field preserve their prior confirmed-stop semantics. An occupied but unreadable assignment is quarantined from automatic enforcement, not mistaken for a new job. No tracker URLs, private passkeys or credentials enter the stop journal.

The same journal now also protects rTorrent accounts through `RTorrentSeedingPort` (see **Remote rTorrent enforcement** below). It does not promise background enforcement after Android terminates the service, or prove that every engine has matching stopped-state semantics.

**Local identity and activation.** Use the native added time in milliseconds, as supplied by the pinned binding. Local assignments retain the existing v1 key, use the full SHA-256 for pure v2 and encode both digests together for hybrid jobs. A legacy record under the same short locator blocks automatic changes for the BEP 52 owner, including when the old record is damaged or contains an uncertain Pause. Preserve it for reconciliation. Never copy the old policy or retry the Pause. Details, dry run and enforcement use the same verified owner. A pending or unbound row cannot authorize policy changes. Recheck the registration token, Place and identity for counters, upload limits and Pause.

**Local read-fault isolation, merged #1828 (2026-11-17):** A failed per-torrent upload-limit read (including `null` from the native adapter) never authorizes a cap write; a bad counter read never triggers an unverified automatic Pause; either failure is confined to that exact transfer so healthy jobs continue. A transient read-failure note must not overwrite an earlier uncertain Pause warning. Similarly, a failed cap setter or unsupported cap size must preserve any existing safety warning instead of overwriting the durable uncertain-Pause explanation; this does not prevent a cap error from being recorded when no earlier warning exists. For native inventory, snapshot handle pairs under the synchronized map lock and then read each handle independently under the engine lock; one invalid handle must not make the whole fact inventory appear empty. This is JVM fault-injection plus source-exact Android/lifecycle/real-engine compatibility evidence, **not** a claim of an induced invalid-handle fault on the owner's Pixel.

## rTorrent read-only seeding evidence (engineering prerequisite, 2026-11-17)

`RTorrentRemote.readSeedingEvidence(hash)` acquires the exact v1 hash before
and after reading the server's cumulative uploaded/downloaded byte counters,
completed/active flags, optional completion timestamp and named throttle.
The returned evidence also carries the exact configured endpoint and
opaque principal from the source client. Identical infohashes on two
remote accounts are distinct observations; never merge their counters
across scopes. This field by itself does not prove authentication or grant
mutation authority. The scope remains redacted from object rendering.
Unsupported optional getters remain unknown; authentication, transport, and
operational faults abort instead of silently substituting zero. No server
mutation, background polling, assigned rule, or automatic Stop occurs as a
consequence of this read.

This is **not remote Smart Seeding enforcement**. Cumulative counters may
have imported/reset history; a zero denominator does not establish ratio.
`d.timestamp.finished` records completion, not accumulated active seeding
duration. A named rTorrent throttle may be shared by several torrents and
cannot be described as a verified per-transfer cap. A future adapter must
prove exact authenticated account, verified semantics of the ratio and
rate-limit controls, capability-specific postconditions, persistent
uncertainty handling, and consent before starting or stopping a remote job.
Until then remote rules are saved/previewed only, never represented as
active server enforcement.

### Protected Seedhost getter compatibility probe (candidate, 2026-11-17)

The manual main-only `seedhost-readonly-probe.yml` workflow now has an
optional **Inspect seeding capabilities** control, separately from its
existing inventory-fixture export. The two modes are mutually exclusive so
the redacted probe cannot inadvertently produce an inventory artifact.

The capability probe is restricted to the exact primary authorized
`/rutorrent/plugins/httprpc/action.php` account and requires an HTTP
Basic/Digest challenge, HTTPS without redirects and a positive authenticated
read. Only a bounded, current `main` view of v1 hashes is sampled; an
exact hash is checked again before and after six strictly allowlisted
read-only getter calls: cumulative upload/download, complete/active, finished
timestamp, and throttle name. Values are validated in memory and **never
printed, persisted or uploaded**. The run log contains only
`supported`/`unsupported` capability classifications, with no infohash,
transfer name, host filesystem path, tracker/passkey, throttle name, counter
value or credentials. An empty view supplies no evidence; unexpected
faults, changed hashes, authentication failure, invalid values and unexpected
XML/redirect responses fail closed. A method-not-found result is an
**unsupported** getter, not proof of unlimited or zero.

The PR's offline tests exercise the serializer, read-only method allowlist,
XML parser, false capability classification, identity drift and redacted
output before this opt-in can be promoted to `main`. Once merged, a human
must dispatch the protected workflow with the capability checkbox checked
to obtain **actual primary-account getter evidence**. Successful offline
tests and an available workflow do not establish that the live account
supports any getter; an actual authenticated run is a separate tier. The
probe carries **no Stop, Start, throttle setter or automatic policy
enforcement authority**. It does not prove per-transfer upload limits,
independent seeding duration or the behavior of numbered ruTorrent profiles.

## Remote rTorrent enforcement (opt-in, while connected; 2026-11-19)

**Live getter evidence.** The protected probe ran on trusted `main` `9ffc532` (run 44481003865) against the exact primary account. It reported `d.up.total`, `d.down.total`, `d.complete`, `d.is_active`, `d.timestamp.finished` and `d.throttle_name` as all **supported**, with `policy_mutations=disabled` and `independent_per_torrent_cap=unproven`. Numbered instances were not probed.

**Execution.** `seeding/RemoteSeeding.kt` runs the same `SeedingController`, rules, snapshots and write-ahead Stop journal as Local. The account is a `SeedingController.EnginePort`; there is no second engine.
- **Opt-in:** per exact server (`remote:` + endpoint/principal ID), switched by **Apply while Chunks is open** in the server's Defaults entry. It is off by default; when off, nothing is read.
- **When it runs:** only while that exact server is connected in the app. The tick runs every 30 s, under the same `RemoteMutationReadbackGate` as every other server change. A tick that sent a Stop is followed by a fresh read before any other write.
- **What it manages:** the activation tick records every current main-view transfer as pre-existing, and those are never managed. Only transfers first seen after it are snapshotted.
- **Per-account journal:** one assignment store per exact account. The preference file name is a digest; no endpoint or user is stored in names.

**Capability limits, enforced in code:**
- **Ratio:** from rTorrent's own `d.up.total` / `d.down.total`. A zero denominator cannot be judged.
- **No seed time:** rTorrent has no accumulated seeding-time counter (`d.timestamp.finished` is completion). Minimum and maximum seed times are therefore **cannot judge**, never a Stop. With `ANY`, a ratio that is met still stops; with `ALL`, it never does.
- **No per-transfer upload cap:** rTorrent has only shared throttle groups. A rule's cap is reported as not applied, never emulated.
- **Private transfers:** their tracker URLs (passkeys) are never read, so only the server default can apply to them.
- **Stop:** the existing exact-hash `setStarted(false)` with verified readback. An unconfirmed Stop is never retried, and a later manual Start is respected.

**Evidence:**
- JVM: `RemoteSeedingControllerTest` (6), the switch test in `SeedingRulesScreenTest`, and all existing seeding suites.
- Real rTorrent 0.9.8, loopback, `RemoteSeedingInteropTest` (2 of 2 local runs): rTorrent downloads every piece from a Local seeder, with ratio 0 and no stop. A fresh Local leech pulls them back. rTorrent's own counters pass 0.5, and the controller sends exactly one verified Stop. A manual Start is never re-stopped.

### Protected live Seedhost Stop gate (2026-11-19)

`seedhost-remote-seeding-stop-once.yml` is manual and main-only. It requires the explicit `apply_seeding_stop` input, runs on the first attempt only, and is owner-authorized (2026-11-14) for Stop/Start of existing transfers. It runs `SeedhostRemoteSeedingStopOnceTest` against the **exact primary** endpoint:

1. A read-only selection finds one started, complete transfer whose own server ratio is at least 1.0, choosing the lowest hash.
2. The production `RTorrentSeedingPort` and `SeedingController` run behind a wrapper that exposes **only that hash**, so no other transfer is evaluated or touched.
3. They send one rule Stop, verified by exact-hash readback.
4. A second tick must send nothing.
5. One restoring Start, with readback, returns the transfer to its original state.

Logs carry only redacted outcomes. A local loopback rehearsal used a real rTorrent job with an actual 1.0 ratio. It showed a verified Stop and no second Stop, and a restored Start confirmed independently as `d.state=1 d.is_active=1`. **Live result** (trusted `main` `3131d51`, run 44496130679, first attempt):
```
tests=1 skipped=0 failed=0
started_complete=44 eligible=true
stop=verified reason_ratio=true
second_tick=no_write
restore=verified
```
One existing primary-account transfer was stopped once by the production rule path from its own server ratio, then restored to started.

### Transmission, qBittorrent and Deluge (same controller, 2026-11-19)

**Port.** `ProtocolSeedingPort` reads each client's own counters through the optional read-only `TorrentClient.seedingFacts(hash)`:
- **Transmission:** `uploadedEver`, `downloadedEver`, `secondsSeeding`, `isPrivate`.
- **qBittorrent:** `uploaded`, `downloaded`, `seeding_time`, and `private` (else `torrents/properties` `is_private`).
- **Deluge:** `total_uploaded`, `all_time_download`, `seeding_time`, `private`.

**Behavior:**
- **Trackers:** tracker URLs are read only for a transfer the client reports as public. A transfer that is private, or whose privacy is unknown, gets only the default.
- **Stop:** the shared verified `ClientOperations.setStarted(false)`.
- **Upload caps (2026-11-19, #1903):** each client's own per-transfer limit — qBittorrent `torrents/setUploadLimit` (bytes), Transmission `torrent-set uploadLimit`+`uploadLimited` (its session speed unit), Deluge `core.set_torrent_options max_upload_speed` (KiB). Read first, written once only when different, confirmed by an independent read; a cap the client cannot store exactly is reported as not applied and never rounded. Proved on real daemons (`ProtocolUploadCapInteropTest`); no live Seedhost protocol cap check yet.
- **Opt-in:** the same per-profile switch (`remote:` + the exact client identity).
- **When it runs:** in each profile's existing 30 s loop, alongside its Finish in Order steps.

**Real-daemon evidence**, loopback rig, `ProtocolSeedingInteropTest`. These are plain JUnit tests, because the desktop libtorrent JNI library must not load in a Robolectric sandbox:
- **Deluge 2.1.2:** its own `seeding_time` for an idle seed passed 8 s, then exactly one verified Stop. A manual Start was respected.
- **qBittorrent 4.6.3:** real pieces both ways, then its own `uploaded`/`downloaded` passed a ratio of 0.5 and exactly one verified Stop followed. A manual Start was respected.
- **Transmission:** behavior depends on the version.
  - **4.0.5 (local rig):** `secondsSeeding` stayed **0** for an idle seed verified at Add, so the time rule never fabricated a Stop.
  - **4.1.1 (CI):** the counter advanced, and the rule stopped the job once its own counter passed the limit.
  - The test asserts the shared invariant: a Stop happens only once the client's own counter passes the limit.
  - qBittorrent's `seeding_time` also stalled (at 2 s) while idle.
  - Loopback Transmission peering is a known rig limit, so a Transmission ratio Stop is unproved.

**Product consequence:** on these clients, seeding time may count only while a transfer is active. A time limit can then stop later than wall-clock time, never earlier.

The gate and persistence are covered by `RemoteSeedingTickTest` (Robolectric, fake client).

**Not established:**
- a live Seedhost Stop (no protected mutation was dispatched);
- numbered instances;
- background enforcement while Chunks is closed;
- an installed-UI switch journey;
- a Transmission ratio Stop;
- native per-client upload caps.

### aria2 foreground upload limits

Under Review defaults, enable upload limits separately for the verified aria2 profile. Each activation and each new daemon process excludes the initial inventory. Later transfers use the first matching rule on reported tracker hosts. Assignments bind the hash and GID. An incomplete inventory or pending metadata lookup holds the poll. For a resolved magnet, both the completed metadata parent and the payload must name each other and the same hash. The rule applies only to the payload. Enable this expanded scope again even if ordinary transfers were already opted in. A rule needing an unavailable privacy flag waits.

Chunks can set one positive per-job upload cap per poll. A verified cap can be enforced again after manual changes. An uncertain attempt must first reconcile through exact readback. Turning enforcement off leaves limits in place. This grant excludes global limits, automatic Stop, deletion and retroactive application.

## Runtime and capabilities

- Local libtorrent4j and remote rTorrent must share a policy/rule domain model, UI, serialization and matching semantics; adapters independently negotiate supported per-torrent speed, ratio/scheduler behavior, persistence and readback.
- Never assume rTorrent supports arbitrary native ratio groups, inherited settings, remote scripts, writable user configuration or per-torrent policy persistence. Where native engine supports enforcement, prefer verified native state. Chunks-managed enforcement requires an explicitly disclosed always-running/periodically connected controller; no promise that a phone app can enforce remote stopping when offline or killed.
- If per-torrent upload caps or seeding duration cannot be applied, don't claim equivalent group caps or an enforceable stop. Explain unsupported properties in Add before auto-start. Existing server rules may already act: detect where feasible, avoid overwriting without consent, and show unresolved interaction/precedence.
- Policy data must be saved as Chunks-only metadata keyed by stable environment identity and verified torrent infohash, with resilient migration/schema versions. Tracker passkeys never enter nonsecret policy serialization. No external service, central account or remote companion required for basic local rule matching.
- When copying a transfer job between engines, display the target's default or proposed inherited policy, apply only on target after review, and never assume the source's group or counters represent equivalent progress. Moving a job leaves source data intact under the separate job-handoff contract.

## Acceptance criteria

1. Set up "IPTorrents: unlimited seeding" and "Everything else: stop at 1.00, upload max 24 KiB/s", with explicit differentiation between kbit/s and KiB/s; verify expected match and precedence on fixture metadata.
2. All interactive Add routes prominently show destination, directory, seeding group, and start-on-add with no unnecessary advanced-settings navigation.
3. Trackerless, partial and multi-tracker magnets show pending/ambiguous states; no invented provenance or leaked passkeys.
4. Auto-add/auto-start with opt-in rules applies only verified supported policy, otherwise follows configured stop/notify or explicit fallback.
5. local-only, remote-only, and dual-mode with two named servers use identical UX but independently enforce and identify scope; disconnect does not imply remote enforcement continues.
6. Per-transfer caps and aggregate caps are not confused; ratio stop, time stop, rule-driven stop, and global/manual pause show separate reasons.
7. Changes to saved rules do not retroactively stop old jobs without an explicit reviewed batch operation; manual overrides survive rematching.
8. Unit, property, lifecycle, controller-offline, duplicate/uncertain-command, policy collision, persistence/process-death, accessibility and 200% type tests; test on approved public torrent fixtures only.
9. Rules are clearly selectable per one, several or all named environments; adding a new profile does not unexpectedly include it; disabled/offline scope and capability differences are explicit. Generated descriptive names are editable and stable, with a separate immutable rule identity and no secret leakage.
10. Native engine and Seedhost remote capabilities are reported from evidence, not from aspirational UI. Maintain SPEC-COVERAGE and QUALITY-LEDGER separately when implementation/test evidence exists.

## Implementation note: domain model (2026-10-29)

`app/src/main/java/io/github/gamesbyian/chunks/seeding/SeedingRules.kt` holds the shared, offline rule domain:
- `RateLimit.parse` with exact units, showing bits beside bytes;
- `SeedingPolicy`, with independent ratio, duration and cap, ANY/ALL combination, contradiction warnings, and a plain-language description that says stopping never removes or deletes;
- `TrackerHosts`, matching whole labels and never keeping credentials or paths;
- `SeedingRule`, with a stable ID, generated names that follow conditions until the user renames, and explicit environment membership where future environments are opt-in;
- `SeedingRuleEngine.resolve`.

Evidence: JVM tests, including acceptance case 1. `SeedingRuleStore` persists rules and per-environment defaults as versioned Chunks-only JSON with domains and numbers only: no tracker URLs, passkeys or infohashes. A URL-shaped domain, duplicate ID, unknown version or corruption never loads, and an unreadable record is reported and never silently overwritten (Robolectric tests). Not yet: Add/detail UI, or local/remote enforcement adapters with readback.

## Implementation note: rule editor (2026-10-29)

**Seeding rules…** opens from the Server tab and the local device screen. It shows ordered rules, each with its exact **Applies to** environments, and a default per environment. The editor provides:
- tracker domains, rejecting anything URL-shaped;
- an any/private/public filter;
- independent ratio, maximum days, minimum hours and an upload limit with live exact-unit feedback, plus ANY/ALL when both stop conditions are set;
- explicit environment checkboxes (phone, each saved server, the connected server) and a separate "Also apply to servers added later";
- an editable generated name with "Use suggested name".

Environment IDs are `local` and `remote:` plus the saved-profile ID, so renaming a server never changes rule scope. The editor's banner, **What these rules do today**, states exactly what is applied (since the local device controller below: phone transfers added from now on; servers not yet). Evidence: Compose tests (create, scope, persistence, refused URL and ambiguous unit, delete confirmation) and renders. Not yet: remote adapters and TalkBack/handset review.

## Implementation note: phone enforcement primitives (2026-10-29)

`SeedingEnforcement.decide` turns a policy plus engine counters into **keep**, **stop (pause only)** or **cannot judge**:
- with nothing downloaded on this engine (for example a seeded copy) a ratio goal is never met by itself;
- the minimum seed time comes first, and ANY/ALL combine as written.

The local engine gains `setUploadLimit` with exact readback (null removes the cap) and `seedingObservation` (all-time counters and seeding time from one snapshot).

Evidence: JVM decision tests, plus a desktop-libtorrent loopback swarm showing cap readback and real counters. The original seeder reports zero downloaded bytes, so its ratio goal correctly cannot be judged. Not yet: remote adapters.

## Implementation note: phone controller (2026-10-29)

`SeedingController` runs from the local device engine's foreground-service poll (`LocalSeeding.tick`):
- A transfer gets a frozen policy **snapshot** the first time it is seen after the controller's first run (the stored epoch). Transfers that existed earlier are marked unmanaged for good, and later rule edits never rewrite a snapshot. This is the contract's "future transfers only" default.
- Magnets wait until metadata gives tracker identity and the private flag.
- The upload cap is applied only with exact readback.
- A reached stop condition **pauses once**, after the engine confirms; a later manual resume is respected. Unconfirmed results are noted, never retried blindly.
- Snapshots hold policy numbers and reasons only, never tracker URLs. Unreadable rules mean no change.

Evidence: JVM controller tests with fakes, plus a desktop-libtorrent loopback test. In that test a downloaded transfer matched a rule by its tracker host, got a verified 24 KiB/s cap, and was really paused after a one-second time limit, never removed.

Not yet: remote rTorrent enforcement, the reviewed "apply to existing transfers" batch, and handset/Doze evidence. Enforcement runs only while the foreground service polls.

## Implementation note: local Add-review preview (2026-10-29)

The local Add review shows a **Seeding** line for a `.torrent`: the rule (or this device's default) the controller will snapshot, in plain words, with the first match reason and any flagged conflicts. It is computed offline from the file's tracker hosts and private flag, using saved phone-scoped rules only. Magnet links have no preview; the controller resolves them once metadata arrives. The preview never changes a transfer; the controller still decides on first sight after Add.

Each local transfer card then shows the stored snapshot, read-only: the policy and its source, whether the rule paused it (and that starting it again is respected), any unconfirmed-action note, and **Why this rule?** with the stored match reasons. Transfers that were there before the controller's first run say they are not managed by rules.

Evidence: JVM tests for the preview helper, metainfo tracker/private parsing and the card summary (Compose). Not yet: the remote Add preview, a manual rule override in Add, listing considered-but-unmatched rules in an explanation, and TalkBack/handset review. Observed versus proposed values, conflict previews, current-transfer dry runs, Apply to existing and the other MF31 acceptance items are implemented; see [effective-policy explanations](EFFECTIVE-POLICY-EXPLANATIONS.md#implementation-status-2026-12-03).

**Remote tracker identity for private torrents (decided 2026-12-03, [D-REMOTE-PRIVATE-TRACKER-HOSTS-20261203](DECISIONS.md)).** Tracker-domain rules match private torrents on every client, as they already did on This device. For a transfer the client reports as private, Smart Seeding's read gets its enabled trackers and reduces each announce URL to its host inside that read: `RTorrentRemote.readPrivateTrackerHosts`, and `privateTrackerHosts` in each protocol client's `seedingFacts`. A URL with user info is dropped, and the path, query and passkey are never kept, logged or shown. Privacy is re-read afterwards, and the hosts are discarded unless the transfer is still private. Only the host can appear in a stored match reason, exactly as for local transfers. Copy Transfer and magnet export still use `readPublicTrackers`, which reads nothing for a private transfer. rTorrent also has no per-transfer upload cap (only shared throttle groups that are server-wide configuration), so a remote rule's cap must be reported as not applied rather than emulated.


Periodic connected-client rules require the current authenticated connection, foreground lifecycle and account privacy access. If that authority changes during a tick, the old tick cannot send another mutation. An interrupted Stop retains its existing durable attempt marker. A typed client with both policy types active shares one inventory observation. A Smart Seeding write ends that observation's use for Finish in Order.


On Transmission, qBittorrent and Deluge, Smart Seeding and Finish in Order share the same account-and-transfer command lease as Details. An in-flight or unresolved Details command defers automatic enforcement for that transfer. The same infohash on another account has its own lease. A deferred Stop is not recorded as attempted. Disabling Smart Seeding also revokes future dispatch from a tick already in progress.

A saved policy with no upload cap and no possible automatic Stop needs no per-transfer counter read after assignment. This includes keep-seeding rules and transfers with a confirmed or unresolved automatic Stop. The saved assignment and any pending Stop marker stay in place. Upload cap enforcement still requires independent readback.

Finish in Order may discover a legacy policy when the exact Local engine or current authenticated remote account observes the corresponding hash. Discovery adds owner metadata in one preference transaction per observed roster and keeps the original policy and journal bytes, including stopped jobs. Undiscovered legacy entries remain eligible for conservative discovery.

A remote account starts enforcement after its current authenticated connection observes the activation roster. Chunks saves the activation marker and protective assignments in one transaction. Failed or retired observations leave activation pending. On upgrade, the first successful roster protects previously unassigned existing jobs. Existing assignments, activation timestamps and unresolved Stop journals stay intact. Every later activation works the same way: turning enforcement on again names a new activation, and its first successful roster protects every job that has no assignment yet, including those added while enforcement was off. Explicit choices, earlier assignments and unresolved Stop journals are kept as they are. Work begun under an earlier activation cannot write under a later one. A job recorded as unmanaged, or with a Stop that may have been sent, keeps that state when metadata completes its identity.

Rules and switches act only on confirmed saves. If Android cannot confirm a switch that was turned off, it is off for the running app at once, and the screen warns that a restart could turn it on again until a retry is saved. A switch whose turning on was not confirmed stays off. While the last rule edit is unconfirmed, no rule acts on any client or on this device.

## Batch 12 actionable speed and limits (owner approved 2027-01-02)

Apply the [binding item 6 workflow, investigation and acceptance](WORK-QUEUE.md#batch-12-item-6-actionable-transfer-speed-and-seeding-limits-owner-approved-2027-01-02): supported individual speed and seeding controls directly in Details, native controls independent of Smart Seeding, truthful unsupported/inherited states, exact-client global settings shortcut, compact history and no raw endpoint prose. Preserve existing capability, scope, rule precedence and independent readback. Source investigation and corrective implementation await dispatch; no new acceptance credit.

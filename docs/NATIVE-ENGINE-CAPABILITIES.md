# Native engine controls and full-queue admission

**Owner-authorized implementation convergence (2026-12-22):** Extend the existing typed settings and native admission/receipt owners for applicable expert controls; common load/validate/review/readback and exact identity/Place should be shared, but native queue, peer, writer/cache and version-specific capabilities remain explicit. Do not invent a generic unsupported native action or make separate expert-control UI stacks for each format (O214–O225). See the [existing-owner convergence map](ARCHITECTURE.md#converge-existing-product-owners-during-functional-completion-2026-12-22). No additional release scope.

**December 22 status authority:** The [post-semantic reconciliation](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#december-22-post-semantic-reconciliation--exact-client-variants-and-dispatch-residuals) supersedes older implementation-state descriptions and dispatch triage below. Consult the assigned gate and exact variant in the register, rather than duplicating its dispatch counts here. Dispatch classes do not constitute acceptance or closure. Check current source and the affected row; retain the binding requirements and historical evidence.

Owner direction 2026-12-09. Binding Android product contract, one completion gate with all other adopted outcomes. Applies to Local and capability-qualified remote equivalents. [Source audit](audits/LIBTORRENT-CAPABILITY-AUDIT-2026-12-09.md) supplies the tagged API census, not runtime evidence. [Unified register](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md) owns outcome dispositions; [WORK-QUEUE](WORK-QUEUE.md) alone orders work. Adopted controls below are required where proven safe and supported, with explicit intrinsic limitation disposition otherwise. Do not expose every raw setting or bypass native safety.

## Full-queue Start and multi-selection (F02.06, O030 and O214)

Use exact-client limits (overall active, download, seed, check, and any relevant discovery quotas).

**Independent download and seeding queues (owner clarification 2026-12-09):** Local Queue management must expose independently configurable maximum active downloads and maximum active seeds, plus independent overall-active and checking limits. Allow each applicable limit to be enabled/disabled or unlimited where the backend supports that meaning; do not couple the download and seed values or require a finite total cap. Existing remote clients and adopted adapters expose their native independent limits where supported, with exact per-profile settings, readback and meaningful unsupported explanations. A combined total is an additional simultaneous constraint, not a replacement for either category. Local must qualify native auto-management and actual independent enforcement; do not infer limits from defaults or just persist settings. Show configured and observed usage by category, identify all binding caps in full-queue Start, and list every active job even if its disposition does not free the required category. A download slot and a seed slot are not interchangeable. On verified download completion, transition into the native seed queue under its limit (or truthfully report its native outcome); keep completed waiting-to-seed, active seed, checking, forced and exempt jobs distinct. No hidden manual pause, job deletion or policy override on completion. Test each cap alone, both independently, combined total conflicts, disabled/unlimited values, completion at a full seed queue, restart, external native edits, and multi-selection with irrelevant category rows. Example: 5 downloads and 20 seeds, with no total cap, can permit 25 simultaneous downloading/seeding jobs; a total cap of 12 constrains the combined count to 12, subject to native semantics and exemptions. Define queued, manually paused/stopped, active, checking, metadata-only, stalled/exempt and forced independently; never equate zero speed with a vacant slot. Native automatic management must be explicitly qualified; manual starts may bypass native auto-managed quotas. Explain actual counting and zero/unlimited semantics.

When an explicit Start/Resume would encounter a full applicable cap, show a compact accessible sheet or dialog with target, exact client, observed active/limit counts and which caps are binding. Offer **Queue next** without interrupting active jobs (only if actual queue behavior supports that promise), **Make room and start**, optional **Start anyway** with predicted counts only where explicit override is supported and other policies permit it, and Cancel. No automatic selection, no mandatory displacement if a nonpreempting queue route is available. Ordinary Start with available capacity needs no extra modal. Use same owner from row, Details and reviewed batch Start, and preserve Add Start consent (a new Add cannot silently displace anything).

Make room lists **all X currently active transfers on that exact client**, not just the minimum number needed to free a slot and not only the visible/filtered list. Show title, state/type, progress, rates, ratio when known, which cap(s) each occupies, exact profile and any protective policy/unavailable action reason. Each row permits independent multi-selection and choosing **Pause**, **Stop**, **Return to queue**, **Remove (keep data)** or **Remove & delete data**, according to qualified backend semantics. Pause and Stop are manual holds until explicitly resumed; distinguish them where the engine has different verified effects and use the native equivalent/combined label where identical. Return to queue remains eligible for automatic admission. Remove retires the job without deleting payload. Remove & delete data separately authorizes the exact job and eligible payload deletion. Allow any subset, including all X, and selecting more jobs than required; mixed per-row dispositions are allowed. Provide Select all and Clear selection for the whole reviewed roster, with a bulk disposition and individually changeable rows. No preselected victims, no automatic deselection when enough slots are freed, no arbitrary single-victim limit. Every active row remains visible even when it cannot free the relevant cap or a capability/policy bars an operation; give the exact reason rather than hiding it or pretending it can run. If a selection frees no relevant slots or cannot free enough, show that fact and disable combined Start, preserving the review and offering correction/queue/cancel. No implicit Stop/remove/delete equivalence. Selecting a row or generic Apply never authorizes deletion. Use the existing exact job-removal and destructive-review owners: separately confirm the explicitly chosen data-deletion subset (a single reviewed batch may cover every such item), show exact client, identity, Place, paths, file count/bytes, effect on seeding and shared ownership, and require complete verified file ownership and no target/unselected-job/shared-backing overlap. Never silently substitute session-only removal for unavailable deletion. Unsupported/unsafe choices remain visible with an explanation. Never delete unrelated files, original metainfo or extracted/library outputs. Cancel the destructive review with zero writes before dispatch.

Preview exact intended changes for every selected job and target, including removals and independently reviewed deletion scope; show predicted counts per relevant cap, temporary versus durable effects and that returned jobs may later start under native scheduling. If user selects all five and only starts one, execute all five chosen dispositions, not just the first sufficient one; if returned jobs can refill freed slots, make the target's actual admission/order and subsequent queue behavior truthful. Never promise five returned jobs remain idle. Preserve manual holds across restart. Queue-next and return-to-queue must not spuriously preempt another job or allow a returned job to claim the reserved target slot; qualify native order/reservation semantics or decline that compound action. Force Start may exceed the soft native cap; do not claim it respects a hard cap or bypass VPN, storage, battery, time, privacy, admission or error holds.

Freeze reviewed target and selected immutable identities/registration generations, fresh complete roster, native limits and policies; serialize through existing exact command/receipt owner. Revalidate at submit and each dispatch, refuse stale/foreign/replaced selection and ask for fresh review if roster/capacity changes materially. Apply all approved per-job operations in deterministic order, independently read back actual manual hold/queued state, confirmed job absence and (for authorized data deletion) independently verified payload absence, separately from job absence, and all applicable caps; start target only when reviewed changes are confirmed and actual capacity and policy allow it. No unreviewed substitute, no hidden bystander mutation. If a victim is refused, fails or becomes uncertain, stop further mutation, show exact completed/pending/refused/uncertain results and leave target unstarted unless independently known started. Reconcile read-only after uncertainty, cancellation, remote disconnect or process death; no blind replay, no automatic rollback or victim resume. Preserve per-item receipts and explicit next actions. Selecting zero means no victim mutation; a combined start needs independently available capacity. Cancel before dispatch means zero writes.

Acceptance: real Local and each capable remote with five active and a sixth paused; select one, two, all five, mixed Pause/Stop/Return/Remove/Remove & delete data, Select all/Clear, change selection after enough slots, irrelevant seed vs download/check capacity, exempt and forced jobs, no selected victim, hidden/filtered roster, locked/stale/duplicate profile, unknown/unavailable capability, queue-next, valid forced start, external mutation between review and dispatch, partial/uncertain command, process death, cancellation, manually paused restart and native queue refill. Test separate destructive confirmation/cancellation, shared payload/target overlap, permissions and replacement races, job-only removal with unchanged bytes, actual deletion with independent file-absence readback, partial deletion/unknown result, mixed and all-selected removals. Assert native independent state, target admission/order, all selected dispositions and unchanged unselected jobs/payload; verify 48dp, 200% text, TalkBack selection count, clear cap/eligibility/result announcements, scrolling without inaccessible action buttons, and exact installed evidence. Use existing shared queue/command owners, not a second scheduler.

## Adopted native feature outcomes (O215–O225)

- O215 Super-seeding: expert per-transfer toggle and optional reviewed initial seeding mode in Create & Share, only for verified complete seeds; actual peer propagation and mode readback, reset/restart, privacy and tracker constraints. *Local implementation (2026-12-11):* Details **Super-seeding…** panel and Create & Share **Start as a super-seed** (default off), with real-native JVM proof of a verified-seed-only enable, readback, the peer-visible effect and restart; installed and signed-package qualification remain.
- O216 Upload-only: explicit per-job user policy, separate from existing engine admission/error UPLOAD_MODE holds. Show wanted incomplete data and no additional payload download, preserve verified uploads where allowed, explicit exit and no safety-hold bypass. *Local implementation (2026-12-11):* Details **Upload only…** panel; the choice is a durable app-owned record distinct from the native flag, kept through Start, metadata arrival and restart, and turning it off never clears an engine hold. Real-native JVM proof of zero received payload while chosen, exact upload from a chosen seed, and restart; installed and signed-package qualification remain. Local v1 choices keep their original bytes. Pure v2 and hybrid choices include every verified digest. A short legacy identifier, conflicting owner or unreadable choice can keep the protective hold but cannot authorize clearing or replacing it. Details rechecks the reviewed registration and the exact native handle for persistence.
- O217 Share mode: default-off expert swarm-contribution mode; explain selective acquisition, may never finish, file priority/streaming conflicts, accounting, disable/recovery and no implicit publication or unapproved traffic. Verify actual selective native behavior.
- O218 Discovery: inheritable global/per-job DHT, PEX, LSD controls, DHT fallback and bounded custom bootstrap/read-only/privacy options where supported; private flag/global Off/required proxy and VPN always win. Explicit source, readback, reset, leak negatives, no anonymity claim. *Per-transfer step (2026-12-11):* Details **Peer discovery…** narrows DHT and peer exchange for one transfer (native per-torrent flags, readback, resume save, restart), refuses allowance for private torrents and shows engine DHT Off as not in use; a real three-engine PEX witness passes. Inheritable defaults, bounded bootstrap controls and device-wide LSD qualification remain. See the reviewed DHT choices below.
- O219 Trackers: exact reviewed list/tier management, per-tier/all-tier announce policy, UDP preference, bounded reannounce and scrape with backoff, attributable health/readback and private-passkey redaction; preserve exact original definition and distinguish runtime edits from changed info identity. No bypass of minimum intervals or tracker rules. *Readback and request step (2026-12-11):* Details **Tracker list…** shows a scheme-and-host-only per-tracker readback with state and the tracker's own counts, and sends a person's announce (running only, `force_reannounce(0, index)` per tracker without `ignore_min_interval`; the binding's no-argument form is a no-op) or scrape (first eight trackers) at most once a minute per transfer, reported as requested; witnessed at a local HTTP tracker, including delivery after and holding within the tracker's minimum interval (`LocalTrackerRequestsEngineTest`); reviewed add (new last tier) and exact-token remove via `replace_trackers` with exact readback and resume save, refused for private torrents, kept across restart, identity unchanged.
- O220 Web seeds: inspect/add/edit/remove qualified HTTP(S) URL and HTTP seed types, Create & Share URLs, health, attributed rates/bytes and bounded connections; distinguish BEP17/19, secure origin/redirect/SSRF/credential/required-route policies and independent piece verification. Existing import/export preservation is not full management. *Inspection step (2026-12-11):* Details **Web seeds…** shows `url_seeds()` by scheme and host and aggregates `peer_info` entries whose connection type is web or HTTP seed (live only: libtorrent closes them when nothing is wanted). libtorrent's SSRF mitigation refuses loopback web seeds with a query string (`LocalWebSeedViewEngineTest`). *Reviewed edit step (2026-12-11):* the same panel adds a BEP 19 web seed (http or https with a host, at most 2,048 characters, no spaces, fragment or user name/password, at most twenty) and removes the exact reviewed seed by token with a two-step confirmation; refused for private torrents and before metadata. The native `url_seeds()` set is read back exactly and saved; an added seed and a removed `.torrent` seed both hold across restart (`LocalWebSeedEditEngineTest`, the added seed as the only source of verified bytes).
- O221 Expert engine statistics: on-demand bounded session/transfer counters, payload vs overhead, failed/redundant bytes, DHT, tracker/transport, peer disconnect causes, disk queue/file pool and resource indicators where observed; readable/copyable redacted values, rate/cumulative/reset distinctions, no unbounded logging or invented stats. *Per-transfer counters step (2026-12-11):* Details **Transfer statistics…** shows `total_download`/`total_payload_download` (and upload) as file data plus overhead since the last start, `total_failed_bytes`, `total_redundant_bytes` and the all-time payload totals (folded in on libtorrent's one-second tick), read on request; witnessed with a garbage-serving wire peer and an honest seed (`LocalTransferCountersEngineTest`).
- O222 Expert metadata: selective-file magnet links (BEP53) if exact version supports them, custom bootstrap nodes and BEP38 similar/collection metadata in creation/review/export where supported; distinct from app collections. Exact identity, portability, privacy and independently verified round trip. *BEP 53 step (2026-12-11):* libtorrent's `parse_magnet_uri` sizes `file_priorities` to the highest `so=` index, leaving later files at default (wanted) and an out-of-range selection with nothing wanted; Local Add re-applies the exact selection at metadata, before any Start (`LocalMagnetSelectOnlyEngineTest`). A magnet still fetching metadata, `so=` selection included, survives an engine restart through the app-owned pending-magnet record (O205).
- O223 Certificate-authenticated SSL torrents: conditional expert creation/admission/certificate workflow only if native build, JNI, peer authentication and interoperability prove support. Separate tracker TLS and peer encryption, platform protected credential storage, expiration/revocation, no validation downgrade or key disclosure. *Local implementation (2026-12-18):* Details **SSL torrent certificate…** imports a PKCS #12 file checked against the torrent's own root (issuer, validity, torrent name or `*`, key match), keeps it sealed by a non-exportable Android keystore key and gives it to the native handle in memory; libtorrent has no certificate readback. SSL listeners open beside the plain ones only when a certificate is in use, and never under a proxy or held VPN route. A stored certificate is applied when the engine asks for it after Add or restart (`LocalSslTorrentEngineTest`, installed `ssl-torrent` scope). *Creation (2026-12-23):* Create **Only peers with a certificate (SSL torrent)…** takes one current self-signed issuer certificate, refuses a file with a private key, a chain or a peer's certificate, and publishes only that certificate, re-encoded. It works for v1, hybrid and v2 torrents. Because each would bypass or could not use the certificate, web seeds are refused and magnets, browser peers, public listings, local tracker invitations and seeding through another client are not offered. The seeding device still needs its own certificate, added in Details. Chunks does not issue certificates. Interoperability with another client on Android remains open.
- O224 Truthful engine privacy mode: native anonymous-mode controls where supported; explain precise effects on client identification and remaining exposure, private-tracker compatibility, independent traffic witness, no spoofing other clients, no anonymity promise. *Local implementation (2026-12-11):* Options → Privacy & network **Anonymous mode**. On the pinned engine it removes the handshake version string and uses a generic User-Agent for public trackers only; the peer ID still identifies libtorrent and private trackers still get the real User-Agent (independent peer and tracker witnesses). No fingerprint change is made, so no client is impersonated.
- O225 Capability assurance: complete exact packaged ABI/JNI/public API, flag, setting, extension and metric inventory and whole-app caller trace. Classify internal, exposed, already binding, newly adopted, proven unavailable, or explicitly excluded. Track version/build changes and independent real native effects; no blanket support from wrapper names or generated constants. Source audit currently partial.

Extend existing O042/O043/O062–O074, O079–O081 and O121 rather than double counting: safe user-facing native queue preference and slow-exemption thresholds, connection speed, incoming/outgoing TCP/uTP and mixed-mode balancing, LAN/peer bandwidth classes, overhead and DHT bandwidth, outgoing ports and DSCP, peer timeout/limits, partial-piece preference, range sequential selection, availability/partial-block observations, fixed/rate upload slots and supported seed choking algorithms; disk/FD/hashing/buffer/I/O controls and measured battery/low-memory/throughput/custom presets. Expose meaningful supported controls in Options or contextual Details via existing typed settings/readback, with safe ranges, explanation, explicit reset, persistence, policy conflict and actual effect tests. Engine-owned rarest-first/endgame cannot be represented as independent toggles without proof.

Intentional exclusions: unsafe seed/no-verify/disable-hash-checks shortcuts, arbitrary raw SWIG commands, direct DHT data publishing without approved use, fabricated peer identity, arbitrary diagnostic logging/secrets, and unmeasured protocol timer knobs. Low-level internals use safe native defaults or measured engineering tuning, not new settings simply because symbols exist. Conditional candidates require feasibility evaluation and honest evidence-backed refusal where intrinsically unsupported; never silently waive an available useful approved feature.

## Integration and release acceptance

Native adoption is one deliverable, not a later milestone or separate release. Reuse existing F02.06, F04.08–15, F04.21, F05.09/10, F08.10–12, F13.01–03, E1, Create & Share and dependency/security contracts. Rank through P4/P6 and R0/R4 as applicable. Qualify affected real Local and remote variants, signed packaged ABIs, exact full identity and no-replay safety. UI functional and accessibility acceptance separate from deferred visual atlas. Retain existing user defaults, existing compatible saves and all safety fences. No completion credit for new documentation.

## O217 · Share mode, priorities and restart

On the pinned Linux JNI build, NativeShareModeTest exercises a paused
single-file v1 registration with a non-default LOW priority. Saving after
enabling share mode writes both the share flag and IGNORE. A fresh session
restores those values. Disabling the flag leaves IGNORE in place. Applying
the separately saved original priority restores the wanted byte count.
A second save and fresh session retain LOW and stay paused. There is no
payload download during this recovery.

The independent demand cases also save after an actual
selective upload and explicit exit. One path first restarts in share mode and checks the held piece before exit. A fresh paused session verifies the
same previously served piece against the source bytes on disk. This test
performs an orderly exit. It does not prove interrupted migration of the
part file during a priority change. A product path needs an exact durable
pre-entry selection, recovery after interruption, control of conflicting
operations and a status distinct from ordinary completion.

**Product path.** Local Details has **Share mode (expert)…**, collapsed and off by default.
- **Entry** requires a stopped, current registration with metadata, durable engine state and an explicit consent check. The engine first writes every native file priority, the full identity and the Place to an app-private record. New records use a checksum, exclusive creation and file and directory fsync. A valid earlier registration can be archived under a distinct name. Unreadable, torn or linked records cannot supply choices. Version 2 records remain readable. Only then does the engine set the flag, read it back fresh and confirm it in the exact saved resume data.
- **While held:** as long as the record or the live flag exists, every file-choice writer refuses. That covers file selection, priorities, Finish in Order, episode focus and streaming demand. Ordinary completion stays withheld as before.
- **Exit** applies the recorded priorities and clears the flag. Both are read back live and in the saved resume data before the record is removed. Exit can be repeated after an interruption.

`LocalShareModeEngineTest` proves this with the real native library, including across restarts and an interrupted exit.

## Local queue implementation boundary (O030/O214)

**Seeding & limits → Queue activity** reads the running libtorrent session and distinguishes automatic limits, paused jobs, manual starts, metadata and actual transfer states. Changes use the existing queue editor, Local mutation fence and engine preferences. A verified setting persists independently after native readback. Zero download, seed or overall slots means no automatic slots in that category. Unlimited uses −1. Checking offers positive values and unlimited. Editing with automatic jobs requires a complete impact review.

For manually managed jobs, canonical Transfers quick Start and the Details and batch review route use those limits as review thresholds. Manual Start can exceed a threshold. Changing a setting does not itself displace or restart a job. The review reads the whole Local roster, protects other Start targets, and supports manual holds, Return to queue and removal with files kept on verified v1, v2 and hybrid registrations. Queue deletion for v1 and full hybrid registrations needs an exclusive stable file roster and separate confirmation. Pure v2 uses the stopped check in Details. An interrupted command can remain uncertain. Refresh before considering a new action.

The direct JNI peer test exercises automatic scheduling independently of Chunks' manually managed registrations. Session-only Return and interrupted-command handling are described below. Durable admission, safe queue reservation, complete command history, other identity families, Add admission, remote parity and installed accessibility remain open. No adoption or gate is removed.

### O221 session sample

Options → About Chunks → Engine statistics reads the next delivered
libtorrent session alert on demand. It does not start or restore an engine.
The 19 counters reset with the session. The 14 gauges are observations at
sample time. Resolve index and type from the loaded runtime, show unavailable
for unsupported or negative values and never synthesize a zero. Only the
fixed aggregate labels and numbers are eligible for sensitive clipboard copy.
A closed engine, replaced session or four-second wait invalidates the read.
No native alert or sample history is stored. Separate Details counters keep
their own transfer-specific reset semantics.

**Measure rates and peer errors** takes two successive alerts in the same
four-second window. It reports 12 session byte rates and 32 interval counts,
including peer disconnect causes, µTP retransmissions and disk operations.
Missing counters and negative, decreasing or overflowing values remain
unavailable. A native timestamp interval outside 250–4,000 ms or more than
200 ms away from monotonic elapsed time invalidates the comparison.
Refreshing, hiding or replacing the session discards the report.
Two handshake-only loopback samples each counted ten peer disconnections,
no payload and nonzero protocol traffic. These are overlapping engine
counters. They do not account for every byte on the network.

Connection attempts, incoming connections, peer error types and µTP packet
counts appear under a separate heading with their own sensitive copy action.
One packet can contribute to several counters. A connection attempt count
does not establish the cause of a transfer failure. Review sharing opens
an explicit confirmation for a text file containing exactly the displayed
sample. The engine, foreground state and privacy review must stay current
through file preparation. The chooser grants read access. Chunks cannot
verify whether a receiving app keeps a copy.

### Local interrupted queue actions

A reviewed full-queue Start uses the shared operation receipt owner. Each
selected action and the target Start get a separate possible-write entry
immediately before dispatch. Failure to persist an entry withholds that
action and subsequent actions. A lost readback remains uncertain. A restored
in-flight entry requires an explicit read-only check in Details, or on the
Transfers receipt card when a complete visible Local inventory no longer
contains that job. Registration absence cannot establish file deletion.
For Local v2 and hybrid Start, Stop, Return and Remove with data kept, the journal and review use the complete identity. A shared prefix can block a write. Only an exact read can resolve the receipt. When the job disappears, require a complete roster, no retiring handle, no competing topic and verified native and durable absence. Membership alone cannot establish a previous action’s effect.
A keep-data removal uses the same exact registration check as Details.
After the handle drains, the queue requires absence of the full identity
before attempting the next action. This cannot authorize deleting v2 or
hybrid files. Even extra deletion consent on a keep-data choice invalidates
the entire approval.
A hybrid deletion has a separate full-identity receipt. Check both topics and the
native token before dispatch. Check the exact file set, file identities and lengths
again. Require deletion completion and independent file and job absence before Start.
Successful readbacks clear their entries. The journal does not retain a
complete history or a resumable plan. No command is replayed.

### Session-scoped automatic admission in a reviewed Local Start

An explicit **Return to queue** enrolls an already running, identified manual
download or seed in libtorrent automatic management. It can keep running or
be readmitted immediately. The prediction therefore credits **zero** slots for
Return. Other choices still have to provide enough capacity. Bulk commands
apply to the entire selection only when each selected job supports the action.
Permanent deletion retains its independent review.

Automatic pause is a queue wait, never proof of a user Stop. Manual Stop
withdraws the job from admission before pausing. Existing stopped restore
remains in force after engine restart. Active and waiting jobs can exchange
slots while a review is open, so changed bystanders invalidate the plan.
**Queue next** is available for a later paused download when automatic
downloads fill the download cap, all active registrations are eligible
managed downloads, slow jobs count and nobody else is waiting. In Queue
activity, review Slow transfers to request counting them next engine start.
Saving this choice leaves the live scheduler alone. Only observed running
settings can authorize admission.

After separate confirmation the existing command owner journals the target
and sets its automatic flag without Resume or a position change. Confirm
waiting twice against the original roster, policy, identities and ranks.
A change can leave an uncertain outcome. Stop withdraws consent. The engine
can promote the waiting download when a slot opens. Persistent admission,
general queue order guarantees and other queue configurations remain open.
The direct pinned JNI witness checks that a waiting job manually stopped
stays held beyond the management interval after capacity rises and admits
again only after re-enrollment.

### Editing limits with automatically managed jobs (O030)

When a reviewed limit may change admission, the settings review lists every
automatic registration, including waiting transfers. Timing, slow-transfer
exemptions and scheduler order can affect which jobs pause or run. The
review requires at most 20 identifiable automatic jobs with verified full identities without native
errors. A paused session, a protected Local collection, an incomplete
review or a changed registration blocks the edit. Existing start and speed
policies are checked again before writing. Verification covers the setting,
not a guaranteed admission order. Refresh to observe later activity.

## Selective share-mode witness (O217)

The pinned host JNI test uses a seed, a share-mode relay and three consumers
on loopback. It disables discovery, fixes the share target at two and allows
multiple peers on one address. A further peer attaches after the seed and
two consumers are visible. Two downstream files must independently match a
piece acquired by the relay, whose payload counters must prove a partial
download and onward transfer. This is a controlled fixture. Demand and
timing on other swarms can differ.

Local transfer snapshots suppress ordinary completion while the share flag is set.
They also flag a finished non-seed with metadata, positive payload size and zero wanted bytes.
This check cannot reconstruct earlier choices after an interrupted priority change.

An empty share-mode relay can already report finished. Clearing the flag
alone leaves the file ignored. The test holds the relay, clears the flag,
restores its known starting priority and checks wanted bytes and the held
state. Production admission still needs explicit traffic consent, durable
priority recovery, conflict handling for file selection and streaming,
separate accounting and exclusion from completion and publication paths.
No production switch is enabled by this test.

## O220 · Publishing BEP 19 mirrors

Create & Share can include up to twenty distinct HTTPS mirrors in the
top-level `url-list` of a public v1, hybrid or v2 torrent. Use a direct file
address or a base ending in `/` for one file. Folder torrents require the
parent base ending in `/`. The review exposes the exact links before sharing.
The magnet omits them. Changing the field invalidates the generated file.
Private torrents, user information, queries, fragments, custom ports and
literal network addresses are refused before reading source content.
Creation is offline. A syntactically accepted DNS name cannot prove origin
safety, redirect behavior, availability or correct bytes. Continue transport
qualification separately, including required routes, BEP 17 and per-source
readback.

### Replacing a BEP 19 address in Local Details

For a manually stopped public v1 transfer, a uniquely displayed mirror can
be replaced after reviewing a new HTTPS address. The review is bound to
the registration and complete native list. At least one spare slot below
the twenty-address limit is required. The engine verifies the addition
before removing the old address and checks the final set before saving.
An interruption can leave both mirrors. Refresh before further action.
This uses the creation address checks without claiming DNS or redirect
verification. It does not add BEP 17 support.

## O222 · Optional public BEP 38 links

Create & Share accepts explicit related v1 hashes and public collection
names. They go inside the info dictionary and change its hashes. A private
torrent cannot include them here. Chunks does not derive these relationships
from the device, saved transfers or app collections. The review lists them
before sharing. The pinned Linux reader and writer retain the full identities
and both fields when loading the complete generated metainfo for all three
formats. Passing a decoded TorrentInfo alone to empty native parameters
lost necessary piece layers for a two-piece hybrid in this experiment.
Do not infer Local session re-export, external interoperability or bootstrap
support from the complete-file round trip.
## O219 · Moving a tracker tier earlier

On a manually stopped, public v1 registration, Details can exchange one
whole tier with the preceding tier. The review shows every group by tier,
scheme and host. Membership and numeric gaps are preserved. A salted
witness binds every address, position and tier to the current registration.
Incomplete or unreadable rosters, duplicates, private jobs, active jobs and
automatic waits cannot authorize this change. The shared tracker editor
compares the complete native list and saves resume data. This changes the
runtime list without modifying the original definition. Announcement
timing and the server that answers first remain uncertain.

## O219 · Asking a remote client's trackers

Details for one v1 transfer on Transmission, qBittorrent, Deluge or rTorrent offers **Ask trackers for peers**. It reads the transfer first, sends one request only when the client reports it downloading or seeding, and waits a minute before another for the same client and transfer. The request is recorded in the command history. An accepted request is not reported as an answer: **Check trackers** shows what the client last heard. Transmission 4.0.5 answers "success" and ignores a request that comes before its own minimum interval has passed. aria2 and BiglyBT are not offered this, and neither are v2 or hybrid qBittorrent jobs.

## O035, O044 · Recovering a stalled download on a remote client

Details on a saved Transmission, qBittorrent, Deluge, rTorrent or aria2 client offers **Watch this download**. A stall is 10 minutes in which the client's own list shows the download running with a zero download rate and an unchanged completed size. A longer gap than two minutes between readings, any progress or another state starts the window again. The person chooses one response:

- **Ask trackers for peers**, up to three times, waiting 20 and then 40 minutes between them. This also covers a magnet that is still looking for metadata.
- **Stop once**, confirmed by a fresh read.
- **Start again after an error**, up to three times with the same waits, on Transmission, qBittorrent, Deluge and rTorrent. It acts only when the client itself has shown for 10 minutes that an error stopped the download: Transmission's local error on a stopped job, qBittorrent's `error`, Deluge's `Error`, or on rTorrent a started transfer whose file check could not finish, for example because its folder could not be opened. It never starts a download that a person stopped. qBittorrent's `missingFiles` is excluded, because a Start there can download everything again into a folder whose disk is only disconnected. If the error returns at once, the run counts and the wait goes on. On December 24, a full disk on Transmission 4.0.5 and a blocked folder on qBittorrent 4.6.3 and Deluge showed these states, and a plain Start cleared them once the cause was gone.

The consent (`RemoteStallWatch`) is saved for one job on one account. Each run is saved before it is sent, so a lost reply or a stopped app spends it and nothing repeats it. The evidence is not saved, so a restart begins a new window. The watch ends when the job disappears or finishes, or when the account changes. It runs while Chunks is open and connected.

**Also during background checks** is a separate choice for each watch, and that client's background automation must be on too. A check compares what it reads with what the previous check saved. If both are at least 10 minutes and at most two hours apart and show the same state and the same completed size, nothing was received between them, and the chosen response runs under the same limits. Android runs these checks about every half hour and may delay them. The phone conditions, transfer lock and login checks of background automation apply. The response is claimed before it is sent, so a check and an open app never both send it.
rTorrent lists a paused or hashing job as started, so there Chunks also reads that the job is active and not hashing right before it acts. History shows these commands as sent by the stall watch.

aria2 has no command to ask trackers, so only **Stop once** is offered there. A waiting download takes the stopped one's place. While aria2 is still fetching a magnet's metadata, its jobs are not judged. A v2 or hybrid job on qBittorrent offers **Ask trackers for peers**, also as a button of its own, and **Stop once**, which checks the job's private definition first. It does not offer Restart, because a Start could need a choice about a full queue. Every read and request is bound to the full identity, folder and added time that qBittorrent reports.

Not offered: BiglyBT and unsaved clients.

## O219 and O218 · Local announce policy

**Tracker list…** in Local Details reports a snapshot of the native next
announce and any remaining minimum wait in seconds. Active endpoints and
protocols must agree. Suppress stopped, updating, stale, sentinel and
implausible times. Refresh for a new reading. The schedule can change and
does not prove delivery. A failed endpoint waiting for a retry blocks the
entire manual request for the selected tracker range, including scrapes.
This preserves libtorrent's observed failure delay even when the minimum
interval alone would allow an earlier announce. There is no queued app retry.

In **Privacy & network → Tracker announces**, review the session policy for
all current and future Local transfers. This uses the holder's existing
preferences, session pack and native settings readback. There is no forced
announce or tracker interval override. A pinned host JNI test uses four
healthy loopback HTTP endpoints on two tiers. It observed one initial
announce by default, one per tier with all tiers selected, both in the first
tier with all trackers selected and all four with both choices enabled.
Failure, backoff and network policy can change which requests actually arrive.

The pinned native default prefers UDP. Loading a stopped list with HTTPS
first and UDP second on the same host promoted UDP even across tiers.
Turning the preference off retained the specified order. Changing this
setting does not rewrite a live list. Edits that would trigger such a swap
are refused before replacement while preference is enabled or unreadable.

Optional DHT fallback sets `use_dht_as_fallback` without enabling DHT.
The pinned source suppresses a torrent's DHT announce when any tracker is
marked verified. This can permit announces before the first tracker reply.
The private and per-transfer restrictions and engine switch still apply.
Details reports permission and fallback separately from observed activity.
The tracker witness checks settings, tracker behavior and order. DHT
fallback packet timing and physical Android qualification remain open.

### Read-only DHT and lookup privacy (O218)

The same Options review saves two further independent choices, both off
by default. Read-only DHT requests exclusion from routing tables and stops
replies to incoming queries. It does not turn off outbound lookups or
announces. Lookup privacy obscures part of the target in early requests.
The [pinned lookup implementation](https://github.com/arvidn/libtorrent/blob/24a3adf35d3e689bde700371337aad61b160bafa/src/kademlia/get_peers.cpp#L182-L226)
can proceed to an ordinary full-hash request. The [native node](https://github.com/arvidn/libtorrent/blob/24a3adf35d3e689bde700371337aad61b160bafa/src/kademlia/node.cpp#L293-L295)
checks read-only mode when handling queries. Neither setting confers
anonymity, enables DHT, or permits discovery for a private torrent.

The pinned desktop engine sent genuine bootstrap and explicit synthetic
peer lookups to a loopback-only UDP receiver for all four combinations.
Every read-only query set the BEP 43 marker and ordinary queries omitted it.
Initial peer lookups preserved the target prefix and differed from the full
test hash only with lookup privacy enabled. No reply or external node was
needed. This verifies the first query, not the subsequent routing sequence.

### O220 web-seed diagnostics

The session listener counts URL seed error alerts using salted tokens for the native
registration and exact address. Only the last 128 distinct keys are retained in
memory, cleared at engine close. Refresh in Details to see the counts alongside
the redacted scheme and host. Absent reports cannot establish reachability.
Loopback HTTP 404 and 503 both produced an alert with numeric error zero on the
pinned desktop engine. Server messages, paths and raw URLs never enter this
diagnostic history. Live traffic remains attributed to web-seed connections in
aggregate. Per-mirror rates and redirect attribution are still open.

### O219 and O220 on a remote client

Details on a connected client reads its trackers and web seeds on request, by scheme and host only.

| Client | Trackers | Web seeds |
| --- | --- | --- |
| qBittorrent | Add, remove | Read; add and remove from WebAPI 2.11.3 (5.1) |
| Transmission | Add, remove; tier order from 4.0 | Read; it has no command to change them |
| Deluge | Add, remove, tier order | Not reported |
| rTorrent | Add only; it has no remove command | Not supported by the client |
| aria2, BiglyBT | Not offered | Not offered |

- One address is added or removed at a time. Private torrents are refused, and so is a client that does not say whether the
  torrent is private.
- The list is read again just before the change and must match the one shown. The result is confirmed only when a later read
  shows exactly that change. A lost reply is never retried.
- Deluge accepts only a whole list. A tracker that someone else changes there between that read and the write would be lost.
- WebAPI 2.11.2 (qBittorrent 5.0) covers versions that read an encoded address differently, so removing an address that
  contains `%` or `|` is refused there.
- The client may contact a new server at once.
- **Change tier order…** moves one whole tier one place earlier on Transmission and Deluge, after showing the new order. Only the
  order may differ in the later read. Both clients take the whole list for this, so the caution about Deluge above applies to
  Transmission here too. qBittorrent and rTorrent show tiers but Chunks cannot reorder them there.

### Local full-queue deletion consent

The final destructive review lists the device, job name and identifier,
folder, file count, total logical bytes, each path and individual observed
length. No path or file key enters the command journal. The existing ownership
survey must still approve every file, including competing-job, pending-folder
and hard-link checks. The queue owner checks the selected scope before each
dispatch and compares it again with the final prepared removal. A missing,
replaced, resized or unsafe-to-display file blocks deletion. This compares
file identity and length. It does not prove content equality or make native
asynchronous removal atomic against external filesystem changes. Independent
job and payload absence checks remain mandatory.

Return to queue is unavailable if an automatically managed registration was
already in the reviewed roster. Native reordering could displace it. Multiple
manual transfers can still be returned together when other choices free
enough capacity. No returned job counts as a guaranteed vacancy.

### O222 public bootstrap nodes in Create & Share

For a public trackerless torrent only, the optional BEP 5 field accepts up to
eight distinct numeric public IPv4 endpoints with UDP ports 1024–65535.
No saved account, routing table or network lookup supplies these addresses.
They are visible to recipients, so enter only endpoints authorized for publication.
Editing clears the prior share result. The top-level `nodes` list stays outside
the hashed info dictionary. No node enters the magnet.

The pinned desktop reader verified both addresses in v1, hybrid and pure v2
output. Explicit native serialization with `include_dht_nodes` preserved both,
while the default writer dropped them. Create shares its generated bytes
directly. Reconstruction of a running transfer does not automatically export
the session routing table. No contact, reachability or remote support is implied.
The separate Local startup configuration is described below.

### O220 · Connection scheduling and HTTP seed distinction

Options → Privacy & network → Web seed connections controls
`max_web_seed_connections` for each Local transfer. The pinned library defaults to
three. Four independent loopback servers in NativeWebSeedLimitTest hold real
BEP 19 byte ranges open. Raising the running setting from one to two to four
admits the corresponding number of servers. Returning to one leaves four
established peers. Report live use separately from the configured target.
The [scheduler](https://github.com/arvidn/libtorrent/blob/24a3adf35d3e689bde700371337aad61b160bafa/src/torrent.cpp#L10510-L10542)
skips entries that are disabled, retrying or no longer interesting. This is
a limit on scheduling eligible mirrors and does not revoke existing requests.
Zero would mean unlimited with an internal bound of 100. It is never offered as Off.

The pinned [loader](https://github.com/arvidn/libtorrent/blob/24a3adf35d3e689bde700371337aad61b160bafa/src/load_torrent.cpp#L289-L316)
reads BEP 19 `url-list`. The compatibility [BEP 17 getter and setter](https://github.com/arvidn/libtorrent/blob/24a3adf35d3e689bde700371337aad61b160bafa/src/torrent_info.cpp#L1535-L1553)
return an empty list and perform no addition. CreateWebSeedsTest feeds real JNI
a canonical v1 definition with `httpseeds` alone and alongside `url-list`.
The native list and default re-export retain only the BEP 19 mirror when
present. The v1 digest stays identical. Never reinterpret a piece endpoint
as a direct file, even though both can use HTTP. Keep O220 open for a
maintained backend with verified BEP 17 support or explicit owner disposition,
plus redirect, origin, route and per-source attribution qualification.

### Per-transfer local network announcements (O218)

In Local Details, **Peer discovery** reads the device setting for Local
Service Discovery (LSD) and the transfer's separate allowance. Block future
local announcements or return a public transfer to the device setting. This
does not turn on multicast. The production device setting stays off. Private
or unresolved metadata cannot gain an allowance. No claim about incoming
peer filtering or discovery traffic follows from flag readback alone.

Each change compares the reviewed registration, all three allowances and
the native device policy, sets only the changed flags together, and reads
back the result before saving resume data for that same handle. The pinned
desktop JNI retained all eight masks through resume serialization and an
isolated paused session accepted the same combinations with device DHT
and LSD disabled. Keep device-wide opt-in blocked pending private, proxy
and required-route network isolation evidence.

### O222 selective magnet export

After creating a public v1 torrent with at most 256 source files and at least
two nonempty files, **Choose files for a magnet link…** offers a temporary
selection. Each page shows up to twelve files. File numbers follow the
actual zero-based metainfo list. Padding and empty files occupy indices but
cannot be selected. The sensitive copy contains only the btih topic and a
nonempty proper subset of payload indices in wire order. It omits tracker
URLs and display names, so a recipient may need DHT. The whole swarm and
its metadata remain discoverable. Selection does not restrict access or
guarantee what another client downloads. The ordinary link, saved definition
and seed copy retain the whole torrent. No hybrid or v2 selection is offered.

The pinned desktop reader matched all three payload paths at indices 0, 3
and 5 of an aligned six-entry definition with an empty file. Its native
magnet parser matched the v1 topic and selected indices 0 and 5. This checks
encoding separately from the existing Local metadata and selected-byte test.

### O220 reviewed mirror changes

Details binds Add and Remove to the current registration and exact set of
BEP 19 addresses, including hidden paths. A partial view, changed roster,
different registration or new engine session needs a fresh review. Removal
also requires one distinguishable scheme and host. A duplicate label cannot
identify which private path to retire. Add now reviews the entered URL before
dispatch, warns about immediate traffic and exports, and rejects overlong
input without silently truncating it. The salted values stay in memory.
Comparing two matching sets does not detect temporary changes in between.
This does not establish redirect provenance, per-mirror rates or route safety.

### O218 Local DHT bootstrap configuration

Under Privacy & network → Tracker announces → DHT bootstrap nodes, review
up to eight distinct public numeric IPv4 endpoints with UDP ports 1024–65535.
Blank restores the library list. Chunks never imports these addresses from
a torrent or routing table. Addresses are visible for review and sensitive
copy. They stay out of Create & Share and exported magnets.

The existing preference owner commits the bootstrap list with the tracker
settings. A running session keeps its original bootstrap configuration.
Options distinguishes that readback from a pending choice. On the next Local
engine start the initial native settings receive custom endpoints before
DHT enablement. The holder checks the complete native string, including
the pinned SessionManager defaults when no custom list is supplied. The
setting leaves DHT opt-in, private transfer and route controls unchanged.
Bootstrap nodes can learn the device address. These initial contacts do
not constrain the wider DHT.

Three isolated Linux session starts with DHT off matched the four library
defaults, two custom addresses, then defaults again. Live fallback changes
left the configured addresses intact. This checks settings, not reachability,
public network privacy or installed Android behavior.

### O062 Local TCP and uTP directions

Options → Privacy & network → Peer transports sets incoming and outgoing TCP
and uTP independently for the next engine start. The settings apply before
resume and pending magnet restoration. A peer proxy restricts this to permitted
outgoing TCP. A uTP-only outgoing policy can therefore leave zero peer paths.
Clearing a proxy restores only this session's startup permissions. Changing
VPN routing does not broaden the flags. They govern ordinary peer connections,
not listener creation, DHT, tracker, proxy or web seed traffic.

NativePeerTransportsTest forces each outgoing protocol against incompatible
and compatible loopback seeds. TCP produces TCP_DISABLED. The pinned
[uTP manager](https://github.com/arvidn/libtorrent/blob/24a3adf35d3e689bde700371337aad61b160bafa/src/utp_socket_manager.cpp#L163-L164)
discards a new SYN before the session can signal a blocked peer. The uTP sender
reports connect timeout. Both refused paths transfer zero bytes. Both compatible
paths report the selected protocol at both ends and deliver 65,536 exact bytes.

Details uses native peer flags instead of the wrapper's endpoint scheme.
Counts distinguish observed address families and transports at last refresh.
Only counts go to the sensitive copy action. Reachability excludes handshakes
and web seeds and reads running port mapping flags. A bound port alone proves
neither permission to accept incoming peers nor a mapping on a router.
Mixed-mode balancing, IPv6 network effects, real router behavior and packaged
physical qualification remain separate evidence.

### O218 · Blocking Local peer exchange

The reviewed switch applies at engine startup. Before any native registration,
including metadata-only review and pending or saved job recovery, merge
`DISABLE_PEX` into the existing flag mask when blocked. Never clear a
per-transfer restriction or imply that reopening permission will reset saved
flags. Private metadata remains restrictive. Details checks both the current
registration and engine policy. An old session is unaffected by a saved change.

The pinned [extension](https://github.com/arvidn/libtorrent/blob/24a3adf35d3e689bde700371337aad61b160bafa/src/ut_pex.cpp#L222-L246)
still advertises its message ID and ignores received introductions when
blocked. The [send paths](https://github.com/arvidn/libtorrent/blob/24a3adf35d3e689bde700371337aad61b160bafa/src/ut_pex.cpp#L431-L480)
also check the flag. A loopback wire test saw ID 1 in both handshakes.
Only the allowed instance dialled the introduced listener and echoed the
exact torrent identity. The blocked arm had no such connection in six seconds.
This does not prevent other peers from sharing an address, or affect tracker
traffic, DHT, LSD or the connection itself. Signed Android, external traffic
and long-running network changes need their own verification.

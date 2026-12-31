# Declarative settings registry and page composition

**Owner-authorized implementation convergence (2026-12-22):** Complete the existing metadata registry with typed, capability-qualified bindings to domain owners for affected settings families. Reuse GuardedSettingApply and PortableNativeSettingsControls for load/witness/review/apply/readback/compare; derive field availability, placement/search and portable mapping from the same descriptor where safe. Preserve native units/defaults/zero meaning, provider-specific persistence and specialist composite operations. Do not add another parallel settings editor family or second value store (O087/O096/O098/O121/O134/O150). See the [existing-owner convergence map](ARCHITECTURE.md#converge-existing-product-owners-during-functional-completion-2026-12-22); this clarifies implementation of the same existing requirements, not new release scope.

**December 22 status authority:** The [post-semantic reconciliation](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#december-22-post-semantic-reconciliation--exact-client-variants-and-dispatch-residuals) supersedes older implementation-state descriptions and dispatch triage below. Consult the assigned gate and exact variant in the register, rather than duplicating its dispatch counts here. Dispatch classes do not constitute acceptance or closure. Check current source and the affected row; retain the binding requirements and historical evidence.

**Binding architectural direction (owner 2026-11-15).** Preserve the existing eight Options categories, immediate-apply behavior, and single owning store for every preference. Implement a **declarative, reusable setting definition layer** between domain-owned persistence/state and Compose presentation. This is an incremental refactor, not permission to rewrite working settings or reclassify unfinished features as implemented.

## Three separate responsibilities

1. **Setting definition**: stable semantic ID, label, help text, value type/control hint, scope (global, client, transfer), applicable capability, validation policy, effective-value/default provenance, owning read/write adapter, availability, and search aliases. Definitions do not directly perform torrent operations. One canonical definition per ID.
2. **Setting binding**: typed, reactive reads of actual effective values and authorized writes through the existing domain repository/controller. Do not introduce a second preference database. Existing secure credential storage remains separate from ordinary preferences. Protect write order and process-restart persistence. A remote operation is pending until independently verified where required.
3. **Page composition**: ordered groups of setting IDs and specialist screen/action references. A page determines placement, not the underlying value or persistence. The same setting may be shown from multiple routes without cloning its value, callbacks or defaults. Contextual use must bind the correct client or transfer identity.

Reusable Compose controls handle switches, choices, sliders, folder selection and text input; specialist existing screens (connection setup, rule editor, filesystem verification, destructive actions) remain specialist and may be referenced by page composition rather than forced into a generic switch renderer.

## Invariants

- Keep **one authoritative write path per setting** even when displayed from multiple pages. Never create two independent stores for the same preference.
- **Definition identity and instance identity differ**: a per-client setting has one definition but effective instances keyed by exact client identity; a transfer override is keyed by exact client plus torrent identity. Reuse never leaks values between clients.
- Global defaults, inherited client values, and transfer overrides must expose effective value, provenance and reset semantics. Do not overwrite a parent setting when editing an override.
- A setting's visibility and enabled state are distinct. An unsupported or unauthorized control must not look functional. Capability gates are evaluated against the selected actual client/backend. Do not infer rTorrent capabilities from another client.
- A setting may appear on multiple pages with one canonical home and intentionally repeated editable controls. Generate reciprocal navigable Also found in links from available placements; index canonical/native labels and native category paths, deduplicate search by setting ID plus exact client, default to canonical home and preserve origin/back. Share live value, pending/error and verified readback across all occurrences. #2264 authorizes incremental typed remote binding (not a new database or wholesale renderer); persistent Client Colours/name/backend and privacy gates everywhere. [REMOTE-CLIENT-SETTINGS](REMOTE-CLIENT-SETTINGS.md).
- Distinguish **configuration** from a consequential command (Add, Delete, Move, server folder Create). Those operations retain verification/confirmation and safety guarantees.
- Avoid extra save/apply gestures for independently valid preferences. Keep transactional exceptions specified in the Options architecture.
- Reuse currently shipped preferences and IDs without migration unless necessary. If migration is necessary, test it across process death and old installs. Keep existing secure credentials isolated.
- Preserve Compose state/focus, TalkBack labels, 44–48 dp controls, search, root footer, and the eight category cards. Do not expose a future setting just to fill a page.
- Do not equate an Options category or navigation shortcut with an implemented setting. UI capability and persistence must both exist.

For significant settings work, the portable [Settings Systems Engineering Skill](../skills/settings-systems-engineering/SKILL.md) supplies an executable inventory, scoping, UI, migration and evidence procedure. This document and Chunks' owner-approved Options specification remain authoritative over the generic Skill, which must never create a separate queue or settings store.

## Implementation decision and migration guards

Before extending the metadata foundation, make a bounded inventory of affected controls: stable semantic ID, owner store/key and all readers/writers, global/client/transfer scope, fresh-install versus existing-install default, explicit opt-out, effective-value provenance, override/reset behavior, canonical search location and runtime consumer. Classify each candidate as **preference, temporary view state, per-task override, consequential action, OS capability/status or composite editor**. Only persistent preferences and explicitly approved overrides belong in the typed settings value system. Do not add a toggle for a speculative ability or move a frequent contextual command into Options.

Choose the smallest conventional mechanism that fits the inspected code. AndroidX Preference, Compose with hoisted state, existing SharedPreferences/Keystore-backed repositories and DataStore are distinct options, **not a migration mandate**. `SettingsRegistry.kt` holds metadata only, and `DevicePreferences.kt` binds each registered device setting to its owning store; `ClientSettings.kt` registers every remote client setting that has a typed definition in `PortableNativeSettings.kt`, under a stable `client.` ID with the client's own name as its search alias, and reads its value only from that section's current report. Its control type (switch, choice, number or reported only) comes from the same definition, and a transfer's own settings have transfer scope. Finding one in Options opens the client's settings with that name already searched there; introducing a full generic renderer or new storage layer is justified only when a shipping user journey and demonstrated duplication require it. A page's category, visual component and search entry do not constitute a second store. A typed per-client definition may have separate *instances* keyed by exact immutable client ID. The effective resolver must name its supported precedence (never assume global → client → transfer is universally valid), expose provenance and reset only the selected override.

Where only placement changes, prefer zero storage migration. If semantics or keys change, test old populated values including **absent, explicit false, empty, and unknown values** before/after install upgrade; preserve explicit revocation of network metadata/artwork consent and keep credentials protected separately. A change that saves a preference locally must still verify any actual downstream engine/provider behavior before claiming success. Rapid edits, failed writes, invalid typed text and uncertain remote applies require truthful feedback and must not allow stale completions to win.

Prior-art basis (research, not an external implementation dependency): [Android settings hierarchy](https://developer.android.com/develop/ui/views/components/settings), [Compose state](https://developer.android.com/develop/ui/compose/state), [DataStore](https://developer.android.com/topic/libraries/architecture/datastore/), [VS Code configuration contribution points](https://code.visualstudio.com/api/references/contribution-points) and [Apple settings placement guidance](https://developer.apple.com/design/human-interface-guidelines/settings). These support reusable definitions and context-aware presentation; they do not require JSON Schema, a form generator, or a class per toggle.

## Incremental adoption

**Phase 0 (foundation, safe):** establish a small typed metadata registry and ordered page declarations for verified existing settings, with uniqueness, scope and placement tests. It is descriptive until wiring is implemented; *existing screens and stores remain authoritative*. No user-visible behavior claim.

**Phase 1 (one vertical slice):** choose ordinary media presentation toggles whose current stores and controllers already work. Bind registered definitions to existing store/controller flows, render via shared controls in the current Artwork & metadata category, and prove toggling/relaunch/reset/search/deep links. Refactor without duplicating default values in code. Test old behavior before replacing presentation.

**Phase 2 (broader catalog):** inventory each shipped setting against source paths, storage keys/defaults, scope, owning read/write, and tested status; migrate other simple toggles and choices by domain. Include per-client binding tests using two distinct remote profiles and the Local client. Keep credential screens and advanced rules as custom page entries.

**Phase 3 (composition):** allow all Options subpages to declare ordered setting IDs and specialist entries. Preserve the current eight categories and search aliases. The original `.torrent` file policy already has its global home at **Options → Downloads & storage → Add & files**; `OriginalTorrentHandlingChoice` edits it there and `OriginalTorrentHandlingSummary` renders a read-only summary in Universal Add. Preserve this ownership during registry adoption, including stored-value migration, the Archive default and separate destructive confirmation. Do not restore duplicate Add radios or let an Add draft silently override global policy.

## Local speed limits

| Placement | Scope and ownership | Resolution |
| --- | --- | --- |
| **Speed limits** in Options → Seeding & limits and Options search | Device-local `SPEED_LIMITS` shortcut and existing normal rate preferences in `LocalEngineHolder`. The calendar editor stores its profile and reviewed override together in `local-speed-calendar.json`. | An enabled calendar sets the effective limits during its resolved window. The reviewed normal-limits override expires with that window, and manual edits set the normal profile. The editor reports the current native readback separately from values saved for the next startup. |

## Local listening port

Options → Privacy & network → Local peer listening port and Options search refer to the same Local client preference. A reviewed port is saved immediately for the next native session. Port 0 lets Android select a port as before. A chosen fixed value disables native adjacent-port and automatic-port fallback. Check current listening port reads the existing engine without starting one.

## Local VPN required

Options → Privacy & network → VPN required and Options search (`VPN_REQUIRED`) refer to one device-local preference, `LocalVpnRequiredStore`, owned by `LocalVpnRequiredSettings` and applied through `LocalEngineHolder`. Default off. The saved choice is part of the engine's start settings. When it is on, or cannot be read, the engine starts bound to the addresses of the VPN that Android reports as Chunks' active network. When there is no such VPN, the engine starts held. Turning it on is saved before the engine changes, so a failed engine change leaves the setting on and transfers held. Turning it off changes the engine first and saves only after readback. It cannot be combined with the peer proxy: each refuses while the other is saved. Network changes are followed by `LocalVpnRouteMonitor` only while the setting is on. The panel reports the saved choice and the engine's readback separately. It does not claim to cover the VPN's own route, or traffic outside the Local engine's peer, tracker and web seed connections.

## Local anonymous mode

Options → Privacy & network → Anonymous mode and Options search (`ANONYMOUS_MODE`) refer to one device-local preference, the `anonymous-mode` key of `LocalEngineHolder`'s `local-engine` preferences, applied as libtorrent `anonymous_mode` in the engine's start settings. Default off. With a running engine a change is saved only after native settings read it back; if saving fails the engine is set back. Without an engine it is saved for the next start. The panel reports the saved choice and the running engine's readback separately. Its wording is limited to what `LocalAnonymousModeEngineTest` observes on the shipped engine: peers no longer get the client version string, public trackers get a generic User-Agent, while the peer ID still identifies libtorrent and private torrents' trackers still get the normal User-Agent. It never claims to hide the IP address or provide anonymity (O224).

## Required evidence before claiming complete

- Registry uniqueness, stable IDs, control type/scope, missing references, canonical homes, duplicate placements and intentional cross-page reuse.
- Existing preference value and default behavior identical before/after migration; immediate persistence after relaunch and rapid toggles.
- Two remote clients with distinct values (no cross-profile leakage), transfer overrides and reset semantics where applicable.
- Search to individual settings, screen-reader naming, back/focus, narrow handset and large text acceptance.
- Media privacy/consent off stops new online work; changing appearance does not mutate artwork retrieval policy.
- Regression checks on Add external intents, remote folder browser and torrent lifecycle. Compare test contracts with current UX before running expensive suites.

## Current code landmarks

- `OptionsCategories.kt` defines the eight visual/navigation categories and search synonyms.
- `MainActivity.kt` still dispatches route/shortcut choices explicitly.
- `media/MediaSettingsStore.kt` is an existing authoritative domain preference store.
- `OPTIONS-INFORMATION-ARCHITECTURE.md` governs category taxonomy, scope, persistence and immediate apply.

`SettingsRegistry.kt` is a **non-UI metadata catalog** for selected shipped preferences, not a second settings store, a replacement screen or evidence that the app has a schema-driven renderer. Continue according to the single ranked `WORK-QUEUE.md`; do not create a new development queue.

## Local tracker announces

`network.localTrackerPolicy` is one reviewed Local client choice under Privacy & network.
The settings registry and Options search expose the same label and aliases. The
Local engine holder reads the existing device preferences and compares the saved
policy, engine presence and effective settings again before committing. Six live choices and the initial DHT bootstrap list are saved together.
The bootstrap list uses the existing local-engine preference owner and the
key `tracker-dht-bootstrap-v1`. Empty or absent means library defaults.
Bootstrap changes apply to the next Local session. Changing a live tracker
option in the meantime preserves the currently running bootstrap list. Older settings retain all four tracker choices and leave
both additional DHT options off. Defaults restore first working tracker with fallback, UDP preference
on, ordinary lookups and replies, and no tracker restriction on DHT. Review explains the scope, including private
torrents. Cancel discards the draft. Reading or saving while stopped never starts a
session. A running engine must confirm the live pack and its original bootstrap list. An uncertain write prompts a
fresh review. Startup verifies the policy before exposing the session.

## Local web seed connections

`network.localWebSeedLimit` and Options search `WEB_SEED_LIMIT` lead to one
Local client setting in Privacy & network. LocalEngineHolder owns the integer
`web-seed-connections-per-transfer` in its existing local-engine preferences.
Use 1–20, default 3. Review the saved and running values and the effect on
all Local transfers. Cancel keeps the draft without changing either value.
The holder checks the same engine instance, saved preference and native
readback again before applying, restoring the prior setting on failure.
A stopped engine stays stopped. Startup sets and verifies the value before
restoring transfers. Details shows the running target alongside actual use.

## Local peer transports

Privacy & network and the `PEER_TRANSPORTS` search shortcut share
`network.localPeerTransports`. LocalEngineHolder owns one four-bit
`peer-transports-v1` value in the existing engine preferences. All four
directions default on. The editor requires an outgoing protocol, reads the
current engine and proxy constraints again before saving, and separates the
saved startup policy from the last verified running flags. Saving does not
start, restart or disconnect the engine. Reset goes through the same review.

The same editor stores `peer-handshake-mode` alongside the transport bits.
**Allow** accepts plaintext or Message Stream Encryption (MSE). **Prefer**
favours RC4 during MSE negotiation and still permits plaintext. **Require**
restricts incoming and outgoing BitTorrent peers to MSE with RC4 payloads.
It can reduce the number of compatible peers. Startup checks the native
policies, payload mode and preference together. A proxy still blocks
incoming connections and outgoing uTP.

In Details, **Show connected peers** reports each connection’s observed
flags at refresh. An MSE handshake can lead to a plaintext payload. These
legacy obfuscation modes provide neither anonymity nor authenticated
transport. HTTPS tracker certificate checks remain separate.

## Local peer exchange

Privacy & network and the `PEER_EXCHANGE` shortcut share
`network.localPeerExchange`. LocalEngineHolder reads `block-peer-exchange`
from the existing Local preferences. The default keeps per-transfer
settings. Confirming a block affects the next engine start, including
restores. Refresh separates the saved setting from the running policy.
Clearing the block never forces a saved per-transfer flag on.

### Count slow transfers in the Local queue

Seeding & limits → Queue activity → Slow transfers owns the next-start
choice. The client-scoped descriptor `queue.localCountSlow` searches for
queue exemptions. The existing Local engine preferences store
`queue-count-slow` as a Boolean. Absent or false preserves the library
default. True requests `dont_count_slow_torrents=false` at startup.
Review and confirm before saving. No active session changes. Queue activity
reports the running value independently. No migration, network request,
transfer identity or credential storage is involved.

### Automatic queue and peer settings on this device

Search Options by native name to open the matching editor. For example,
`checking_mem_usage` opens Queue activity and `strict_end_game_mode` opens
Connection preset. The 19 tuning descriptors and the existing slow transfer
choice point to the same next-start editors as the plain-language shortcuts.

Under **Seeding & limits**, open **Queue activity** or **Connection preset**.
Each editor shows the running settings separately from the saved settings.
Review the proposed group and save it for the next Local engine start.
The engine checks libtorrent's values before restoring jobs. Saving these
settings leaves current transfers running as they were.

| Editor | Setting | Default | Range or alternative |
| --- | --- | --- | --- |
| Queue activity | Priority when the overall limit binds | Downloads first | Seeds first |
| Queue activity | Slow download and upload thresholds | 2,048 B/s each | 0–1,048,576 B/s each. Zero disables that exemption |
| Queue activity | Inactivity delay | 60 s | 5–600 s |
| Queue activity | Automatic queue interval | 30 s | 2–300 s |
| Queue activity | File checking target | 256 blocks | 64–1,024 blocks of 16 KiB per checking transfer. Whole pieces and native minimum reads can exceed the target. |
| Peer tuning | Connection attempts per second | 30 | 1–100 |
| Peer tuning | Connect timeout | 15 s | 5–60 s |
| Peer tuning | Peer reconnect delay | 60 s | 10–600 s, multiplied by one plus the current failure count |
| Peer tuning | Peer failure limit | 3 | 1–10 failures before skipping a peer. A successful connection resets the count and rediscovery outside DHT can lower it. |
| Peer tuning | Outgoing TCP source ports | Automatic (0 and 0) | First and last inclusive, at least 16 ports within 1024–65535. Narrow ranges can prevent reconnects. |
| Peer tuning | Peer DSCP | 1 (Lower Effort) | 0–63, including web seeds. 0 requests no marking. Actual treatment depends on the network. |
| Peer tuning | DHT upload limit | 8,000 bytes/s | 1,024–1,048,576 bytes/s on average. Does not enable discovery. |
| Peer tuning | Include estimated TCP/IP overhead in rate limits | On | On or off |
| Peer tuning | Apply global limits to LAN peers | Off | At next start include private-network and loopback peers in global speed, connection and upload-slot limits. Peer bans and discovery permissions stay independent. |
| Peer tuning | Idle peer timeout | 120 s | 60–600 s |
| Peer tuning | Known peers per running transfer | 3,000 | 500–10,000 including disconnected peers |
| Peer tuning | Known peers per paused transfer | 1,000 | 50–3,000 up to the running limit |
| Peer tuning | Mixed TCP and uTP traffic | Balanced | Prefer TCP |
| Peer tuning | Piece selection | Standard | Prefer partial pieces |
| Peer tuning | Per-peer request window | 3 s | 1–10 s |
| Peer tuning | Whole-piece threshold | 20 s | 0–60 s. Zero disables the preference |
| Peer tuning | Nearby piece grouping | Standard | Group nearby pieces in 4 MiB regions |
| Peer tuning | Duplicate requests | Strict end game | Allow earlier duplicates |
| Peer tuning | Upload slots | Fixed by preset | Rate-based |
| Peer tuning | Seeding preference | Rotate peers in turn | Prefer faster uploads or peers starting or finishing |

The inactivity delay controls how long a slow job takes to qualify for an
exemption. The queue interval controls periodic slot reassessment. A slow
job can still occupy an overall slot. Rate-based upload slots can exceed
the preset count while upload speed limits remain in effect. Changing the
traffic balance leaves transport permissions and proxy selection intact.

If a torrent is added stopped because capacity is full or uncertain, review
**Start** in **Transfers**. For a magnet, the engine checks capacity when
metadata arrives. The file choices survive a queue hold. Freeing a slot
does not start a manually held job.

### Stopped swarm comparison

In **Downloads & storage**, clear the Options search and choose **Allow stopped swarm
comparison**. This device-local opt-in defaults to off. Open the incomplete
transfer in Details and choose **Find sources for this download** while it
runs, or **Compare stopped swarms** → **Find stopped sources** when stopped.
Search checks metadata and piece records for up to 32 stopped jobs and
shows up to 32 matching files. A single source can offer several choices.
Metadata search supports public jobs up to 64 GiB, 8,192 pieces and 32
wanted files. Multi-file destinations support search only. A v1 member
needs independent piece boundaries. Virtual padding cannot stand in for
file data. A possible byte count is an estimate.

To select a running source, enter its full hash or magnet. For two running
single-file downloads up to 64 GiB each with complementary verified pieces,
choose **Stop source for byte check**. Refresh and search again. A complete
single-file seed up to 64 GiB can stay active during comparison.

Check the selected source bytes before choosing **Stop destination for
comparison**. Review both jobs and folders again after stopping. Comparison
and recovery require a single-file destination and a source file no larger
than 64 GiB each. Creating an independent copy and switching the destination
requires a separate decision. Resume stopped jobs manually. Active piece
injection and automatic copying remain disabled.

### Checking a saved Local record

In Details, select **Check full infohashes**, then **Check saved recovery
record**. This compares the saved identity and folder with the current
registration. It reports saved piece claims and layout state. If both
priority lists are complete it compares the file choices, omitting padding.
A share-mode warning means ignored files may reflect a temporary native
choice. The original priorities cannot be inferred from those entries.
Use **Recheck files** to verify the payload on disk.

## aria2 defaults for future additions

The aria2 client limits screen reads and edits daemon defaults for new jobs. Existing transfers retain their own settings. Each review changes one reported key and checks the remaining settings and queue. Restarting the daemon can reset these values.

| Native keys | Supported values |
| --- | --- |
| `max-download-limit`, `max-upload-limit` | 0 to 2,147,483,647 bytes/s per job, zero unlimited |
| `bt-max-peers` | 0 to 10,000 per torrent, zero unlimited |
| `split` | 1 to 16 connections per file |
| `max-tries` | 0 to 1,000 attempts, zero unlimited |
| `retry-wait` | 0 to 600 seconds, positive enables HTTP 503 retries |
| `timeout`, `connect-timeout` | 1 to 600 seconds |
| `bt-tracker-timeout`, `bt-tracker-connect-timeout` | 1 to 600 seconds for new torrents |
| `max-connection-per-server` | 1 to 16 connections per host per download |
| `bt-stop-timeout` | 0 disables the timeout. Chunks offers 1–604,800 seconds of zero download speed before a new torrent stops. |
| `enable-http-keep-alive` | Allow HTTP connection reuse for new jobs. |
| `ftp-reuse-connection` | Allow FTP control connection reuse for new jobs. |
| `bt-request-peer-speed-limit` | 0 to 2,147,483,647 bytes/s below which aria2 can seek more peers |
| `lowest-speed-limit` | 0 to 2,147,483,647 bytes/s, zero disables disconnection of slow sources. Does not affect BitTorrent. |
| `max-file-not-found` | 0 to 1,000 HTTP or FTP missing file responses before receiving data, zero disables the threshold |
| `min-split-size` | 1 to 1,024 MiB in bytes. A range must be at least twice this size to split. |
| `seed-ratio` | 0 to 1,000 with up to two decimals. Chunks writes canonical text such as `1.5`. 0 seeds regardless of ratio. Other reported text stays unavailable. |
| `seed-time` | 0 to 525,600 whole minutes, only when aria2 already reports it. 0 stops new torrents at completion. aria2 cannot unset the key, so Chunks never adds it. |
| `bt-require-crypto` | Off or on. On refuses peers without an encrypted handshake. |
| `bt-min-crypto-level` | `plain` (handshake only) or `arc4` (all peer traffic). `bt-force-encryption` is not offered: it changes this key too. |
| `enable-peer-exchange`, `bt-enable-lpd` | Off or on, for torrents that are not private |
| `bt-prioritize-piece` | None, beginning, end, or both ends of each file, at aria2's own 1 MiB. aria2 does not report the key until it was set once; Chunks shows that as None. A custom size stays unavailable. |
| `bt-tracker-interval` | 0 to 86,400 seconds. 0 follows the tracker. |
| `file-allocation` | `none`, `prealloc`, `trunc` or `falloc` |

The shared `bt-max-open-files` limit covers multi-file BitTorrent and Metalink jobs across the daemon. Chunks offers 1 to 1,024 files only while all jobs are paused.

Existing native values above the edit range for per-job speeds, peers, split count and attempts remain visible. Review warns when Chunks cannot restore a higher value.

## aria2 transfer limits

Details → Review transfer limits is the only editor for these live overrides on
a verified aria2 1.37.0 BitTorrent registration. The daemon owns all values.
Chunks stores no local default or copy. Zero removes a bandwidth or peer cap.
Daemon-wide caps still apply across all transfers. A restart or removal can
discard the override. Read the current values again after reconnecting.

| Native ID | Scope and range in Chunks | Meaning |
| --- | --- | --- |
| `max-download-limit` | Transfer, 0–2,147,483,647 bytes/s | Download cap alongside shared download capacity |
| `max-upload-limit` | Transfer, 0–2,147,483,647 bytes/s | Upload cap alongside shared upload capacity |
| `bt-max-peers` | Transfer, 0–10,000 peers | Peer ceiling, independent of bandwidth |
| `bt-request-peer-speed-limit` | Transfer, 0–2,147,483,647 bytes/s | Below this speed aria2 can seek more peers. Zero disables the threshold. |
| `seed-ratio` | Paused torrent, 0–1000 in hundredths | Zero ignores ratio. The first applicable time or ratio limit ends seeding. |
| `seed-time` | Paused torrent, 0–525,600 minutes when present | Zero disables seeding after completion. An absent option cannot be restored. |
| `bt-stop-timeout` | Paused torrent, 0–604,800 seconds | Stop after download inactivity. Zero disables this timeout. |
| `bt-tracker-connect-timeout`, `bt-tracker-timeout` | Paused torrent, 1–600 seconds each | Tracker connection and response timeouts |
| `max-tries`, `retry-wait` | Paused torrent with wanted HTTP(S) web seed | 0–1000 attempts (0 unlimited), 0–600 s delay (positive enables 503 retries) |
| `connect-timeout`, `timeout` | Same web seed scope | Connection and response timeouts, each 1–600 seconds |
| `bt-remove-unselected-file` | Paused torrent, turn off only | Preserve skipped files at completion. Excluded from import and export. |

The typed `Aria2TransferLimit` definitions use `getOption` and the two
aggregate fields from `getGlobalOption`. The existing Details receipt owner
and `ClientSettingEdit` authorize a single `changeOption` after fresh review.
Confirmation requires reading the requested value and unchanged companion
settings from the same active, paused or waiting registration. Waiting transfers must retain their reviewed native position. An uncertain request
requires a read-only check. No automatic replay or implicit daemon-wide edit.

Evidence lives in `Aria2ReadOnlyRpcTest`, `ProtocolClientOperationsPanelTest`
and the `InstalledAria2QueueTest` relay. The relay independently checks the
two other torrent registrations and the restored values. Readback proves
configuration only. Actual throughput and peer counts depend on the swarm.

## Interface colours

`display.interfaceColours` holds only the chosen colours, as `ROLE=HUE` pairs in a fixed order; empty means the theme's own. `display.ratioColours` turns ratio colours on or off. `ColourChoices` owns both, and an import is refused when it names an unknown role or hue. Client colours are not part of either.

## Transfer cards, footer and naming reminder

`InterfaceDisplay` owns five switches in the appearance store: `display.clientStripe` and `display.clientName` (both on), `display.footerColoured` (on), `display.footerHighlight` (off) and `display.namingReminder` (on). They are independent, apply at once and travel with a setup file. Hiding the stripe and the name never removes the client from what a screen reader says.

## Queue slots, rolling warning, order defaults and client colours

These device settings are registered and bound in `DevicePreferences`, so export, compare and reset cover them. Their stores and editors are unchanged. `queue.slots.*` reads and saves the count used at the next engine start; `default` leaves libtorrent's own number, and `-1` means unlimited. Changing a running queue stays with its reviewed activity control. `downloads.finishInOrder.*` has one three-way value per kind of content (general default, on, off). Turning `downloads.rollingWarning` off, or changing which networks it counts, clears its history as the existing control does.

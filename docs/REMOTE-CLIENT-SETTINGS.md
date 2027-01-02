# Remote client settings

**Owner-approved extension 2027-01-01 (FI06/FI07/FI13/FI18):** [native rule and search parity](FUNCTIONAL-COMPLETENESS-AND-INTELLIGENT-USABILITY.md) requires supported native feed/rule read/edit with daemon-side execution, existing native search/plugin selection/control, exact queue reorder, and targeted remaining known capability/workflow parity. Reuse typed setting/capability/readback and shared Discover owners; distinguish native vs Chunks authority, no arbitrary RPC/plugin installation, fake capability or mutation from search. Verify each supported exact client/version and preserve unsupported/unknown status.

**Owner-authorized implementation convergence (2026-12-22):** Deliver missing native setting families using typed registry/domain bindings and the shared guarded/portable edit lifecycle, not another bespoke load/review/compare/settle screen. Keep exact version-specific unit, zero/unlimited, capability and readback semantics in native client adapters (O121/O150 and applicable native gates). See the [existing-owner convergence map](ARCHITECTURE.md#converge-existing-product-owners-during-functional-completion-2026-12-22); this clarifies implementation of the same existing requirements, not new release scope.

**Binding owner direction, 2026-11-30.** Comprehensive capability-qualified native configuration of every adopted supported remote client is required; rTorrent, Transmission, qBittorrent and Deluge are established adapters, and additional candidates acquire settings support only after native capability proof. [#2264](https://github.com/gamesbyian/Chunks/issues/2264) tracks closure; [WORK-QUEUE](WORK-QUEUE.md) alone orders work. Specification, not implementation evidence.

## Authority and scope

Distinguish Chunks-owned preferences and Add overrides, actual native client configuration, and separately authorized host administration. The remote client is the source of truth. Changes affect that client outside Chunks; distinguish live-only, persisted, restart-required and unknown persistence. No shadow configuration, automatic upload of defaults, arbitrary RPC, shell, configuration-file editor, host firewall/VPN, package or user administration. Remote unpackers remain independent; Chunks archive extraction/publication/cleanup is Local Device only. Ordinary remote file management remains separate.

## Reconnect a saved client for settings

In Connections, select **Settings** on the saved account. For a disconnected
Transmission, qBittorrent, Deluge or aria2 client, choose
**Speed, queue and network**, unlock if prompted and select **Reconnect for settings**. Chunks makes a
read-only inventory request for that account. A complete, current response
opens its usual settings here. A failed check leaves the editors closed.
The check does not replace the active connection, save credentials or change
a setting. Closing this panel discards its verification. BiglyBT has its
own inventory check under **Review BiglyBT settings**.

## Organization and navigation

Keep the eight root Options categories. Connections → exact profile → Settings → Speed, queue and network opens the authoritative index. Options → relevant existing category → named client and Search options reach the same settings instances. Options → Connections also reaches the full index. Back restores origin, query, scroll and focus. Local-only hides remotes; remote-only hides Local engine options; combined distinguishes Chunks-wide, Local and each remote.

Use consistent subordinate category order: Downloads & storage; Speed & bandwidth; Queue management; Seeding; Connections; BitTorrent & privacy; Advanced. Reuse existing root Downloads & storage, Seeding & limits, Privacy & network and Connections routes. Local follows semantic categories where applicable without rebuilding working owners. Omit empty categories and unsupported controls; explain limitations where relevant. Client-specific options belong in their semantic category, not automatically Advanced.

Canonical Chunks labels plus accurate native labels/category paths and aliases preserve familiarity. Optional native-label-first presentation is not a separate layout. Index both vocabularies, historical labels and protocol names. Preserve semantic differences, units, unlimited encodings, actions and persistence. Allow intentional additional fully editable placements wherever native familiarity or Chunks tasks justify them. All occurrences share identical definition, exact-client instance, live value, pending/error and readback state. Generate reciprocal navigable **Also found in …** references automatically from available placements. Search deduplicates by setting ID plus exact client, lists locations and defaults to canonical home. Cross-links retain client and return context; no locked-profile disclosure.

Use existing Client Colours prominently, persistent profile name, backend label, accent and truthful connection state on index, nested pages, search, duplicate placements, edits, status/error and confirmations. Text identity and meaningful disambiguators remain when colours are off or labels duplicate; respect contrast, TalkBack and privacy. No new colour system. Switching profiles never transfers drafts, pending writes or stale callbacks.

## Capability inventory

**Implementation economy:** use the existing typed registry and versioned upstream API definitions (including maintained client wrappers and actual native settings sources). Generate or batch allowlisted descriptor tables/mappings from structured upstream definitions when they reduce repetitive Kotlin work; hand-map semantic exceptions and preserve stable IDs, terminology, permissions, units, capability/version checks, redaction, persistence and exact readback. No generic arbitrary RPC/settings writer, blind reflection over the full response, automatic writes or second registry. Reuse the existing renderer, search and editor; admit only safely supported definitions. See [reuse-first policy](ACCELERATED-DEVELOPMENT.md#reuse-first-implementation).

Inventory documented and observed native configuration by backend/version/provider: qBittorrent application preferences, Transmission session get/set, Deluge core config with exact daemon routing, allowlisted legacy/modern rTorrent XML-RPC. These are starting points, not proof. For each key/group record native name/path, stable ID, placements, type/range/units/unlimited encoding, dependencies, permissions, capability, persistence, consequences, redaction and actual readback/effect. Classify writable, read-only, unsupported/refused, dangerous/out-of-scope or unresolved. Aim for all safely supportable ordinary settings; unresolved is work, not completion. Explain exclusions and native UI alternatives.

Inventory default/incomplete destinations, allocation/cache, global and alternative bandwidth/scheduling, download/upload/total queue, ratio/time/idle/completion policies, peers/connections, port/interface, DHT/PEX/LSD/encryption, tracker/proxy/privacy, automatic torrent management/categories, advanced and safe plugin-exposed ordinary settings where independently proven. No remote unpacker control; secret-bearing or access-changing settings require separate proven authority, otherwise refuse. Do not expose secrets in logs, search or backup.

### Bandwidth discovery on disposable clients

These observations apply to the listed versions. Each fixture ended with its initial inventory. Native settings edits and restoration in the discovery fixtures do not establish Chunks write authority, restart persistence, installed navigation or protected-provider capability.

| Backend and version | Native observation | Binding disposition |
| --- | --- | --- |
| Transmission 3.00 and 4.0.5 | Projected `session-get` returns `units.speed-bytes`, normal limit values and enabled flags, and alternate values and mode in one authenticated response. A disabled normal limit retained its configured value. The fixture returned 1000 bytes per speed unit. | Typed adapter readback merged in [#2275](https://github.com/gamesbyian/Chunks/pull/2275). Scheduler, persistence and additional server versions require separate evidence. |
| qBittorrent 4.6.3 | `transfer/downloadLimit`, `transfer/uploadLimit` and `transfer/speedLimitsMode` report the effective mode and rates. The effective limits changed from 72,704/44,032 to 19,456/11,264 B/s when alternate mode was enabled. A field argument to `app/preferences` still returned 202 fields. Submitting byte values below 1024 was observed to yield 1024 B/s for the tested values. | The adapter’s separate effective-bandwidth observation corroborates two bounded reads of mode and both active rates. Distinct normal and alternate values were verified with an authenticated disposable 4.6.3 daemon. Separate GETs provide corroboration only. **Configured rates (2026-12-02):** `app/preferences` cannot be narrowed and also returns stored proxy, mail and DynDNS passwords, so the adapter parses it with the exact unique-key reader under a 256 KiB bound, keeps only `dl_limit`, `up_limit`, `alt_dl_limit` and `alt_up_limit` as whole-KiB integer bytes/s (upstream getters return stored KiB × 1024; 0 is unlimited) and never retains, logs or quotes the reply. Two corroborated effective reads bracket it and the active mode's configured pair must equal them, so units and mode are observed. A disposable 4.6.3 daemon returned 72,704/44,032 normal and 19,456/11,264 alternate in both modes, and a 0 alternate upload as unlimited; wire tests refuse disagreement, a mode change across the read, non-KiB, negative, non-integer, duplicate, missing, non-object and oversized replies. Scheduler state, persistence and writes require separate evidence. |
| Deluge 2.1.2.dev0 | Authenticated `core.get_config_values` through the selected daemon returned only `max_download_speed` and `max_upload_speed`. It retained fractional values 73.5/47.25 and distinct configured encodings -1.0/0.0. | Typed narrow read merged in [#2275](https://github.com/gamesbyian/Chunks/pull/2275), retains both encodings and converts only whole bytes without rounding. A two-daemon authenticated fixture observed different settings and refused a stale daemon after the shared slot switched. Effective traffic and persistence remain separate. |
| rTorrent 0.9.8 / libTorrent 0.13.8 | The two no-argument `throttle.global_down.max_rate` and `throttle.global_up.max_rate` getters in one `system.multicall` returned integer bytes/s, including 72,704/44,032 after the disposable explicit KiB setter. The nominal byte setter rounded 72,703 to 71,680 B/s. Both reported zero after restoration. The tested `get_download_rate` and `get_upload_rate` calls faulted. | Modern allowlisted typed readback merged in [#2275](https://github.com/gamesbyian/Chunks/pull/2275), exercised through authenticated HTTP and SCGI. Legacy aliases, permission restrictions, persistence and provider variants require separate evidence. |

The read-only bandwidth view in **Connections → Settings → Speed, queue and network** uses the verified profile's existing privacy scope and Client Colours. Opening it reads the current limits from the exact client. All four clients show configured values; qBittorrent's are corroborated by its active mode, and only if that read is refused does it fall back to the active mode and effective rates. Transmission requires a fresh authentication challenge for each settings read.

**Managed bandwidth writes (all four remote clients; 2026-12-02).** `ClientBandwidthEditor` is the one client-wide edit workflow: the person reviews one field's new value (a whole number of the client's own speed step, or Unlimited where the client can express it), a fresh read must equal the reviewed observation, exactly one write of that field's native keys is sent under the write-owner fence, and Verified requires a fresh read showing that field as requested with every other field and the alternate mode unchanged. Outcomes are Verified, Unchanged (nothing sent), ChangedSinceReview (nothing sent), Refused, Pending and Uncertain; every outcome is followed by a fresh read and nothing is re-sent. Native keys: qBittorrent `app/setPreferences` with one of `dl_limit`/`up_limit`/`alt_dl_limit`/`alt_up_limit` in bytes/s (0 unlimited); Transmission one `session-set` of only the changed `speed-limit-*`/`*-enabled`/`alt-speed-*` keys in its reported speed unit (Unlimited turns the limit off and keeps the saved value); Deluge one `core.set_config` of `max_download_speed` or `max_upload_speed` in KiB/s (-1 unlimited) through the selected daemon; rTorrent one `throttle.global_down.max_rate.set_kb` or `throttle.global_up.max_rate.set_kb` in whole KiB/s (0 unlimited) after the write authentication preflight. The local 0.9.8 daemon stored `set_kb 71` as 72,704 B/s and floored a 72,703-byte setter call to 71,680, so only whole KiB is offered; an XML-RPC fault is a processed refusal and any other failure stays uncertain. Real disposable daemons (Transmission 4, qBittorrent 4.6.3, Deluge 2.1, rTorrent 0.9.8 behind nginx authentication) verified single-field writes, a stale-review refusal, alternate edits where supported, and exact restoration; `NativeBandwidthEditTest` drives the review, Apply, Cancel and changed-since-review paths on the screen. The installed protocol lanes perform the change through the screen on disposable Transmission, qBittorrent and Deluge daemons. An independent witness reads it back and the original is restored exactly; the lanes require the `native-bandwidth-edit-verified-and-restored-<kind>` stage ([#2307](https://github.com/gamesbyian/Chunks/pull/2307)). This is emulator evidence. The earlier `local-document` reds are an unrelated intermittent ([#2302](https://github.com/gamesbyian/Chunks/issues/2302)). Legacy rTorrent setter aliases, SCGI-only and ruTorrent-restricted providers still need separate evidence.

**Queue limits (Transmission, qBittorrent, Deluge; 2026-12-02).** The second settings family uses the same workflow, now the generic `ClientSettingEdit` that `ClientBandwidthEditor` also delegates to. Observed native shapes on disposable daemons:

| Client | Native keys | Semantics |
| --- | --- | --- |
| Transmission 4.0.5 | `download-queue-enabled/size`, `seed-queue-enabled/size` | Each queue has its own switch and keeps its size while off. There is no overall limit, and 0 is not offered. |
| qBittorrent 4.6.3 | `queueing_enabled`, `max_active_downloads/uploads/torrents` in `app/preferences` | The master switch is edited on its own, with reviewed on/off and one `queueing_enabled` key; -1 means unlimited. `max_active_checking_torrents` is shown and edited only when the daemon reports it; other clients refuse a checking limit before sending. Read through the same allowlisted, exact preferences reader. |
| Deluge 2.1 | `max_active_downloading/seeding/limit` via `core.get_config_values` / `core.set_config` | -1 means unlimited, read through the selected daemon. |

For Deluge, Review and Apply each need two consistent, bounded reads of the selected daemon’s whole queue. The preview summarizes reported states, shows up to 12 names and separates automatic management preferences from current activity. A paused job can still have automatic management configured. The guard compares all entries including position, name, time added, daemon locator, state, completion and management preference. Unsupported reports and drift block submission. This does not predict the next admission or provide atomic server-side compare-and-set. A disposable Deluge 2.2.0 daemon reported both Paused and Downloading with automatic management configured and accepted independent changes and exact restoration of all three limits.

**Saved queue sizes.** Transmission reports the stored size even when a queue is off. Its portable report includes a separate saved count for each disabled queue with a positive size. If the destination still limits that queue, first review turning off the limit. Continue the comparison and review the saved count on its own. Only the size is written. Verification requires the queue to remain off. A disposable Transmission 4.1.5 instance confirmed download counts 5 → 7 → 5 and seed counts 10 → 7 → 10 while disabled, then restored the original switches.

**Slow transfers.** A reported Boolean `dont_count_slow_torrents` on qBittorrent or Deluge or `queue-stalled-enabled` on Transmission controls the exemption. Transmission also needs a positive `queue-stalled-minutes` value. Review the current queue before changing the switch. Exempting slow transfers can free slots for waiting jobs. The portable queue report carries the switch and a separate Transmission interval. Each requires its own review. A disposable Transmission 4.1.5 daemon verified 30 to 47 minutes and restoration without changing exemption or slot limits. Independent empty-queue RPC checks changed and restored the switch with other limits unchanged on Transmission 4.1.5, qBittorrent 5.1.0 and Deluge 2.2.0. Active-job transitions remain to qualify.

rTorrent has no queue and reports none. Real-daemon interop changed each limit, refused a stale review and restored the original exactly. JVM tests cover representability, the side-effect Pending case and the screen review/Apply flow. The installed tier is not claimed (#2302).

**Seeding limits (Transmission, qBittorrent, Deluge; 2026-12-02).** These are the third family on `ClientSettingEdit`. Each client's own action at a limit is shown and never changed here. A limit can always be turned off. It can be set or tightened only when that action does not remove transfers: stop and super-seed are allowed, while remove job, remove job and files, and unknown actions are refused, so that Chunks never makes a client delete or drop seeding transfers sooner.

| Client | Native keys | Semantics |
| --- | --- | --- |
| Transmission 4.0.5 | `seedRatioLimit(ed)`, `idle-seeding-limit(-enabled)` | The client stops the transfer at a limit. Each limit keeps its saved value while off. |
| qBittorrent 4.6.3 | `max_ratio(_enabled)`, `max_seeding_time(_enabled)`, `max_inactive_seeding_time(_enabled)`, `max_ratio_act` | The upstream setter reads the value from the **same** request when `*_enabled` is true, and an absent value becomes 0, which would act on every seeding transfer. Enabling therefore always sends the pair; turning off sends only the switch and stores -1. Action values: 0 stop, 1 remove, 2 super-seed, 3 remove with files. |
| Deluge 2.1 | `stop_seed_at_ratio`, `stop_seed_ratio`, `remove_seed_at_ratio` | Only the stop-at-ratio limit is shown. `share_ratio_limit` and the seed-time keys rotate the queue rather than stop seeding. |

Ratios are compared as exact decimals and offered with at most two decimals. rTorrent has no native seeding limits. Real-daemon interop set each limit, refused a stale review and restored the original exactly. JVM tests cover the removal-action guard, ranges, decimal readback, an action change, and the screen offering only Off when the client removes transfers with files. Chunks Smart Seeding rules remain separate, and the screen says so.

**Network & peers (Transmission, qBittorrent, Deluge; 2026-12-02).** This is the fourth family on `ClientSettingEdit`. DHT, peer exchange, local peer discovery and automatic port forwarding are on/off switches, and the overall and per-transfer peer-connection limits are counts. The listening port and encryption are shown read-only: changing either can make the client unreachable or refuse peers, so each needs its own reviewed qualification. Enabling a discovery switch states in the review that the client will find and announce to more peers. Any change to the port or encryption during an edit prevents Verified.

| Client | Native keys | Semantics |
| --- | --- | --- |
| Transmission 4.0.5 | `dht-enabled`, `pex-enabled`, `lpd-enabled`, `port-forwarding-enabled`, `peer-limit-global/per-torrent` | Peer limits are always positive numbers, so Unlimited is not offered. |
| qBittorrent 4.6.3 | `dht`, `pex`, `lsd`, `upnp`, `max_connec(_per_torrent)` | -1 means unlimited. Read through the same allowlisted, exact preferences reader. |
| Deluge 2.1 | `dht`, `utpex`, `lsd`, `upnp`, `max_connections_global/per_torrent` | -1 means unlimited. The port is shown only when both `listen_ports` entries agree. |

rTorrent 0.9.8 exposes `protocol.pex`, `throttle.max_peers.normal`, `network.port_range`, `throttle.max_uploads` and `throttle.max_downloads`. The slot counts are independent defaults for newly loaded transfers. Each reported count from 1 to 65,535 enables its own reviewed edit and portable restoration. Connection presets leave download slots alone. Zero, faults and unrepresentable counts leave the slot edit unavailable. Separate SCGI checks for both defaults on 0.9.8 and 0.16.17 verified that a stopped transfer retained 50 slots while a later one inherited 7, then restored the default to 50. DHT mode and encryption have setters but no getters, so they cannot be read back and are not offered. Chunks therefore offers peer exchange and the per-transfer peer limit (which applies while downloading; `throttle.max_peers.seed` is separate), and shows the port only when the range is a single port. Reads use one allowlisted read-only multicall; writes (`protocol.pex.set`, `throttle.max_peers.normal.set`, `throttle.max_uploads.set` and `throttle.max_downloads.set`) take the write authentication preflight. Real-daemon interop, including rTorrent behind nginx authentication, flipped every switch both ways, set and restored every peer limit, tried Unlimited where it is expressible, refused a stale review and restored the original exactly.

The separate defaults `throttle.min_uploads` and `throttle.min_downloads`
accept zero through the matching slot maximum. Zero specifies no minimum.
Raise the maximum before restoring a higher minimum. Lower the minimum
before restoring a smaller maximum. An unknown or inconsistent pair prevents
editing that direction. Existing transfers retain their own slot settings.

**Seed peer default.** The rTorrent network editor and portable report preserve `throttle.max_peers.seed` separately from the normal peer ceiling. A native −1 keeps the normal limit. A positive setting must respect the effective seed minimum. The editor uses `throttle.min_peers.normal` when `throttle.min_peers.seed` is −1. A fault or ambiguous value leaves this edit unavailable. Presets leave the seed setting alone.

Disposable 0.9.8 and Debian 0.16.17 XML-RPC daemons both accepted 151 and restoration to −1. A newly loaded one-byte file that became complete on its initial hash check kept 200 peers. Reopening a session with the job already complete used 151 when launched with that setting and 200 when launched with −1. This checks the daemon's loading behavior. It does not establish persistence of a runtime edit or an immediate change to existing seeds. In 0.16.17 see `src/core/download_factory.cc` for completed registrations and `src/core/download_list.cc` for the transition when the current peer maximum still equals the normal default.

**Download defaults (Transmission, qBittorrent, Deluge; 2026-12-02).** This is the fifth family on `ClientSettingEdit`. The editable switches are paused start for new transfers, whole-transfer disk reservation and the unfinished-file suffix. The default folder and the secondary folder (incomplete or move-on-completion) are shown read-only, because writing a folder needs a reviewed Place check first. Chunks sends an explicit Start choice with every Add, so the client's paused-start default affects only transfers added from elsewhere, and the screen says so. rTorrent offers its default folder (`directory.default`) and disk space reservation (`system.file.allocate`) through the same editor; both last until rTorrent restarts unless `rtorrent.rc` sets them.

**Transfer download defaults** copies only reported switches for the same client family. Compare paused start, disk reservation, unfinished-file suffix and queue placement where supported. Review and apply one difference at a time. Neither folder, the account nor its credentials enter the portable format. The [qBittorrent suffix switch](https://github.com/qbittorrent/qBittorrent/blob/release-5.1.0/src/base/bittorrent/sessionimpl.cpp#L769-L778) can immediately rename existing incomplete files across the client. The confirmation discloses this before either a manual or imported change.

| Client | Native keys |
| --- | --- |
| Transmission 4.0.5 | `start-added-torrents` (inverted), `rename-partial-files`; folders `download-dir`, `incomplete-dir(-enabled)`. Preallocation is not offered. |
| qBittorrent 4.6.3 | `start_paused_enabled`, `preallocate_all`, `incomplete_files_ext`; folders `save_path`, `temp_path(_enabled)`, read through the existing allowlisted exact reader. |
| Deluge 2.1 | `add_paused`, `pre_allocate_storage`; folders `download_location`, `move_completed(_path)`. There is no partial-file suffix. |

rTorrent reports nothing for this family here. Real-daemon interop flipped the original switches both ways, refused a stale review and restored the original exactly.

When reported as a Boolean, qBittorrent’s `add_to_top_of_queue` and Deluge’s `queue_new_to_top` control default placement for new transfers. The review sends one setting, leaving the current order alone. Native queueing and explicit client overrides can affect placement. The additional switch has separate adapter tests.

**Speed schedule (Transmission, qBittorrent; 2026-12-02).** This is the sixth family on `ClientSettingEdit`. The alternative-speed schedule's switch, start time, end time and days are each editable as one reviewed field, in the client's own time zone. Transmission uses `alt-speed-time-enabled`, `-begin` and `-end` (minutes after midnight) and a `-day` bitmask with Sunday as the lowest bit. qBittorrent uses `scheduler_enabled`, `schedule_from/to_hour/min` and `scheduler_days` (0 every day, 1 weekdays, 2 weekends, 3 to 9 Monday to Sunday). Malformed day values are refused rather than guessed. Turning the schedule on is reviewed with the exact window it will apply. Deluge's scheduler is a plugin and rTorrent has none; neither shows a schedule. Day choices offered on both clients are every day, weekdays, weekends or one day. Transmission writes the matching bitmask; qBittorrent writes its enum, and any other multi-day set is refused there. qBittorrent 4.6.3 ignored `schedule_from_hour` sent alone, so a time is always sent as its hour and minute pair. Real-daemon interop flipped the switch both ways, moved the start and end, changed the days (two days on Transmission, weekends on qBittorrent), refused a stale review and restored the original exactly.

**Schedule effect and the speed mode (O037/O043; 2026-12-10).** Real-daemon interop also proves that the daemon itself applies a reviewed window. With a window covering now, Transmission 4.0.5 and qBittorrent 4.6.3 each reported their alternative limits active at the first poll. With a window that starts an hour from now, Transmission switched back at once and qBittorrent within about 30 seconds (`schedule_effect`). The interop run also found that turning the schedule off does not switch a client back to its normal limits. **Switch to normal limits now** / **Switch to alternative limits now** in Speed & bandwidth (`ClientSpeedModeEditor`, the seventh `ClientSettingEdit` family) changes the mode as one reviewed, exact write and verifies that every limit is unchanged. Transmission writes `alt-speed-enabled`. qBittorrent writes `transfer/setSpeedLimitsMode` (present on 4.6.3, WebAPI 2.9.3); a qBittorrent without it answers 404 and is refused. Its `toggleSpeedLimitsMode` is never used, because a replayed toggle lands on the wrong mode. Both panels explain that the schedule switches again at the window's next edge. Tests `ClientSpeedModeEditorTest`, `SpeedModeWireTest`, `NativeBandwidthEditTest`, interop `speed_mode` and `schedule_effect`; controls `speed-mode-sent-as-toggle` and `speed-mode-limits-unchecked` KILLED.

**Peer port, network and encryption (O041; 2026-12-25).** `ClientPeerBinding`, `PeerBindingEditor` and `PeerBindingSettings` change what a client uses for traffic with peers, one reviewed setting at a time. They never change the address Chunks uses to reach the client.

- **Transmission**: the peer port, a random port at each start, and the encryption rule. Its RPC has no network choice.
- **qBittorrent**: the peer port, the encryption rule, one network from the server's own list, and one of that network's addresses. The network cannot change while an address of the old one is still set. A chosen network that is no longer on the server is shown as missing.
- **Deluge**: the peer port (a range becomes one port), a random port, one encryption rule for both directions, where it accepts peers and where it connects from. Deluge reports the port that is really open, so a network that does not exist shows that no port is open.
- rTorrent, aria2 and BiglyBT are not covered here. BiglyBT's port and encryption are in its own limits editor.

`PeerBindingInteropTest` runs this on real clients and puts everything back. It has not been run on installed Android.

**Advanced native settings (O062, O064, O069, O070; 2026-12-25).** `AdvancedSetting` is one table of less common settings: 34 for qBittorrent, 12 for rTorrent, 10 for Deluge and 2 for Transmission. rTorrent forgets a change when it restarts, unless its configuration file sets the same value, and the review says so. They cover uTP and TCP, what speed limits count, upload slot and seeding choices, send buffers, disk access, trackers and new transfers. `ClientAdvancedPanel` shows one group at a time and changes one key after a review. The table gives each value's type and limits, so a new setting is one line. The same table feeds the search in Client settings and the saved settings comparison, where a saved value opens the same review. A client version that does not report a key does not show it, and a value the table does not know is shown as it is.

Left out on purpose: Transmission's `tcp-enabled`, which a real 4.0.5 accepts but ignores, and settings that run programs, change the web interface or its sign-in, weaken certificate checks or move existing files. `AdvancedSettingsInteropTest` changes and restores every setting in the table on real clients. It has not been run on installed Android.

**Peer blocklists (O066; 2026-12-25).** `ClientPeerFilter`, `PeerFilterEditor` and `PeerFilterSettings` show and change the client's own list of refused peer addresses, one reviewed setting at a time.

- **Transmission**: on or off, the list address, and a download of the list now (`blocklist-update`). The result shows the number of rules, and a failed download is reported as refused.
- **Deluge**: the bundled Blocklist plugin, its list address, loading at start, and a download now. Deluge gives the same answer when a download fails, so only a newer `last_update` counts as done. A Deluge without the plugin shows nothing.
- **qBittorrent**: on or off, the filter file on its own server, and whether it covers trackers. qBittorrent does not report whether it could read the file or how many rules it has, and the screen says so.
- A list address is shown only as its host, because it can contain a sign-in. rTorrent, aria2 and BiglyBT have no editor for this.

rTorrent's own address filter is not offered for bans. On 0.9.8, `ipv4_filter.add_address` for one address inside a loaded range removes that whole range, no call removes an entry, and the only way back marks the address as preferred. Disconnecting a peer from one transfer still works.

`PeerFilterInteropTest` runs these journeys on real clients and puts the settings back. It has not been run on installed Android.

**Deluge and rTorrent schedules (O037; 2026-12-23).** Both use the client's own scheduler, on the server's clock, with Chunks closed.

- **Deluge** has it as the bundled Scheduler plugin (`DelugeWeekSchedule`, `DelugeScheduleSettings`). Speed & bandwidth shows whether the plugin is on, what applies this hour, and the week by day. Each reviewed change is one `core.enable_plugin`, `core.disable_plugin` or single-key `scheduler.set_config` with readback: turn it on or off, set chosen days and whole hours to Normal, Slow or Stopped, and set the slow download or upload limit. The review says that stopped hours pause every transfer and that turning the plugin on applies a timetable saved earlier. A Deluge without the plugin shows nothing. The slow-hours active-transfer counts are shown, not edited. On a real Deluge 2.2.0 a stopped timetable paused the session, a slow one resumed it, a stale review was refused and the plugin was turned off again (`DelugeWeekScheduleInteropTest`, `DelugeScheduleSettingsTest`).
- **rTorrent** has no timetable setting, but its scheduler can change the global limits at two times each day (`RTorrentDailyLimits`, `RTorrentDailyLimitsSettings`). One reviewed request sets two named `schedule2` tasks and a private record of them, and the record is what Chunks reads back. rTorrent keeps all three in memory only, so a restart clears them together. Chunks remembers the last confirmed limits for the account and then offers **Set them again…**, which opens the same review (`RTorrentDailyLimitsMemory`). It never sets them by itself. If only part of the request is accepted, the result is reported as not confirmed. Chunks cannot see schedules in `rtorrent.rc`, it offers no day selection because `schedule2` refuses a start with a day (rTorrent 0.9.8 answers `Could not parse interval` to `1:10:00:00` and `Mon 10:00:00`), and after a daylight-saving change the times need applying again. A real rTorrent 0.9.8 changed its own limits at the scheduled minute and the tasks were then removed (`RTorrentDisposableClientSettingsTest`, `RTorrentDailyLimitsSettingsTest`).

Neither has been run on installed Android.

**Timed alternative limits (O043; 2026-12-17).** For a saved, verified Transmission, qBittorrent or Deluge client, switching to alternative limits can also choose **For 30 minutes**, **1 hour** or **3 hours, then switch back**. After the confirmed switch, Chunks saves the client's limits as read back. When the time is up it reads the client again. It switches back once, through the same reviewed speed-mode write, only if the alternative limits are still on and every limit and saved alternative rate is unchanged. If the person or the client's own schedule changed anything, or the client is already on normal limits, nothing is sent. A lost reply is settled only by a later read and is never sent again. The switch back runs in the policy loop while Chunks is open, and in a one-shot Android job at the due time, which Android may delay. That job needs the same saved server and account, the login generation at its start and no transfer lock; a transfer lock postpones it. **Keep alternative limits on** cancels the switch back. The last result is shown with the bandwidth settings.

**One rTorrent transfer’s peer exchange (O218).** Details → **Check peer exchange** reads `d.peer_exchange` for that exact registration. The person can then turn it on or off for that transfer, with a fresh read before and after. rTorrent keeps it off for private torrents, and Chunks sends nothing for them. Peers already connected stay connected, and loading the transfer again may return it to the client default. `RTorrentPeerExchangeInteropTest` checks this on a real rTorrent.

**A transfer’s own labels on its client (O014).** Details → **Show labels** reads the labels that the client itself keeps, which other apps for that client also see. They are separate from Chunks Collections. Each tap or new label is one change: a fresh equal read, one write, then a read that must show it.

| Client | What it has | Limits |
|---|---|---|
| Transmission 3.00 and later | Labels, any number | It takes only the whole list, so a label that someone else changes at the same moment could be lost. |
| qBittorrent | One category and any number of tags | A new category is created first, without a folder. A category is locked while automatic torrent management is on, because it could move files. |
| Deluge | One label, while its Label plugin is on | A new label is created first, without rules. A label that also sets limits, queue rules or a folder is refused. |
| rTorrent | One label, in the field ruTorrent uses (`d.custom1`) | Written percent-encoded, as ruTorrent does. |

The transfer list reads the same labels with each inventory, without another request. Transfer search finds them, the view options can narrow the list to one label for this session, and **Client labels** can be shown on rows. “None” means that the client says there are none; “Not reported” means that it did not say, as Deluge does while its Label plugin is off.

With several transfers selected, one label can be put on or taken off all of them, up to 200 at a time. The review reads every client first and says what happens to each transfer. Changes are then sent one at a time, and the first unconfirmed one ends the batch. On qBittorrent this changes tags unless the category is chosen.

The Add form can also take one label (the category on qBittorrent). It is set once the new transfer is confirmed, through the same change and check. The Add itself is never changed or repeated for it, and a label that was not set is said so in the result.

`RemoteLabelsInteropTest` checks each row on the real client.

**Timed normal limits (O043; 2026-12-24).** The review of a new download or upload limit on a saved Transmission, qBittorrent, Deluge or rTorrent client offers the same three times, **then the earlier limit**. Each direction has its own end. At the end Chunks reads the client and sets the earlier limit once, only if the client still shows the one Chunks set. A second timed change still goes back to the limit from before the first, and a later change without a time cancels the end. **Keep this download limit** cancels it too. A lost reply is settled by a read. A limit that was off goes back to off, but a separate rate that Transmission keeps for a disabled limit is not restored. rTorrent has no Android job of its own here: its limit ends while Chunks is open and connected, or in the background check for that client when it is on. If rTorrent restarted meanwhile, it already forgot the limit and nothing is sent.

**Connection presets (O042 / F05.09; 2026-12-11).** Network & peers offers **Lighter on the client** (100 peers overall, 30 per transfer, 8 upload slots overall, 3 per transfer) and **More connections** (800, 150, 30 and 8) for Transmission, qBittorrent, Deluge and rTorrent. A preset changes only the limits that client reports: Transmission has no upload-slot setting, and rTorrent offers its peer and upload-slot defaults where reported. More only raises a limit and never turns an unlimited one into a number; Lighter only lowers. The review lists each limit as before → after and explains when the defaults apply. `ClientConnectionPresetRunner` sends the changes as single `ClientNetworkEditor` edits. Each is compared against what the previous step read back and verified before the next is sent. The run stops at the first step that is not verified, names it and what was already confirmed, and sends nothing after it. A lost reply is Uncertain and is never retried. **Go back to the earlier values** restores the exact values from before the last preset, unlimited included, the same way. The values are kept for the app process, keyed by the exact verified client (`ConnectionPresetJournal`; a protocol client's identity witness, which a re-verification replaces, or rTorrent's exact server identity), so Go back is still offered after leaving and reopening that client's settings and never for another client. For a saved client, `ConnectionPresetStore` also keeps these numbers under its profile and account from before the first change is sent, so Go back is offered after Chunks closes or stops partway (2026-12-24). An unsaved client's values are not written to disk. Real-daemon interop `connection_preset` applied each preset and its Go back with an exact restore: qBittorrent 4.6.3 changed four limits for each preset, and Transmission 4.0.5 changed two. Hosted interop at the #2697 head (run 48676998508) also recorded `DELUGE connection_preset=verified_lighter:3_more:2_each_with_exact_go_back` and `RTORRENT connection_preset=verified_lighter:1_more:0_each_with_exact_go_back`. rTorrent's per-transfer limit was already above More's value, so More sent nothing. Tests `ClientConnectionPresetTest` and `NativeNetworkEditTest`; controls `remote-preset-continues-after-unverified-step`, `remote-preset-steps-compare-against-first-reading`, `remote-preset-go-back-loses-unlimited` and `remote-preset-more-lowers-or-limits-unlimited`, `remote-preset-journal-crosses-clients` and `remote-preset-go-back-forgotten-on-leaving` KILLED. Not yet: installed and handset proof.

The schedule-effect journey no longer waits for a time of day. Its windows are relative to now and may wrap past midnight, which both daemons treat as an overnight window. A run at 23:52 UTC verified both daemons across midnight (`schedule_effect=…_across_midnight_exact_restore`).

**Persistence across a real daemon restart (2026-12-02).** `ClientSettingsPersistenceInteropTest` (a manual rig, run beside `tools/interop/restart_daemons_on_signal.sh`) makes one verified change per family through the production editors and restarts each disposable daemon with its original command line. It then reads each family back with a fresh client and restores the original exactly.

| Client | Bandwidth | Queue | Seeding ratio | Peers per transfer | Download switch |
| --- | --- | --- | --- | --- | --- |
| Transmission 4.0.5 | persisted | persisted | persisted | persisted | persisted |
| qBittorrent 4.6.3 | persisted | persisted | persisted | persisted | persisted |
| Deluge 2.1 | persisted | persisted | persisted | persisted | persisted |
| rTorrent 0.9.8 | **live only** | n/a | n/a | **live only** | n/a |

**rTorrent versions (2026-12-02).** `RTorrentDisposableClientSettingsTest` runs the shared bandwidth and network edit journeys (`ClientSettingsEditJourneys.kt`, the ones `RealClientInteropTest` uses for all four clients). They run through the disposable probe workflow's per-run Basic-authenticated loopback `/AUTHRPC` on both the legacy **0.9.8** engine and the accepted modern **0.16.26** build ([#2323](https://github.com/gamesbyian/Chunks/pull/2323), [run](https://github.com/gamesbyian/Chunks/actions/workflows/disposable-rtorrent-probe.yml)). Each global throttle, peer limit and network switch was changed one at a time and verified by fresh readback with every other field unchanged. A stale review was refused, and the original was restored exactly. Both jobs require 2 executed tests with zero skips. The same modern command names served both versions; no alias was needed. Pre-0.9 command names (`get_download_rate` and similar), SCGI-only and ruTorrent-restricted providers remain unmeasured. rTorrent's runtime throttles and peer limit revert to `rtorrent.rc` on restart. Its Client settings screen and every rTorrent review therefore state that "rTorrent forgets this change when it restarts unless its configuration file sets the same value." After a Deluge daemon restart the Web UI drops its daemon connection, and exact routing correctly refuses the old client until a fresh one connects the slot. Provider-managed restarts, other versions and qBittorrent 5.x persistence remain unmeasured. Scheduler state and the remaining settings families are still open.

**Accessibility (JVM tier, 2026-12-02).** `NativeClientSettingsAccessibilityTest` renders all six sections together at the narrowest supported phone width (320dp) with 200% type. Every action has a spoken label, a laid-out touch target of at least 48dp in both directions, and stays inside the screen, both in the overview and with a review open. Each section's status line is a polite live region. Shrinking one real button to 40dp fails the test. Physical TalkBack traversal on a device is separate and not claimed.

**Per-key coverage (2026-12-02).** This lists what the six Client settings sections read and change, by native key. It was taken from the client code at this date. **Edit** means one reviewed field per write through `ClientSettingEdit`, verified by fresh readback with every other field unchanged. **Shown** means read and displayed, with no write offered. **None** means the client has no such setting, or Chunks refuses it with a reason and sends nothing. Every Edit key was changed and restored exactly on the disposable daemons by the `RealClientInteropTest` journeys; rTorrent's were also changed and restored on the 0.9.8 and 0.16.26 probe engines. Persistence and provider restrictions are separate (see above).

| Section | qBittorrent (`app/preferences`, allowlisted) | Transmission (`session-get`/`session-set`) | Deluge (`core.get_config_values`/`core.set_config`, exact daemon) | rTorrent (XML-RPC) |
| --- | --- | --- | --- | --- |
| Bandwidth | Edit `dl_limit`, `up_limit`, `alt_dl_limit`, `alt_up_limit` | Edit `speed-limit-down`/`-up` with `-enabled`, `alt-speed-down`/`-up`; Shown `alt-speed-enabled` | Edit `max_download_speed`, `max_upload_speed`; None alternate | Edit `throttle.global_down`/`up.max_rate` (`.set_kb`); None alternate |
| Queue | Edit `max_active_downloads`, `max_active_uploads`, `max_active_torrents`, `queueing_enabled`; `max_active_checking_torrents` (4.4+, counts 1–10000 only: no unlimited or zero is offered) when reported | Edit `download-queue-size`/`-enabled`, `seed-queue-size`/`-enabled`; None total, switch | Edit `max_active_downloading`, `max_active_seeding`, `max_active_limit`; None switch | None |
| Seeding limits | Edit `max_ratio(_enabled)`, `max_seeding_time(_enabled)`, `max_inactive_seeding_time(_enabled)`; Shown `max_ratio_act` | Edit `seedRatioLimit`/`seedRatioLimited`, `idle-seeding-limit(-enabled)`; None total time | Edit `stop_seed_ratio`/`stop_seed_at_ratio`; Shown `remove_seed_at_ratio`; None time limits | None |
| Network | Edit `dht`, `pex`, `lsd`, `upnp`, `max_connec`, `max_connec_per_torrent`, `max_uploads`, `max_uploads_per_torrent` (O064, when reported); Shown `listen_port`, `encryption` | Edit `dht-enabled`, `pex-enabled`, `lpd-enabled`, `port-forwarding-enabled`, `peer-limit-global`, `peer-limit-per-torrent`; Shown `peer-port`, `encryption` | Edit `dht`, `utpex`, `lsd`, `upnp`, `max_connections_global`, `max_connections_per_torrent`, `max_upload_slots_global`, `max_upload_slots_per_torrent` (O064); Shown `listen_ports`, `enc_in_policy` | Edit `protocol.pex`, `throttle.max_peers.normal`; Shown `network.port_range` |
| Download defaults | Edit `add_stopped_enabled` (5.x) or `start_paused_enabled` (4.x), `preallocate_all`, `incomplete_files_ext`; Shown `save_path`, `temp_path(_enabled)` | Edit `start-added-torrents`, `rename-partial-files`; Shown `download-dir`, `incomplete-dir(-enabled)`; None preallocation | Edit `add_paused`, `pre_allocate_storage`; Shown `download_location`, `move_completed(_path)`; None partial suffix | None |
| Speed schedule | Edit `scheduler_enabled`, `schedule_from_hour`/`_min` and `schedule_to_hour`/`_min` as pairs, `scheduler_days` | Edit `alt-speed-time-enabled`, `-begin`, `-end`, `-day` | Edit the Scheduler plugin: `core.enable_plugin`/`disable_plugin`, `scheduler.set_config` `button_state`, `low_down`, `low_up` | Edit two daily limit changes through `schedule2` (no days) |
| Disk & cache (O070, 2026-12-09) | Check `app/buildInfo` before editing engine-specific keys. Show ignored or unconfirmed keys read-only. Supported fields include `disk_cache` (MiB, -1 automatic, 0 off) and `disk_cache_ttl` on 1.2; `memory_working_set_limit` and `hashing_threads` on 2.x; `async_io_threads`, `file_pool_size`, `checking_memory_use` (1–1,024 MiB) and `disk_queue_size` (wire bytes, 1–1,048,576 KiB in Chunks, omitted for fractional KiB) | Edit `cache-size-mb` | Shown only: `cache_size` (16 KiB blocks), `cache_expiry`. libtorrent 2 ignores both, and editing is offered only on a confirmed `core.get_libtorrent_version` 1.x | Edit live only `pieces.memory.max` (exact bytes), `network.max_open_files`. The open-file limit is editable only on rTorrent 0.9.x, where real-daemon readback verified it; current rTorrent keeps `network.max_open_files.set` as a deprecated stub that discards the value (0.16.29 read back 4096 after 4093 and 4099), so other or unknown versions show it read-only with that reason. |

Use **Transfer disk and cache settings** to compare a numeric snapshot with another client of the same family. rTorrent piece memory uses exact bytes. Older whole-KiB rTorrent reports convert on import. Other sizes use KiB. The snapshot excludes ignored, read-only and out-of-range values. Select one supported difference to review the client-wide effect and any restart requirement. **Apply change** rereads that client before writing. rTorrent changes apply to the running session only.

Passwords, Web UI, proxy, interface binding, tracker and remote unpacker keys are not read or offered. Any other key a client exposes is out of scope until it is inventoried here with its own evidence.

**Placement.** Options search now finds these native settings through a Remote client settings entry, listed beside the device's own Speed limits and DHT entries. It matches bandwidth, queue, seeding, network and download words and client names, and opens the settings of the exact remote client that is connected and verified at that moment: Connections, that profile's Manage, with Client settings already open. This is navigation only. The section still reads its values only after it opens, and a request without a connected client shows the Connections roster unchanged. It names no other profile, so a different profile is never substituted. Options search also lists **Client settings · <name>** for each saved connection (up to eight), with the general entry or when the query names that connection or its client. Choosing one opens that exact profile’s Manage panel in Connections by its immutable ID. Its settings open at once only when that profile is the current verified connection; otherwise nothing connects or is read, and an unknown or forgotten ID leaves the roster unchanged (`ConnectionsScreenPresentationTest`). Reciprocal per-setting placements and installed evidence for this route remain open.

The [API35 installed protocol run 47671380721](https://github.com/gamesbyian/Chunks/actions/runs/47671380721) opened native bandwidth through Options on disposable Transmission, qBittorrent and Deluge. Each selected daemon independently confirmed the rate and unchanged transfer inventory before the first edit. The subsequent user-reviewed upload edit was read back and the original limits were restored exactly. The successful installed tree was `6fe72fb3`, containing exact test head `6057156c`. The [manual run 47671376413](https://github.com/gamesbyian/Chunks/actions/runs/47671376413) reached the same new positive checkpoints before Deluge became unavailable in the later Add journey. This evidence covers the three typed protocol routes in an emulator. Installed exact-route evidence for rTorrent, physical interaction and the other settings families remains open.

## Typed binding and safety

Extend [SETTINGS-REGISTRY](SETTINGS-REGISTRY.md) incrementally with exact authenticated profile instances and native adapters. Reuse session, privacy and command owners; client-wide lease and arbitration with related Add/Move/policy operations, no invented torrent hash. Fresh bounded reads; validate exact owner, capability, types, dependencies and units; send only explicitly changed allowlisted keys. No raw pass-through or whole-object writes. Safe independent controls apply immediately, text on validation/debounce/focus loss, sliders throttled/on release. Consequential/composite changes require scoped review and safe recovery proof. Explain conflicts between native and Chunks rules without silently changing either.

Actual observed value, pending, verified, refused, stale/offline or uncertain state shared across placements. ACK alone is not proof; fresh independent readback. Observe external edits on entry/reconnect/refresh, bounded single-flight. Offline cache explicitly stale, no queued writes after reconnect/import/restart. Fence wrong/stale/locked owner before dispatch; after possible dispatch retain bounded durable credential-free uncertainty and block conflicting writes pending explicit read-only reconciliation. No blind retry, automatic rollback over external edits or invented compare-and-set. Prevent stale rapid-edit completions. Prove persistence separately on disposable fixtures.

## Acceptance

- Registry uniqueness/order/native labels, intentional multi-placement, reciprocal links, deduplicated scoped search, shared state and single authority.
- Real authenticated disposable daemon tests on all four backends and supported variants: exact read/write/readback/effect, unchanged unrelated keys, external edit refresh, persistence, units, malformed/unsupported/permission refusals. Per-key inventory and evidence; no fake-only completion.
- Same-backend distinct profiles (including duplicate names), different backend, same endpoint Deluge daemon isolation; stale/locked/disconnect/reconnect/lost ACK/cancellation/process death/rapid edit and concurrent native edit negatives. No cross-client write/leak/replay. No broad live seedbox configuration mutation without separate safe scope.
- Installed Connections and Options routes, search and reciprocal links, change from either occurrence and observe shared state, Back restores context; Local-only/remote-only/combined, colours on/off, accessibility, contrast, keyboard, focus and Pixel ergonomics. Physical and assembled release separately.
- Preserve all existing Add, privacy, folder and mutation gates. Both Local extraction switches ON never dispatch against remote same-hash transfers or imported remote rules.

Implementation sequence is in the single ranked [WORK-QUEUE](WORK-QUEUE.md).


## Full-queue Start and native capability parity (owner 2026-12-09)

[Native engine controls](NATIVE-ENGINE-CAPABILITIES.md) governs exact-client queue limits (independent download and seed caps, optional overall cap and checking where native support exists), multi-select manual holds, queue returns, job-only removal and separately authorized data deletion, explicit force semantics and actual admission/readback. Show all active jobs for that profile even if a row cannot free a relevant cap; allow any subset up to all, including surplus and mixed choices. Use shared exact command/receipt owners and independently qualified native capabilities. Do not approximate unsupported remote queue or advanced settings writes; prove mode, transport, discovery, tracker, web-seed and diagnostic equivalence per version.

### Queue order while transfers run

Queue moves on Transmission, qBittorrent, Deluge and this device no longer need every job stopped. The review says how many jobs are not stopped and that a move can let the client start or pause others under its own limits. Before the one request, and again afterwards, Chunks compares the complete order with every job's registration and folder. Bytes, sizes and activity of running jobs may change. A stopped job must stay stopped. A finished download, an added or removed job, or a different order needs a fresh review. On aria2 a waiting job can move while others download, wait or seed. Active jobs hold no place in its order, and their registrations must stay the same during the move. aria2 starts waiting jobs from the front, and the review says so. BiglyBT still needs a stopped queue.

rTorrent has no queue order to change. It keeps a `d.priority` for each job, but libtorrent 0.13.8 and 0.16.17 share out slots without it: in `ResourceManager::balance_unchoked` the line that would weigh jobs by priority is commented out. Chunks therefore offers no rTorrent order or priority control, because one would change only a stored number.

### qBittorrent queue order

Reviewed queue moves accept qBittorrent 4.6.3, 5.1.0, 5.1.4 and 5.3.1, and Deluge 2.1.1, 2.1.2.dev0, 2.2.0 and 2.2.1.dev0+20250824. On qBittorrent, v2 and hybrid jobs keep their place in the review under both full hashes, and each can be moved from its own Details or in a batch. Two jobs that share any hash refuse the whole review. Changing version invalidates an open review. On 5.1.0, full-queue Start supports reviewed Stops without removal.

qBittorrent seeds with verified completion and priority zero stay in the reviewed snapshot. They have no download position. A changed seed registration prevents confirmation.

### Admission without registration removal on qBittorrent 5.1.0, 5.1.2 and 5.1.4 and Transmission 4.1.5 (004527f8d1)

Details Start uses the existing full-queue review for downloads and seeds. The dialog permits stopping selected active jobs to free capacity. Transmission also supports waiting and a native override. On qBittorrent these choices require a download target without active seeds. Removal is unavailable. Every step rechecks the exact reported version. On both disposable daemons three synthetic private registrations retained their hashes, positions, directories and registration times through waiting, stopping, overriding, releasing the active slot, starting the target and returning to all stopped. Separate seed and mixed runs verified stopping one active seed and admitting another with unchanged synthetic files and an uninterrupted active download in the mixed runs. qBittorrent required a recheck to recognize prepopulated data. Installed application and removal remain unqualified on these builds. qBittorrent 5.1.2 and 5.1.4 take the same review, with the same stop-only limit; `QBittorrentFullQueueInteropTest` runs waiting, override and making room on the hosted 5.1.4 daemon.

### qBittorrent 5.3.1 Details admission boundary (#2264)

For a full, enabled queue of v1 transfers with contiguous download priorities,
active counts exactly at the applicable download, seed or overall cap, no other waiters,
no forced jobs and no slow-job exceptions, Details Start reviews the
selected transfer and all active registrations. Pause and Stop both use
the daemon's persistent Stop. Select any subset or all. A binding category limit
requires freeing a slot of that type. Seeds require zero native priority,
complete byte and progress evidence and an upload state. They have no
download rank. For a seed target or any active seed, Queue next and
Start anyway are unavailable. With downloads alone, Queue next
requires every active job already to outrank the target. Start anyway
sets force-start and can exceed both limits until stopped. The active
jobs are already queue-managed. A priority change can displace another
job, so Return is not offered as a way to create room. Choose **Switch to Remove, keep files** for any selected job. Review the
exact removals and stops together before starting. This command requests
registration removal only. Data deletion requires its own Details review.

Revalidate the login, settings, positions, names, identifiers, paths,
sizes and registration times before each dispatch. Require two matching
reads after each individual write, including every bystander. An
interrupted sequence can leave previously confirmed stops and removals in place.
The daemon can drop a job before it compacts the priority numbers. A temporary
hole in the original position of that exact job only allows another read.
Require the complete compacted roster in its original relative order before
continuing. Never resend the removal or infer disk contents from absence.
A queued download has a separate Stop guarded by a fresh waiting-state
read. The API has no atomic multi-command transaction or registration
nonce. Other states, payload deletion during admission, other
entry points and versions require further proof.

The pinned network-isolated 5.3.1 daemon with six private downloads
confirmed waiting in sixth position, forcing a sixth active download,
and stopping just positions two and four before admitting six. Starting
a higher-ranked target directly instead displaced an active download.
A second six-job run removed position two, stopped position four and started
position six in three writes, with retained canary bytes and unchanged bystanders.
In a mixed queue with five active jobs, even a last-ranked download
displaced a seed. With two seed slots full, the adapter removed one seed,
stopped a download and admitted the stopped seed in three writes. All
three seeded payloads remained byte-identical. Installed verification uses
the reviewed-qbit-queue comparison route.

### aria2 1.37.0 live global settings

Connected profiles use the existing client settings entry, privacy gate and
`ClientSettingEdit`. A fresh authenticated registration and the same daemon
session before and after the read are required. Keep only the three required shared controls, the optional open file limit and up to twenty reported
[defaults for new jobs](SETTINGS-REGISTRY.md#aria2-defaults-for-future-additions)
from `getGlobalOption`. Other keys may include private data.
Never display or copy the option dictionary. No credentials, queue or process
identifier are included in the copyable limit report.

- `max-concurrent-downloads` is one shared limit. Offer 1 through 10,000
  only with no active job and every waiting entry paused, including other
  downloads. No separate seeding or checking setting is inferred.
- `max-overall-download-limit` and `max-overall-upload-limit` use whole
  bytes per second. Zero is unlimited.
- Recheck the entire bounded waiting roster and counts, session, account
  generation and all reported controls. Send one selected key to
  `changeGlobalOption` and verify it by reading again. Do not retry a lost
  write. The daemon does not offer atomic comparison or startup-file
  persistence here. Details also supports [individual transfer limits](SETTINGS-REGISTRY.md#aria2-transfer-limits)
  for eligible jobs, including waiting torrents. A queue position change
  invalidates a waiting job review.

### aria2 waiting order with active seeds

All waiting jobs must be paused. Active jobs may continue seeding when
every one has complete bytes, explicit seed status and a distinct torrent
registration. Review, preflight and readback compare the active set and
daemon session around the full paused order. Upload progress can advance.

### aria2 wanted files

Details can change the wanted files of a paused, identified multi-file torrent
on the connected process. Keep at least one file wanted. Each change replaces
the whole selection via one GID-specific `changeOption` call. A sibling change
invalidates review. Readback checks all indices, paths, sizes and wanted flags.
Shared pieces can still download. There are no high or low levels or Finish in
Order for this adapter. A process restart requires a fresh connection.

aria2 can remove skipped files when a download finishes. Selective document
Add sets `bt-remove-unselected-file` to `false` for the new GID. For an existing
paused transfer, open **Review transfer limits**. If removal is on, choose
**Review keeping skipped files**, then **Keep skipped files**. Chunks checks
the same registration again, turns off removal only for that job and verifies
the setting. The transfer stays paused. This choice is excluded from portable
reports. Chunks cannot turn removal on or recover a file already deleted.
Skip and Start require an explicit off reading. If unavailable, verify the
job in aria2 and refresh before continuing.

### BiglyBT 4.2.0.0 and XMWebUI 1.3.3

Open **Read inventory** on the authenticated account, then **Open BiglyBT
client settings** or **Open BiglyBT queue order**. The separate temporary
inspection remains read-only. Queue order uses its existing reviewed move
and receipt. Limit changes use the shared client setting editor. Each edit
requires a matching authenticated session, a complete queue reading and confirmed
settings. The download count, total count and stop ratio also need every job stopped with
metadata, because changing them can start or stop jobs. Slot edits also require positive limits with downloads within total activity. Refresh after an unknown
result. These settings affect all jobs, including future admissions.

The editor also offers the following settings when XMWebUI reports them.

| Native field | Effect |
| --- | --- |
| `speed-limit-down` | Whole KiB/s, 0 through 2,097,151. Zero disables the cap. Read both speed flags to distinguish disabled limits from remembered rates. |
| `seedRatioLimit` | Stop ratio from 0 to 1000 in hundredths. Zero disables the ratio. BiglyBT decides how its native queue applies this rule. |
| `start-added-torrents` | Boolean default for new jobs. Universal Add still requires a stopped registration. |
| `rename-partial-files` | Boolean setting for the incomplete file suffix. |
| `speed-limit-up` | Whole KiB/s with the same range as the download cap. BiglyBT turns off its automatic upload speed and uses the same rate while only seeding. The review says so. |
| `peer-port` | Incoming port, 1 through 65535. Offered only while BiglyBT reports that it does not pick a random port at launch. |
| `encryption` | Required or preferred. BiglyBT treats Transmission's two softer choices alike. |
| `download-dir` | Default folder for later additions. An absolute path that BiglyBT reports back. Existing jobs stay where they are. |

**Recovery, sources and blocklist** (O035, O044, O066, O219, O220). `BiglyBtInteropTest` proves each on a real daemon.

- Details can ask trackers again (`torrent-reannounce`). BiglyBT keeps its own shortest time between announces, so the request can wait.
- Details can check the files of a job that is stopped or stopped by an error (`torrent-verify`). Checking a running job would leave it stopped, so that is not offered.
- A download that an error stopped (native state 100) can be started again while every other job is stopped. The stall watch offers the same after consent.
- Details lists real tracker addresses and web seeds. XMWebUI reports DHT, local discovery and web seeds as trackers too; those are left out. A tracker can be added while the transfer has no limit of its own, because XMWebUI clears both limits in the same edit. XMWebUI cannot remove one.
- Details can check the tracker results, and the slow-download diagnosis reads them with the connected peers, checking state and free space. XMWebUI always says a tracker was announced to and has no failure field. A tracker therefore counts as failing only when BiglyBT asked it for a running job and it neither works nor gave a peer count.
- The client settings show the IP filter: `blocklist-enabled`, `blocklist-url` and `blocklist-size`. BiglyBT downloads a new address at once; `blocklist-update` answered without loading it again.
- `torrent-rename-path` ignores its path and renames the whole job with its folder. `torrent-set` with `files: [{index, name}]` renames one file. Both leave an existing file with that name alone, but the second one still answers success, and a refused folder rename leaves the new title behind. Chunks reads the names back and puts the title back.
- For a job of **one** file, `torrent-rename-path` and `torrent-set-location` with `move` dropped the downloaded bytes when the new name was already taken, and reported success. Chunks never sends either for such a job. It renames the file with `torrent-set` and can only point the stopped job at another folder.
- A folder that already ends in the job's name gets no second folder inside it on Add.

These requests bind to the exact registration, not to the whole queue, so other jobs may run meanwhile. Only Start after an error needs the others stopped.

**Beside running jobs** (O013, O027, O130, O186, O204; December 25). Start, Stop, file choices, sequential download and removal of a stopped job no longer need every other job stopped. While other jobs run, Chunks binds each request to the exact registration (session, native ID, identity, registered time, name, folder and size) and lets BiglyBT decide about the others. A Start at a full limit can make another job wait, and a Stop can let a waiting one start; Details says so. With everything else stopped, the whole queue is still compared as before.

- Add works beside running jobs too. The other registrations must stay the same. Chunks always adds stopped and confirms the job and its files first. If Start was chosen, one further request starts that exact registration. Feed rules and copied jobs use the same path.
- A finished stopped job can be removed with its files kept.
- **Copy files to this device** works for a finished public job that BiglyBT is running, when it reports a fixed port. BiglyBT can keep a finished job waiting in its queue; Chunks then says so. `BiglyBtPeerCopyInteropTest` proves the copy, and adds, starts, stops and removes a second job while the first keeps seeding.
- aria2 also starts an added `.torrent` after confirming it paused. A magnet starts too: aria2 fetches its metadata and goes on with every file. With Start off, its files are chosen after the metadata arrives. If other aria2 jobs are waiting, the new one stays stopped and Chunks says so.

XMWebUI accepted global and per-job peer counts, PEX, DHT, an incomplete folder, and per-job
ratio, idle, speed and priority requests without applying them, so none are offered.

**Measure client traffic** reads BiglyBT's own all-time `cumulative-stats`, and the background
monitor can record the same totals. A missing or partial counter is reported as unavailable.

Universal Add reads `download-dir` as this client's default folder and offers the folders its jobs were added to. The person still chooses the folder: BiglyBT Add always sends an explicit one.
Port randomization at launch and DHT status are read-only and excluded from portable
settings. DHT can still be starting.
The stop ratio requires agreement between `seedRatioLimit` and `seedRatioLimited`.
Only ratios reproducible as a native float from whole hundredths can enter the portable report or editor.
The review sends only the numeric limit. The pinned offline fixture verified 2.25, 1.1 and Off with the same three stopped jobs.
This does not qualify automatic seeding behavior or restart persistence.

Chunks cannot read or restore BiglyBT's earlier automatic upload or seeding-only choices after
an upload change. Restart persistence is unconfirmed.

After an uncertain settings edit, both BiglyBT and aria2 retain the previous
and requested values on the open screen. Refresh compares the current value
without repeating the request. A match cannot prove who changed the setting.

Both queue actions require status 0 with native state 70, no error and
an explicit unforced flag for every job. A client restart requires a new
review even if every registration is identical. A stopping job can report
0/65. In a [three-job experiment](https://github.com/gamesbyian/Chunks/issues/2669#issuecomment-7733695314),
starting a higher-ranked job at capacity displaced another download. Do
not infer safe admission or exact waiting order from a successful reply.

BiglyBT numbers downloads and seeds separately. In a stopped queue with
all files selected, each group must have contiguous ranks starting at one.
A move stays within its group. In Details, an incomplete download can also
switch sequential download on or off while both groups stay stopped. This
preference does not guarantee piece order. Both native speed limits for
the download must read zero because XMWebUI can clear them during the edit.
Other jobs can retain their own limits. A mixed queue does not enable
file selection or registration removal.

Use front, previous, next or back for BiglyBT. XMWebUI 1.3.3 returned
success for `torrent-set` with `queuePosition=1` on the third of three
disposable stopped jobs. The same registrations still occupied positions
1, 2 and 3 after the request. The bundled `TorrentMethods.java` (Git blob
`02ee69b893b449de1e352c38c03a6057ddca96d4`, lines 910–911) passes the
field name itself to the numeric parser. Chunks therefore offers the
four directional commands and checks the resulting order.

If a move loses its reply, choose **Check current queue order** on BiglyBT
or **Check current aria2 waiting order** on aria2. While the same review
remains open, Chunks compares the complete current order against the
original and requested orders. A session change prevents comparison.
Closing the review discards this comparison. The pending check can still
read current state, but cannot establish who moved a job. It never repeats
the command.

The pinned plugin JAR includes SessionMethods.java (Git blob
`304ffa3f543e6580bf211044bc5e9e0e50ffb251`). Lines 279–289 calculate
`seed-queue-size` as downloads minus total. Lines 543–582 can raise the total
when downloads increase or change it through the seed field. With three
disposable stopped jobs, the genuine daemon reported 4/4, 4/9, 2/9, 4/9
and 4/4 for downloads/total. Its seed field was 0, −5, −7, −5 and 0.
No independent seed or checking control is offered. The editor rejects
implicit sibling changes, zero queue sizes and active jobs. This proves settings readback.
Admission under load and survival across restart require separate evidence.

### Transmission numbered queue moves

With at least four stopped jobs, review a numbered destination in Details.
The app sends a single `torrent-set` with one hash and zero-based
`queuePosition`. A fresh complete order must match the requested move,
including the relative order of all other transfers.

### Transmission Details at a full download or seed queue (#2264)

Transmission 4.0.5 (a6fe2a64aa), 4.1.0-beta.2 (ac5c9e082d) and 4.1.1 (56442e2929) use
the shared review for an explicit Start at the applicable download or seed
limit. Read the two independent switches and sizes. A complete job must
report the full size verified, no unchecked bytes and no bytes left.
A change from downloading to seeding invalidates an outstanding review.
Transmission reports no equivalent total or checking limit here. Never
count an observed stalled job as a guaranteed occupant. A stalled-job
timeout can change admission after review.

Require authentication, a stable session, a complete transfer
roster with non-stalled active jobs, all files wanted, exact reported hash strings, numeric IDs,
addition times, directories, sizes and contiguous positions. Protect other
states from compound actions. With no other waiter and the target behind
the active jobs in its category, Queue next requests ordinary Start and checks
status 3 for downloads or 5 for seeds. Start Now checks activity above the limit, without inferring a durable
forced flag. Stop and unregister with files retained can be mixed across
any subset of active downloads and seeds that frees the required slot. Require exact compacted order and two
matching observations after each single request. No deletion or automatic
rollback. A lost reply leaves the outcome uncertain.

Other builds can still use ordinary Start when a complete read shows no
applicable queue pressure. Withhold the compound review on those builds.

The Ubuntu 4.0.5, Ubuntu 4.1.1 and Debian 4.1 beta daemons with two active synthetic downloads
and one stopped job each verified a stale-limit refusal, waiting, Start Now
and mixed Stop, unregister and Start. This proof covers the observed
RPC registration, not physical storage or independent v2 identity.
Keep additional versions, other entry points, persistent
registration evidence and physical accessibility open.

4.0.5 reported stalled on a fresh stopped job and again while it
waited. The 4.1 beta reported false on both. Only active downloads and seeds
occupy the reviewed slots. Withhold compound action if any active
transfer reports stalled or any row lacks a definite stall indicator.

The same three desktop builds each also passed a private three-job seed
queue and a mixed queue with both limits at one. A changed seed limit
blocked dispatch. Queue next returned 5, Start Now returned 6, and the
mixed plan stopped the first job, unregistered a seed without deleting data
and started the last seed. All original completed payloads remained byte
identical. This observes daemon activity and local fixture bytes. It does
not prove peer delivery or durable enforcement after restart.

### Deluge queue order

A seed outside the download order must report position `-1` and
`is_finished`, with `is_seed` matching its completed bytes. The review reads
up to 512 jobs. Only the job being moved needs a v1-only magnet topic; the
others are compared by registration. A changed seed invalidates the review. Only downloads with consecutive positions can move.

### Deluge versions reviewed for stopped limits, queue moves, piece states and full-queue Start

2.1.1, 2.1.2.dev0, 2.2.0 and 2.2.1.dev0+20250824 share one list (`delugeReviewedVersions`). Between 2.1.1 and 2.1.2.dev0 the server's torrent options and status code are unchanged. `DelugeVersionedJourneysInteropTest` runs all four features on a real daemon: six stopped limits and piece-order switches written, read back and put back; the piece states read; one queue step there and back; and a full queue where one download is stopped and the waiting one takes its place. Taking a job off the client to free its place stays limited to 2.2.0.

### Deluge 2.2.0 full-queue Start (#2264)

Details reads the selected daemon’s download, seed and total limits. With
capacity available the existing Start operation still applies. At a binding
limit, review requires one daemon in this WebUI and automatic
registrations with stable names, sizes, locations, add times, roles, positions
and states. The target and every job the review could stop or remove must
report exactly the expected v1 topic in its magnet, with at most 32 of those.
Slow-job exemptions, queued bystanders, completion moves and ratio actions
prevent this review from authorizing a write.

A last-position download at its category limit can request Queue next.
Otherwise select active jobs, including all, and choose Stop or Remove with
files kept independently. Pause and Stop use the same native hold. Free at
least one slot in the target category when it is full. Deluge reports no seed
positions. This flow grants neither forced Start nor data deletion.

Each action requires an unchanged account, WebUI session, selected daemon,
limits and expected survivors. Chunks records a separate write boundary and
requires consecutive matching reads before continuing. A lost response may
leave earlier changes in effect. Refresh before deciding what to do next.
The daemon has no atomic compare-and-write operation or immutable registration
nonce. Identical re-registration within the same timestamp remains ambiguous.

### What a client cannot do (O043, O062 to O066, O069, O070, O075, O078, O121)

Each client's settings end with **What … cannot do**. `ClientCannot` is the one source of these answers. Do not probe them again unless the client's interface changes.

| Client | Not possible | How it was found |
| --- | --- | --- |
| Transmission, aria2, BiglyBT, qBittorrent before 5 | Browse folders | No method lists a folder. A new folder is made by the client when the job is added |
| Transmission | Ban one peer; timeouts, request sizes and piece order | No such RPC method or session key |
| qBittorrent | Port test from the internet | No such Web API method |
| Deluge | Ban one peer; list or change web seeds; disk cache | No core method; libtorrent 2 ignores the cache settings |
| rTorrent | Limit for one transfer; alternative limits | Only named throttle groups |
| rTorrent | Confirm encryption or DHT mode | `protocol.encryption.set` and `dht.mode.set` have no getter in `system.listMethods` |
| rTorrent | Blocklist, lift a ban | `ipv4_filter.load` reads a file on its own device and 0.9.8 removes ranges wrongly; `p.banned` needs a connected peer |
| aria2 1.37.0 | Port, DHT, disk cache | `changeGlobalOption` answers OK and `getGlobalOption` or behaviour stays the same: startup only |
| aria2 1.37.0 | Bans, blocklist, announce, recheck, alternative limits | No such option or method |
| aria2 1.37.0 | Copy a job or its files elsewhere | `tellStatus` has no private flag, and private torrents may not be handed on |
| aria2 1.37.0 | Delete a job's files | `forceRemove` and `removeDownloadResult` only change the list |
| Transmission, Deluge, aria2, BiglyBT | Give out the original .torrent | No export method. Snapshots say so per transfer and keep the names, hashes and a public magnet |
| BiglyBT 4.2.0.0 | See the XMWebUI section above | Accepted without effect, or no field in XMWebUI |

rTorrent, qBittorrent, aria2 and BiglyBT have no port test of their own. Chunks connects to their reported port from this device, which is an outside test whenever the device is on another network.

### Find a setting on one client (O150)

Client settings for Transmission, qBittorrent, Deluge and rTorrent start with
**Find a setting on this client**. It matches plain words or the client's own
name, such as `max_active_downloads`, and shows the value from the sections
loaded now. Choosing a match goes to the section with its editor and changes
nothing. A setting the client did not report is not listed. Options search takes
the same native names to **Remote client settings**. aria2 and BiglyBT show all
their settings in one list and have no search field.

### Putting settings back to the client's defaults (O134)

**Compare with defaults** is in **Transfer native settings** of each section. It lists only the settings that differ from a new installation of that client. **Review default…** opens the ordinary editor for one setting, with its own review and check. Nothing changes together or without that review.

`ClientSettingDefaults` holds the values. They were read from new profiles of Transmission 4.0.5, qBittorrent 4.6.3 and 5.1.4 (equal in both), Deluge 2.1.2, rTorrent 0.9.8, aria2 1.37.0 and BiglyBT 4.2.0.0. Memory, open file and random port values follow the computer, so they are left out. A package or a server image can start with other values, and the screen says so. Deluge disk settings have no comparison, because its new profile reports none that Chunks reads.

### Moving several settings sections together

In Client settings for Transmission, qBittorrent, Deluge or rTorrent,
open **Transfer several settings sections**. Wait for the sections you
want to finish reading, check the report and copy it. The readings are
separate observations. A section being edited or unavailable may be absent.

On the destination, open the same panel for the same client family,
paste the report and choose **Load sections for comparison**. Check
which sections are available. Open the individual settings transfer
control below and compare that loaded section. Review and confirm each
change separately. A saved rate or limit cannot authorize a write.

Only existing numeric settings reports participate. Profiles, credentials,
folders and individual torrent overrides stay out. Clear loaded sections
to remove the grouped comparison. Already opened individual comparisons
remain until you close them.

### Trackers, web seeds, peers and names of v2 and hybrid qBittorrent jobs

qBittorrent addresses a v2 or hybrid job by a shortened v2 hash. Details gives these jobs the same peer directions, connected peers, address bans, tracker status, tracker and web seed lists and file renaming that v1 jobs have. Every read is kept only while the exact registration (both hashes, added time and folder) is listed before and after it. Every change checks that registration first. A tracker, web seed or peer change is refused when the job is private or its privacy is unknown.

The versions keep their own limits: renaming needs qBittorrent 5, and web seed edits need Web API 2.11.3. Rename receipts are kept under the complete identity. Start, Stop, Remove, folders, limits and priorities stay with their own verified controls.

## rTorrent transfer priority (O029)

rTorrent has no download queue, so there is no order to move a transfer in. Its own order between transfers is `d.priority`. Details of one rTorrent transfer can read it and set Low, Normal or High, stopped or running (`RTorrentTransferPriorityEditor`). Each change is one write after a fresh read of the exact registration, with readback. rTorrent's "off" is shown when something else set it, and never offered: rTorrent keeps such a transfer started, so Stop is the clear choice.

## One transfer's own limits (O043)

- **Review transfer settings** in Details works on a running transfer as well as on a stopped one, on the reviewed Transmission and Deluge versions. It covers the download, upload and peer limits, Transmission's session-limit switch and bandwidth priority, and Deluge's upload slots. Each change is one request, bound to the exact registration and read back.
- Sequential download and first and last piece priority still need a stopped transfer, because changing them can reorder pieces that are being requested. A review made while a transfer is stopped ends when it starts. A review of a running transfer stays valid when the client queues it or it finishes.
- With transfers selected in the combined list, **Download limit for each** and **Upload limit for each** set or remove one limit on qBittorrent, Transmission and Deluge transfers. This includes registered v2 and hybrid transfers on qBittorrent 5. On qBittorrent 4.6.3 too the transfer may be running, stopped or finished; only its piece-order switches need a stopped one there. The other clients' transfers are passed over and named. Transmission stores whole kB/s, so its value is rounded down. The first unconfirmed result ends the batch.
- rTorrent has no speed limit for one transfer, only named throttle groups; its transfer priority above shares bandwidth instead.

## Turning a tracker off, and checking v2 and hybrid files (O219)

- rTorrent cannot remove a tracker, but Details can turn one off and on again (`t.is_enabled.set`). The write goes to the exact place in the list only while the same address is still there, and a fresh list must show only that change.
- A registered v2 or hybrid qBittorrent transfer can have its files checked, from Details or in a batch. The exact registration is read before the one request and after it.
- The slow-download diagnosis reads tracker results and free space for these transfers too.

## Phone rules for a client's limits (O040/F05.07)

Remote clients never follow the phone's state by themselves. A person can add a rule for one saved client: while this phone is on Wi-Fi, on a metered connection or charging, keep the download or upload limit at a chosen rate.

- The rule works only while Chunks is open and connected to that client. It only ever lowers a limit.
- The limit is a half-hour lease that Chunks renews (`PhoneSpeedRules` on `TimedLimits`). It goes back when the phone's state ends, the rule is removed or Chunks stops. Going back is the same read-first single change as a timed limit.
- If Chunks stops first, the background job ends the lease. Android may delay it, and it needs to reach the client. rTorrent has no such job: there the limit goes back when Chunks next connects, or in a background check if those are on.
- The earlier limit is saved before the request leaves, so a lost reply is put right too.
- If the person changes the limit meanwhile, the rule leaves the client alone until the phone's state ends. A limit set for a chosen time is also left alone.
- If Android does not say what the phone's state is, nothing changes.
- aria2 and BiglyBT have the same rules on their own settings screens, through `OverallRateClient` (2026-12-25).
- Rules follow the kind of network, never its name. Android gives a Wi-Fi name only to an app that may read the device's precise location, and Chunks does not ask for that. This settles the "named networks" part of F05.07, which allows per-network choices only with network state that Android already grants.
- The client's speed page shows whether each rule is holding, waiting or not active. The command history names these changes "phone rule".

## Finish, add and peer facts in the transfer list (O096)

The combined list can sort by **Date finished** and show a **Finished date** field. Local, Transmission, qBittorrent, Deluge and rTorrent record that time; aria2 and BiglyBT show "Not reported". A client keeps an old finish time after more files are chosen, so Chunks shows it only while the transfer is complete. Transmission records none for a transfer whose data was already there when it was added.

The list can also sort by and show the amount uploaded, the last activity and the place in the client's queue, and sort by time left (2026-12-25). Time left uses the speed at that moment, so a transfer that receives nothing has none. rTorrent and aria2 record no last activity, rTorrent has no queue, and BiglyBT rows show none of these three yet. A missing value shows "Not reported" and sorts last.

rTorrent rows also carry connected peers and seeds, so the Peers and Seeds sorts and fields work for it. rTorrent itself keeps no add time that survives a restart. ruTorrent and Flood record one in the custom value `addtime`; Chunks reads it and records it on its own rTorrent adds. Transfers added in another way show no added date.

## Batch 12 actionable speed and limits (owner approved 2027-01-02)

Apply the [binding item 6 workflow, investigation and acceptance](WORK-QUEUE.md#batch-12-item-6-actionable-transfer-speed-and-seeding-limits-owner-approved-2027-01-02): supported individual speed and seeding controls directly in Details, native controls independent of Smart Seeding, truthful unsupported/inherited states, exact-client global settings shortcut, compact history and no raw endpoint prose. Preserve existing capability, scope, rule precedence and independent readback. Source investigation and corrective implementation await dispatch; no new acceptance credit.

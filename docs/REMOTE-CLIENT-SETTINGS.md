# Remote client settings

**Binding owner direction, 2026-11-30.** Comprehensive capability-qualified native configuration of rTorrent, Transmission, qBittorrent and Deluge is required Android v1 scope. [#2264](https://github.com/gamesbyian/Chunks/issues/2264) tracks closure; [WORK-QUEUE](WORK-QUEUE.md) alone orders work. Specification, not implementation evidence.

## Authority and scope

Distinguish Chunks-owned preferences and Add overrides, actual native client configuration, and separately authorized host administration. The remote client is the source of truth. Changes affect that client outside Chunks; distinguish live-only, persisted, restart-required and unknown persistence. No shadow configuration, automatic upload of defaults, arbitrary RPC, shell, configuration-file editor, host firewall/VPN, package or user administration. Remote unpackers remain independent; Chunks archive extraction/publication/cleanup is Local Device only. Ordinary remote file management remains separate.

## Organization and navigation

Keep the eight root Options categories. Connections → exact profile → Manage → Client settings opens the authoritative index. Options → relevant existing category → named client and Search options reach the same settings instances. Options → Connections also reaches the full index. Back restores origin, query, scroll and focus. Local-only hides remotes; remote-only hides Local engine options; combined distinguishes Chunks-wide, Local and each remote.

Use consistent subordinate category order: Downloads & storage; Speed & bandwidth; Queue management; Seeding; Connections; BitTorrent & privacy; Advanced. Reuse existing root Downloads & storage, Seeding & limits, Privacy & network and Connections routes. Local follows semantic categories where applicable without rebuilding working owners. Omit empty categories and unsupported controls; explain limitations where relevant. Client-specific options belong in their semantic category, not automatically Advanced.

Canonical Chunks labels plus accurate native labels/category paths and aliases preserve familiarity. Optional native-label-first presentation is not a separate layout. Index both vocabularies, historical labels and protocol names. Preserve semantic differences, units, unlimited encodings, actions and persistence. Allow intentional additional fully editable placements wherever native familiarity or Chunks tasks justify them. All occurrences share identical definition, exact-client instance, live value, pending/error and readback state. Generate reciprocal navigable **Also found in …** references automatically from available placements. Search deduplicates by setting ID plus exact client, lists locations and defaults to canonical home. Cross-links retain client and return context; no locked-profile disclosure.

Use existing Client Colours prominently, persistent profile name, backend label, accent and truthful connection state on index, nested pages, search, duplicate placements, edits, status/error and confirmations. Text identity and meaningful disambiguators remain when colours are off or labels duplicate; respect contrast, TalkBack and privacy. No new colour system. Switching profiles never transfers drafts, pending writes or stale callbacks.

## Capability inventory

Inventory documented and observed native configuration by backend/version/provider: qBittorrent application preferences, Transmission session get/set, Deluge core config with exact daemon routing, allowlisted legacy/modern rTorrent XML-RPC. These are starting points, not proof. For each key/group record native name/path, stable ID, placements, type/range/units/unlimited encoding, dependencies, permissions, capability, persistence, consequences, redaction and actual readback/effect. Classify writable, read-only, unsupported/refused, dangerous/out-of-scope or unresolved. Aim for all safely supportable ordinary settings; unresolved is work, not completion. Explain exclusions and native UI alternatives.

Inventory default/incomplete destinations, allocation/cache, global and alternative bandwidth/scheduling, download/upload/total queue, ratio/time/idle/completion policies, peers/connections, port/interface, DHT/PEX/LSD/encryption, tracker/proxy/privacy, automatic torrent management/categories, advanced and safe plugin-exposed ordinary settings where independently proven. No remote unpacker control; secret-bearing or access-changing settings require separate proven authority, otherwise refuse. Do not expose secrets in logs, search or backup.

### Bandwidth discovery on disposable clients

These observations apply to the listed versions. Each fixture ended with its initial inventory. Native settings edits and restoration in the discovery fixtures do not establish Chunks write authority, restart persistence, installed navigation or protected-provider capability.

| Backend and version | Native observation | Binding disposition |
| --- | --- | --- |
| Transmission 3.00 and 4.0.5 | Projected `session-get` returns `units.speed-bytes`, normal limit values and enabled flags, and alternate values and mode in one authenticated response. A disabled normal limit retained its configured value. The fixture returned 1000 bytes per speed unit. | Typed adapter readback candidate [#2267](https://github.com/gamesbyian/Chunks/pull/2267). Scheduler, persistence and additional server versions require separate evidence. |
| qBittorrent 4.6.3 | `transfer/downloadLimit`, `transfer/uploadLimit` and `transfer/speedLimitsMode` report the effective mode and rates. The effective limits changed from 72,704/44,032 to 19,456/11,264 B/s when alternate mode was enabled. A field argument to `app/preferences` still returned 202 fields. Submitting byte values below 1024 was observed to yield 1024 B/s for the tested values. | Effective observations and configured rates need separate binding. Leave the broad preferences response outside the narrow reader until sensitive-field handling and exact semantics are qualified. |
| Deluge 2.1.2.dev0 | Authenticated `core.get_config_values` through the selected daemon returned only `max_download_speed` and `max_upload_speed`. It retained fractional values 73.5/47.25 and distinct configured encodings -1.0/0.0. | Narrow read candidate. Establish the effective meaning of both encodings and cross-daemon isolation before mapping them to typed limits. |
| rTorrent 0.9.8 / libTorrent 0.13.8 | The two no-argument `throttle.global_down.max_rate` and `throttle.global_up.max_rate` getters in one `system.multicall` returned integer bytes/s, including 72,704/44,032 after the disposable explicit KiB setter. The nominal byte setter rounded 72,703 to 71,680 B/s. Both reported zero after restoration. The tested `get_download_rate` and `get_upload_rate` calls faulted. | Modern allowlisted typed readback candidate [#2267](https://github.com/gamesbyian/Chunks/pull/2267), exercised through authenticated HTTP and SCGI. Legacy aliases, permission restrictions, persistence and provider variants require separate evidence. |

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

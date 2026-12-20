# Native libtorrent capability audit — 2026-12-09

Owner-requested source audit. The subsequent owner direction adopts the meaningful native features and unrestricted multi-selection through the [binding native contract](../NATIVE-ENGINE-CAPABILITIES.md). That contract supersedes the earlier proposal and candidate-only disposition where adopted; this source census remains historical evidence, not an additional executable queue. Baseline Chunks `2a19c7d6faf9c767d804eb92360b608f314bd396`; [Local engine](https://github.com/gamesbyian/Chunks/blob/2a19c7d6faf9c767d804eb92360b608f314bd396/app/src/main/java/io/github/gamesbyian/chunks/engine/LocalTorrentEngine.kt), [Gradle dependency](https://github.com/gamesbyian/Chunks/blob/2a19c7d6faf9c767d804eb92360b608f314bd396/app/build.gradle.kts) declares libtorrent4j 2.1.0-39; upstream tag [v2.1.0-39](https://github.com/aldenml/libtorrent4j/tree/v2.1.0-39). The later qualified native build and actual packaged artifact must be rechecked on adoption. This is a source-based first-pass audit of native settings, flags and major wrapper classes, not a claim of runtime capability, complete whole-repository caller tracing, or inspection of every generated SWIG symbol. No build, physical test or native probe executed here.

## Findings and recommendation

Compare the [unified register](ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md), [intake/queue](../INTAKE-QUEUE-AND-POLICIES.md), [files/protocol](../FILES-PROTOCOL-AND-DIAGNOSTICS.md), [Create & Share](../CREATE-AND-SHARE.md), [expansion](../PROTOCOL-AND-CLIENT-EXPANSION.md), and [security](../SECURITY.md). Status refers to specification coverage, not completion. 'Candidate' means no explicit requirement found in reviewed contracts, not proof of absence. Existing binding outcomes retain their IDs and priority.

| Capability family | Disposition / actionable outcome |
| --- | --- |
| Active download/seed/check/total slots, native queue position | Already binding F02.05/06, O030; Local engine has reviewed native queue position and direct resume/pause, but no explicit active-limit settings calls found in inspected engine. Qualify auto-management, separate queued/paused/forced and independent limit effects. |
| Full-queue Start resolution, force start, queue next, pause-and-replace | Refine existing F02.06/F05.10 with explicit semantics; proposal below. Native bypass is not a strict cap. |
| Super-seeding | Candidate, especially new verified seeds and Create & Share. Tagged TorrentFlags.SUPER_SEEDING exists; native effect only for seeds. Verify readback, actual peer propagation, restart and private tracker constraints. |
| Share mode | Candidate expert feature, distinct from ordinary seeding: selective payload acquisition for swarm contribution; incompatible expectations with file priorities/completion. Verify exact selected bytes, traffic, consent and safe exit. |
| Upload-only mode | Internal flag already used for held magnet/checked admission; candidate user operation must have distinct intent/owner and never clear admission or error holds. Verify no payload writes and no premature resume. |
| Seed mode, no-verify files, disable_hash_checks | Intentional exclusion for ordinary user operations; conflicts with verified payload and identity guarantees. Never expose skip-verification shortcuts. |
| Stop when ready, metadata-only, default don't download | Internal and/or covered by metadata staging, O153; preserve existing safety fences, consider explicit stop-after-metadata/check only if distinct useful workflow. |
| Sequential download, per-file priorities, time-critical deadlines | Existing F04.15/O069 and F09.02/O084, preview owner already uses deadlines; candidate range-based sequential selection, partial-piece-first preferences and piece availability/partial-block diagnostics. Don't offer rarest-first as an independently selectable flag without real support. |
| Native readPiece/addPiece, moveStorage, renameFile, cache flush | Existing recovery, storage, E2 and verification contracts; low-level APIs are not safe public actions. No direct write behind active native writer, no unverified addPiece/overwrite; prove ownership, journal and independent bytes. |
| DHT/PEX/LSD per-transfer disable flags | Candidate explicit inheritable per-job controls; privacy-required restrictions already binding. Private torrents must never gain discovery override, and proxy/VPN/global Off takes precedence. |
| DHT fallback, bootstrap nodes, read-only/privacy lookup policy | Candidate bounded expert controls; distinguish privacy mitigation from anonymity. Direct DHT get/put/announce (mutable/immutable data) is unrelated to normal transfer UX; internal or exclude absent approved purpose. No arbitrary DHT publishing. |
| Tracker tier/announce choices, refresh and scrape | Creation tracker tiers and diagnostics/repair already covered in part; explicit per-job edit and tier policy, protocol preference, truthful reannounce/scrape and backoff details merit review. Respect min intervals, private account and passkey redaction; no ignore-min-interval user control by default. |
| HTTP web seeds (BEP17/19) | Local engine already imports and exports URL seeds; tagged TorrentHandle add/remove/list URL seed functions and builder URL seed functions exist. E1 export and O072 proxy policy mention webseeds. Candidate explicit inspect/edit/review/create, source health, independent traffic statistics and bounded concurrency. Verify BEP17 and BEP19 separately (Java convenience wrapper only shows URL seeds); private auth, SSRF, redirect, origin and no payload corruption. |
| Transport and peer classes | Existing F04.08–12, F13.01–03; explicitly consider incoming/outgoing TCP/uTP, mixed-mode bandwidth, LAN classes, protocol overhead accounting, DHT bandwidth, outgoing ports, DSCP, exact peer constraints. Do not claim full peer-class support without checking SWIG/session_handle. |
| Connection and upload algorithms | Existing O042/O064/O069; expert candidate fixed/rate choking and seed choking round-robin/fastest/anti-leech (verify enum values against exact native). Separate selection from unsupported algorithms and no unsafe artificial benchmark traffic. |
| Anonymous mode and peer fingerprint | Tagged SettingsPack supports anonymousMode; candidate truthful privacy setting, not anonymity, never spoof other clients or bypass private tracker rules. Prefer fixed client identity and safe defaults. |
| I2P, WebTorrent/STUN, TLS certificate torrents | Existing F13.02 and Create & Share browser route cover conditional transports; dedicated SSL torrent certificate workflow candidate, distinct from peer encryption/tracker TLS. Tagged TorrentHandle.setSslCertificate exists; prove build flags/JNI/native interoperability and Keystore policy before UI. Never weaken certificate validation or enable mixed anonymity routes silently. |
| Selective magnet file indices (BEP53), source nodes, similar torrents and collections in metadata | Candidate expert Create/share/intake controls. Tag TorrentBuilder supports nodes, similarTorrents and collections; BEP53 support needs exact parser/native proof. Never leak private infohashes in public metadata. Existing app collections are not BEP38 metadata. |
| Engine session statistics and counters | Tagged SessionManager.postSessionStats/postDhtStats and SessionStats; existing F08.10–12 and O079–O081 cover partial diagnostics. Candidate on-demand expert engine stats: payload/protocol traffic, redundant/hash-failed bytes, DHT routing, disconnect reasons, disk queues, file pool and resource warnings, source attribution. Bounded sampling/redaction, not always-on debug logging. |
| Disk/cache/FD, hashing, connection and buffer presets | Already O042/O070; measured Android low-memory, battery-saver, throughput and custom presets may be useful. OS-backed cache/mmap settings vary by ABI; no old libtorrent 1.x cache knobs assumed. Never enable unverified or platform-specific unsafe shortcuts. |
| Session pause/resume, state export/reopen sockets | Lifecycle/recovery already binding; don't expose raw session mutation bypassing per-transfer policy, privacy and receipt authority. |
| Alert masks, listeners, thread counts, low-level protocol timings and internal limits | Internal default; use measured tuning and failure diagnosis, not hundreds of raw options. Maintain cancellation and alert-loop safety. |

## Initial full-queue Start proposal (historical; superseded by binding O214)

Existing clients offer normal queue admission and a bypass (qBittorrent Force Resume, Transmission Start Now, Deluge disabling auto-management). See [qBittorrent API](https://github.com/qbittorrent/qBittorrent/wiki/WebUI-API-%28qBittorrent-5.0%29), [Transmission RPC](https://github.com/transmission/transmission/blob/main/docs/rpc-spec.md), [Deluge schema](https://deluge-web-client.readthedocs.io/en/latest/api_doc/schema.html), [libtorrent settings](https://libtorrent.org/reference-Settings.html). Not all backends have the same forced-start counting semantics.

When explicit Start would exceed the effective cap, show **All 5 transfer slots are occupied** with exact client, blocked cap(s), target name and category. Offer **Queue next** (default, respecting limits), **Pause another and start this** (select eligible active job(s) from that exact client; show state, progress, speed, ratio and protection; explain manual Pause does not automatically resume), **Start anyway (6 of 5)** only where a verified native override exists and policy permits it, and Cancel. Prefer inline accessible list or sheet, no hidden bystander mutation. Optionally offer a separate **Return selected transfer to queue** if qualified, not as a synonym for Pause. If one swap cannot free all applicable caps, require sufficient exact selections or refuse; downloading vs seeding vs checking slots differ. Forced, stalled/exempt and metadata-only states are separate. Queue-next behavior must not unexpectedly preempt an active job; native front movement must be qualified or label the actual behavior. No unconditional force and no automatic victim selection. No permanent global limit change for temporary override.

Revalidate fresh exact profile, target identity, complete current native roster, cap rules, and selected victim identities immediately before executing. For swap: explicit approved pause(s), independent readback, then checked Start only if cap/policies permit; a timeout or uncertainty blocks the subsequent write and presents read-only reconciliation. Partial success is reported exactly (including victim paused, target not started); no blind retry or automatic rollback. Respect storage/VPN/conditions/privacy/error holds, private tracker and seeding policies. Handle slot freed/occupied concurrently, remote clients changed externally, stale/locked/disconnected/unavailable inventory, process death, batch Start, and force override clearing; no unsupported remote emulation. Use existing command receipt and lifecycle owners. Acceptance: exact local and capable remote fixtures with five active and sixth paused, queue-next without bystander interruption, confirmed swap, refusal/cancel zero writes, races and uncertainty, separate download/seed/check limits, persisted pause/forced state, no unrelated job change and native readback. Adapt UX to actual backend capability. The owner subsequently adopted and strengthened this proposal: select any/all active jobs, surplus and mixed Pause/Stop/Return/Remove/Remove & delete data dispositions with separate destructive consent and exclusive backing proof. The binding contract controls.

## Exact tagged settings inventory

218 named keys (12 strings, 63 booleans, 143 integers; three internal maximum sentinels excluded). Source: [generated settings_pack.java](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/swig/settings_pack.java), blob `b9819234c0938e3c20a15a2af13d4a79702475e0`. Each key appears once in the following family triage; not every key is public-product material. † means literal `.key.swigValue()` seen in the pinned LocalTorrentEngine source; absence of † is NOT proof of non-use (convenience calls, other owners or native defaults may apply). Group-level dispositions are preliminary; individually qualify user-facing candidates with type, current native value, reset, persistence, Android effect and tests. Counters and generated native symbols are a separate universe.

### Safety, privacy and compatibility guards — internal/default-safe; never expose arbitrary disabling (21)

- string_types: `user_agent`, `announce_ip`, `handshake_client_version`, `peer_fingerprint`
- bool_types: `disable_hash_checks`, `allow_i2p_mixed`, `report_true_downloaded`, `no_recheck_incomplete_resume`, `report_web_seed_downloads`, `no_connect_privileged_ports`, `apply_ip_filter_to_trackers`, `ban_web_seeds`, `report_redundant_bytes`, `listen_system_port_fallback` †, `validate_https_trackers`, `ssrf_mitigation`, `allow_idna`, `enable_set_file_valid_data`, `socks5_udp_send_local_ep`, `proxy_send_host_in_connect`
- int_types: `predictive_piece_announce`

### Queue, activity, seed limits — covered by O029/O030/O043; explicit refinements proposed (19)

- bool_types: `auto_manage_prefer_seeds`, `dont_count_slow_torrents`, `incoming_starts_queued_torrents`, `support_share_mode`
- int_types: `active_downloads`, `active_seeds`, `active_checking`, `active_dht_limit`, `active_tracker_limit`, `active_lsd_limit`, `active_limit`, `auto_manage_interval`, `seed_time_limit`, `auto_manage_startup`, `share_mode_target`, `share_ratio_limit`, `seed_time_ratio_limit`, `inactive_down_rate`, `inactive_up_rate`

### Web seeds — candidate product controls plus bounded advanced tuning (7)

- bool_types: `always_send_user_agent`
- int_types: `urlseed_timeout`, `urlseed_pipeline_size`, `urlseed_wait_retry`, `urlseed_max_request_bytes`, `web_seed_name_lookup_retry`, `max_web_seed_connections`

### DHT, discovery and tracker routing — partly covered, candidates for explicit controls (43)

- string_types: `dht_bootstrap_nodes`
- bool_types: `use_dht_as_fallback`, `announce_to_all_tiers`, `announce_to_all_trackers`, `prefer_udp_trackers`, `enable_lsd` †, `enable_dht`, `dht_prefer_verified_node_ids`, `dht_restrict_routing_ips`, `dht_restrict_search_ips`, `dht_extended_routing_table`, `dht_aggressive_lookups`, `dht_privacy_lookups`, `dht_enforce_node_id`, `dht_ignore_dark_internet`, `dht_read_only`
- int_types: `tracker_completion_timeout`, `tracker_receive_timeout`, `stop_tracker_timeout`, `tracker_maximum_response_length`, `num_want`, `auto_scrape_interval`, `auto_scrape_min_interval`, `min_announce_interval`, `local_service_announce_interval`, `dht_announce_interval`, `udp_tracker_token_expiry`, `max_pex_peers`, `dht_upload_rate_limit`, `tracker_backoff`, `max_concurrent_http_announces`, `dht_max_peers_reply`, `dht_search_branching`, `dht_max_fail_count`, `dht_max_torrents`, `dht_max_dht_items`, `dht_max_peers`, `dht_max_torrent_search_reply`, `dht_block_timeout`, `dht_block_ratelimit`, `dht_item_lifetime`, `dht_sample_infohashes_interval`, `dht_max_infohashes_sample_count`

### Proxy, interfaces, NAT and transports — O062/O063/O071–O074/O078; native evidence needed (52)

- string_types: `outgoing_interfaces`, `listen_interfaces`, `proxy_hostname` †, `proxy_username` †, `proxy_password` †, `i2p_hostname`, `webtorrent_stun_server`
- bool_types: `upnp_ignore_nonrouters`, `enable_outgoing_utp` †, `enable_incoming_utp` †, `enable_outgoing_tcp`, `enable_incoming_tcp`, `anonymous_mode`, `announce_crypto_support`, `enable_upnp` †, `enable_natpmp` †, `prefer_rc4`, `proxy_hostnames` †, `proxy_peer_connections` †, `proxy_tracker_connections` †, `enable_ip_notifier`
- int_types: `outgoing_port`, `num_outgoing_ports`, `peer_dscp`, `utp_target_delay`, `utp_gain_factor`, `utp_min_timeout`, `utp_syn_resends`, `utp_fin_resends`, `utp_num_resends`, `utp_connect_timeout`, `utp_loss_multiplier`, `mixed_mode_algorithm`, `listen_queue_size`, `max_retry_port_bind` †, `out_enc_policy`, `in_enc_policy`, `allowed_enc_level`, `proxy_type` †, `proxy_port` †, `i2p_port`, `utp_cwnd_reduce_timer`, `upnp_lease_duration`, `i2p_inbound_quantity`, `i2p_outbound_quantity`, `i2p_inbound_length`, `i2p_outbound_length`, `announce_port`, `i2p_inbound_length_variance`, `i2p_outbound_length_variance`, `min_websocket_announce_interval`, `webtorrent_connection_timeout`

### Piece picker, peer policy and choking — O064/O065/O069; expert candidates (36)

- bool_types: `allow_multiple_connections_per_ip` †, `send_redundant_have`, `use_parole_mode`, `close_redundant_connections`, `prioritize_partial_pieces`, `rate_limit_ip_overhead`, `strict_end_game_mode`, `seeding_outgoing_connections`, `smooth_connects`, `auto_sequential`, `piece_extent_affinity`
- int_types: `whole_pieces_threshold`, `connection_speed`, `unchoke_interval`, `optimistic_unchoke_interval`, `initial_picker_threshold`, `allowed_fast_set_size`, `suggest_mode`, `choking_algorithm`, `seed_choking_algorithm`, `max_peerlist_size`, `max_paused_peerlist_size`, `seeding_piece_quota`, `max_suggest_pieces`, `num_optimistic_unchoke_slots`, `upload_rate_limit`, `download_rate_limit`, `unchoke_slots_limit` †, `connections_limit`, `connections_slack`, `torrent_connect_boost`, `peer_turnover`, `peer_turnover_cutoff`, `peer_turnover_interval`, `connect_seed_every_n_download`, `rate_choker_initial_threshold`

### Disk, memory and resource tuning — O042/O070; measure before exposing (27)

- bool_types: `no_atime_storage`, `disk_disable_copy_on_write`
- int_types: `file_pool_size`, `max_queued_disk_bytes`, `send_buffer_low_watermark`, `send_buffer_watermark`, `send_buffer_watermark_factor`, `disk_io_write_mode`, `disk_io_read_mode`, `recv_socket_buffer_size`, `send_socket_buffer_size`, `max_peer_recv_buffer_size`, `optimistic_disk_retry`, `tick_interval`, `alert_queue_size`, `max_metadata_size`, `hashing_threads`, `checking_mem_usage`, `aio_threads`, `max_http_recv_buffer_size`, `alert_mask`, `close_file_interval`, `send_not_sent_low_watermark`, `max_piece_count`, `metadata_token_limit`, `disk_write_mode`, `mmap_file_size_cutoff`

### Protocol timers, request bounds and remaining implementation controls — internal by default; expert exposure only with evidence (13)

- int_types: `piece_timeout`, `request_timeout`, `request_queue_time`, `max_allowed_in_request_queue`, `max_out_request_queue`, `peer_timeout`, `max_failcount`, `min_reconnect_time` †, `peer_connect_timeout`, `inactivity_timeout`, `handshake_timeout`, `max_rejects`, `resolver_cache_timeout`

## Tagged wrapper census

Distinct method names matched in selected high-level Java classes (overloads collapse; multiline signatures and inherited or SWIG-only calls may be missed). Source pointers support a later automated jar/API/caller reconciliation; list presence is not proof of Android runtime availability.

- [TorrentFlags](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/TorrentFlags.java) (0 distinct matched public method names; source blob `c7c50c445ed9265509b2226e564f902d2ea85e12`): `SEED_MODE`, `UPLOAD_MODE`, `SHARE_MODE`, `APPLY_IP_FILTER`, `PAUSED`, `AUTO_MANAGED`, `DUPLICATE_IS_ERROR`, `UPDATE_SUBSCRIBE`, `SUPER_SEEDING`, `SEQUENTIAL_DOWNLOAD`, `STOP_WHEN_READY`, `NEED_SAVE_RESUME`, `DISABLE_DHT`, `DISABLE_LSD`, `DISABLE_PEX`, `NO_VERIFY_FILES`, `DEFAULT_DONT_DOWNLOAD`, `I2P_TORRENT`, `ALL`
- [TorrentHandle](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/TorrentHandle.java) (59 distinct matched public method names; source blob `9b06c9bdaba20b2836300b6312e2286df8154496`): `addPiece`, `readPiece`, `setSequentialRange`, `havePiece`, `peerInfo`, `torrentFile`, `status`, `getDownloadQueue`, `infoHash`, `pause`, `resume`, `getFlags`, `setFlags`, `unsetFlags`, `flushCache`, `needSaveResumeData`, `queuePosition`, `queuePositionUp`, `queuePositionDown`, `queuePositionTop`, `queuePositionBottom`, `queuePositionSet`, `setSslCertificate`, `saveResumeData`, `isValid`, `makeMagnetUri`, `getUploadLimit`, `setUploadLimit`, `getDownloadLimit`, `setDownloadLimit`, `forceRecheck`, `forceReannounce`, `forceDHTAnnounce`, `forceLSDAnnounce`, `scrapeTracker`, `trackers`, `replaceTrackers`, `addTracker`, `addUrlSeed`, `removeUrlSeed`, `urlSeeds`, `pieceAvailability`, `piecePriority`, `prioritizePieces`, `piecePriorities`, `filePriority`, `prioritizeFiles`, `filePriorities`, `setPieceDeadline`, `resetPieceDeadline`, `clearPieceDeadlines`, `fileProgress`, `savePath`, `getName`, `moveStorage`, `renameFile`, `inSession`, `equals`, `hashCode`
- [SettingsPack](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/SettingsPack.java) (45 distinct matched public method names; source blob `e6aad7b2717071a4327927b6a44cd2b13eafdedb`): `getBoolean`, `setBoolean`, `getInteger`, `setInteger`, `getString`, `setString`, `getBytes`, `setBytes`, `clear`, `hasValue`, `getPeerFingerprint`, `setPeerFingerprint`, `downloadRateLimit`, `uploadRateLimit`, `activeDownloads`, `activeSeeds`, `activeChecking`, `activeDhtLimit`, `activeTrackerLimit`, `activeLsdLimit`, `activeLimit`, `connectionsLimit`, `maxPeerlistSize`, `maxQueuedDiskBytes`, `sendBufferWatermark`, `tickInterval`, `inactivityTimeout`, `seedingOutgoingConnections`, `anonymousMode`, `isEnableDht`, `setEnableDht`, `isEnableLsd`, `setEnableLsd`, `getMaxMetadataSize`, `setMaxMetadataSize`, `getDhtBootstrapNodes`, `setDhtBootstrapNodes`, `getWebtorrentStunServer`, `setWebtorrentStunServer`, `listenInterfaces`, `stopTrackerTimeout`, `alertQueueSize`, `getAnnouncePort`, `setAnnouncePort`, `defaultSettings`
- [SessionManager](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/SessionManager.java) (50 distinct matched public method names; source blob `d407e198d0d0aed1024df7c6e5fe47172b7563c3`): `swig`, `addListener`, `removeListener`, `start`, `stop`, `restart`, `isRunning`, `pause`, `resume`, `isPaused`, `stats`, `downloadRate`, `uploadRate`, `totalDownload`, `totalUpload`, `dhtNodes`, `isFirewalled`, `externalAddress`, `listenEndpoints`, `settings`, `applySettings`, `downloadRateLimit`, `uploadRateLimit`, `maxActiveDownloads`, `maxActiveSeeds`, `maxConnections`, `maxPeers`, `listenInterfaces`, `postSessionStats`, `postDhtStats`, `postTorrentUpdates`, `isDhtRunning`, `startDht`, `stopDht`, `find`, `download`, `remove`, `fetchMagnet`, `types`, `alert`, `dhtGetItem`, `dhtPutItem`, `dhtGetPeers`, `dhtAnnounce`, `moveStorage`, `saveState`, `reopenNetworkSockets`, `magnetPeers`, `lastAlertError`, `run`
- [TorrentBuilder](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/TorrentBuilder.java) (31 distinct matched public method names; source blob `3e88528a9f0d8cb578cc7f7bb4fa44a90622dce6`): `path`, `pieceSize`, `flags`, `alignment`, `comment`, `creator`, `creationDate`, `urlSeeds`, `addUrlSeeds`, `addUrlSeed`, `nodes`, `addNodes`, `addNode`, `trackers`, `addTrackers`, `addTracker`, `isPrivate`, `setPrivate`, `similarTorrents`, `addSimilarTorrents`, `addSimilarTorrent`, `collections`, `addCollections`, `addCollection`, `listener`, `generate`, `pred`, `progress`, `entry`, `numPieces`, `pieceLength`
- [SessionStats](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/SessionStats.java) (10 distinct matched public method names; source blob `89fe176b448365678dc84de2a498c25bb228585a`): `totalDownload`, `totalUpload`, `downloadRate`, `uploadRate`, `dhtNodes`, `add`, `tick`, `rate`, `total`, `clear`
- [TorrentStatus](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/TorrentStatus.java) (67 distinct matched public method names; source blob `9af2c67ac18c695b7e5f24cf3e812f3a15dafdac`): `swig`, `errorCode`, `name`, `nextAnnounce`, `currentTracker`, `totalDownload`, `totalUpload`, `totalPayloadDownload`, `totalPayloadUpload`, `totalFailedBytes`, `totalRedundantBytes`, `pieces`, `verifiedPieces`, `totalDone`, `total`, `totalWantedDone`, `totalWanted`, `allTimeUpload`, `allTimeDownload`, `addedTime`, `completedTime`, `lastSeenComplete`, `storageMode`, `progress`, `progressPpm`, `queuePosition`, `downloadRate`, `uploadRate`, `downloadPayloadRate`, `uploadPayloadRate`, `numSeeds`, `numPeers`, `numComplete`, `numIncomplete`, `listSeeds`, `listPeers`, `connectCandidates`, `numPieces`, `distributedFullCopies`, `distributedFraction`, `distributedCopies`, `blockSize`, `numUploads`, `numConnections`, `uploadsLimit`, `connectionsLimit`, `upBandwidthQueue`, `downBandwidthQueue`, `seedRank`, `state`, `needSaveResumeData`, `isSeeding`, `isFinished`, `hasMetadata`, `hasIncoming`, `isMovingStorage`, `announcingToTrackers`, `announcingToLsd`, `announcingToDht`, `getInfoHashes`, `lastUpload`, `lastDownload`, `activeDuration`, `finishedDuration`, `seedingDuration`, `flags`, `fromSwig`
- [PeerInfo](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/PeerInfo.java) (13 distinct matched public method names; source blob `c31b6d9b98d6993dd25e3292a751f9c360a2eb16`): `client`, `totalDownload`, `totalUpload`, `flags`, `source`, `upSpeed`, `downSpeed`, `connectionType`, `progress`, `progressPpm`, `ip`, `swig`, `fromSwig`
- [AnnounceEntry](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/AnnounceEntry.java) (7 distinct matched public method names; source blob `8f824bd16c471e50a428eeb656395935538dd04d`): `endpoints`, `url`, `trackerId`, `tier`, `failLimit`, `source`, `isVerified`
- [AddTorrentParams](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/AddTorrentParams.java) (48 distinct matched public method names; source blob `b89ebe35c50c92af5ac7da835f68b0c89e199e1d`): `getVersion`, `getTorrentInfo`, `setTorrentInfo`, `getTrackers`, `setTrackers`, `getTrackerTiers`, `setTrackerTiers`, `getDhtNodes`, `setDhtNodes`, `getName`, `setName`, `getSavePath`, `setSavePath`, `getStorageMode`, `setStorageMode`, `getTrackerId`, `setTrackerId`, `getInfoHashes`, `setInfoHashes`, `getMaxUploads`, `setMaxUploads`, `getMaxConnections`, `setMaxConnections`, `getUploadLimit`, `setUploadLimit`, `getDownloadLimit`, `setDownloadLimit`, `getFlags`, `setFlags`, `getUrlSeeds`, `setUrlSeeds`, `filePriorities`, `piecePriorities`, `peers`, `bannedPeers`, `getLastDownload`, `setLastDownload`, `getLastUpload`, `setLastUpload`, `getComment`, `setComment`, `getCreatedBy`, `setCreatedBy`, `getCreationDate`, `setCreationDate`, `parseMagnetUri`, `writeResumeData`, `writeResumeDataBuf`
- [TorrentInfo](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/TorrentInfo.java) (24 distinct matched public method names; source blob `aedeadbb4f05c07d99e8b2f8327b634ba062e9f5`): `swig`, `files`, `similarTorrents`, `collections`, `totalSize`, `sizeOnDisk`, `pieceLength`, `numPieces`, `infoHash`, `infoHashes`, `hasV1`, `hasV2`, `numFiles`, `mapBlock`, `mapFile`, `isValid`, `isPrivate`, `isI2p`, `pieceSize`, `hashForPiece`, `isLoaded`, `name`, `info`, `bdecode`
- [Priority](https://github.com/aldenml/libtorrent4j/blob/v2.1.0-39/src/main/java/org/libtorrent4j/Priority.java) (3 distinct matched public method names; source blob `8960b7b683812ac4f79225d9092cc7a2b9d06741`): `swig`, `fromSwig`, `array`


## Follow-through

The following high-value candidates have now been adopted in O214–O225: full-queue UX, super-seeding, explicit discovery controls, web-seed management, expert engine statistics, upload-only/share modes, advanced algorithms. Keep existing O030/O042/O069/O070/O072 and related work with existing owners. The remaining low-level settings default to internal/unsupported unless a measurable user outcome justifies exposing them. Re-run an actual compiled jar and JNI-symbol census on the adopted engine build (all public classes/overloads, generated SWIG methods, feature macros and session metrics), trace entire application callers, distinguish internal, directly exposed, existing binding, proposed, unavailable and intentional exclusions, and preserve exact installed/real-peer evidence. Do not disrupt active agents or treat this audit as a parallel queue. No runtime change or new completion claim.

Upstream references: https://libtorrent.org/reference-Core.html · https://libtorrent.org/reference-Torrent_Handle.html · https://libtorrent.org/reference-Settings.html · https://libtorrent.org/reference-Session.html · https://libtorrent.org/reference-Stats.html · https://libtorrent.org/reference-Alerts.html .

## December 12 binary and peer evidence

On main `b32701ca`'s pins, the [offline inventory and loopback case](../../experiments/native-capability-inventory/README.md)
checked the binding JAR (SHA-256 `f3cc58c318c7bcb680c9e20fd69695dd149602f33ccd953f932790dc771a4e35`)
against the [pinned libraries](../../app/native/libtorrent4j-native.properties).
Android arm64-v8a, Android x86_64 and Linux x86_64 each exported all 3,659
named JNI methods with no unmatched Java exports. Sorted LF-delimited names
have SHA-256 `58368977c384c052e449b160aef78e646aada771a496fda615b4ddbc975cdf31`.
Reflection counted 7,707 declared public methods including generated methods,
417 public constructors, 1,907 public fields and 27 fields of Flags wrappers.
Linux resolved 218 settings (12 string, 63 boolean, 143 integer) and 296
metric names with matching indexes. This is O225 asset evidence. The published
Android APKs predate these pins and the local download of the Actions build
from 49032614769 was forbidden. Run with --apk against an exact candidate,
trace compiled app consumers and classify operations, extensions and flags.
No Android runtime behavior follows from symbol presence alone.

O223 now has a genuine Linux peer result. The pinned host reported
libtorrent 2.1.0.0 and OpenSSL 3.5.10. With a disposable CA in the v1 info
dictionary, the sending peer emitted a certificate verification error for
a peer with a matching torrent name but unrelated issuer. Neither piece
was received. A distinct signed peer received and verified both pieces,
matching all 17,000 source bytes. Both certificate path overloads and
the SWIG buffer entry point are present. Only the three-path overload was
exercised. The first negative witness watched the wrong alert type and
timed out. The corrected witness requires the sender's actual PeerErrorAlert.
Keep O223 conditional pending Android secure credential lifecycle, equivalent
installed positive and negative transfers and independent implementation
interoperability. No app flow enabled by this experiment.

## December 13 packaged debug evidence

[Run 49048474656](https://github.com/gamesbyian/Chunks/actions/runs/49048474656)
built the [#2785](https://github.com/gamesbyian/Chunks/pull/2785) PR merge
`0298d6ff42ee80e9afa58d328a1407231c4dc1f8`. The artifact's source tree
`337b6c1048fbc2d8b24e7d1413f26377c0a61192` equals head `b5b49dfe`'s tree.
The GitHub connector retrieved artifact 16648103712 after the original
redirect route failed. Its SHA-256 matched GitHub's published digest
`a9c37f0f60d8ba1547654fd3228d4abe67d0a43e523e73b93fd05f96e2d4f53b`.
Both inner APK checksums passed. App SHA-256 was
`79f1d9f8fd6b11e72f2c6bb6774a5821ee3f097274be762070e8856edaa3eef7`.

[Offline inventory and caller scan](../../experiments/native-capability-inventory/README.md)
found both Android engine libraries byte-identical to their pins. The 3,659
native declarations across 14 DEX files agree by JNI name with the binding
and exports. The 30,776 packaged classes contained 2,011 direct references
from 234 Chunks methods to 443 distinct engine descriptors. No other package
outside the binding referenced it through the scanned instructions.

| DEX source | References |
| --- | ---: |
| LocalTorrentEngine.kt | 1,836 |
| LocalResumeIdentity.kt | 85 |
| LocalNativePieceEvidence.kt | 27 |
| D8 synthetic classes | 17 |
| LocalSessionStatistics.kt | 13 |
| LocalResumeMetainfoSourceV1.kt | 11 |
| StoppedCheck.kt | 7 |
| LocalQueueActivity.kt | 7 |
| AddFileChoice.kt | 7 |
| LibtorrentAlertLoopShutdownGuard.kt | 1 |

26 setting keys had direct references. Seven more appeared in a directly
called wrapper (DHT enablement, alert mask, connection and rate limits,
metadata size and DHT bootstrap nodes). 185 keys had neither reference.
12 of 27 named wrapper flags had direct references. No support status
follows from the other 15. Reproduction SHA-256 for surface.tsv without
the certificate option was `250011c1daef29ec873385d36d188ef653ab27778d1c5019ad38e533025bed63`
and for trace.tsv was `0badc61435a5c2f3800d170aebb70cbbcda17521a7e6a50cbd102d1f47dad0ca`.
This single debug tree predates further tracker settings. Rerun for the
release candidate. Reconcile numeric settings, implicit extensions, indirect
calls and actual runtime effects with the per-feature dispositions. Keep
O225 partial pending that classification and signed ARM64 evidence.

### O225 metric names in the same packaged debug build

Rerunning the [offline trace](../../experiments/native-capability-inventory/README.md)
against the identical APK and surface above produced SHA-256
`7c1a0cb8402258fb884b55b4bd406735cac0ff7f81700a0a4cf6a3f6b8faf8bd`.
Removing only metric rows reproduces the earlier trace digest exactly.
Of 296 names enumerated and index-checked on Linux, 29 appeared once
apiece in the static initializer of LocalSessionStatistics in classes3.dex.
No other non-binding class loaded one as a literal. The 267 unmatched names
remain unclassified for runtime use. An exact string match shows a packaged
reference, not a live Android counter, type check or display. Repeat on the
next build after statistics changes and compare with live session readback.

## December 20 packaged Local recovery evidence

[Run 50585415613](https://github.com/gamesbyian/Chunks/actions/runs/50585415613)
tested commit `9d1041f85a6d88c9fc268885ec48a55de3b58268`, tree
`3cb112239df3cdf4c419e3ed790bc7a622a0abe8`. Artifact 17349273904 matched
GitHub's SHA-256 `e737d4ae98b6641b8fa2ae7fbcc7f1f64f9be91c68e22454326def5b8333d5c2`.
Both inner checksums passed. Debug app SHA-256 was
`e24786a36eed989bd0ddd5090b73718a5e19788a5e45652e51ceee7375c64ce2`.

The [offline scan](../../experiments/native-capability-inventory/README.md)
verified both packaged engine pins and all 3,659 JNI names against the
binding, Android arm64-v8a and x86_64, and Linux x86_64. Across 14 DEX files
and 36,624 classes, 362 app methods contained 3,223 direct references to
568 binding descriptors. LocalPeerLayers reads piece_layers and
LocalResumeIdentity sets both Merkle trees and their masks. The installed
API 35 suite executed 15 cases, including recovery from a renamed hybrid
member with an incomplete sibling.

| Debug evidence | Count |
| --- | ---: |
| Direct setting keys | 67 |
| Additional setting keys through called wrappers | 5 |
| Setting keys without either reference | 146 |
| Named flags with direct references | 15 of 27 |
| Literal metric names | 100 of 296 at 105 sites |

These counts describe packaged references. Runtime effects, indirect
calls, extension classification and signed ARM64 qualification remain open.
Reproduction SHA-256 without the certificate option was
`37e4441e93fe89af4f98821e401a2725b755dc87c2fa63f756e1e957ae7da1e6`
for the inventory and
`dcab671d5c924d45fc4ceb52fd4f817b3eb91420a3b1f2480af159e34f6c1f1d`
for the caller trace.

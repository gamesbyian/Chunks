# BitTorrent protocol and client expansion

**Owner-approved extension 2027-01-01 (FI09–FI11/FI18):** [additional protocol and backend usefulness requirements](FUNCTIONAL-COMPLETENESS-AND-INTELLIGENT-USABILITY.md) includes optional authenticated remote control of Chunks Local, distributed related-content discovery, native WebTorrent interop and continuing exact backend/workflow parity. These are capability/feasibility-qualified, not automatic support for every native protocol; reuse existing identity, swarm/verified data, typed remote adapter, route and acceptance owners. Preserve the established conditional client roadmap and real evidence.

**Owner-authorized implementation convergence (2026-12-22):** Extend TorrentIdentity/UnifiedTransferKey and existing exact registration/Place owners to affected persisted consumers and receipt/command paths. Wire locator is not a full identity. Reuse the same sharing, file/priority, policy, alias and snapshot orchestration for v1/v2/hybrid when supported; keep real BEP52 layout/hash verification or backend wire dialect separate. Migrate legacy records with explicit unresolved hold, not silently truncate or re-key. Additional clients use existing application-level workflows with precise native adapter differences (O168–O177/O184–O186). See the [existing-owner convergence map](ARCHITECTURE.md#converge-existing-product-owners-during-functional-completion-2026-12-22); this clarifies implementation of the same existing requirements, not new release scope.

**December 22 status authority:** The [post-semantic reconciliation](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#december-22-post-semantic-reconciliation--exact-client-variants-and-dispatch-residuals) supersedes older implementation-state descriptions and dispatch triage below. Consult the assigned gate and exact variant in the register, rather than duplicating its dispatch counts here. Dispatch classes do not constitute acceptance or closure. Check current source and the affected row; retain the binding requirements and historical evidence.

Owner-authorized protocol and client requirements, adopted 2026-12-07 and governed by the unified completion decision 2026-12-09. E1–E4 are dependency-ordered engineering work packages within the same Android product goal, not later release scope. [WORK-QUEUE](WORK-QUEUE.md) sets execution order. Qualify additional adapters in independent increments; do not advertise an unqualified capability.

## E1. BitTorrent v2 and hybrid support

Implement BEP 52 end to end, using the pinned libtorrent native implementation where proven. First inventory actual JNI/engine capabilities and every caller that assumes a 40-character SHA-1 hash. Introduce one typed, versioned identity model with exact 20-byte v1 and 32-byte v2 digests, both for a verified hybrid; backend locators (including truncated hashes) are not canonical identity. Preserve original info dictionary bytes, strict bounded canonical parsing, v2 file tree, piece layers, Merkle roots, padding and file offsets; reject invalid lengths, duplicate keys, inconsistent hybrid layouts and unverified alias mappings. Parse btmh/btih magnets and require verified metadata before granting portable identity or destructive authority. Never manufacture a v1 digest from v2 or conflate independent jobs on different profiles. Preserve existing v1 storage and records through a versioned, tested migration; unknown or conflicting records remain safely recoverable.

Apply identity consistently to Universal Add, duplicate detection, inventory, Details, priorities, rules, routing, receipts, snapshots, resume, file recovery, cross-seed, checksums, sharing and Create & Share. Qualify each remote by its real version and wire semantics; unsupported formats/actions receive honest refusal before writes. Do not weaken existing v1 admission or hash checks. Do not enable unsupported paths merely because the JNI accepts a torrent. UI uses existing Add/Create/Details and capability explanations; show format and both exact identities where known, without creating a second workflow.

Acceptance: independent BEP 52 fixture generation and hash oracle; real v1-only, v2-only and hybrid peer download/seeding, cross-file and file-aligned layouts, padding, corrupt pieces/layers, magnet metadata, exact duplicates and distinct identities, process death/restart, stopped recheck, sharing/import round-trip and creation. Exercise migration, collisions of truncated identifiers, mismatched hybrid aliases, malformed/oversize input and no writes on refusal. Installed Android and real-client per-version evidence, arm64 and x86_64 native provenance, existing regression and DEX/R8 gates. Reference: https://www.bittorrent.org/beps/bep_0052.html .

### qBittorrent reported identities

On the [5.3.1 fixture](../experiments/remote-client-expansion/qbittorrent/bep52_readback.py), both public BEP 52 jobs used the v2 prefix as their WebUI locator. Filtering by either full v2 digest or the hybrid v1 digest returned HTTP 200 with an empty list. Recheck the full roster for aliases before using an empty filtered result as absence. Uncertain writes stay read-only.

Transfers compares two authenticated inventory responses before showing a declared pair or full v2 digest under the profile. A changed registration, conflicting topic, missing partner field or changed directory invalidates that read. The locator is a separate API address. Explicit stopped piece review and individually consented [file search](TRANSFER-FILE-RECOVERY.md#search-files-by-owner-and-reported-metadata) on 5.1.0 and 5.3.1 check the exported definition and geometry. A separate [sharing review](TRANSFER-SHARING.md) reads and strips two matching exports for the same verified registration. The normal list does not fetch private definitions. V1-only commands and automatic limits cannot adopt these reported registrations. Older servers without either field retain the legacy inventory path. No independent remote payload verification is claimed.

On qBittorrent 5.1.0, 5.1.2, 5.1.4 and 5.3.1, **Verify and stop** reads the private export for this operation. **Verify and start** can allocate files, download and share data. This default path requires two matching private definitions and complete wanted file lists under the selected folder. Both actions verify the authenticated account, full digests, registration time and directory before sending one request using the native locator. The WebUI cannot atomically compare a registration and change its state. A concurrent external replacement remains possible. Check the same registration and requested state after dispatch. A lost reply, changed registration or interruption leaves a full-identity receipt for explicit read-only reconciliation. That check reports current membership only. It cannot establish what happened earlier. Other versions, removal and automatic changes remain outside this capability.

With queueing on, Start sends at once only while a place is free. The free place is read again after the files are checked. If the queue is full, the same review as for a v1 transfer opens: queue it next, force it, or choose which transfers stop for it. Every transfer in that review is compared under its complete identity, folder and added time, so v2 and hybrid transfers can be the one that starts, one that stops or a bystander. A batch Start leaves such a job unchanged and says so. Stop also works for a transfer that waits in the queue. A stop can let a waiting transfer start.

Sequential download and first and last piece priority can be reviewed and changed for a stopped, incomplete v2 or hybrid job, as for a v1 job.

**Move files to another folder…** asks qBittorrent to move a v2 or hybrid job's files. It is sent only while the exact registration is listed. The result is read from the job with the same identity and added time in the new folder. That shows the new folder, not that every file arrived, so check the downloaded files there before removing anything from the old folder.

If files are already in the reviewed folder, use **Review existing data** and **Recheck existing data** on a stopped registration with no pieces, downloads or skipped files. This requires the client’s complete private export. qBittorrent temporarily starts the transfer for checking and can contact the network. Disable queueing, automatic management, manual category paths, share limits, completion email, scripts and backups, preallocation, the incomplete suffix and separate download folders. Chunks requires a transition to stopped with every piece, file and wanted byte reported complete and no downloaded bytes. An incomplete result, a slow check or a lost response can leave confirmation pending. Check qBittorrent before acting again. Chunks cannot independently read the remote disk.

A resolved magnet may report full metadata before it can export piece layers. In Details, **Choose matching .torrent** reads a complete document on this device. Both digests must match when reported. The document stays on the device and its trackers do not replace the client’s trackers. Confirm Start or Stop separately. Require two matching observations of the registration, folder, native paths, lengths, piece ranges and wanted priorities against the document. The same account, version, queue, receipt and state checks apply. Use the matching document to review priorities while stopped. Both transfer limits support selected files while stopped, downloading or seeding. A changed state or priority can invalidate the review. Select the document again after leaving the review. The client must still obtain missing layers from peers. Chunks cannot guarantee peer availability or verify the remote filesystem through this operation.

For a stopped multi-file job with zero completed and downloaded bytes, open **Review file priorities** before Start. Choose **Skip this file** or restore a wanted priority. Keep at least one file selected. The separate incomplete folder, unwanted folder, incomplete suffix and preallocation must be off. Use **Review selected files before Start** to check every path, length and choice, then **Start with this selection**. With queueing on it needs a free place. The ordinary all-files Start refuses skips. Check the destination first. qBittorrent can create full-size zero-filled files for skipped entries. Selected progress does not establish which files contain data. After Stop, **Review selected files before Resume** can resume a partial or complete selection without changing which files are wanted. A completed selection can seed or download repairs. Confirmation for a completed selection requires seeding state and unchanged completed file reports. It requires two stable reports of the same selection and progress, positive downloaded and completed counters, zero progress on skipped files and file fractions consistent with the reported completed bytes. Rounded or contradictory reports can block Resume. These are client reports. Check existing files on the client first. Peer availability can change after a stop.

While qBittorrent 5.1.0, 5.1.2, 5.1.4 or 5.3.1 reports an active metadata lookup, **Check and stop metadata lookup** requires the same full topics and registration, no definition and zero payload. This stops one unforced lookup without exporting a definition. If metadata arrives during the request the same job might be paused. A changed state leaves the result unconfirmed. Check membership without retrying, including when the client now reports a hybrid for a previously v2-only topic. This cannot authorize another operation or resume the lookup.

Universal Add accepts pure v2 and hybrid magnets on these two qBittorrent versions with Start off. Use only exact topics, an optional display name and trackers. Clear the Chunks alias. Chunks sends the entire link to the selected client and sets the reviewed folder explicitly with automatic management disabled. It checks the full roster for related registrations before submission. The 5.1.0 acknowledgment is generic and the 5.3.1 reply names the locator. Two agreeing full roster observations establish the stopped registration and folder. Neither proves that the topics belong to one metadata definition. After a lost reply, Check status reads membership without repeating Add. For a stopped magnet without metadata, Details offers **Fetch metadata and start**: one Start for the exact registration, with a free queue place if queueing is on. qBittorrent then downloads every file. To choose files first, use the lookup below when adding.

On 5.1.0, 5.1.2, 5.1.4 and 5.3.1, **Fetch metadata on Add, then stop** separately authorizes peer and tracker contact. Keep payload Start off. This uses the [native stop condition](https://github.com/qbittorrent/qBittorrent/blob/release-5.1.0/src/base/bittorrent/torrentimpl.cpp#L1851-L1860) and requires queueing, automatic tracker additions and the separate incomplete folder off. The lookup can continue after leaving. Confirm the stopped registration only after two matching full rosters report metadata, the chosen folder and zero completed bytes. A newly reported hybrid must retain the requested full SHA-256. Pin both topics to the receipt. Definition export can still fail for missing layers, so file commands require their own proof. On 5.3.1 the [torrent controller](https://github.com/qbittorrent/qBittorrent/blob/release-5.3.1/src/webui/webapplication.cpp#L907-L915) and its [metadata cache](https://github.com/qbittorrent/qBittorrent/blob/release-5.3.1/src/webui/api/torrentscontroller.h#L131) belong to one WebUI session. Chunks logs in separately and never primes that cache. Do not reuse an external session for this operation.

If an ordinary stopped v2-only magnet gains a second topic before Check status, the explicit read can bind the pair after two stable reports with metadata, stopped state, zero completed bytes and the chosen folder. This confirms current registration only. A changed pair cannot replace the earlier binding.

Before registration, choose **Check a .torrent against this magnet** to verify a public definition offline. Every supplied topic must match. Chunks discards the document’s trackers and keeps only the admitted magnet trackers. Review the resulting document and folder before a separate stopped Add. A failed check leaves the magnet unchanged. This cannot upgrade a registration already on the client.

The same qBittorrent versions also accept a reviewed v2 or hybrid document stopped. Keep the original, use the reviewed save folder with no separate incomplete folder, and register all files at Normal. Chunks sends the full document including trackers, excluding unsupported documents before upload. Supported layouts have 1–256 nonempty payload files, at most 524,288 pieces and no resume or path overrides. The session checks two private exports and file lists for matching digests, path, size, piece range and level. Check status repeats that verification with fresh user authorization. It cannot claim a new Add from membership alone.

**Remove job…** in Details unregisters one v2 or hybrid job on these versions and keeps its files. **Also delete its downloaded files** is a separate choice that shows the folder, the file count, their size and any transfer that shares them. Chunks reads the full roster and every overlapping file list twice under complete registrations, refuses when another job uses a file or anything changed, and sends one request. Absence of the job never confirms that the files are gone.

### Identity, registration and persistence

After **Check full infohashes** on a verified Local hybrid, **Review earlier Local display name** checks only the Local v1 key. The suggestion is separate from normal lookup. The person can copy a recognized name to the verified pair after another native registration check. A concurrent edit, malformed or existing target, or pending name blocks a copy. Keep the single-digest record and other accounts intact. Never propose a label from a pure-v2 locator, infer ownership of other settings or retry an uncertain save automatically.

Local pending record version 3 adds the original directory device and inode to the checksum. Version 2 covers the original encoded magnet (including both supplied topics, trackers and file selection) and destination with SHA-256. This detects corruption, not hostile replacement. Existing version 1 and 2 records retain their canonical format and are never rewritten by observation. Check the locator and topics, keep damaged records for recovery and report inaccessible inventories. A restart restores only a stopped pending registration. Never infer verified identity, possession or Start permission from the record.

While a saved Local magnet is still waiting for metadata, stop it and cancel any automatic Start request. In **Check saved magnet request**, verify the requested hashes and file numbers, then choose **Check a matching .torrent offline**. If a hybrid file lacks piece layers, select matching documents or choose **Use files from stopped Local transfers**. Enter a public source hash and select the files to read. Repeat for other sources, then choose the hybrid document from the source panel. Chunks reads up to 32 sources and 8 MiB in total. For a partial file, choose different transfers whose verified pieces cover it completely. When recovering several equal-size partial files, use v2 or hybrid sources with matching file roots. The selected data supplies hashes only. No possession or file relocation is inferred. Chunks verifies the public definition against every requested topic and checks the original folder and requested indices. **Use definition and keep stopped** keeps the magnet’s admitted tracker tiers and web seeds. The document supplies no network addresses. Review the resulting file choices before starting. If the result is uncertain, reopen Local and inspect the saved registration before taking another action.

For an unresolved stopped hybrid magnet with no payload or outstanding Add, **Rebuild definition from matching files** checks selected copies offline within the layer limits below. Verify every selected member’s v1 and v2 pieces against the retained info bytes and native layout. Only the rebuilt trackerless definition can be saved after explicit review. Never retain the file grant, change a tracker, import possession or redirect storage. Reject changed native owners, folder changes, pending registrations and nonempty resume claims. Check both committed records and reopen after uncertainty.

A stopped public Local magnet can lack piece layers after metadata arrives. In expanded details, choose **Check torrent definition** and review a matching public file, the full hashes, folder and document checksum. **Save verified definition** retains the complete file, including any sensitive addresses, only after rechecking the native registration and an untouched stopped resume. Compare both committed records before exposing the identity. Reopen after uncertainty. This neither submits another Add nor changes current trackers or downloads payload.

- The canonical key pairs the exact environment with verified `TorrentIdentity`. Keep native handles, the 20-byte libtorrent `getBest()` result and opaque remote job IDs as locators belonging to that environment. Even the pinned SHA-256 lookup can return a handle for a different digest with the same first 20 bytes. Use full `info_hash_t` digests for native readback. Cold restore requires native duplicate refusal and exact full-identity readback before publishing the handle. Any locator-based operation requires an unambiguous current handle and full-identity confirmation before dispatch and on independent readback.
- Magnet topics are requests. Check every supplied topic against the same independently validated definition before attaching an alias or enabling payload traffic or recovery. Hybrid metadata supplies a durable association only after the v1 and v2 layouts agree. A v1 or v2 match in isolation cannot reconcile a conflicting pair. Keep unverified metadata held and unavailable to portable snapshots, job handoff and destructive actions.
- `TorrentMetainfoReader` owns bounded original-byte parsing. Validate BEP 52 binary keys, aligned file extents and piece layers independently of JNI. Compare native version flags, both full hashes and index/offset geometry before admitting a definition. A verified piece layer establishes expected hashes. Native piece verification and independently checked destination bytes establish payload evidence.
- `TorrentV2Definition.piece` derives the expected hash, file-relative offset and exact byte length of a complete destination piece from validated metadata. It counts payload files independently of hybrid padding entries and hashes 16 KiB blocks with the BEP 52 tail rules. The caller still needs a stable, independently proven backing and separate authority for any write.
- Migrate `LocalResumeDatabase` inside its existing durable transaction and authority namespace. Preserve original locator, phase, revision, resume BLOB and checksum across schema migration. Associate a versioned identity only when original metainfo and native readback prove the mapping. A saved 40-digit value by itself can be a v1 digest or a truncated v2 locator. Keep unresolved rows and removal tombstones. Hold conflicting rows for read-only reconciliation and prevent their locators from admitting a new job. Validate reopen and interrupted upgrade without reimporting legacy files or replaying writes. Retain the verified v2 piece layers alongside the original definition before enabling Add or portability. Full native digest readback alone may survive a restart even when native metainfo re-export fails to reconstruct the layers.
- The resume metainfo record keeps the verified byte buffer and checksum beside the full identity in the same transaction as the resume binding. An ordinary native checkpoint preserves that record and confirmed retirement clears it. On cold restore, retest the retained definition against native full digests, payload paths, lengths, positive file offsets, roots and piece count before using its identity or expected hashes. A legacy export that passes the same checks can supply verified info and layer bytes. Widened Add must supply its original reviewed source bytes.
- Checked Local registration for a reviewed v2 or hybrid definition reserves the exact Place and obtains the serialized resume from the new paused handle. Validate the full identity in the resume header and embedded metainfo, declared backing, unmanaged state and absence of pre-existing piece claims. Commit the resume and original definition together under the resume revision check and confirm both stored rows before publishing the handle. Until confirmation, keep commands and checkpoints away from the handle and hold its backing through an uncertain result. A restart observes durable state without replaying the Add. Universal Add still needs its full-identity review and reconciliation before using this backend path.
- Before Add, Local also offers optional hybrid review for magnets with one btih and one btmh. An offline document or a v2 peer lookup must prove both topics against the same original info bytes. A proposed btih never authorizes a second lookup. Keep the ordinary pending magnet action separate. Selection, exact source URLs, peer hints and unrecognized fields never silently fall through to this review.
- For a public v2 or hybrid magnet, **Choose matching files** selects local copies through the document picker. **Check files with peer metadata** reads up to 8 MiB total plus an overflow byte, then requests metadata under the usual Local network settings. Retire the metadata handle before rebuilding the piece layers. **Rebuild definition from matching files** uses the same verifier offline for an eligible stopped magnet. Select one copy per distinct root needing a layer, in any order. Limit the torrent to 32 payload files and files from the picker to 8 MiB in total. Stopped Local transfers can supply up to 64 GiB in total, read in blocks. Repeated members count toward the limit. Require the original info bytes, exact topics, native geometry, complete layers and every selected piece, including hybrid SHA-1 checks at each member offset. Refuse unrelated or duplicate copies and missing layers. The selected files supply hashes only. No grant is retained, no bytes are served from them and no possession or destination is inferred. Continue through normal Add review or explicitly save the stopped definition. Use a complete matching .torrent when the copies cannot prove the layers within these limits.
- Local btmh-only review can also match a public document offline before Add. Bind the complete topic, validate the original info and all required layers, and reconstruct only the magnet’s admitted trackers. Accept up to 16 distinct HTTP, HTTPS or UDP addresses within the magnet limit, one tier per address in input order. Show hosts before lookup. Reject duplicate or unsupported trackers and overflow without contacting peers. Discard the document’s other endpoints and grant no original-document deletion authority. Missing peer layers alone still refuse review. This path neither inserts nor replays a pending magnet.
- Verify v2 and hybrid exports from the live handle against its full identity, paths, geometry and piece layers. Refuse export when native reconstruction is incomplete. Retained tracker URLs belong to the original source. Export needs the current reviewed tracker and web-seed configuration.
- Move callers in ownership order. Local Add and `LocalTorrentEngine` own admission, handle registration and restart. `UnifiedTransferKey`, environment snapshots, operation receipts and routing own exact profile-scoped visibility and actions. Migrate persisted per-job policies, notes, media, snapshots and shares with their owning schemas. Keep current remote adapter commands on their qualified version contracts until each real backend proves full identity, metadata, restart and refusal behavior.

| Boundary | Existing owners to qualify or migrate |
| --- | --- |
| Intake, reviewed Add and Create | `MagnetDraftCheck`, `TorrentLinkImport`, `UniversalAddCoordinator`, Local and remote Add adapters, `SourceTorrentArchive`, `TorrentMetainfoBuilder`, `CreateSeedCopy`. Verify the claimed topics and original definition through navigation, recreation and exact native or daemon readback. |
| Inventory, Details and commands | `UnifiedTransferKey`, the Combined read owners, exact operation receipts, lifecycle, session removal, priorities, batch/Move and Finish in Order. Carry the owning profile and verified identity through selection, uncertain outcomes and destructive review. |
| On-disk app state | Resume DB and legacy event store, snapshot manifests and restore journals, aliases, collections, notes, outcomes, progress/history, seeding, watchdog, routing, archive and publication settings. Use each store's existing owner and version boundary. Credential/profile digests, artwork cache keys and checksums have their own formats and need no torrent identity conversion. |
| Payload and portability | Local archive/inspection/recovery and cross-seed, remote path mapping, metainfo review/export and batch handoff. Preserve full versioned file geometry and bitfield proof. Keep snapshot v1 readers and format-specific verification available for existing exports. |
| Remote protocol | `ClientHashes`, `StoppedRemoteAddPlan`, `TransmissionClient`, `QBittorrentClient`, `DelugeClient` and `RTorrentRemote` with their read owners. Probe exact version, hash format, wire locator, complete definition availability and independent readback before widening any contract. |

## E2. Verified swarm merging

Extend [cross-seed and payload copy](CROSS-SEED-AND-PAYLOAD-COPY.md), not a second matching or storage engine. Help complete compatible files in different swarms by transferring only independently verified available ranges into an eligible destination job. Start Local with independent physical backing; shared backing requires its separate ownership model and proof. Match via exact v2 file roots where available; size/path/name alone are suggestions, never evidence. V1 uses exact candidate piece geometry and verified destination-piece hashes, including sibling bytes and padding. Treat partial or concurrently changing data as unavailable unless stable verified reads are demonstrated. Native injection/priority changes need explicit capability proof; never write directly behind an active native writer. Begin with stopped reviewed target, bounded staging and native recheck; active coordinated merging is a subsequent gate, not implied by offline comparison.

Expose an opt-in, default-off policy in Options and a contextual review in Details/Find compatible torrents. Show exact selected source/target jobs and Places, matched/verified/missing bytes, independent-copy cost, progress, pause/cancel, refusal and actual independently verified recovered bytes. No new root navigation. Explicit per-job consent before mutation; automatic execution only within separately reviewed eligible scope. No tracker disclosure, private-to-public promotion, cross-account scan, silent source modification, unapproved job Add or deletion. Preserve original seeding, tracker rules and separate byte/upload/download accounting. Reuse existing task, journal, storage budgets and cancellation owners. No blind replay after uncertain write.

Acceptance: controlled two incomplete swarms with complementary verified ranges and no complete seeder; exact destination completion and real seeding after native verification. Different piece sizes, reordered files, partial boundaries, v1/v2/hybrid, equal-size wrong bytes, stale source or target, concurrent writers, interruption, restart, insufficient space, private scope, cancellation, unchanged source and unrelated jobs. Demonstrate benefit against a no-merge baseline; verify actual bytes independently. Remote merging only where real backend APIs and authorized byte access support it; RPC alone is insufficient.

A complete hybrid destination piece must match the SHA-1 digest of its declared v1 extent and the BEP 52 Merkle root of its file bytes. The v1 digest includes the declared zero padding. A matching v2 root with a conflicting v1 digest gives no payload-reuse authority.

An offline write requires the same verified effective roster used by Local recovery and Remove, exclusive target backing across Places and jobs, and a stopped native handle under the existing mutation fence. Stage bounded complete destination pieces with source descriptors pinned to the reviewed files. Revalidate the two exact jobs, backing identities, target reservations and free space before any commit. Recheck through libtorrent and confirm completed destination bytes independently. Keep both writer exclusion and staged recovery state across uncertainty. Prove the native cache and disk-writer handoff separately before permitting an active target. [Local recovery](TRANSFER-FILE-RECOVERY.md) · [Cross-seed and payload copy](CROSS-SEED-AND-PAYLOAD-COPY.md)

### Running destinations

Details offers this since [#3848](https://github.com/gamesbyian/Chunks/pull/3848). It was
built in [#3661](https://github.com/gamesbyian/Chunks/pull/3661). The path uses one
public, single-file running destination already placed in Upload only by
the user. One pinned donor must cover every missing piece. Only the native
writer submits pieces. Each submission requires a current registration,
unchanged peer download counters, an empty block queue and the exact
remaining piece map. Pause and cancel apply between submissions.

The [installed API 35 run](https://github.com/gamesbyian/Chunks/actions/runs/50608967663)
at `7647fdfb7` passed 26 cases. Independent peers downloaded the completed
v1 and pure-v2 payloads. Killing the process after the first hybrid
checkpoint left a 16,384-byte gap. A new process verified the partial
map, preserved the original intent and assigned no recovery credit.
A complete file without the terminal receipt also receives no credit.
This evidence excludes simultaneous peer downloads and broader layouts.

### O181 BiglyBT merge scope

The engine can merge files. The bundled RPC surface does not expose a reviewed pair operation. The [global merger](https://github.com/BiglySoftware/BiglyBT/blob/v4.2.0.0/core/src/com/biglybt/core/global/impl/GlobalManagerFileMerger.java#L372-L420) scans the daemon inventory when **Merge Same Size Files** is enabled. Changing that preference can involve unrelated jobs. Its [merged byte counter](https://github.com/BiglySoftware/BiglyBT/blob/v4.2.0.0/core/src/com/biglybt/core/global/impl/GlobalManagerFileMerger.java#L2323-L2346) increases before the block write and cannot prove verified recovery.

The pinned plugin archive contains the RPC dispatcher in `XMWebUIPlugin.java` (lines 1747–1999) and the global configuration getter (lines 2118–2146). The built-in methods offer no pair-scoped piece import or writer handoff. The dispatcher can delegate to installed extensions, so this conclusion applies only to the tested bundle. Keep configuration writes separate from merge approval.

Run `python3 experiments/biglybt-app-inventory/swarm_merge.py BiglyBT.jar xmwebui.zip` with the [pinned fixture](../experiments/biglybt-app-inventory/run.py). The network-isolated daemon returned the global preference. Its three exact stopped jobs omitted `mergedData`, `mergedBytes` and `swarmMerge` from selected reads. The roster stayed unchanged. Missing fields mean unknown. The probe performs no merge and establishes no capability for other versions, extensions or separately mapped filesystems.

## E3. Additional remote clients

**Binding owner disposition (2026-12-23):** [conditional scope and trust decision](DECISIONS.md#d-v1-conditional-scope-and-trust-20261223). Local, rTorrent, Transmission, qBittorrent, Deluge, aria2 and BiglyBT are the seven adopted clients. The other named candidates below are conditional; absent an established supported interface, applicable rights and genuine authorized fixture, they are not v1 shipping blockers. Preserve existing evidence and honest unqualified status; no speculative adapters. Linux µTorrent Server is deferred from v1; DSM is deferred unless a free authorized genuine fixture becomes available. BitComet official structured access and Windows Classic may proceed only within actual permissions; Vuze, µTorrent Web and KTorrent require a practical maintained authorized interface. No paid provisioning or automatic adoption.

Use one capability-qualified adapter architecture, stable exact profile/principal identity, versioned backend type, shared Add/Transfers/Details/Connections, settings registry, policies, routing, snapshots, artwork, colours, privacy and uncertain outcome owner. Inventory hard-coded roster assumptions and preserve existing persisted backend identifiers. No separate client-specific root screens or mandatory intermediary. Add client selection and native capability explanations through existing Connections and Options. Unknown/unqualified versions fail closed for mutations; do not advertise unsupported features.

| Candidate | Proposed order | Reproducible real-client qualification investigation |
| --- | --- | --- |
| BiglyBT | First cohort | Headless JVM and RPC plugin; probe Transmission compatibility and differences, do not assume interchangeable wire contracts |
| aria2 | First cohort | Pinned Linux daemon JSON-RPC; verify torrent-specific lifecycle, GID versus infohash, pause and data-removal semantics |
| BitComet | First cohort | Investigate official Linux console/container and authenticated remote API; verify licensing, unattended install and real read/write semantics |
| µTorrent Classic | Next cohort | Official Windows Classic 3.6.0 build 47390 package resolves through the vendor and has a pinned RainCo HK Limited signature. Windows verification runs without executing or distributing the installer. Unattended offline provisioning, license constraints, WebUI and client version/capabilities remain to be established. |
| Synology Download Station | Next cohort, hardware-dependent | Official API and genuine authorized DSM/virtual DSM fixture or volunteer; mocks do not qualify |
| Vuze | Conditional | Maintained compatible headless RPC, licensing and overlap with BiglyBT |
| µTorrent Web | Investigate separately | Authorized Windows fixture; supported API and authentication, no assumption of Classic compatibility |
| KTorrent and other maintained alternatives | Conditional | Verify actual supported interface, demand and reproducible provisioning before committing |

Connections → **Inspect an additional client** uses the shared read-only inventory review for BiglyBT 4.2.0.0 with XMWebUI 1.3.3 and aria2 1.37.0 with BitTorrent. It uses the exact entered endpoint and temporary credentials. The review has a bounded display and marks current reported hashes as sensitive when copied. It does not create persistent client profiles or grant engine operation capability. Those belong to shared onboarding and its qualification gates.

Candidate order is engineering prioritization, not a commitment to unsupported or unmaintained APIs. Record feasibility, pinned versions, upstream references, licensing/redistribution, security, capability matrix and blocking dependencies before implementation. Stage independently, first read-only connection/inventory, then complete vertical daily-use journey. The initial UI architecture and truthful capability gates precede visual refinement; individual additional clients ship only after qualification. If a genuine fixture cannot be provisioned, retain the conditional candidate as explicitly blocked/unqualified, without treating it as an adopted v1 shipping requirement.

The staged aria2 1.37.0 reader requires an exact JSON-RPC address and observes that the daemon demands authentication before sending the configured RPC secret. It keeps daemon GID and v1 infohash separately, compares bounded queue counts with the exact active, waiting and retained stopped lists, and counts ordinary downloads separately. An unallocated job's total remains unknown. The saved profile and lifecycle paths have separate gates below.

The vendor BitComet Linux 2.23.1 binary runs directly on a pinned Ubuntu base with the vendor assets mounted read-only, a temporary profile, a nonprivileged account and an isolated loopback network. The fixture supplies ephemeral WebUI credentials through the vendor daemon’s supported environment settings. The fixture independently matches the running process to the checksum-verified vendor package and proves authenticated legacy task and statistics reads. The [official AJAX interface](https://wiki.bitcomet.com/ajax-interface-for-remote-download/) documents XML inventory from 1.34 onward. Only 2.23.1 is qualified here. The disposable fixture rejects anonymous and incorrect credentials on `/panel/task_list_xml`, verifies an empty list, submits one generated 16 KiB torrent through the vendor's own form and confirms the exact v1 digest, size, name, running state and zero download progress. The all-zero v2 field supplies no identity. The fixture never exports XML, tracker URLs or credentials. This establishes a WebUI read capability only. Form submission is test setup. Global actions do not establish per-job commands. The JSON task route returns App Access disabled with or without those legacy credentials. Token-authenticated structured inventory, identity and mutation capabilities remain unqualified. [Vendor Linux package](https://download.bitcomet.com/linux/x86_64/BitComet-2.23.1-x86_64.deb)

**Connections → Inspect an additional client → BitComet** takes the HTTPS
WebUI root and temporary WebUI credentials. HTTP is limited to loopback.
The only request is a GET of the documented XML inventory, first without
credentials and then after challenge. Redirects, malformed text, partial
lists, duplicate registrations and nonzero v2 fields withhold the report.
Limit the UTF-8 response to 512 KiB and 256 tasks. Show the reported name,
size, v1 hash and running indication. The response supplies no version.
Discard comments and tracker URLs. The XML field cannot prove a complete
portable identity. Never use the displayed hash to dispatch commands.
Only the one-task BT case has genuine daemon evidence. The parser counts
HTTP and FTP rows separately without displaying addresses.


## E4. Real-client qualification and operating plan

Use disposable GitHub-hosted Linux/Windows runners and authorized client packages, isolated credentials, ephemeral backing directories, loopback or isolated peer network, synthetic deterministic legal fixtures, independent hashes and independent daemon/filesystem readback. No owner PC, personal Seedhost subscription, new paid account, public tracker or mandatory cloud service. No protected host writes beyond existing authorization. Do not expose credentials or private metainfo in logs/artifacts. Pin artifacts and verify checksums where available; document install/license limitations, cleanup and version matrix. Genuine DSM may require authorized external test access; do not provision paid infrastructure without owner approval.

For every candidate, prove exact endpoint/authentication, complete and partial inventory, reconnect/stale state, actual stopped Add and Start/download/seed/Stop, supported priorities and settings, exact session-only Remove and separately authorized Delete data, shared-backing refusal, lost ACK/no replay, independent account isolation, restart, v1/v2/hybrid supported or explicit refusal, job-only handoff, applicable real byte access, installed Android shared UI and accessibility. Test unsupported operations as refusals, not silent success. Record exact source/tree, real client version, APK identity and executed named receipts. Fixtures/mocks are unit evidence only; genuine daemon, installed Android and physical/production tiers remain distinct. Use targeted adapter lanes and one assembled regression campaign, with existing five-client gates preserved. Do not advertise a candidate until its declared support tier is independently qualified.

## Scope and exit

Complete the currently adopted Android specification as one goal. E1–E4 have feature-specific functional and entry-point acceptance, but share the final completion gate with all other binding outcomes. E2 active execution depends on verified writer safety. Deliver each additional adapter in independently qualified increments, respecting its documented feasibility conditions. Report one deduplicated implementation and acceptance denominator. A binding requirement is accepted only from evidence, proven capability limitation with truthful fallback or an explicit owner-approved deferral. Existing release, physical, privacy, safety and accessibility requirements stand. The visual atlas remains explicitly deferred.

## Candidate fixture evidence (2026-12-12, #2669)

- **O187 BitComet.** The [official changelog](https://www.bitcomet.com/en/changelog) records WebUI mobile binding in 2.13, QR binding refinements in 2025 and separate Mobile App/WebUI filters in 2.23. The changelog does not document third-party structured API authorization or token issuance. The existing isolated 2.23.1 fixture's Basic-authenticated legacy reads leave App Access disabled. Next inspect supported Mobile App Configuration and pairing on a disposable profile for explicit third-party enablement, scope and revocation. Require a documented grant before App Access reads or writes. Keep WebUI XML inspection separate from canonical identity, saved profiles and commands. Mixed task types need independent daemon evidence. The [Linux guide](https://wiki.bitcomet.com/bitcomet-installation-guide-for-linux/) describes WebUI credentials and [options](https://wiki.bitcomet.com/bitcomet-options/) distinguish the two services. Neither establishes a third-party token procedure. Do not reuse mobile credentials or treat QR pairing as a third-party contract.
- **O188 Windows Classic.** The [vendor EULA](https://www.bittorrent.com/legal/eula/) explicitly includes uTorrent, treats installation as acceptance and limits use to personal, non-commercial purposes. Signature verification of 3.6.0 build 47390 does not establish permission for shared hosted CI. No supported unattended offline installation or WebUI setup was established. Keep the non-executing signature check. Owner to supply applicable permission or an authorized disposable Windows environment with permitted use. Then verify installed version, authenticated WebUI, denied access, fixture add, hold, resume and removal against independent state.
- **O189 Linux Server.** The [Linux download page](https://www.utorrent.com/downloads/linux/) advertises Debian/Ubuntu 32/64-bit clients but supplies no maintenance commitment there. The same license limitation remains unresolved. Preserve #2596 as historical read evidence only. Owner-approved v1 deferral (2026-12-23): retain the candidate without shipping support or hosted execution pending applicable permission and a maintained target. Windows Classic and Web remain separate.
- **O190 DSM.** [Virtual Machine Manager](https://www.synology.com/en-us/dsm/feature/virtual_machine_manager) supports isolated Virtual DSM on compatible Synology NAS hardware. An authorized volunteer's existing NAS or already licensed instance could avoid new spend. A [Virtual DSM license](https://www.synology.com/en-us/products/VDSM_License_Pack) adds one instance with three years of upgrades and is nonreturnable. Verify host compatibility and obtain a quote and owner approval before buying. The [Download Station package page](https://www.synology.com/en-us/dsm/packages/DownloadStation) did not establish availability on a particular virtual model. No demo permission for torrent traffic was established. Owner-approved v1 deferral (2026-12-23) unless a free genuine authorized DSM tenant with Package Center confirmation, restricted account, isolated share and permission for controlled traffic becomes available. Record DSM and package versions and discover the advertised API before lifecycle testing.

### O191 Conditional remote clients

- **Vuze.** The [vendor plugin](https://plugins.vuze.com/details/xmwebui) requires Vuze 5.7.5.0 or later. Its [0.6.5 source archive](https://plugins.vuze.com/plugins/xmwebui_0.6.5.zip) has SHA-256 `a7aed9d88682a26bc8f5461c38555f8f402de71b539fad353737e6e35d058f54`. The bundled `rpc-spec.txt` and GPL-2.0-only `XMWebUIPlugin.java` show a Transmission-style session challenge at `/transmission/rpc`. The plugin reports `rpc-version=15`, `az-rpc-version=5` and `az-version`. These markers distinguish it from the pinned BiglyBT plugin. Do not route it through an existing account based on the URL. The [Linux 5.7.6.0 release](https://sourceforge.net/projects/azureus/files/vuze/Vuze_5760/) reports SHA-256 `1c5995ed8a25bac4bf1cea012b583af92af04c15579ab686689bca13e6cad36c` for `Vuze_5760_linux.tar.bz2`. The [isolated headless trial](../experiments/biglybt-app-inventory/vuze_inventory.py) verifies that archive, the engine JAR and Web Remote package, using the same pinned offline JDK container as the BiglyBT trials. The first initialization reset a pre-start password preference. Configure the disposable account after startup inside the isolated network and require both anonymous and wrong-password refusals before fixture setup. Successful authentication identified Vuze 5.7.6.0, plugin 0.6.5, RPC 15 and Azureus RPC 5. All three synthetic stopped v1 jobs matched by numeric selection and hash, including file selection and completed bytes. The plugin returned piece size and count but omitted the requested bitmap. This establishes a reproducible read fixture. Maintenance, redistribution terms, installed identity and safe lifecycle behavior remain unqualified. Keep Vuze conditional under [#660](https://github.com/gamesbyian/Chunks/issues/660).
- **µTorrent Web.** The [Remote setup instructions](https://www.utorrent.com/remote/) cover Classic. The [Web product page](https://www.utorrent.com/web/) did not establish an external Android RPC or authentication contract. [Vendor terms](https://www.utorrent.com/legal/terms-of-use/) restrict software use to personal, non-commercial purposes. Defer hosted execution until a supported API, usage rights and an authorized Windows fixture are available.
- **KTorrent.** In the [26.04.0 upstream archive](https://deb.debian.org/debian/pool/main/k/ktorrent/ktorrent_26.04.0.orig.tar.xz) (SHA-256 `505affd4db76b22b0b1fa127d9eb97a373b510aa55adcf0125936b17b1810a08`), `libktcore/dbus/dbus.cpp` registers `/core` on the local desktop session bus. The build list in `plugins/CMakeLists.txt` contains no WebUI plugin. A Linux fixture alone would exercise a local interface. Require evidence of a maintained authenticated remote interface before implementing an adapter. Repository issue search found only [#2669](https://github.com/gamesbyian/Chunks/issues/2669) naming KTorrent.

These findings cover source and vendor documentation only. No candidate was installed, authenticated or granted operations.

### O184 · Saved aria2 inventory

Connections accepts the exact aria2 1.37.0 JSON-RPC address or its origin.
Use the RPC secret in Password. The daemon has one shared RPC principal.
A different secret at the same endpoint replaces that login only after a
fresh verified read. The secret never becomes a profile ID or portable field.
Remember uses the existing encrypted protocol roster. Forget removes that
profile. Reopening Transfers repeats the anonymous-denial and authenticated
BitTorrent checks before publishing live observations. Only torrents appear,
with daemon GIDs kept separate from v1 hashes. Ambiguous duplicates fail the read.
The existing queue review remains separately authorized. Details binds Start and Stop to
the current daemon session, GID, v1 hash, name, folder and profile generation.
Direct Start requires no other active job and may allocate files. Stop uses
pause and can reorder waiting jobs. Both require every waiting job to be paused.

With other jobs active under a fixed limit, **Review aria2 queue** checks every
active BitTorrent registration and the ordered waiting list, including
non-torrent jobs. All waiting jobs must be paused. **Start in available
slot** confirms the reviewed job became active and the waiting list compacted
without changing any sibling. When full, **Queue when a slot opens**
unpauses only the reviewed GID. It may start immediately if a slot opens.
**Pause queued transfer** returns that waiting job to paused while the same
conditions hold. Two matching reads must confirm the resulting position,
active registrations and other jobs. The operation does not move, stop or
remove another transfer. Adaptive concurrency, an unconfirmed full roster or
another job already waiting prevents these actions. Changing registration,
policy or queue requires a new review.

One write goes through the shared command owner and readback. An ambiguous
reply or change after dispatch must be reconciled without replay. Removal is
limited to one paused registration with no active jobs and all waiting jobs
paused. Confirm the challenged process, named GID, hash, path and position
again, then the complete remaining queue and exact job absence. The daemon
can restore the job from an old session file on restart. Chunks does not
rewrite that file or offer payload deletion. Transfers can reconcile an
absent job by re-reading current membership without constructing a new
writer. A replacement registration invalidates open file and removal
reviews even when the v1 hash matches. With fresh opt-in, Smart Seeding can set upload caps on new ordinary registrations and verified magnet payloads. The completed metadata parent receives no change. Keep O184 open for BiglyBT and
further qualification. The reviewed-aria2-queue runtime scope exercises Connect
and a new roster instance against the same real daemon after the queue proof.

### O185 · Transfer limits in aria2 Details

**Review transfer limits** reads download, upload and peer limits for one
active, waiting or paused torrent. Paused jobs also expose reported seed
and timeout settings. Skipped file cleanup can only be turned off. Review the shared daemon caps alongside the
transfer values before applying a change. Restarting or replacing the
registration requires a new review. See the [settings inventory](SETTINGS-REGISTRY.md#aria2-transfer-limits)
for units, bounds and recovery. The installed queue relay checks 18 writes
across nine reversible transfer settings and 48 writes across 24 daemon
options, including restoration. It never enables skipped file cleanup.

### O186 · BiglyBT Start, Stop and file priorities from Details

**Review BiglyBT controls** opens the existing shared command panel
for a public v1 download whose selected files are incomplete, or for a stopped
job whose file choices can be edited. The registration needs
a known directory and an unforced, error-free queue with all other reported
jobs stopped. Starting requires a fresh consistent positive download and
total limit. The operation may allocate files, announce or contact peers.
Stopping can leave partial files on the remote client. No force or Add is
available through this panel.

A stopped job's Files review can skip files and add them back. Skip uses only
the Vuze `files-dnd` key, which XMWebUI 1.3.3 maps to `setSkipped(true)`.
Never send `files-unwanted`. With the plugin's uncheck mode set to delete,
it deletes data. BiglyBT can also move or rename skipped files, using a
DND subfolder or a prefix, so Skip is limited to files with zero reported
bytes. Adding a file back sends `files-wanted` with its priority band in
the same request. Keep at least one file wanted. Readback requires two matching file
reads, the unchanged registration and a selected size equal to the sum of
the wanted file lengths. A pinned 4.2.0.0 core with XMWebUI built from source
verified Skip, refusal to skip every file, adding files back, persistence
across a daemon restart, and Start and Stop of a partially selected job.
Existing payload SHA-256 values were unchanged. The skipped file was still
created as a sparse zero-filled placeholder. Per-transfer `uploadLimited`
and `downloadLimited` stay disabled. XMWebUI 1.3.3 passes the key name,
not its value, to `getBoolean`, so any write resets that limit to unlimited.

**Remove, keep files** and **Remove and delete files** need the selected public
v1 job to be stopped, or stopped by an error. Other jobs may run, and some of its
files may be skipped. Confirm the exact session and registration again before
dispatch. Send one numeric ID in an array and always state `delete-local-data`.
Deleting files also needs the reviewed file list and folder, and is refused when
another job of a fresh inventory uses any of the same files. XMWebUI 1.3.3 TorrentMethods.java lines 517–590
can catch a removal failure without failing the RPC. Require two consistent
inventory reads with the registration absent, the remaining jobs unchanged
and only the expected rank compaction. A missing reply leaves a receipt for
an explicit read-only membership check, including from Transfers if the row
is absent. No repeat request or inference about remote files.

The network-isolated Linux 4.2.0.0 fixture retained an allocated 25,600-byte
file with identical SHA-256 and two stopped jobs after the first registration
was removed. A separate Kotlin run added and removed a stopped document,
preserving three existing jobs and the independent marker. The client can
have its own removal rules. These checks cannot establish arbitrary remote
filesystem behavior.

XMWebUI 1.3.3 TorrentMethods.java lines 621–680 can return after swallowing
a per-job exception. TorrentGetMethods.java lines 904–918 and 2570–2666
collapse stopping and errors into ordinary status zero. Check both status
fields, error, force and the authenticated session. Start requires 0/70
and Stop requires 4/50. Do not accept ready, queued or checking as a
confirmed download. Send one numeric ID in a one-element array through
the existing command owner. Recheck both rosters, session challenge,
identity, native registration and sibling state before the request and
on readback. The endpoint has no atomic compare-and-set. A missing reply
or inconclusive readback never authorizes resubmission.

The network-isolated 4.2.0.0 fixture independently observed stopped,
downloading and stopped on one selected job, a 25,600-byte allocation,
two unchanged siblings, restored limits and unchanged marker bytes. This
proves state transitions and allocation only. Peer payload transfer,
seeding, active siblings and broader identities require separate proof.

While stopped, **Files** reviews up to 256 fully wanted entries. All
priorities and wanted flags must agree between the arrays and fileStats.
Apply only Low, Normal and High to explicit indices. Verify unchanged
siblings as well as every changed band. The offline plugin returned
0 → 1 → 0 → −1 → 0 on the second of two synthetic files, leaving
the first at 0 and both wanted. The Kotlin command path applied High
and restored Normal on a stopped job before its Start and Stop.

XMWebUI 1.3.3 TransmissionVars.java lines 721–724 converts numeric values
by sign. Changing a band can overwrite a custom priority. TorrentMethods.java
lines 1103–1140 can interpret files-unwanted as a deletion depending on
the server preference. Never send that field, files-delete or selection
changes through this editor. No Finish in Order or scheduling guarantee.

### O185 · Paused aria2 documents and magnets in Universal Add

**Magnets (December 26).** Add registers a magnet paused with `pause-metadata=true`. With Start on, Chunks then sets
`pause-metadata=false` on that GID, reads it back and resumes it once, so aria2 1.37.0 continues from the metadata to every
file under the same hash. aria2 lists the finished magnet and its payload as two jobs. Chunks shows one, and other jobs keep
their controls. Before its first Start the payload has its own file review. After that it is an ordinary job. A paused magnet
or payload can be removed. If the finished magnet record is cleared in aria2, the payload still names it and stays readable.

Select the exact saved or temporary client, choose a reviewed v1 .torrent
and turn off Start. Use Details to start later. This destination checks
the account privacy gate before its session probe and exposes only Add
authority. It cannot supply generic Details, rule, copy or routing writers.
The daemon accepts one request up to its own `rpc-max-request-size` (2 MiB unless changed where aria2 is
started). Chunks reads that limit first and names it when a .torrent does not fit. A job can have up to
5,000 files (December 25; aria2 1.37 kept every ordinary file name tried).
Use **Files to download** to untick individual files. Keep at least one
selected. A shared piece can still leave bytes in a skipped file. Padding,
immediate Start and Low or High priorities remain
unavailable.

Keep the original document even if another destination would offer to
archive or delete it. The shared Add ticket uses the authenticated daemon
default folder or the exact absolute Unix folder entered under **Change folder**.
Use a non-root path without trailing or repeated separators. Check access,
available space and existing data in aria2 before starting. Registration
verifies the reported folder and file paths only. The default stays unchanged.
Require exact absence. Bind the process ID from
getSessionInfo, check it and the default again, then send one
[addTorrent](https://aria2.github.io/manual/en/html/aria2c.html#aria2.addTorrent)
with an explicit random GID, the selected folder, pause enabled and
rpc-save-upload-metadata disabled. This option suppresses saving a copy of
the upload for future sessions. A restart can lose the registration.
The daemon still receives the entire definition, including any private
trackers. Its own logging and retention policies apply.

For a partial selection, the same paused Add includes one `select-file`
list of wanted native indices. Convert the reviewed zero-based indices to
aria2's one-based indices only at that boundary. The Add client cannot
issue a later priority write. Confirm the same process, chosen GID, v1
hash, name, directory, paused state and the complete roster of paths,
sizes and wanted flags, including every skipped and untouched file.
A lost reply cannot authorize
another send. A different GID for the same hash cannot confirm the
attempt, and a new Add client has no authority to attest a previous
attempt by hash alone. The installed reviewed-aria2-queue relay admits
one exact fixture after the prior removal, checks the surviving order
and compares directory entries. The Android journey also rereads the
original document. No remote check claims to verify payload bytes.

**Magnet boundary.** In a [loopback test](https://github.com/gamesbyian/Chunks/issues/2669#issuecomment-7734795007),
the completed parent represented metadata alone. With `pause-metadata=true`,
aria2 held the payload under a separate GID. Restart restored the original
magnet and resolving it again produced a new child GID with the same file
selection. With the option disabled, resolution also downloaded the payload.
Universal Add can register the parent paused with one [addUri](https://aria2.github.io/manual/en/html/aria2c.html#aria2.addUri).
It sends the exact reviewed v1 link, including any name and trackers, with a fresh GID,
explicit folder, saved metadata loading and saving disabled, and the payload hold enabled.
Confirm that same process, GID, hash, folder, zero pieces and metadata options.
A failed settling read leaves the outcome pending. No raw URI goes into a receipt.
Transfers distinguishes the paused parent from a resolved payload by checking
both directions of the handoff in two inventories. Neither grants payload command authority.
After a verified Add, **Fetch metadata only** separately authorizes contacting peers and
trackers. Require the same draft, paused parent GID, folder, daemon process, credentials,
metadata options and idle queue. Record the possible write before one parent unpause.
Confirm a separate paused child with reciprocal links and zero reported payload bytes.
The daemon can keep looking for peers after Chunks stops checking. Check the registration
in Transfers without repeating the request. A new session cannot use the original approval.
For an active lookup, open Details and choose **Review active metadata lookup**.
Check the hash, GID and folder. **Pause metadata lookup** targets only that active
parent with the metadata hold still enabled and no runnable waiting jobs. A handoff
cannot redirect the command to a payload. Check an uncertain request without retrying.
For a paused parent, including after a daemon restart, choose **Review paused metadata lookup**.
Check the reported tracker hosts, folder, hash and GID before **Resume metadata lookup**.
This grants fresh network consent for the existing registration. Chunks cannot recover
the original link. Require a nonempty supported tracker report, unchanged full tiers,
no tracker overrides, idle queue and confirmed metadata hold. Only hosts are shown.
The same two observations must confirm the linked paused payload. No automatic resume.

For a paused, linked child with zero reported completed bytes, choose **Review magnet payload**
in Details. This fresh review binds the parent, child, daemon process, hash and folder separately
from the earlier Add. Check the displayed payload GID and paths. The shared file editor sends one
complete wanted list and rereads every file, including untouched siblings. It cannot grant Start
or Remove. Reopen the review if the daemon or either GID changes.
The review also shows the seed ratio, seed time and upload limit that aria2 reports for the payload,
and whether they are the magnet's own. Aria2 1.37 copied them, the download limit and the piece order
to the payload in a live check. File choices do not exist before the payload does, so they are made here.

After any selection edit, reread **Files**. **Start reviewed files** requires a new payload
with zero reported completed bytes, no other active or waiting work, integrity checking on,
and overwrite, automatic removal of unselected files and unverified seeding off.
Check existing files on the daemon first. Chunks verifies the reported paths and wanted
flags before sending one child unpause and checks them again in active state.
**Stop payload** pauses an active child after a fresh review when no other job is waiting.
For a paused payload with progress, open **Review magnet payload** and **Files** again.
**Resume reviewed files** keeps the selection fixed. It requires the same idle queue and
safety options as Start. The wanted sizes and completed counts must agree with the job,
and skipped files must report zero completed bytes. Check the files on the daemon before
resuming. Reported counts cannot establish file integrity. When the selected files are complete,
aria2 must report a seed and have seed hash checking enabled. Resume can upload data
and download repairs. Confirmation requires an active seed with the same selection
and complete counters. This does not prove any peer received bytes. The daemon cannot exclude simultaneous external changes. An earlier uncertain request can only be checked for membership.

### O184 · Remembered BiglyBT inventory

Use Connections with BiglyBT 4.2.0.0 and XMWebUI 1.3.3. An authenticated
inventory can be remembered in the existing encrypted protocol roster. Reopen
with **Read inventory**. The account privacy gate precedes authentication.
Each fresh read repeats the exact endpoint, username, authentication challenge,
session and version checks. Credentials are never inserted in the inspection
form. Closing or backgrounding the review drops the session. The separately
reviewed stopped queue still needs its own explicit approval.

**View in Transfers** requests a separate, session-only read. Repeat the
challenge and compare two complete rosters, including native IDs, addition
times, directories and statuses. Allow rates and completed bytes to advance.
Require public, complete metadata and exactly one v1 topic matching the
reported locator on every row. A single private, pending, ambiguous, v2 or
hybrid row blocks the entire catalog. The inspection stays available.
Details omits whole-transfer progress when only some bytes are selected.
Files and pieces use the current authenticated registration when a directory
is reported. Recheck public status, addition time, topics, ID, name, directory
and length on both selected reads. A missing presence map stays unknown.
Automatic rules and durable job import remain unavailable. Stopped Add requires a separate session opt-in.

The pinned
XMWebUI 1.3.3 archive (SHA-256
`94a2653484c891be318c97c05df2ac10da66fefbdb82a79d2b5a955a558ae3ba`)
includes TorrentGetMethods.java. Lines 610, 707, 945 and 1516 show that
hashString uses getHash(), magnetLink delegates to UrlUtils or is empty
for stubs, and torrentFile is a remote path. [BiglyBT's magnet builder](https://github.com/BiglySoftware/BiglyBT/blob/v4.2.0.0/core/src/com/biglybt/core/util/UrlUtils.java#L448-L461)
emits a synthetic btih for pure v2 alongside btmh. Do not infer a
hybrid identity or persist raw tracker-bearing links. Run
`python3 experiments/biglybt-app-inventory/identity.py BiglyBT.jar xmwebui.zip`
with the pinned artifacts and Docker. This offline disposable daemon verifies
the v1 topic against independently encoded metainfo, the pure-v2 prefix
and btmh, and both hybrid topics. Independent definition reads through the
shared E1 owner remain necessary for broader admission.

### O185 · File and piece observations in aria2 Details

The current canonical Details registration can explicitly read files and
pieces. Check the authenticated daemon session before and after each
report and compare the native GID, hash, name and directory in the selected
status replies. The file report requires agreement with getFiles. A missing
bitfield leaves presence unknown even when count and piece size are known.
Reuse the inspection reports with page-specific sensitive copy. Dispose
them on listing replacement or a changed privacy epoch. The report is read only. Paused multi-file selection is a separate reviewed action. These observations do not authorize local reads.


### O186 · Explicit stopped BiglyBT document Add

In the authenticated inventory, enable **Offer stopped Add for this session**
and select **View in Transfers**. Choose the account in Universal Add and enter a specific absolute Unix folder. The saved account on its own
cannot authorize this. No automatic route, generic commands or original-file
cleanup are granted. A new connection or changed WebUI challenge requires
fresh review. Every listed job must be public v1 with complete metadata. Other jobs may run (December 25).
If Start is chosen, one separate request follows the confirmed stopped Add. Use a destination without existing data. The plugin can
create directories and may open the server's own options dialog.

Only public v1 definitions with complete metadata are accepted, up to 5,000 files and the shared 8 MiB
request bound (December 25). Ordinary Unicode names are accepted. Control and invisible formatting characters,
`/`, `\`, `"`, `.` and `..` are refused, and so are two paths that a server in a plain ASCII locale could store as one.
A server that cannot keep a name leaves the job stopped and unconfirmed. No magnets, padding, file choices at Add or alternate client
instructions. Keep both `files-unwanted` and a partial `files-wanted` list out of
BiglyBT Add. In an [isolated 4.2.0.0 and XMWebUI 1.3.3 test](https://github.com/gamesbyian/Chunks/issues/2669#issuecomment-7733086073),
either form truncated a matching 16 KiB file to zero bytes while stopped.
The plugin calls `setDeleted(true)` on the omitted files before returning
the registration. A matching wanted mask cannot prove preservation. The pinned XMWebUI TorrentMethods.java lines 117–160 handle
Vuze components through the same metainfo argument. The bounded reader
therefore checks the root, info and file dictionaries before dispatch. The
whole document, including tracker URLs, goes to the selected daemon.

The shared Add ticket sends one paused torrent-add. Require a new native
ID in torrent-added, the exact v1 hash and name, stable registered time,
stopped core state 70, all expected paths and sizes selected at Normal,
and unchanged bystanders. Multi-file downloadDir includes the exact torrent
root. Compare that path before reporting its reviewed parent to Universal Add.
A duplicate, dialog, missing receipt or lost response cannot be reconciled
by a new hash-only read. Inspect the server before considering a fresh action.
An observed registration does not verify existing payload bytes or guarantee
retention after a restart.

### O185 and O186 · Smart Seeding previews

In **Seeding rules**, choose a saved aria2 account or a freshly connected
BiglyBT Transfers session, enter a tracker domain and choose **Check current
transfers**. The check reauthenticates that exact profile and validates its
inventory under the transfer privacy gate. The first 300 registrations can
be compared with the draft and saved rule order. A saved rule keeps account
IDs. A preview grants no writer, assignment, limit, Pause or unattended work.

**Check saved rules** also previews the effect of removing each winning rule
individually. Its current first matches are evaluated against the remaining
rules in saved order. The counts distinguish another rule with the same
limits, different limits, no match and insufficient information. Unknown
matches can reflect missing tracker information or a missing private flag.
The comparison uses the same inventory and leaves all saved rules in place.

The pinned aria2 daemon reports BitTorrent announce tiers but omits the
private flag even for a known private fixture. A matching condition that
requires this flag stays unknown. XMWebUI 1.3.3 mixes live tracker addresses
with peer cache, DHT and local discovery labels in its trackers response.
The public v1 catalog uses only tracker fields from its corroborated magnet.
Preview counts are relative to these reported hosts. They cannot establish
an exhaustive list of mirrors or trackers. Absent, malformed, credentialed
or oversized host lists are unknown. Paths and queries are discarded before
matching. No request goes to a tracker.

The rule editor, overlap comparison and saved scope summary use the shared
client palette. Turning off client colours keeps all client names and the
same account selection. Transfers already uses the shared privacy gate and
the account scope for optional observation history. Reconnect, expiry and
physical accessibility checks remain separate acceptance obligations.

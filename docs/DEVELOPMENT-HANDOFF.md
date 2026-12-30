# Development handoff

Follow [AGENTS](../AGENTS.md) and the relevant [active work package](WORK-QUEUE.md#dependency-first-completion-dispatch). The [outcome register](audits/V1-COMPLETION-REGISTER.md) and current source establish actual progress. Inspect live product PRs for unique work and overlapping interfaces; do not duplicate working paths.

<a id="current-state--visual-refinement-authorized-one-functional-residual-reopened-december-28"></a>
## Current state — engineering consolidation dispatched; preserve prior refinement and acceptance obligations

**Progress:** see the [canonical functional scoring projection](audits/V1-COMPLETION-REGISTER.md#functional-completion-measurement-active-baseline-2026-12-22). Check live main for newer work.

**Prior refinement context (retain scope and evidence; check live disposition):** software-only functional development was assessed complete on December 26. December 28 owner review established one concrete existing functional residual: automated remote moved/renamed file recovery (O100), now recorded at 3/4. See [recovery source reconciliation](TRANSFER-FILE-RECOVERY.md#december-28-owner-review-automated-remote-recovery-remains-open-o100) and the pending ninth hands-on batch. Do not reopen other finished features or start speculative ones. The functional test candidate is frozen at `819e0b8f54d8985210d3d2be68af9ae61d534864` and preliminary visual atlas acquisition was authorized and performed. The owner authorized visual refinement, explicitly replacing the chronological progress-bar appearance. Start from the [visual refinement implementation handoff](design/V1-VISUAL-REFINEMENT-HANDOFF-2026-12-26.md) and [updated progress contract](TRANSFER-PROGRESS-CHUNKS.md). Preserve baseline artifacts; later exact-build atlas refresh and acceptance are separate. Physical testing, broad qualification and release remain subject to their existing owner steps; no publication during visual work.

### Done in [#3964](https://github.com/gamesbyian/Chunks/pull/3964)

1. Recovery: late decryption is dropped, forgetting is gated, certificate rollback and overlapping saves are safe (O087, O148).
2. Selected-file search covers aria2 and BiglyBT (O202, O008, O185, O186).
3. Smart and late routing cover BiglyBT, and folder, kind and private flag conditions (O152, O153).
4. The identity consumers were traced. Completion records, stall watches and labels no longer shorten it, and v2 and hybrid qBittorrent jobs can be run, queued, moved, renamed and deleted with their files (O104, O174, O177).
5. Native Add limits of aria2 and BiglyBT follow the clients. Finished BiglyBT jobs can be renamed and moved (O185, O186, O102, O103).
6. Settings have typed controls, scopes, search destinations and a comparison with the defaults of a new installation (O121, O134, O150).

7. The remote full-queue review can delete a transfer's files (O214), releases are in the action history (O077), running limits work on qBittorrent 4.6.3 (O043), Local Add names another app's .parts file (O158), and BiglyBT restore is proven on a real client (O122).
8. A remote command sent before the receipt journal was attached no longer blocks every later command in that process (O019).
9. Whole-folder delivery, standing rules and copies from a remote client can go to an FTPS server (O094). `FtpsFolderDeliveryTest` runs against its own TLS server, and against real ones named in `CHUNKS_INTEROP_FTPS`; vsftpd 3.0.5 with session reuse required and pyftpdlib 2.0.1 pass.

Checked in source and recorded as met: split nested extraction (O053), byte check after a remote move (O102) and batch queue moves (O137). #3960 has nothing left that main lacks.

### Done in [#3965](https://github.com/gamesbyian/Chunks/pull/3965)

1. BiglyBT deletes files with a stopped job and checks and starts an uploaded seed. Finished and failed aria2 jobs can be removed, and aria2 traffic history counts per job (O007, O080, O160; corrected in [#3967](https://github.com/gamesbyian/Chunks/pull/3967)).
2. The LAN tracker has a separately reviewed outside invitation, and browser sharing accepts one named STUN service (O107, O108).
3. Chunks notices when a restarted rTorrent forgot its daily limits (O037). The screen of client limits also lists folder browsing and file deletion (O004).
4. The owner's December 25 geometry: shapes named after the option, neutral tracks, square piece-map cells and a lasting arrangement for each transfer.
5. O008, O145, O184 and O209 were compared with source and recorded as met, with the client limits in their rows.

### Done in [#3966](https://github.com/gamesbyian/Chunks/pull/3966)

1. An approved Start now covers aria2 magnets in Add and in feed rules, and v2 or hybrid magnets in qBittorrent feed rules. A stopped v2 or hybrid magnet can be started from its details (O027, O130).
2. A magnet in aria2 no longer takes the controls of every other aria2 job away. Its payload can be stopped, limited and removed like any job, and a paused magnet can be removed. Clearing the finished magnet record in aria2 no longer makes the whole list unreadable (O185).
3. The list of client limits no longer says that BiglyBT cannot rename one file (O004).
4. O090, O187, O188 and O191 are closed by the [owner decision](DECISIONS.md#d-v1-conditional-scope-and-trust-20261223).

### Corrected in [#3967](https://github.com/gamesbyian/Chunks/pull/3967)

1. aria2 traffic history counted progress as downloaded bytes, so files already on disk looked like traffic. aria2 does not report received bytes, so its history now shows uploads only and says so. Uploads count from a job's last known count in the same aria2 run, so a resumed, re-added or restarted job no longer brings an earlier run's uploads in (O080). `Aria2TrafficInteropTest` shows each case on a real aria2 1.37.0.
2. The Move from Local to Transmission works. The earlier test failure came from its loopback addresses: Transmission never dials 127.0.0.0/8. The same test passes with `tools/interop/separate_transmission.sh`, and a new test shows registration and separate retirement without any download (O013). No app code changed for this.

### What is left

**Active engineering dispatch (owner 2026-12-29, priority clarified):** [V1 engineering consolidation](V1-ENGINEERING-CONSOLIDATION.md#reconciled-implementation-order-owner-approved-2026-12-29) remains the primary assignment. Fresh main at the continuation began at `75bc3f0b5`. The integrated checkpoint at `bef09d0fba22c39b0ed3ece7e80e2ca40b48a700` includes saved-profile startup, suspend seeding, the shared alias reader, on-demand native row facts, Browser Peer recovery, artwork durability, pure-v2 Make room, scheduled read ownership, bounded rTorrent exact reads and shared policy admission, status-only peer proxy readback, and active profile automation leases. The follow-on slices integrated the detail-free service inventory, single-record traffic history, Discovery request ownership, the unchanged-inventory fast path, shared media projections, and separate Android and JVM-test native build owners. The Foundation compiler correction is integrated. Keep #4012 and Batch 10 in their separate assignments.

Cold resume [#4050](https://github.com/gamesbyian/Chunks/pull/4050) passed installed process death and exact-byte completion on API 29 and 35. The [source-only Activity Strip extraction #4053](https://github.com/gamesbyian/Chunks/pull/4053) cleared the DEX suspect reproduced on main and passed remembered reconnect in Combined. Real rTorrent feed intake proved foreground and background Add, exact folder and label readback, and no repeat. Browser Peer passed both Firefox–Chromium directions, including exact 64 MiB receipt and refusal with a wrong expected SHA-256. The [coverage record](https://github.com/gamesbyian/Chunks/issues/687#issuecomment-8204811044) holds the source and evidence for each result.

[Remote witness #4021](https://github.com/gamesbyian/Chunks/pull/4021) is integrated. Conflict reconciliation kept main’s Android 10 build and journey sources. The [installed Deluge rerun](https://github.com/gamesbyian/Chunks/actions/runs/52671021653/attempts/2) proved Copy and source retirement in both directions and stopped custom-folder Add. The [installed Transmission run](https://github.com/gamesbyian/Chunks/actions/runs/52671024904) proved all four response-fault receipts on the reconciled branch. The controlled TVmaze and public rTorrent artwork checks have separate receipts in the coverage record.

The [assembled-main check](https://github.com/gamesbyian/Chunks/actions/runs/52659407892) passed 36 executed cases and both DEX guards before the separately verified media and native-build integrations. The [SQLite resume witness](https://github.com/gamesbyian/Chunks/actions/runs/52657563724) finished the exact 2 MiB transfer after process death on API 29 and 35. The [external FTPS witness](https://github.com/gamesbyian/Chunks/actions/runs/52657203808) executed the folder-delivery case against a disposable pyftpdlib server.

The continuation from `794aadac3` integrated [folder delivery #4049](https://github.com/gamesbyian/Chunks/pull/4049), [archive input stages #4054](https://github.com/gamesbyian/Chunks/pull/4054), [saved-profile edits #4057](https://github.com/gamesbyian/Chunks/pull/4057), [SQLite resume payload ownership #4059](https://github.com/gamesbyian/Chunks/pull/4059), [Add recheck lifetime #4068](https://github.com/gamesbyian/Chunks/pull/4068) and [private share safe reads #4071](https://github.com/gamesbyian/Chunks/pull/4071) through `d921c4252`. The owner waived independent review for this continuation. [Deferred native order readback #4069](https://github.com/gamesbyian/Chunks/pull/4069) also integrated with an exact installed pending-magnet witness. See the [source coverage record](https://github.com/gamesbyian/Chunks/issues/687#issuecomment-8204811044) for current candidates and evidence.

The production continuation from `f0995b9fc` through `263605e6c` integrated [DHT monitor release #4086](https://github.com/gamesbyian/Chunks/pull/4086), [SSL listener monitor release #4089](https://github.com/gamesbyian/Chunks/pull/4089), [exact scheduled-run ownership #4088](https://github.com/gamesbyian/Chunks/pull/4088), [grouped timed settlement #4084](https://github.com/gamesbyian/Chunks/pull/4084), [exact SFTP and WebDAV recovery #4087](https://github.com/gamesbyian/Chunks/pull/4087), [batched provider persistence #4085](https://github.com/gamesbyian/Chunks/pull/4085), [bounded Downloads history #4090](https://github.com/gamesbyian/Chunks/pull/4090) and [shared complete inventory #4091](https://github.com/gamesbyian/Chunks/pull/4091). Retrieval passed against real SFTP and WebDAV services on API 35 and 37. SSL passed real Linux libtorrent checks and the [paired installed certificate witness](https://github.com/gamesbyian/Chunks/actions/runs/52678593786) on API 35 and 37.

Through `1f59a963b`, the follow-on integrated [shared seed upload backoff #4092](https://github.com/gamesbyian/Chunks/pull/4092), [provider detail admission #4093](https://github.com/gamesbyian/Chunks/pull/4093), [exact background-copy settlement #4096](https://github.com/gamesbyian/Chunks/pull/4096), [complete Local command and restore reads #4097](https://github.com/gamesbyian/Chunks/pull/4097), [on-demand delivery reconciliation #4098](https://github.com/gamesbyian/Chunks/pull/4098), [Combined probe lifetimes #4099](https://github.com/gamesbyian/Chunks/pull/4099), [provider credential-generation ownership #4100](https://github.com/gamesbyian/Chunks/pull/4100) and the [shared APK builder for disposable witnesses #4101](https://github.com/gamesbyian/Chunks/pull/4101). The [real disposable WebDAV run](https://github.com/gamesbyian/Chunks/actions/runs/52676831290) includes interrupted seed-upload recovery. Archive and Local Add evidence, measured Downloads selection, comparisons with retained implementations and outstanding source boundaries are recorded in the [coverage map](https://github.com/gamesbyian/Chunks/issues/687#issuecomment-8204811044).

The continuation from `bbd925e91` through `b34b4098e` integrated [native peer network settings #4109](https://github.com/gamesbyian/Chunks/pull/4109), [VPN readback ownership #4114](https://github.com/gamesbyian/Chunks/pull/4114), [Deluge socket settlement #4110](https://github.com/gamesbyian/Chunks/pull/4110), [bounded media cache persistence #4107](https://github.com/gamesbyian/Chunks/pull/4107) and the [display-portability witness #4108](https://github.com/gamesbyian/Chunks/pull/4108). The VPN witness exercised real libtorrent reads and Stop during a pending route change and verified blocked Start and connection admission. Deluge passed the real installed client journey and socket, TLS and proxy cases. Display portability passed on API 35 and 37 against matched app and test APKs.

The same checkpoint includes [Browser Peer verification lifetime #4111](https://github.com/gamesbyian/Chunks/pull/4111), [export picker and write ownership #4112](https://github.com/gamesbyian/Chunks/pull/4112), [one Smart Routing selector #4113](https://github.com/gamesbyian/Chunks/pull/4113), [Organize classification #4115](https://github.com/gamesbyian/Chunks/pull/4115), [cold native asset staging #4116](https://github.com/gamesbyian/Chunks/pull/4116) and [shared QR ownership and rendering #4117](https://github.com/gamesbyian/Chunks/pull/4117). The [coverage record](https://github.com/gamesbyian/Chunks/issues/687#issuecomment-8204811044) records tested revisions and retained distinctions.

Through `fb2b38b5d`, [phone speed rule admission #4118](https://github.com/gamesbyian/Chunks/pull/4118), [peer proxy readback #4119](https://github.com/gamesbyian/Chunks/pull/4119), [retrieval recovery evidence #4120](https://github.com/gamesbyian/Chunks/pull/4120) and [live transfer presentation verification #4123](https://github.com/gamesbyian/Chunks/pull/4123) are integrated. The proxy witness passed 27 real native and settings cases. The recovery witness read one discovery root and made three independent candidate proofs. The display candidate removes test fixtures from the shipping source set and exercises the production state and compact text owners.

Through `6d15e1e85`, the continuation also integrated [exact client settings #4124](https://github.com/gamesbyian/Chunks/pull/4124), [archive receipts #4125](https://github.com/gamesbyian/Chunks/pull/4125), [media inspection #4126](https://github.com/gamesbyian/Chunks/pull/4126), [mounted privacy policy #4127](https://github.com/gamesbyian/Chunks/pull/4127), [Downloads descriptor proof #4128](https://github.com/gamesbyian/Chunks/pull/4128), [snapshot settlement #4130](https://github.com/gamesbyian/Chunks/pull/4130) and [Finish in Order #4132](https://github.com/gamesbyian/Chunks/pull/4132). The [existing coverage record](https://github.com/gamesbyian/Chunks/issues/687#issuecomment-8204811044) names their exact receipts and source boundaries. The archive witness passed on API 35 and 37. The owned Downloads witness passed on API 29 and 35. Local restored priorities retained their exact stopped-state proof across a real native restart.

[Cancellable provider reads #4133](https://github.com/gamesbyian/Chunks/pull/4133) retain a held provider's slot until it returns. [Preview span lookup #4134](https://github.com/gamesbyian/Chunks/pull/4134) touched at most 28 spans across two lookups in a 4,096-file fixture. [Public-share snapshots #4135](https://github.com/gamesbyian/Chunks/pull/4135) reuse decoded observations after reading the exact persisted value. [Collection registration #4136](https://github.com/gamesbyian/Chunks/pull/4136), [Download sign-ins #4137](https://github.com/gamesbyian/Chunks/pull/4137), [media-manager command reads #4138](https://github.com/gamesbyian/Chunks/pull/4138) and [file-reader sign-in replacement #4139](https://github.com/gamesbyian/Chunks/pull/4139) each share an owner across actual callers. The Collection fixture saw one commit for a changed batch and zero for an unchanged repeat. The file-reader run included an overlapping sign-in and real SFTP readback. Its two external recovery cases were conditional skips.

[Shared JSON client transport #4122](https://github.com/gamesbyian/Chunks/pull/4122) passed the [installed Transmission Add fault journey](https://github.com/gamesbyian/Chunks/actions/runs/52697157346). The narrowed fixture setup is integrated separately in [#4131](https://github.com/gamesbyian/Chunks/pull/4131) and took about 17 seconds compared with about 346 seconds in the earlier hosted run. BiglyBT confirmed inventory and one exact queue move on API 35 and 37. The [saved-roster continuation](https://github.com/gamesbyian/Chunks/actions/runs/52697959781) is recorded separately in #687. [Native Browser Peer retirement #4140](https://github.com/gamesbyian/Chunks/pull/4140) integrated at `48d812921`, with 18 native and settings cases. It checks all signaling removals within one bounded window and keeps ordinary tracker tiers. Follow [watched-folder cancellation #4141](https://github.com/gamesbyian/Chunks/pull/4141) and [shared seeding rule observations #4142](https://github.com/gamesbyian/Chunks/pull/4142) for verification and integration.

The launcher vector matches the approved SVG, and the packaged font and license match their source bytes. Both manifests and resource XML parsed locally. The nonshipping native host writer, descriptor and process-restart fixtures ran successfully on Linux. Android JNI and installed evidence have separate receipts in #687.

Semantic coverage remains partial. Continue the unexamined production and presentation families, archive publication and cleanup, provider adapters, remote exact-client orchestration, native integration and the remaining first-party resources, build and test tools. Reconcile coverage and historical findings in [#687](https://github.com/gamesbyian/Chunks/issues/687). Development model: OpenAI GPT-6 (exact snapshot unavailable).

**Cross-cutting review method (owner continuation):** Apply the [pattern-based investigation directions](V1-ENGINEERING-CONSOLIDATION.md#cross-cutting-investigation-directions-owner-authorized-expansion) during ongoing structural work. Investigate analogous implementations beyond the original findings, including working code, both excessive concentration and fragmentation, consistency and appropriate techniques, resource/lifetime and ownership boundaries, domain models, dependency direction, build/test quality and future change cost. Verify candidates against current source; correct justified instances in the existing workstreams and coverage record, not via a new preliminary review or parallel backlog. Continue active candidates uninterrupted.

The owner authorized the earlier software-only visual refinements linked above. The following acceptance obligations remain separate from this consolidation:

| Obligation | Gates | What it needs | Where the procedure is |
| --- | --- | --- | --- |
| Test candidate | O127 | Frozen functional baseline built; later successor must be frozen and qualified after visual work and engineering consolidation. Signing/publication remain separate. | [Steps](RELEASE-ACCEPTANCE.md#making-the-test-candidate) |
| Phone: storage, lock, background, real networks, pickers | O126 | The candidate, the owner's phone and USB permission. | [Phone runbook](PHYSICAL-HANDSET-ACCEPTANCE.md#remaining-cases-for-v1) |
| Outside networks | O107, O108, O078 | A second network with a forwarded port, and a computer browser outside the home network. | Same runbook |
| Long trials | O126 | Phone left unplugged for hours, and a night with background checks. | Same runbook |
| Accessibility with a person | O126, O200 | TalkBack audio, a hardware keyboard, 200% text. | Same runbook |
| Appearance | none scored | Implement the asset-led refinement above; capture successor exact-build atlas and obtain owner review. | [Atlas plan](VISUAL-SPECIMEN-ATLAS-PLAN.md) |
| Real clients with the installed app | O125, O192, O193 | One frozen commit and the supported client versions. | [Release checklist](RELEASE-ACCEPTANCE.md) |
| Security of the shipped files | O123, O124, O225 | Inventory, advisories and native libraries read from the candidate itself. | [Security](SECURITY.md#third-party-dependency-and-vendored-code-assurance) |
| Licenses and publication | O201, O127 | Final license choice, notices, and the owner's approval of a release. | [Licensing](LICENSING-AND-ATTRIBUTION.md) |

### Conditional reference, not work

These are outside v1. Take one up only if its condition comes true:

| Gate | Condition |
| --- | --- |
| O090 | A hosting provider offers a supported service API with its own limited permission. Until then Chunks shows read-only status. |
| O187 | BitComet publishes an official API or permission for other apps. |
| O188 | µTorrent Classic gets an authorized interface and test machine. |
| O191 | Vuze, µTorrent Web, KTorrent or another client gets a maintained, authorized interface and a lawful fixture. |

## Verification and closeout

Follow [AGENTS](../AGENTS.md) and the active queue. Preserve consequential proof and integrate safe slices. Earlier handoffs and exact historical evidence are available in the [immutable previous document](https://github.com/gamesbyian/Chunks/blob/f788594532ab16098f891f323c02a4bd55a4e0ce/docs/NEXT-PUSH-HANDOFF-2026-11-08.md).

# Chunks next-push handoff

Follow [AGENTS](../AGENTS.md) and the relevant [active work package](WORK-QUEUE.md#dependency-first-completion-dispatch). The [outcome register](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md) and current source establish actual progress. Inspect live product PRs for unique work and overlapping interfaces; do not duplicate working paths.

## Current restart — December 25, independent source review after #3963

**Functional score: 89.3%** (191.002976190 of 214 equally weighted functional gates; 129 full, 85 partial, 0 zero; 10 separate assurance obligations). Canonical scoring reconciled in [9bd957f](https://github.com/gamesbyian/Chunks/commit/9bd957f0358b2f97856400e44cc688de8fd5ae55), against product main `f74134156bf2abf1decb4854896c28f4a1749610`. All 224 release requirements remain. This is a functional estimate, not acceptance closure. No fresh tests or physical QA were dispatched. All previous restart plans below are historical; check live main for new work.

**Owner direction:** one Claude agent owns remaining product development and integration. Finish actual adopted v1 behavior, not a new reliability campaign, atlas, physical test campaign, or speculative extensions. Prefer production changes and proportionate targeted checks; merge safe independently useful slices; update the canonical gate score and actual residual with each merge. Existing source owners and precise registration/consent boundaries must survive. Do not spend another session merely restating the entire register.

### Priority 1 — concrete source gaps (start here, not another audit)

1. **O087/O148 recovery security and lifecycle.** In `RecoveryPanel.kt`, the decrypted review adopts the current lifecycle revision *after* decryption returns. Capture/fence the revision at authorized open dispatch, drop any late result after backgrounding or lock, and recheck before exposing credentials or applying. `RestoredServerChoice` gates filling a sign-in but directly forgets one: use the existing sensitive-action gate for the exact saved server credential. In `RecoverySignIns.kt`, inspect conflict checks around async verification and prevent certificate rollback from removing a changed/concurrently owned record. In `SaveFile.kt`, prevent overlapping pending picker requests from replacing reviewed bytes and fail closed on uncertain pre-existing content. Add tightly focused regression cases. Keep recovery strictly opt-in, document picker only, no plaintext/cookie export.
2. **O202/O008/O185/O186 selected-file search.** `CombinedSelectedFileSearch.kt` fetches files/updates choices using Local, rTorrent, full-identity qBittorrent or generic `profile.operations`; aria2 and BiglyBT profiles in `RemoteProtocolCombinedProfiles.kt` have null generic operations but dedicated Details file APIs exist in `CombinedTransfersScreen.kt`, `Aria2Rpc.kt`, and `BiglyBtRpc.kt`. Wire dedicated exact-registration reads and supported reviewed priority writes to cross-transfer search, including mixed selections and honest per-client refusals, without duplicating adapters.
3. **O153/O152 automatic routing.** `MainActivity.kt` excludes BiglyBT from late routing targets; `AdditionalClientFeedIntake.kt` explicitly excludes it from Smart Routing while `ClientJobTransfer.kt` now provides manual stopped job-copy target selection. Determine and deliver the safe supported subset using existing reviewed stopped Add and verified destination mapping. `LateRoute.kt` refuses tracker/private/name/folder conditions where late evidence is not trustworthy: retain fail-closed and rule precedence; implement only provable metadata-based decisions, never guess or broaden authorization. Check one-time versus standing full-identity grants and already-existing collection reorganization preview before changing. Record genuine intrinsic refusals separately.
4. **O174/O177/O104/O175 full identity.** Targeted end-to-end trace of persistent identity consumers (policies, receipts, media, notes, actions, snapshot/recovery) from `UnifiedTransferKey.storedIdentity` versus short `infoHash`. Fix only actual shortening found. Remote v2/hybrid Delete data is explicitly refused while Local supports exact full-identity delete; assess safe support on verified qBittorrent versions, with exact digest/registration and shared-file review, or document the genuine limitation. Never act on short digest alone.
5. **O185/O186 native Add and file support.** `BiglyBtAddPlan.kt` permits plain ASCII and caps metainfo at 1 MiB; `Aria2Rpc.kt` likewise caps definitions at 1 MiB and 2,000 files. These are application-side limits, not established universal daemon limits. Use real/compatible fixtures to establish safe ordinary Unicode and large definition behavior, extend when supported, retain traversal/collision/resource safety. BiglyBT saved-roster enrollment and private/pending/full-topic refusal are intentional security boundaries; do not weaken. Trace aria2 metadata GID handoff to preserve rule/file selections only where the engine provides exact evidence.
6. **O121/O150 settings completeness.** `ClientSettings.kt` descriptors are largely metadata (text controls and limited validation) despite Options indexing; compare actual shared editor binding and canonical/reciprocal links to adopted settings contract. Finish specific missing typed controls, owner scopes and search destinations using GuardedSettingApply/PortableNativeSettingsControls, not a wholesale framework rewrite.

### Priority 2 — reconcile remaining actual implementation gaps

- #3955 is already merged through #3959. Open #3960 was partially cherry-picked through #3961 with source equivalents for overlapping topics. Compare remaining unique behavior before closing as superseded; do not merge conflicting duplicate work. #3962 and #3963 are merged: home-network services, bounded large-inventory snapshots, group artwork, background copy, encrypted recovery and picker saves exist.
- Revisit still-partial gates in canonical score/order only after the concrete gaps above. For each, identify a production owner and one user-visible missing behavior rather than a generic evidence request. For example audit split nested extraction concurrency (O053), remote check versus source retirement (O102), partial versus scoped per-client settings resets (O134), native capability-qualified batch controls (O137/O214/O219/O220), and remaining recovery layout bounds (O178/O180). These are targeted questions, not claims all are defects. If source proves fulfilled, record it. O223 issuer capability and O144 group-provider scope require checking the adopted contract before building new provider/CA features. Do not invent new product scope.
- Keep conditional refusals distinct from absent implementation: exact BiglyBT plugin behavior, unsupported daemon operations, unapproved provider/identity scope, private-safe routing, and external resource limits. Use real loopback clients if useful; no broad CI campaign.

### Deferred by owner

Physical phone testing, visual atlas generation and long trials remain deferred while software development continues. Preserve specific device/API/Keystore/picker/permission/background cases in the QA handoff. O059, O090, O107/O108/O109 and appropriate O145 portions need external permission/provider/public host; O187/O188/O191 and other assurance/conditional decisions need their actual recorded prerequisites. Do not inflate software work to fill an external dependency, or close release obligations on the strength of functional credit. When no further source work remains, report concrete unresolved gate IDs, exact blocker, minimum owner action and which tests will demonstrate closure.

## Historical restart — December 25, after #3953

**Functional score: 85.7%** (183.502976190 of 214 equally weighted functional gates; 99 full, 115 partial, 0 zero; 10 separate assurance obligations), reconciled through main `3901617e0` in [#3953](https://github.com/gamesbyian/Chunks/pull/3953). All 224 release obligations remain. [#3955](https://github.com/gamesbyian/Chunks/pull/3955) (large torrents and clients; copy, extract and deliver finished files) was opened by another session and is open: inspect it before overlapping work. Dated handoffs below are historical, superseded wherever this section or current source differs.

**Solo restart directive (owner request, December 25 UTC):** One autonomous Claude agent owns the entire remaining product, including integration. Earlier lane assignments are historical, not reservations. Recover #3955 first (head `d6ecfcf2986d358e04a6ea77377c1dd7a01617a7`, mergeable at inspection; accelerated development 51709637011 and docs 51709636953 passed; hosted interop and installed checks skipped). Preserve its local real-client and engine evidence; obtain only affected consequential proof required by AGENTS.md, split safe portions if necessary. Do not repeat its large-definition, large-inventory, Downloads, ZIP or selected delivery work. No credit until merged.

**Completion order:** finish O148/O146 together using existing privacy/authentication owners; close O194/O196/O198 dialog and in-place selection residuals and O017 terminology/count semantics where applicable. Then choose finite related residual groups from the canonical register, completing supported variants before moving on. Prioritize actual missing Add/policy/identity and receipt behavior, typed settings and portability, then verified file/publication/automation and specialist residuals according to dependencies. Use actual capability evidence for intrinsic limitations, not speculative parity or invented scope. Finish the approved contract and stop expanding each satisfied feature. No blanket audit, standalone refactor, reliability campaign or redundant full-suite runs. Continue independent work during checks and self-integrate continuously. Record exact delivered behavior and residuals in ordinary PRs; leave numerical reconciliation to the between-session reviewer.

**Integrated since December 24:** #3940 and #3944–#3952 are merged. #3945 adds remote peer/network/encryption and blocklist editors, advanced settings, background stall recovery, magnet/BiglyBT restore and picked-folder resume; BiglyBT restore fixture-only. #3946 adds shared text selection and secret controls, account folder cleanup and bytes-left facts; #3947 portable download templates and read-only aria2 sources; #3948 Local listener/router mapping (no outside reachability test); #3949 device wording; #3950 rTorrent advanced settings, portable advanced settings, list facts, cross-ZIP volume sets and stable file search; #3951 remote diagnosis. #3953–#3954 and #3956 are documentation. The 16 stale rTorrent fixtures from #3939 were addressed in merged #3940. #3946 reports seven baseline failures in its root/local environment and three full-suite timeouts passing alone; do not treat these as newly established product defects or a reason to restart broad testing.

**Not yet reconciled:** [#3952](https://github.com/gamesbyian/Chunks/pull/3952) merged after that checkpoint and changed no scores. It reports work touching O027, O046, O051–O053, O094, O104, O111, O152, O185 and O186; its PR record lists what was not run on installed Android. Read it before taking any of those residuals.

**Concrete gaps found by source check on December 25, not yet built:**

- **O148 (suggested first):** [TRANSFER-PRIVACY-LOCK](TRANSFER-PRIVACY-LOCK.md) asks for optional re-authentication, on by default with the lock, before deleting data, remote delete-with-data, broad bulk changes and credential export or change. `TransferDeviceAuthenticator` is called only for unlock and lock-policy change.
- **O146:** no lock offer in first-run (`NoTransfersWelcome.kt`), and no device-credential-only or strong-biometric-only choice.
- **O194/O196/O198:** `snapshots/BiglyBackupRestore.kt` has a dialog without Select text. O194 also asks for selection of prose in place where gestures allow; today it is a mode.
- **O017:** some visible text says "server" where it means a remote client, for example in `ClientProxy.kt`. SFTP, web and certificate servers are named correctly.

**Limits of the December 25 reconciliation:** rows ending "Restated from the register, not re-checked in source" have reworded residuals only. Their scores were not reassessed, so check source before building: some may be complete already or missing something else. O147 (4/4) rests on a source trace with no device run. O096 (4/4) treats stacked row fields as meeting the column requirement.

**Also open from #3940–#3951** (details in the register rows): O031 BiglyBT tracker results and the added reads for hybrid and pure-v2 qBittorrent jobs; O035 error restart on BiglyBT; aria2/BiglyBT device rules (O040); capability decisions for rTorrent, aria2 and BiglyBT blocklists, editors and port tests (O062, O066, O070, O078).

Development model: Anthropic Claude Sonnet 5.6 (claude-sonnet-5-6)
Development model (solo restart update): OpenAI GPT-6.2 (exact snapshot unavailable)

## Historical restart — December 24, after #3943

**Current functional score: 85.4%** (182.802976190 of 214 equally weighted functional gates; 96 full, 118 partial, 0 zero; 10 separate assurance obligations). [December 24 reconciliation](https://github.com/gamesbyian/Chunks/commit/81f48ede442776f01b6bbea59454e5a170e0c6e6) updates 74 affected rows, 11 numerically, +1.23 percentage points since December 23. All 224 release obligations remain. Dated handoffs below are historical, superseded wherever this section/current source differs.

**Only open PR at this checkpoint:** [#3940](https://github.com/gamesbyian/Chunks/pull/3940): remote free-space diagnosis, rTorrent priority, list dates, phone speed rules, batch requests and notification channels; recover/integrate before overlapping work. Its closeout reports 16 stale rTorrent test fixtures on main after #3939's trackerless DHT preflight; fixes are branch-only and no score credit is given. Inspect live checks and conflicts.

**Integrated:** #3924 (supersedes #3923), #3925–#3926, #3928–#3932, #3934–#3939 (including unique #3927 and #3933), #3941–#3943. Large SFTP kept from #3928; the overlapping #3927 version was dropped in #3938. Current main has nested ZIP/RAR/7z, reordered cross-seeds, remote-to-remote fill, qBittorrent full-topic remote Create, remote rename and verified replacement, standing delivery/retrieval with Plex names, snapshot restore, feed intake and handoffs on all seven supported clients, hybrid late routing with separately authorized job retirement, expanded client settings and timed limits. Do not repeat already qualified paths.

**Next slices:** core agent owns #3940, remaining exact identity/receipt, Add/Smart Seeding, full-topic routing, supported client capability and portable typed settings gaps. Specialist agent owns remaining cross-seed/swarm layout and client pairs, multipart archive breadth, delivery/provider and media/scanner outcome, Create/publication/sharing and durable completion outcomes. Follow the canonical revised row residuals, latest PR evidence and actual approved scope. No new reliability campaign or broad requalification; physical/release assurance remains separate.

Development model: OpenAI GPT-6.2 (exact snapshot unavailable)

## Historical restart — December 23, after #3922

**Current functional score: 84.2%** (214 scored gates, all 224 release obligations retained), reconciled in [5cdc72f](https://github.com/gamesbyian/Chunks/commit/5cdc72ffbbdddc511176ae318f4e6953a9a79279). The dated handoffs below preserve prior evidence and are superseded wherever this section or current source differs.

**Only open product PR at checkpoint:** [#3923](https://github.com/gamesbyian/Chunks/pull/3923), head `0cd6ddcea`, conflicts with main. Hosted accelerated development and documentation checks passed; installed evidence not yet recorded in the PR. Recover its magnet metadata review, larger late routing, Deluge/rTorrent schedules, per-client proxy and SSL creation without duplicating any of them. Verify affected merged result and preserve consequential safety proof. No score credit yet.

**Integrated since the earlier handoffs:** #3886, #3910, #3914–#3922 (excluding the documentation-only attribution change #3913). #3916 closes the batch lifecycle/queue gaps noted below in part and fixes native tracker roster lifetime; #3915 fixes retained-session refresh and Add-time ordering/seeding; #3917 fixes the stale media receipt test and extends swarm/cross-seed/WebDAV; #3918 nested ZIP and stale partial cleanup; #3919 proves authenticated Transmission magnet Add/download and Local download on installed API 30 and fixes re-Add ordering; #3920 adds 14 portable settings; #3921 proves Nextcloud chunked delivery; #3922 proves real BiglyBT folder suggestion and stopped Add on API 35/37.

**Next independent slices (flexible ownership):**
- Identity/lifecycle/routing: recover #3923 first with its original author evidence; then metadata-late unattended/full-topic routing, remaining exact registration consumers and receipts, mixed qBittorrent queue, Deluge queue breadth, supported rTorrent queue and stopped snapshot restoration. Reuse existing job and policy owners.
- Add/settings/automation: implement the supported BiglyBT settings identified by #3922 (download-dir, speed limits, peer-port, encryption; incomplete-dir follows download-dir). Do not retry ignored per-job ratio/idle/speed/peers/priority or ignored PEX/DHT/peer limits on the same plugin. Complete remote typed bindings, portable preferences/rules and authorized automation using existing owners. aria2 metadata-to-payload rule marker remains an edge. Installed smoke is already done; no repeat without affected reason.
- Files/specialists: large single-file SFTP retrieval/relay, verified reordered cross-seed mappings where feasible, server-to-server piece fill, remaining archive formats and storage sharing-impact accounting, remote Create and publication residuals. Nextcloud and Apache resumable WebDAV already delivered; ownCloud and S3-backed Nextcloud untested. Do not repeat existing installed storage/swarm proof for unchanged boundaries.

**Known defects/evidence:** the three earlier reproducible test failures were addressed by #3915/#3916/#3917; intermittent shared LocalMutationFence test issue remains historical unresolved unless reproduced. Keep exactly one cancellation review entry. Physical device/release assurance remains separate. No new reliability campaign, blanket audit or broad requalification. Follow AGENTS.md attribution and self-integration; score only between sessions.

Development model: OpenAI GPT-6.2 (exact snapshot unavailable)

## Files, delivery and swarm lane — handoff of December 23

Development in this lane stopped here at the owner's request. Nothing is left uncommitted or half-applied; main carries every finished slice through [#3909](https://github.com/gamesbyian/Chunks/pull/3909). Open PRs [#3886](https://github.com/gamesbyian/Chunks/pull/3886) and [#3910](https://github.com/gamesbyian/Chunks/pull/3910) belonged to other sessions when this was written.

**Since then.** [#3917](https://github.com/gamesbyian/Chunks/pull/3917) raised active import, stopped rebuilding and Local piece-layer rebuilding to 1 GiB and 8,192 pieces, lets several unfinished files of one transfer be recovered one at a time, and continues interrupted WebDAV uploads. [#3914](https://github.com/gamesbyian/Chunks/pull/3914) added split and joined cross-seeds, and #3917 extended them to v2 and hybrid candidates.

**Other limits left by this lane**

- O178/O179: timing and memory at 1 GiB are unmeasured on a device; the large-file proof is JVM with real libtorrent.
- O094/O116: large WebDAV uploads continue on Nextcloud, ownCloud (untested) and servers that take ranged uploads (Apache). nginx and WsgiDAV get the whole file again. Manual SFTP copies, resumes, retrieval and copies to or from WebDAV stream large files too.
- O061: split or joined files must keep their order. O181: no piece merge between two servers.

**Register rows to reconcile** (development agents do not edit scores): O085 (v2, hybrid and very large pieces are now proven on mapped reads), O094 ([#3879](https://github.com/gamesbyian/Chunks/pull/3879), [#3884](https://github.com/gamesbyian/Chunks/pull/3884), #3909), O116 (WebDAV folder rules, [#3882](https://github.com/gamesbyian/Chunks/pull/3882)), O141 (the uncalled relationship graph was removed in `b304a28`), O178 (#3907).

**Running the WebDAV tests:** start `tools/interop/start_webdav_fixture.py`, set `CHUNKS_WEBDAV_LOCAL_ROOT` and `CHUNKS_WEBDAV_KEY`, and pass `--no-configuration-cache`; a cached old key makes every request fail with 401. `WebDavPieceDeliveryTest` runs only with a disposable Nextcloud: set `CHUNKS_NEXTCLOUD_DATA` to its data folder, `CHUNKS_NEXTCLOUD_PORT`, and `CHUNKS_NEXTCLOUD_KEY` to the password of an account named `fixture`.

## Add, settings and installed-app lane — handoff of December 23

Development in this lane stopped here at the owner's request. Its last merge was [#3904](https://github.com/gamesbyian/Chunks/pull/3904); this note ships with one small Connect-screen hint.

**Open defect: a session recreation test fails on main.** `RemoteSessionRecreationTest.aReadCancelledByRecreationNeverMarksTheRetainedSessionStale` fails every run with `no extra read was needed expected:<2> but was:<3>` (checked at `645f6f5`, with the hint applied).

- It passes at `fe9d1fc` (December 20) and fails at `406bafc`, `eaac26d`, `22f6a47`, `0ac7940` and `0e7323f`. The culprit is among the 57 first-parent commits in `fe9d1fc..406bafc`, which include this lane's own early merges. It has **not** been bisected further or diagnosed.
- Unknown whether an extra server read after recreation is a product fault or a stale expectation. Do not loosen the assertion without finding out.
- Development PR checks were skipped in the Actions runs inspected, so other broken tests could be unnoticed.

**Installed app, partly exercised.** A debug APK of `ec2b45d` installed, launched without a crash and showed the welcome screen, footer, Connections and the Connect form. Nothing past that was run: no connection was completed, no torrent added, no Local download.

- The one fault found: Connect greyed out with no reason when the password was empty. The hint was seen on the emulator for Transmission; the BiglyBT wording was not.
- Without `/dev/kvm`, the `system-images;android-30;aosp_atd;x86_64` image boots in about 6 minutes with `ANDROID_I_WANT_MY_TCG=yes`, `-accel off -cores 1`. Screenshots are black until `adb shell setprop debug.hwui.drawing_enabled 1` and an app restart. `adb reverse` lets the app reach loopback test daemons over HTTP. A cold launch took 36 seconds.
- Transmission needs authentication turned on (`-t -u -v`): the app requires a password.

**Residuals left by this lane**

- O011: a server magnet with no recognisable order drops its Finish in Order request without saying so.
- O010/O130: no seeding rules at Add for aria2, BiglyBT, or v2 torrents on servers.
- O121: no default folder change for rTorrent or BiglyBT. O135: no group pin/reorder at Add.
- O150: peer proxy and remote client bindings are not in the preferences export.
- O186: BiglyBT parity is untested against a real BiglyBT.
- No tests drive the aria2 default folder panel or the seeding rule export/import buttons.

**Evidence not yet recorded elsewhere:** against real qBittorrent 5.1.2, folder browsing, both download folder changes, stopped Add and the unfinished-transfer refusal behaved as designed (relevant to [#3870](https://github.com/gamesbyian/Chunks/pull/3870), [#3895](https://github.com/gamesbyian/Chunks/pull/3895), [#3900](https://github.com/gamesbyian/Chunks/pull/3900)).

## Active development priorities — December 22 restart

**December 22 status authority:** The [post-semantic reconciliation](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#december-22-post-semantic-reconciliation--exact-client-variants-and-dispatch-residuals) supersedes older implementation-state descriptions and dispatch triage below. Its 224 IDs are classified F (57 concrete functional residuals), V (76 exact variant/capability questions), E (73 implemented-path/evidence-first), D (9 owner/external decisions), Q (9 final assurance). These are dispatch classes, not acceptance/closure counts. Check current source and the affected row; retain the binding requirements and historical evidence.

**Recover unique open product work first:** #3652 (O044 controlled stall pause; service reconciliation and actual UI/recovery), #3661 (O179/O180 stopped reconstruction exists; active import branch-only/disabled, reconcile native ownership and activation), #3842 (O140 exact displayed Plex naming control failure). All three reported merge conflicts at the reconciliation snapshot; inspect live heads. #3844/#3845 merged.

- **Identity, engine, files:** use F families identity/job handoff, retry/liveness, active swarm, archives/storage, files/byte delivery, routing and snapshot export; settle applicable V rows within those families. Existing stopped merge, Share mode, v2/hybrid, verified file and browser paths are real. No second identity registry or unsafe generic provider writer.
- **Remote clients, settings, intake:** use F families Add parity, additional clients, preferences/portability, activity and intake; reconcile each exact variant in the linked matrix. Local plus rTorrent, Transmission, qBittorrent, Deluge, aria2 and BiglyBT have real product paths, not blanket parity. Conditional clients require actual capability/rights/fixture disposition. Preserve exact account and full-topic identity.
- **Specialists, media and functional UX:** use F families automation/intake, Create and reviewed sharing, media, task continuity, UI/copy safety and route separation; ownership of shared stores and RPC goes with existing owners. Existing LAN tracker, browser bridge, hosted Atom, signed Gitea, WebDAV/SFTP and webhook paths are real; complete specified residuals or exact affected evidence, not duplicate implementations.

**Required implementation approach:** use [the existing-owner convergence map](ARCHITECTURE.md#converge-existing-product-owners-during-functional-completion-2026-12-22) when delivering these residuals. Identity/engine work should migrate affected v1-shaped records to the existing full identity and durable Copy/Move/receipt owners, with snapshot adapters sharing review/restore/journal steps. Remote/settings/intake work should complete typed registry bindings and the shared setting lifecycle, extend common Add preparation/settlement and authorized exact-client policy timing rather than another per-client workflow. Specialist work should reuse the batch publication and read-grant lifecycle, event claim/receipt machinery, and wire verified media relations into the existing index. Choose concrete end-to-end slices with these shared owners, retain protocol/provider/native differences, and coordinate actual shared-interface changes. Do not dispatch a standalone refactor or require unrelated variants before integrating a safe slice.

**Restart ordering:** use the [current execution order](WORK-QUEUE.md#current-execution-order--shared-prerequisites-and-parallel-slices) for the specific shared dependencies and independent slices, rather than interpreting the three family descriptions above as separate implementations or fixed lanes. Identity/receipt + Add, typed settings/capability + observation, and verified output/files can start concurrently. Consume the minimal shipped prerequisite for each dependent operation; O118, affected automation, remote Create and stopped restore reuse actual upstream operation/byte receipts rather than recreating them. Integrate each safe slice; recover the three open PRs independently.

These are flexible co-ordination boundaries, not permanent roles or staffing rules. Choose independent slices by actual dependency and contention; each agent self-integrates. Prioritize F, resolve V in the relevant family, use E evidence-first without rewriting, preserve D for actual decisions and Q for deliberate hardening. Do not restart the CI reliability campaign, repeat a full census, or undertake discretionary visual polish before functional completion. No unapproved third-party writes.

## Identity, job and client-lifecycle lane — stopped December 23

Development on this lane has stopped for another agent to take over. Nothing is running or claimed. IDs for between-session reconciliation: O013, O136, O137, O173, O174, O177. No score rows were edited.

**Integrated:** #3867, #3872, #3878 (v2/hybrid Copy/Move, batch, remove job); #3883, #3885 (list and multi-selection Start/Stop for qBittorrent, Transmission, Deluge); #3888, #3890 (Smart Seeding and its Details explanation for v2/hybrid); #3897 (routing history for v2/hybrid copies); #3902, #3905, #3906, #3908 (multi-selection Remove keeping files; aria2 Start/Stop and Remove). Finish in Order for v2/hybrid qBittorrent jobs is #3910: merge it if still open and its hosted build is green.

**Known test problems**
- `OwnedMediaStorePublicationJournalTest.mediaReceiptsRequireExactTypeAndASafeName` fails on `main` (expects null, gets `video/mp4`).
- `SmartRoutingTemplateTest` had one failing case on untouched `main` when checked December 23 (missing "Minimum classification confidence: 92%" text). Not diagnosed.
- `FullIdentityJobInteropTest`'s mixed-batch finish step failed intermittently in combined runs: `awaitLocalList` timed out on the process-wide `LocalMutationFence`, which other tests in the same JVM share. It passed alone and on rerun.
- `tools/coroutine_cancellation_reviews.json`: concurrent merges have twice duplicated or dropped the `VerifiedAddScreen` entry `fc01568c991a9b719b253d46`. Keep exactly one.

**Real-daemon tests** skip unless configured: `CHUNKS_INTEROP_QB5_URL`, `QB5B_URL`, `QB5_USER`, `QB5_PASS`, `QB5_CONTAINER` (qBittorrent 5.1.0 in Docker; Smart Seeding copies payload into the first) and `ARIA2_URL`, `ARIA2_SECRET` (aria2 1.37.0), all with the `CHUNKS_INTEROP_` prefix. Use `--no-configuration-cache`.

**Open limitations**
- Not exercised on a device: every new screen control. Not run live: qBittorrent 5.3.1, and the list Start/Stop and Remove paths on Transmission and Deluge.
- Multi-selection Remove leaves this device's v2/hybrid jobs to Details (`FullIdentityJobRemove` can only recheck an unconfirmed receipt on a saved qBittorrent client), and does not cover rTorrent or BiglyBT. It re-checks each job by name, not registration time, for v1.
- aria2 queue admission with a free slot stays in Details; BiglyBT rows have no list actions; multi-selection queue priority (O137) is not built.
- v2/hybrid: no Finish in Order setup at Add time (Add-time Finish in Order has a separate active owner); no automatic metadata-late routing; routing history does not record name or artwork outcomes; client-to-device file copy and device-to-client fill remain v1.
- Full identity is qualified only on qBittorrent 5.x and this device. Do not extend it to another client without an exact capability finding.

## Verification and closeout

Compile, run affected checks, and merge safe behavior. After integration, update only the [affected functional score rows](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#functional-completion-measurement-active-baseline-2026-12-22) alongside changed residuals/evidence, citing the actual production PR or commit. Run `python3 tools/v1_functional_progress.py` for the headline; no new CI or routine comprehensive audit. Consequential operations retain independent real positive/negative proof and review. Update the existing outcome register for changed dispositions and owning PR/issue for actual results.

Apply [ordinary PR closeout](../AGENTS.md#closeout) when materially changing ownership: comparable owner, reuse or necessary distinction, remaining competing authority. No new report/test/review gate.


<!-- Compatibility for existing citations. These anchors identify reference material, not active tasks. -->
<a id="december-15-accelerated-restart"></a>
<a id="december-15-integrated-baseline-and-pending-evidence"></a>
<a id="preserve-existing-evidence"></a>
[Archived context for older citations](NEXT-PUSH-HANDOFF-HISTORY-2026-12-15.md).

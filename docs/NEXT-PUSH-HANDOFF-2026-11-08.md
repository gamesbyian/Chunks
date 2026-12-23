# Chunks next-push handoff

Follow [AGENTS](../AGENTS.md) and the relevant [active work package](WORK-QUEUE.md#dependency-first-completion-dispatch). The [outcome register](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md) and current source establish actual progress. Inspect live product PRs for unique work and overlapping interfaces; do not duplicate working paths.

## Files, delivery and swarm lane — handoff of December 23

Development in this lane stopped here at the owner's request. Nothing is left uncommitted or half-applied; main carries every finished slice through [#3909](https://github.com/gamesbyian/Chunks/pull/3909). Open PRs [#3886](https://github.com/gamesbyian/Chunks/pull/3886) and [#3910](https://github.com/gamesbyian/Chunks/pull/3910) belonged to other sessions when this was written.

**Next slice, investigated but not started — active import is still capped at 8 MiB (O179).** Stopped recovery now handles 1 GiB ([#3907](https://github.com/gamesbyian/Chunks/pull/3907)); importing into a running upload-only download does not.

- `LocalActiveMerge` captures the destination and donor as `ByteArray`, and `LocalTorrentEngine.importActivePieces` refuses images over `StoppedPieceComparison.LIMIT`. The panel hides the action above the same size.
- `PieceBytes`, `LocalPinnedPayloadRead.withPinnedBytes` and `StoppedPieceComparison.assembled` can replace the arrays. libtorrent rewrites the destination during the import, so keep only the **donor** pinned across it and read the missing pieces from there; re-verify each piece before `addPiece`.
- The intent record lists every missing piece and `ExclusiveFsyncJournal` allows 4096 characters, so bound the number of gaps. `confirmed()` and `recover()` also read whole files.
- A flush and resume save per piece makes large imports slow. Consider the screen timeout and the 30-second pause rule.

**Other limits left by this lane**

- O178: no independent copy for destinations over 2,048 pieces (matching still works). Layer rebuilding stays at 8 MiB. Timing and memory at 1 GiB are unmeasured on a device; the large-file proof is JVM with real libtorrent.
- O094/O116: WebDAV uploads cannot resume. A relay partial that is never retried stays until Android clears the cache. A manual single-file SFTP copy and its retrieval stop at 8 MiB; SFTP folder delivery streams larger files. WebDAV is proven only against WsgiDAV.
- O061: split or joined file mappings are not offered. O181: no piece merge between two servers.

**Register rows to reconcile** (development agents do not edit scores): O085 (v2, hybrid and very large pieces are now proven on mapped reads), O094 ([#3879](https://github.com/gamesbyian/Chunks/pull/3879), [#3884](https://github.com/gamesbyian/Chunks/pull/3884), #3909), O116 (WebDAV folder rules, [#3882](https://github.com/gamesbyian/Chunks/pull/3882)), O141 (the uncalled relationship graph was removed in `b304a28`), O178 (#3907).

**Running the WebDAV tests:** start `tools/interop/start_webdav_fixture.py`, set `CHUNKS_WEBDAV_LOCAL_ROOT` and `CHUNKS_WEBDAV_KEY`, and pass `--no-configuration-cache`; a cached old key makes every request fail with 401.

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

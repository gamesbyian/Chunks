# Physical handset acceptance runbook

> **NEXT HANDSET UX/MEDIA TEST ADDITION · 2026-11-09:** When a qualified new APK exists, record the one-row four-root footer, All/device/server identical transfer cards/full Details, two/three-across action controls, 320/412dp and 200%-text/IME focus, conditional default-checked Add-only media checkbox and absence from active Details, and real authorized background poster persistence (with consent/offline/provider failure differentiated). Use [binding test matrix](NEXT-PUSH-UX-RECONCILIATION-2026-11-09.md). A pre-alpha emulator APK or documentation PR does not count as physical handset acceptance.


**Type:** reference/operations (how to produce evidence). It adds no requirements; the gates come from [WORK-QUEUE](WORK-QUEUE.md) 0B/0C/0D, [#5](https://github.com/gamesbyian/Chunks/issues/5) and [#865](https://github.com/gamesbyian/Chunks/issues/865), [#569](https://github.com/gamesbyian/Chunks/issues/569), [#8](https://github.com/gamesbyian/Chunks/issues/8) and [UNIFIED-ENVIRONMENTS](UNIFIED-ENVIRONMENTS.md). Emulator runs never satisfy a handset gate. Record results in [QUALITY-LEDGER](QUALITY-LEDGER.md).

## Receipt (fill for every run)

| Field | Value |
|---|---|
| Device model / OEM build / Android version + security patch | |
| Chunks commit (full SHA) and APK SHA-256 (from CI artifact or `sha256sum`) | |
| Network (Wi-Fi/cellular/VPN) and battery state | |
| Check, command, start/end time (UTC) | |
| Result: PASS / FAIL / INCONCLUSIVE, with the `CHUNKS_*` log lines | |

Never include passwords, cookies, tracker passkeys or private torrent names in a receipt or screenshot.

## Owner-PC physical QA workflow (2026-12-25)

Owner authorized Desktop Commander to prepare the Windows PC for physical testing. Treat that permission as purpose-limited: use the PC only for this QA activity, not builds/ordinary development, personal files or unrestricted phone control. Do not assume the handset is attached, unlocked or authorized; each test session requires the owner's intentional USB-debug connection. Use the official Android SDK Platform-Tools and Google USB driver if Windows needs it. Use a private, user-local workspace (`%LOCALAPPDATA%\ChunksDeviceQA` on Windows), with `platform-tools`, `artifacts` and `receipts` directories. Prefer explicit ADB executable path; Git Bash can run existing shell checks with that directory on its session-only PATH. No system PATH changes, elevated installation or driver-signature bypass without necessity and authorization. No wireless debug or network-exposed ADB.

**Before any install or test:**

1. Verify ADB version and exactly one owner-authorized USB device (not emulator), model, Android API, ABI, page size and actual authorization. Keep USB serial out of shared receipts. If connection fails, verify cable/data mode, phone's USB debugging prompt, and official signed driver in Windows Device Manager. Do not authorize the prompt on the owner's behalf.
2. Obtain exact-source CI-produced APK(s) and matching build receipt from the documented release/workflow; verify source commit, hashes, package and signing identity independently. Stage in the private workspace. No personal phone install is needed to diagnose a build. No update, uninstall, force-stop, clear-data, permission change or instrumentation of the existing owner/signed Chunks package. Prefer `chunks-preview.apk` (separate package) for safe visual/exploratory journeys and an appropriately signed/targeted test APK for instrumentation, built from the same source. Existing scripts/preflight hard-coded to `chunks-debug.apk`/normal package are **not safe to blindly run on the personal handset**; only use them on a deliberately disposable target, or adapt the existing harness with explicit verified preview-package/receipt/test-target support before executing. Reject mismatched or ambiguous package identity rather than trying install flags. Preview proof is not proof of installed signed-release bytes.
3. Reuse installed Android tests where target and prerequisites are compatible, execute only the affected gate/test, then automate ordinary UI navigation and observation using instrumentation or scoped UI Automator/ADB. Start with harmless operations and synthetic transfers/public licensed fixtures. Avoid any real remote account or real private data. No broad logcat, personal-screen captures, notification dumps, clipboard reads or media extraction; collect Chunks-only redacted evidence and exact per-test output. No destructive real-client actions or external provider writes unless independently scoped and authorized.
4. Escalate to short human prompts only for actions that actually need the user: USB trust, unlock/biometric/lock screen, Android picker provider access or physical hands-on gestures, TalkBack audio, deliberate network handover and long unplugged trials. Use disposable test files and explicit provider consent; do not ask for credentials in chat. Avoid changing global device settings unless needed for an approved test; record exact baseline and restore in `finally`/EXIT, with readback and manual fallback. Do not force settings to generic defaults if the owner had custom values. No factory reset, root, bootloader unlock or personal app uninstall.
5. Record the receipt fields below, gate IDs and per-variant result PASS/FAIL/INCONCLUSIVE/NOT RUN, including exact test execution and cleanup. Keep private files on the PC; publish only sanitized source-bound evidence with owner authorization. For any test that cannot run safely or cannot prove its expected result, record the concrete prerequisite; do not award handset credit for emulator proof or setup.

### Final v1 test planning

Derive the run list from current main and the [canonical v1 register](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md), not a blanket repeat of CI. Reuse the exact existing test commands where appropriate, group by setup and device state, and prioritize real device/OS-dependent residuals: package/ABI/native and storage/SAF local/cloud (including save/open, mapped remote access O059 and settings/recovery documents); lock/Keystore/biometrics; local real bytes and lifecycle including background/notification, real network and VPN, Android permission and recovery; authentic LAN/browser reachability O107/O108; real installed accessibility/IME/large text; and provider actions O090 only with separately authorized account/capability evidence. Distinguish external provider/public reachability, multi-hour or multi-device trials from what a single attached phone can establish. Conditional client feasibility O187/O188/O191 is not a seven-client v1 blocker. Do not invent unavailable hardware/providers or duplicate the functional register.

Use [visual specimen atlas](VISUAL-SPECIMEN-ATLAS-PLAN.md) for the separate minimal comprehensive visual review. Capture ordinary viewport/insets/permission/IME geometry on a disposable fixture installation where appropriate; use isolated emulator captures for deterministic tall layouts and other dimensions. A visual specimen is not a functional pass.

## Remaining cases for v1

These need a real phone, another network or time. Everything else is covered by JVM, emulator or real-client tests. Nothing here has passed yet. Start from the [test candidate](RELEASE-ACCEPTANCE.md#making-the-test-candidate), use `chunks-preview.apk` and disposable public or generated files, and follow the workflow above. Mark a case NOT RUN when its prerequisite is missing.

| Case (gate) | Prerequisite | Procedure | Expected result |
|---|---|---|---|
| Install and upgrade (O127) | Two signed builds, disposable install | Install the older one, save a client and a setting, install the newer one over it | Same certificate accepted; client, setting and Local jobs are still there |
| 16 KB pages and ABI (O225, O126) | Candidate on the phone | `getconf PAGE_SIZE`, then start Local and open an archive | Local starts, the archive opens, no native crash; record the page size |
| Lock and saved logins (O087, O148) | Screen lock and fingerprint set | Turn on the Chunks lock, cancel once, unlock once, restart the phone, unlock again. Export a recovery file and import it into a fresh install | Nothing private shows while locked; cancel changes nothing; logins return after unlocking; a wrong passphrase changes nothing |
| Pickers and folders (O059, O094) | Files app and one cloud document provider | Open a .torrent from each, save a settings file to each, grant a folder, then revoke it in Android settings | Both open and save; after revoking, Chunks names the lost access and deletes nothing |
| Local transfer in the background (O126) | Public torrent with peers | Manual check 1 below, at least 2 hours, with the maker's battery saver on and then off | Verified bytes grow, or a visible paused state explains why; hash check passes afterwards |
| Timeout, sudden death, Doze, radio loss (O126) | USB cable, no wireless ADB | The scripts below. Run those that name the normal package only on a disposable device | Each script's own pass line; settings read back as before |
| Wi-Fi to cellular, VPN and transfer conditions (O126) | Mobile data the owner agrees to use, one VPN | Manual check 2, then repeat with the VPN going down and with "unmetered only" on | Local pauses when its condition fails, never uses the wrong network, and resumes only as its rule says |
| Reboot and background checks overnight (O027, O126) | One saved client with background checks allowed | Manual check 3, then one night with a feed rule and a completion notice | Local returns stopped; each feed item is added once; a night's checks may be late but never double |
| Outside port (O078) | Router with a forwarded port | Run the outside port check with the port open, then closed | Open and closed are told apart; without the outside service it says unknown |
| LAN tracker invitation (O107) | Second device on another network | Create the outside invitation, download with an ordinary client from outside | The file arrives and matches; stopping the tracker ends the access |
| Browser sharing (O108) | Computer browser outside the home network | Share one public file, open the invitation, once with the named STUN service and once without | The browser gets the exact file, or says plainly that no connection was possible |
| Camera and sharing between apps (O126) | Printed or second-screen QR code | Scan an invitation; share a magnet and a .torrent into Chunks from another app | A draft opens; nothing is added before confirmation |
| TalkBack, keyboard, large text (O126, O200) | TalkBack, a hardware keyboard, 200% text | The human accessibility checklist at the end of this page, plus copying from Details | Every control is announced with its client and state; nothing is cut off or unreachable |
| rTorrent journey from the phone (O125) | Named development server, licensed file and magnet | The rTorrent section below | Received and verified bytes grow; remove keeps the files |

Provider service actions (O090) and the conditional clients (O187, O188, O191) are outside v1 and have no phone case.

## Setup

Enable USB debugging, connect one handset (`adb devices` lists exactly it), and use a **disposable** install: the scripts install the debug APKs and create/remove their own test transfers in app storage. From the repository root with the Android SDK and Gradle 9.3.1 (see [BUILD](BUILD.md)):

```sh
gradle :app:assembleDebug :app:assembleDebugAndroidTest
```

**Emulator-only exception:** `tools/phone_intake_journey.sh` is the installed Share/magnet → real bytes → process death → restore/seeding acceptance harness. It starts a cold process for each flow, preserves package data/MediaStore ownership, refuses a nonempty pre-consent job inventory, and refuses physical devices before stopping the app. Data-clear/reinstall ownership is a separate scenario. Its CI success is never a handset receipt.

## Automated checks that run unchanged on a handset

These are the same opt-in scripts CI runs on emulators; each fails unless its test actually ran (not skipped).

| Check (gate) | Command | Pass means |
|---|---|---|
| dataSync timeout honesty (#569) | `bash tools/fgs_timeout_repro.sh` | Shortened limit → readback-confirmed pause, notice, bytes intact. Uses Android's documented test controls; restores them on exit |
| Sudden death after download (#5/#569/#865) | `bash tools/process_death_repro.sh` (after `fgs_timeout_repro.sh` installed the APKs) | Restored stopped, no leftover notification, SHA unchanged, 100% recheck |
| Real-peer download / interrupted resume / Doze / network loss (#568/#569) | Collect the sanitized Debian torrent as in `android-public-swarm.yml`, export `CHUNKS_PUBLIC_SWARM_TORRENT`, `CHUNKS_PUBLIC_SWARM_BUDGET_BYTES`, `CHUNKS_PUBLIC_SWARM_SECONDS`, then run `tools/android_public_swarm.sh`, `…_interrupt.sh`, `…_doze.sh` or `…_netflap.sh` | Verified bytes from ordinary peers; restore + continuation; behaviour under forced Doze; recovery after radios return. INCONCLUSIVE = peer availability, not engine acceptance |
| Real 200% font Compose (#8) | `bash tools/run_compose_system_font_200pct.sh` (needs `RUNNER_TEMP` set to a writable folder) | Seven real-pixel captures including All environments and Open in its list |

**Network-flap safety:** `netflap` requires USB adb (no wireless `IP:port`), one uniquely selected device or explicit `ADB_SERIAL`, and a readable `0`/`1` baseline for both Android's `wifi_on` and `mobile_data` global settings. It refuses to toggle radios if either value is unknown, as can occur on multi-SIM/OEM builds. It disables both radios during the configured outage, then requests the **original individual states** and checks their readback; a failed restoration fails the test. This is a device-settings check, not proof of every carrier/OEM connectivity state. After any interruption, manually check Wi-Fi/mobile-data toggles, especially if the test was forcibly killed before its EXIT trap ran.

**Restore the handset afterwards.** These scripts change device settings:
- **`run_compose_system_font_200pct.sh`** sets the display size, density and font scale and does **not** reset them. Run `adb shell wm size reset; adb shell wm density reset; adb shell settings put system font_scale 1.0`.
- **`fgs_timeout_repro.sh`** tries to restore the `dataSync` limit on exit. On an emulator the `device_config delete` step reported failure, so confirm with `adb shell device_config get activity_manager data_sync_fgs_timeout_duration` that it prints `null`. If it doesn't, delete it again or reboot.
- **`doze.sh`** unforces idle and resets the battery state on exit. If it was interrupted, run `adb shell dumpsys deviceidle unforce; adb shell dumpsys battery reset`.

## Remote rTorrent actual-transfer acceptance on the physical handset (#4)

This is a **human-operated positive test**, not a mock, a synthetic-hash RPC fixture or the emulator's local engine. Apply [real-transfer-first acceptance](REAL-TRANSFER-ACCEPTANCE.md). Use the tested APK with its actual SHA, the **selected named development rTorrent environment**, and licensed/owner-provided **real** .torrent and magnet sources with available conventional peers. Confirm known-good reference-client behaviour with ruTorrent or Transdroid on the same instance. Avoid adding an already-present infohash and keep the resulting session/contents identifiable for cleanup. Do not paste credentials or tracker-passkey URLs into issues.

- **File Add:** From the phone's installed Chunks UI, select the exact server and real `.torrent` plus intended download parent. Record source infohash and source/client entry path. Observe the exact hash and chosen parent on rTorrent, **started and active** state, per-hash received-byte and hash-verified piece growth, and actual file progress. Then Stop, Start and prove continued functioning, change a selected file priority and confirm it takes effect. Session-only Remove must leave payload files intact.
- **Magnet Add, independently:** Use a fresh magnet with live metadata-serving peers. Observe *metadata pending → actual filename/files/size/pieces → exact-job received and verified-byte growth*. A fake hash or a magnet that never resolves metadata is **not** a pass. Inspect the same transfer through ruTorrent/Transdroid before and after Chunks Stop/Start to catch a Chunks-created paused state which other clients cannot recover.
- **Reference differential:** On that exact server, perform equivalent fresh Adds through ruTorrent or Transdroid (use the same fixture only after exact session retirement, or a comparable separate known-good fixture). Compare native Add start-on-load semantics, initial state, destination, metadata resolution and peer transfers. A reference success alongside a Chunks failure is a **Chunks-specific regression** until independently disproven.
- **Honest evidence:** Record the tested source SHA/APK, server profile alias, `.torrent` or magnet and nonsecret infohash, actual visible result, per-job received/verified bytes before/after, metadata/name/files result, Stop/Start and Remove observations, reference control and any exact network/permission error. Use **PASS / FAIL / INCONCLUSIVE / NOT RUN** per action. If the public swarm lacks reachable peers, report **INCONCLUSIVE peer availability** and retry with an actual controlled seeder or a healthy public swarm; a started flag alone never earns PASS.
- **Scope and cleanup:** Only mutate the explicitly selected test server/profile and exact testing infohashes. Protected host tests remain authorized as documented in [SEEDHOST-REMOTE-TESTING](SEEDHOST-REMOTE-TESTING.md); do not blindly repeat a write after timeout or delete unrelated data. Owner-designated test torrents are suitable for destructive tests; default Remove retains payload.

An Android emulator can establish a separate installed-app gate with an actual server, but it cannot substitute for this physical-phone outcome. This runbook asks for evidence; it **does not claim** the current APK, magnet or host have passed it.

## Manual checks (no script yet)

1. **Natural background and Doze:** start a real public download, lock the screen, leave unplugged ≥ 2 h; record whether it is still running, the notification state and verified bytes. Repeat with the OEM battery optimizer on and off.
2. **Real handover:** during a download, walk out of Wi-Fi range onto cellular and back; record pause/continue and whether any error is shown.
3. **Reboot:** with transfers present, reboot; confirm they return **stopped** and nothing auto-starts (Android forbids starting `dataSync` from boot).
4. **Reinstall/ownership and access loss (#568):** with files in `Downloads/Chunks Downloads`, uninstall and reinstall; then revoke file access in Settings; record what Chunks can still read, what it reports and that no file is deleted.
5. **TalkBack and keyboard (#8):** with TalkBack on, operate phone list, server list, All environments (scope, sort direction, Select…, Start/Stop review, Open in its list, Environment colours) and confirm every control is announced with its environment and state; repeat with a hardware keyboard.

Each manual check records the receipt above plus the exact observed outcome; a step that could not be performed is recorded as such, never as a pass.

## Hosted physical qualification (O126, #569, checked 2026-12-12)

No authorized device reservation or billing project was established. Never upload private fixtures, production accounts or protected-host credentials. No paid runs without approval. Check the live model, OS, primary ABI, device type, available minutes, artifact retention and allowed traffic before booking.

| Facility | Access and cost | Qualification boundary |
|---|---|---|
| [Firebase Test Lab](https://firebase.google.com/docs/test-lab/usage-quotas-pricing) | Spark lists five physical runs/day. Blaze lists 30 physical minutes/day before $5/hour, rounded up by minute. Verify project quota. Use the [device catalog](https://firebase.google.com/docs/test-lab/android/available-testing-devices) and [instrumentation route](https://firebase.google.com/docs/test-lab/android/command-line). | Candidate for short on-device app storage and lifecycle tests. A matrix result alone cannot establish identical installed bytes, arbitrary adb access, external SAF, cellular handoff or sustained Doze. |
| [Android Device Streaming](https://developer.android.com/studio/run/android-device-streaming) | [Streaming quota](https://firebase.google.com/docs/test-lab/usage-quotas-pricing) checked December 13. Spark and Blaze each list 30 no-cost minutes per project per month. Blaze charges $0.15 per additional minute. This quota is distinct from Test Lab runs. | Remote physical units, ADB over SSL and interactive rotation or unfolding. Google lists Pixel 9 series including Pro Fold and selected OEM lab devices. Verify actual OS, available capacity, shell permissions and allowed traffic at allocation. Factory reset after release prevents a later session from proving persistence. |
| [AWS Device Farm](https://aws.amazon.com/device-farm/pricing/) | Physical devices at $0.17/device-minute after applicable trial. Check remaining trial in an authorized account. | Evaluate instrumentation and interactive remote access. Establish signing policy and shell access first. Reject repackaged APKs for exact-byte proof. Neither a shared device nor an interactive session guarantees removable storage, inbound peers or overnight background execution. |
| [Samsung Remote Test Lab](https://developer.samsung.com/remote-test-lab) | Advertises real Galaxy S26 Ultra, Z Fold8, Z Flip8 and Tab S11. The [mobile guide](https://developer.samsung.com/sdp/blog/en/2021/02/18/get-started-with-remote-test-lab-for-mobile-app-testing) requires a Samsung account. Current credits, duration, available OS images and cost were not established. | [Remote Debug Bridge](https://developer.samsung.com/remote-test-lab/blog/en/2022/07/13/connect-to-devices-on-remote-test-lab-using-rdb-in-android-studio) supports ADB on a reserved real device. Samsung also [documents 16 KiB testing](https://developer.samsung.com/remote-test-lab/blog/en/2025/07/07/optimize-your-applications-for-16-kb-page-size-compatibility-using-samsungs-remote-test-lab). Verify both capabilities on the same allocation before claiming coverage. |

On December 13 the unauthenticated Google Android catalog request returned
HTTP 403. The [AWS fleet page](https://aws.amazon.com/device-farm/device-list/)
directs users to the signed-in Public Devices list. Neither establishes current
availability. With an authorized project, check
`gcloud firebase test android models list` or the console for the physical
model, OS and stability indicator. Select physical hardware explicitly.
Do not book a device, accept lab terms or install a bridge on the owner's PC.

Request an authorized disposable physical Pixel API 35+ and an independent OEM arm64-v8a handset, plus Android 10 where available for legacy shared storage. These are requested slots, not confirmed availability. Preserve provider model/OS and physical allocation proof independently of adb properties. With direct adb on the authorized runner and a verified CI artifact, run:

```sh
CHUNKS_REQUIRE_ARM64=1 bash tools/physical_android_preflight.sh /path/to/chunks-debug.apk
```

The preflight binds the adjacent build receipt, installed single base APK digest, version, primary ABI and launch. A primary ABI observation does not prove that a particular decoder executed. If adb or installed bytes are unavailable, mark exact installation inconclusive. Run the applicable automated checks above on the same device, verifying no intervening rebuild or reinstall changed the digest. Record app-private and shared provider outcomes separately. Require explicit network permission before controlled peer traffic. Reserve VPN transitions, physical media removal, battery restrictions and multi-hour recovery for a device with those facilities.

### Recheck an installed artifact without disturbing lifecycle evidence

Prefer an authorized Spark project with enough unused streaming minutes.
Use a supported Android Studio Device Manager session on an authorized
runner. Google documents the narrower Firebase Test Lab Direct Access
Admin and Service Usage Consumer roles. An owner or editor must separately
enable a partner lab. Do not change project access or billing as part of a test.
Use Start to connect, without deploying an IDE build. Record the provider's
physical allocation and remaining quota before testing. No authorized project
or runner allocation has been verified here.

Set `ADB_SERIAL` privately to the selected streaming device and bind
`CHUNKS_EXPECTED_COMMIT` to the reviewed full checkout hash independent
of the downloaded receipt. For a disposable device, install once, then
recheck after each approved journey on that same reservation.

```sh
export CHUNKS_EXPECTED_COMMIT="${REVIEWED_BUILD_SHA:?full checkout SHA required}"
export CHUNKS_REQUIRE_ARM64=1
export ADB_SERIAL="${STREAMING_SERIAL:?select the authorized device}"
bash tools/physical_android_preflight.sh "$artifact/chunks-debug.apk"
# After the journey, preserve process state and recheck the bytes.
bash tools/physical_android_preflight.sh --verify-installed "$artifact/chunks-debug.apk"
```

For a 16 KiB page-size witness, also export `CHUNKS_REQUIRE_16K=1` before
both commands. The script requires `adb shell getconf PAGE_SIZE` to succeed
and return exactly 16384 before installation or readback. Without the
requirement an unavailable query reports `page_bytes=unknown`. An ARM64 ABI
alone cannot establish page size. Exercise the actual engine and archive
worker on that reservation to test native compatibility.

The second command only inspects the current installation. It neither
installs nor starts the app. Preserve the two receipts with the same allocation
and OS evidence. Two matching samples do not prove uninterrupted execution.
Do not infer support for routing to peers, removable storage, real touch
gestures, screen-reader audio, a reboot or an overnight hold from streamed
ADB access. Record any unavailable operations and retain the physical
handset checks for those cases.

### Human accessibility checklist

- At 200% text, navigate Transfers, Add, Details and client settings with TalkBack. Check focus order, exact client, transfer identity, action availability and spoken pending, success and failure states.
- With a hardware keyboard, traverse every action in both orientations. Verify visible focus, scroll reachability and focus restoration on cancel and back.
- Review multiple transfers, change selection and clear it. Confirm spoken count, individual actions and scope. Cancel deletion separately. Record missing controls as gaps.
- Check reduced motion, contrast and redundant non-colour status. Record OEM, OS, accessibility service version and precise failures without private content.

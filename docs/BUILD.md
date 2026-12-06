# Building and qualifying Chunks Android

**Build instruction:** Work from an exact immutable source commit/Git tree. Use the project's pinned Android/Gradle toolchain, existing CI workflows and documented security policy. Build the debug APK, install and test those exact bytes, independently rehash the tested file and record source SHA/tree, APK SHA-256, run IDs, actually executed tests, real peer/piece evidence and limitations in [QUALITY-LEDGER](QUALITY-LEDGER.md). A previous APK is historical, never assumed current. Do not publish/sign a release without explicit publisher credential and required acceptance.

**Implementation gates:** Use [WORK-QUEUE](WORK-QUEUE.md) and [CI-POLICY](CI-POLICY.md) for current tests. The [physical handset runbook](PHYSICAL-HANDSET-ACCEPTANCE.md) is mandatory for claims about owner hardware; emulator proof alone does not suffice. Historical build records and artifact names are archived in [BUILD-HISTORY-2026-11-09.md](BUILD-HISTORY-2026-11-09.md).

## Local JVM toolchain for agent containers

Match `android-check.yml` before spending hosted minutes: **JDK 17** (JDK 21 fails Security-Manager-based tests), **Gradle 9.3.1**, SDK `platforms;android-37.0` + `build-tools;36.0.0` via `sdkmanager --channel=3`, `sdk.dir` in the ignored `local.properties`, and a **UTF-8 locale** (`LC_ALL=C.UTF-8`; otherwise Unicode-path tests fail with `InvalidPathException`). Run `python3 tools/prefetch_robolectric_sdk.py --sdk 35` once, then `gradle --no-daemon --init-script tools/ci_jvm_two_forks.init.gradle :app:testDebugUnitTest :app:assembleDebug`. Behind a rate-limiting proxy, add `-Dorg.gradle.internal.repository.max.retries=12 -Dorg.gradle.internal.repository.initial.backoff=3000` and retry on HTTP 429 until the dependency cache is warm. Containers without `/dev/kvm` cannot run the installed/emulator tiers; those remain hosted CI evidence. For the real-daemon tier, `apt-get install transmission-daemon qbittorrent-nox deluged deluge-web rtorrent nginx`, then `SUDO= bash tools/interop/start_local_clients.sh <dir>` and `source tools/interop/local_env.sh <dir>` before the `real-client-interop.yml` test selection (use `curl --noproxy '*'` to probe loopback daemons). A local JVM pass is foundation evidence only.

## Canonical SVG launcher artwork

The authoritative icon drawing is [`docs/design/approved/chunks-app-icon-master.svg`](design/approved/chunks-app-icon-master.svg), the transparent scalable folder-and-chunks illustration with **no baked-in black bezel**. The original owner-supplied [`chunks-app-icon-master.png`](design/approved/chunks-app-icon-master.png) is retained byte-for-byte **only as visual reference** (Git blob `03a8677e9c90f4b455e67683fcc4a2b79517b1ea`). The Android APK no longer ships that 1.2 MB PNG foreground.

Android adaptive-icon resources cannot directly point at `.svg`; they require a platform drawable. The source-controlled `app/src/main/res/drawable/chunks_launcher_artwork.xml` is a **generated native VectorDrawable**, derived from the SVG by `tools/generate_launcher_vector.cjs`. It retains paths, gradients, symbols and transparent edges; raster-only blur/shadow underlays are omitted. Android's `mipmap-anydpi-v26/ic_launcher.xml` uses that vector over a dark launcher background, and the manifest points round and normal icons to `@mipmap/ic_launcher`. The 0.73 scale keeps artwork inside adaptive masks, which the OS applies.

To change icon art, edit **only the SVG**, then run:

```sh
node tools/generate_launcher_vector.cjs
node tools/generate_launcher_vector.cjs --check
gradle --no-daemon :app:verifyChunksLauncherArtwork :app:assembleDebug
```

The dependency-free Node 22 converter runs in `--check` mode in Android build/release/visual CI. Gradle `preBuild` verifies that the SVG's Git blob matches the generated vector provenance, the reference PNG is unchanged, and manifest/adaptive wiring is intact. Ordinary Gradle builds do not require Node unless regenerating the asset. Never add runtime PNG back. A successful build is not physical-device launcher-mask or themed-icon acceptance. Avoid uninstalling installed debug builds solely to change the icon, as that can delete app-owned torrent data.


> **Signed-release workflow supply chain (2026-10-31):** The manual main-only `release-apk.yml` job references immutable reviewed commits for checkout, Java/Node setup, Gradle setup and artifact upload, with offline tests rejecting unreviewed action revisions. This constrains action-tag drift and does not authorize a signing dispatch or demonstrate publisher-key/device acceptance. Signing credentials are supplied only at manual workflow invocation. The general security and verification requirements remain in [CI-POLICY](CI-POLICY.md).

## Downloadable APK in GitHub Releases

A dedicated [Publish Chunks installable Android debug APK](../.github/workflows/publish-debug-apk.yml) workflow builds and JVM-tests the exact checked-out `main` SHA, verifies the Android versionName suffix, produces a paired SHA-256 receipt and publishes both files as assets of an immutable pre-release tag `android-debug-<12-character-source-SHA>`. The workflow is **manual-only on `main`**. Editing its YAML or merging source does not automatically create a public pre-release; use an explicit dispatch after the relevant exact-head tests pass. The release asset URL remains valid until a newer manually requested debug test release replaces it; routine CI APKs are never uploaded.

The GitHub release files are `chunks-debug.apk`, `chunks-preview.apk` (side-by-side install), and `CHUNKS-BUILD-SHA256.txt`. Gradle itself may still produce `app-debug.apk` internally; publication workflows copy and rename the distributable APKs. All uploaded APK filenames must contain `chunks`. They must be kept together when running `sha256sum -c CHUNKS-BUILD-SHA256.txt` or the physical-handset preflight. These are development builds **signed with the Android debug key**, not signed publisher-authentic releases, verified handset compatibility, or ready-for-production APKs. Do not expose server credentials or infer real torrent/seeding acceptance merely because the APK installs.

## Debug APK identity and device evidence

The `Chunks Android foundation` workflow embeds the **exact Git commit checked out by the runner** into the debug APK's Android `versionName` as `0.1.0-dev+<12 hex digits>`. Developer-built APKs without `CHUNKS_SOURCE_SHA` keep `0.1.0-dev`, which intentionally carries no source claim.

Routine `Chunks Android foundation` CI verifies the compiled APK's embedded source version and computes a SHA-256 receipt, but **does not upload an APK**. Build and test results remain in the workflow logs and summaries. Only the manually dispatched `publish-debug-apk.yml` produces downloadable owner-test APKs in GitHub Releases: `chunks-debug.apk`, the separately installable `chunks-preview.apk`, and `CHUNKS-BUILD-SHA256.txt`. Keep the files together and run `sha256sum -c CHUNKS-BUILD-SHA256.txt` before installing.

Each successfully published owner-test release supersedes older `android-debug-<sha12>` prereleases. Manual debug publications are serialized across **all source SHAs**, not merely duplicate requests for one SHA, so a late older build cannot race a newer build's release-retirement step. GitHub concurrency only permits one running and one pending operation per group; an additional dispatch can replace the pending request, so this is a serialized latest-request workflow rather than an archival queue. The workflow retires only older matching debug test releases after the new release is verified present; no source commit, test evidence, signed production release or unrelated tag is deleted. Previously uploaded Actions artifacts continue to expire on their original schedules. The workflow verifies that the APK manifest exposes the expected revision **before** publishing the requested test release. On a handset, Android Settings → Apps → Chunks → App info reports its version. Compare the suffix with the receipt and record the device model, actual Android release/API, artifact workflow run, APK digest, tested remote/engine mode and the sequence of visible outcomes. The suffix identifies the **built checkout**, which for pull requests is GitHub's temporary merge-ref commit; it is not automatically the PR head or the eventual squash-merge commit. For a beta APK corresponding directly to a commit on `main`, manually dispatch the workflow on that commit/ref and verify the receipt.

Debug signing is unsuitable for production distribution. The exact APK receipt proves source/artifact traceability only; installation, SSL connection, actual bytes, foreground-service survival, and usability on a physical phone require separate recorded acceptance.

## Receipt-checked install on a physical Android handset

After downloading `chunks-debug.apk` and its matching `CHUNKS-BUILD-SHA256.txt` from the current explicitly requested GitHub debug prerelease, attach one authorized handset with USB debugging enabled. Run:

```bash
bash tools/test_physical_android_preflight.sh
bash tools/physical_android_preflight.sh /path/to/extracted/chunks-debug.apk
```

The preflight requires `adb`, `sha256sum` and Bash. It verifies that the exact APK bytes match the paired `CHUNKS-BUILD-SHA256.txt` receipt, extracts its 40-hex built-checkout SHA, rejects an emulator or ambiguous device selection, installs the debug APK, checks the installed package's versionName against that SHA and opens MainActivity. Use `ADB_SERIAL=...` to select one attached device when several are authorized; the script does not print the serial. It prints only source commit, APK SHA-256, Android version/API and model, plus clear **not verified** boundaries. The script deliberately does not capture logcat, screenshots, credentials, torrent paths or media.

The device is ready for **manual acceptance**, not yet accepted. Separately record on the physical handset: a protected Seedhost connect/list/refresh/offline-reconnect journey; deliberate tracker-bearing public stopped Add with user-selected parent Place, post-command exact-hash verification, Start/Stop, file priority and session-only Remove; real on-phone download, exact downloaded bytes/seeding, foreground notification and Stop-all; and screen-off, background/quota, network/VPN, process death/reboot and SAF scenarios. Use the controlled fixture scope in [SEEDHOST-REMOTE-TESTING](SEEDHOST-REMOTE-TESTING.md), and keep any credentials or private device screenshot evidence outside public repository artifacts. No connected API35 emulator or this preflight substitutes for device acceptance.

The receipt is **not a publisher signature**. The version suffix identifies the GitHub CI checkout, which may be a synthetic PR merge commit rather than `main`; use a manually dispatched `main` build for a precisely identified beta and preserve its original checksum receipt.

## Recovered second verified source

Merged PR #12 provided read-only synthetic loopback RPC transport tests. [Run 40057876761](https://github.com/gamesbyian/Chunks/actions/runs/40057876761) passed `gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug` on head `5b5b75ed4abaa9f4e97ec4c7e4fa517130e8f681`. A `chunks-debug-prealpha` artifact was produced. These tests do **not** prove real rTorrent auth/proxy interoperability or Android on-device behavior.

See [critical review](CRITICAL-REVIEW-2026-10-24.md) and [quality ledger](QUALITY-LEDGER.md) before extending network or filesystem capabilities.

## New read-only Android dashboard (2026-10-24)

[CI run 40060156362](https://github.com/gamesbyian/Chunks/actions/runs/40060156362) passed `gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug` on PR source `7a7aae0a811542d38b3b523640d05f9d24fccbd7` and published a `chunks-debug-prealpha` Actions artifact. Merge commit: `a1573a4cf7047f40e3221d4222c87650ce2937ae`. This is a debug APK, not a signed release. Connect only to a protected HTTPS rTorrent RPC endpoint; credentials are volatile. The Add destination editor previews locally but never sends an Add command. No Android handset acceptance or live rTorrent interoperability has been recorded.

## Android magnet handoff (2026-10-24)

[CI run 40060539699](https://github.com/gamesbyian/Chunks/actions/runs/40060539699) passed on PR SHA `d586f712da63ba5c56a3d275ec68e29eb8834a7b`. It produced another `chunks-debug-prealpha` artifact. The build handles Android ACTION_VIEW magnet links and ACTION_SEND text/plain into a local, unsent Add draft. No server write or actual destination verification occurs. No physical Android Sharesheet/intent observation has yet been recorded.

## Reproducible real rTorrent smoke route

The manual-only [Disposable rTorrent protocol proof](https://github.com/gamesbyian/Chunks/actions/workflows/disposable-rtorrent-probe.yml) installs a throwaway rTorrent 0.9.8 and nginx SCGI proxy on a GitHub runner, and tests version/probe/empty listing through Chunks' JVM adapter, with loopback access only. First completed positive evidence: [run 40060755245](https://github.com/gamesbyian/Chunks/actions/runs/40060755245), source `cd337cc8560c8c1d90c581be3de6f61176106e1c`. This is neither an app APK build nor a live seedbox acceptance. It uses no user credentials or media. It is retained manual-only to respect the shared runner budget.

## Hosted ruTorrent URL handling

[Run 40062658654](https://github.com/gamesbyian/Chunks/actions/runs/40062658654) passed `:app:testDebugUnitTest` and `:app:assembleDebug` at PR SHA `b7fc42a8b6d8307ee00309fddb256dbbca9a91c4` (merged #20). The connection form now accepts ruTorrent HTML URLs and derives a candidate `/plugins/httprpc/action.php` endpoint. This compile/test result does not confirm the endpoint works for the owner's server. Use the manual-only [Seedhost RPC smoke workflow](https://github.com/gamesbyian/Chunks/actions/workflows/seedhost-readonly-probe.yml) once the relevant Chunks repository secrets are confirmed.

## Current native build evidence

[CI run 40125371644](https://github.com/gamesbyian/Chunks/actions/runs/40125371644) passed `:app:testDebugUnitTest :app:assembleDebug` for the confirmed transfer lifecycle UI (#49), PR SHA `99322233b093cd9b8dd75837e7fb2fc0f5a5094e`. Artifact: `chunks-debug-prealpha`. The two-stage Add screen (#44) and exact-byte binary load (#43) were independently merged after their focused CI. Native emulator screenshot/hierarchy PRs #45/#48 are separate gates: compilation alone is not a captured screenshot or a real-device usability signoff.

## Historical integration baseline (2026-10-24; superseded by current queue)

Current `main` includes device-local editable transfer aliases (#74), lazy-queue alias sort optimizations (#78), read-only ZIP structural inventory (#79/#85), Android platform XML-RPC parser compatibility (#81), storage-warning policy hysteresis (#87) and session mutation confirmation recycling safety (#89). The #89 merge `3e11d502dca11513e7b272676aab49079280e10d` had Android/JVM [40143850496](https://github.com/gamesbyian/Chunks/actions/runs/40143850496) and API35 [40143850653](https://github.com/gamesbyian/Chunks/actions/runs/40143850653) green at source `cdea90ce1e62cd7d82c6013a24a1dc17846e5389`. Native installed-app populated synthetic acceptance [#82](https://github.com/gamesbyian/Chunks/pull/82) **merged** at `6dd07cb36df1df674b2a9a210c8ab6c0b7e22b27`; exact source `5b26357b2c67b54ebb688e1d62107c13bdbc1fa0` passed [Android/JVM 40155244595](https://github.com/gamesbyian/Chunks/actions/runs/40155244595), [API35 40155244582](https://github.com/gamesbyian/Chunks/actions/runs/40155244582) (17/17) and [four-viewport 40155244601](https://github.com/gamesbyian/Chunks/actions/runs/40155244601), with inspected native PNGs; physical phone, full hosted Seedhost adapter inventory, local download/seeding engine, real quota enforcement/extraction and filesystem mutation acceptance are still outstanding. Consult WORK-QUEUE and QUALITY-LEDGER for live gates; historical build examples above are not the present feature inventory.

## Reproduce the Local RAR worker overlay

On Linux, use Gradle 9.3.1 and an UnRAR checkout containing `cacdcb8cbe1813b6151e3f92f2ccec7afe4d6a41` and Android NDK `27.3.13750724`. The build helper archives the pinned source, applies the verified descriptor patch and publishes both ABI binaries and the pinned notice into a new overlay. The same link step is used by installed archive qualification.

```sh
bash tools/build_rar_worker_overlay.sh build "$ANDROID_HOME/ndk/27.3.13750724" "$UNRAR_CHECKOUT" "$NEW_OVERLAY"
gradle :app:assembleDebug -PchunksArchiveWorkerOverlay="$NEW_OVERLAY"
```

For unsigned regular-release qualification, use `:app:assembleRelease` with `-Pchunks.archiveReleaseQualification=true` and `-Pchunks.releaseShrink=true`, then run `python3 tools/verify_native_dependency_notices.py --require-rar-worker` against the APK. Publisher-signed upgrades and physical ABI execution are separate release gates.

## Persistent-signature owner APK updates

**Use [Build signed Chunks release APK (manual)](../.github/workflows/release-apk.yml) for all future owner-installed Chunks updates.** This is a new, opt-in channel distinct from the historical `publish-debug-apk.yml` test channel. Debug / Preview builds are not suitable for updating this signed install. The package remains `io.github.gamesbyian.chunks`. The workflow automatically assigns `versionCode = github.run_number` (monotonically increasing *for this workflow*) and `versionName = 0.1.0-alpha.<run_number>`. It verifies the packaged manifest, signing scheme, immutable signing certificate, and exact source commit before publishing a new GitHub prerelease `android-update-v<versionCode>` containing `chunks.apk` and `CHUNKS-RELEASE-SHA256.txt`. It never replaces or deletes an older signed update release.

### One-time key provisioning

On a trusted machine with `keytool`, generate a **private permanent keystore**, ideally using a strong unique password:

```sh
keytool -genkeypair -keystore chunks-owner-release.jks -alias chunks -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Chunks Owner"
keytool -list -v -keystore chunks-owner-release.jks -alias chunks
```

Save the keystore and its passwords **offline** in protected backup storage. Losing them means future APKs cannot update this signing identity; the repo cannot recover the signing key. Never commit or post keystore bytes, passwords or credentials in issues, pull requests, chat transcripts or CI logs.

In **GitHub → gamesbyian/Chunks → Settings → Secrets and variables → Actions**, create these repository *secrets*:

| Secret | Contents |
| --- | --- |
| `CHUNKS_RELEASE_KEYSTORE_BASE64` | Base64-encoded bytes of the permanent `.jks` (e.g. `base64 -w0 chunks-owner-release.jks` on Linux) |
| `CHUNKS_RELEASE_STORE_PASSWORD` | Keystore password |
| `CHUNKS_RELEASE_KEY_ALIAS` | `chunks` |
| `CHUNKS_RELEASE_KEY_PASSWORD` | Private-key password |

Also create the **repository variable** `CHUNKS_SIGNING_CERT_SHA256` containing the public **SHA256 certificate fingerprint** from `keytool -list -v`, with colon-separated hexadecimal pairs (e.g. `AA:BB:…`; exactly 32 bytes). This public fingerprint is the signing-identity pin. On *every* future build, the workflow checks that the signed APK matches it. Missing secrets, missing certificate pin, failed JVM tests, a signature mismatch or an invalid manifest prevent publication.

The GitHub app connector cannot provision these repository secrets. The owner must do this one time via GitHub Settings from a trusted device. Do not generate a new signing key on a GitHub runner for each build.

### First installation and subsequent updates

1. Finish provisioning and manually dispatch the signed release workflow on `main`. Confirm all steps pass and download `chunks.apk` with its checksum file from the newest `android-update-v…` GitHub prerelease.
2. For **this one transition only**, uninstall the old *debug-signed* ordinary Chunks (after safely handling any local app-owned torrent data). Then install this **signed** `chunks.apk` and configure rTorrent/TMDB again. Installing over a debug-signed app usually fails on certificate mismatch; **do not attempt to force it**.
3. On subsequent builds, dispatch the **same** workflow, download the new `chunks.apk` and open/install it over the running Chunks **without uninstalling**. Android keeps the app's sandboxed data and stored settings when package identity, certificate and version progression are compatible. Test that both remote connection and TMDB credentials survived before declaring the update path accepted.

The signing contract protects upgrades but cannot guarantee against a future app bug that deletes or fails to migrate stored credentials. Changes to persistence must be covered by old-populated-data migration tests. The app is pre-alpha; security/physical Android device acceptance remain separate release gates.

**Version caveat:** GitHub's `run_number` increases for each invocation of this workflow. Never manually ship APKs under this same signing identity using larger versionCodes than those assigned by this channel. If you do, later lower-numbered updates will be rejected until the version sequence is advanced deliberately.


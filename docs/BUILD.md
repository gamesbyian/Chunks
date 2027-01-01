# Building and qualifying Chunks Android

**Build instruction (when installed/build qualification is applicable):** [Accelerated development](ACCELERATED-DEVELOPMENT.md) governs risk-proportionate ordinary PR checks; full installed qualification is not mandatory per ordinary PR. Work from an exact immutable source commit/Git tree. Use the project's pinned Android/Gradle toolchain, existing CI workflows and documented security policy. Build the debug APK, install and test those exact bytes, independently rehash the tested file and record source SHA/tree, APK SHA-256, run IDs, actually executed tests, real peer/piece evidence and limitations in the owning PR/issue; [QUALITY-LEDGER](QUALITY-LEDGER.md) indexes archived receipts. A previous APK is historical, never assumed current. Do not publish/sign a release without explicit publisher credential and required acceptance.

**Implementation gates:** Use [WORK-QUEUE](WORK-QUEUE.md) and [CI-POLICY](CI-POLICY.md) for current tests. The [physical handset runbook](PHYSICAL-HANDSET-ACCEPTANCE.md) is mandatory for claims about owner hardware; emulator proof alone does not suffice. Historical build records and artifact names are archived in [BUILD-HISTORY-2026-11-09.md](BUILD-HISTORY-2026-11-09.md).

## Local JVM toolchain for agent containers

Match `android-check.yml` before spending hosted minutes: **JDK 17** (JDK 21 fails Security-Manager-based tests), **Gradle 9.3.1**, SDK `platforms;android-37.0` + `build-tools;36.0.0` via `sdkmanager --channel=3`, `sdk.dir` in the ignored `local.properties`, and a **UTF-8 locale** (`LC_ALL=C.UTF-8`; otherwise Unicode-path tests fail with `InvalidPathException`). If the SDK is installed as `platforms/android-37.0` and `platforms/android-37` is absent, create the `android-37` alias exactly as `android-check.yml` does. Prefetch both JVM runtime tiers with `python3 tools/prefetch_robolectric_sdk.py --sdk 29` and `python3 tools/prefetch_robolectric_sdk.py --sdk 35`, then `gradle --no-daemon --init-script tools/ci_jvm_two_forks.init.gradle :app:testDebugUnitTest :app:assembleDebug`. Behind a rate-limiting proxy, add `-Dorg.gradle.internal.repository.max.retries=12 -Dorg.gradle.internal.repository.initial.backoff=3000` to bound dependency-download retries. If HTTP 429 persists, preserve the dependency failure and diagnose it before another run; it is not a test result. Containers without `/dev/kvm` cannot run the installed/emulator tiers; those remain hosted CI evidence. For the real-daemon tier, `apt-get install transmission-daemon qbittorrent-nox deluged deluge-web rtorrent nginx`, then `SUDO= bash tools/interop/start_local_clients.sh <dir>` and `source tools/interop/local_env.sh <dir>` before the `real-client-interop.yml` test selection (use `curl --noproxy '*'` to probe loopback daemons). `tools/interop/start_recovery_sftp.sh <dir>` (disposable machine only, as root) starts the OpenSSH and Transmission pair for `RecoverySftpSetupInteropTest`. Run interop tests with `--no-configuration-cache --rerun`: a cached configuration keeps the old environment and the tests then skip. A local JVM pass is foundation evidence only.

## Pinned native engine

The app does not use the upstream `libtorrent4j-android-*` or `-linux` native jars. Android builds fetch only the two pinned Android libraries, and the JVM test jar fetches only the Linux library. `:app:fetchPinnedLibtorrent4jNative` prepares all three for manual use. Each library is read from the release named by `release_tag` in [the native lock](../app/native/libtorrent4j-native.properties) and streamed to a private staging file, then placed in the build output only if its SHA-256 matches the pin. The Android libraries become each variant’s `jniLibs`. The Linux library goes in the JVM-test `libtorrent4j-linux-pinned.jar`. For offline builds, pass `-Pchunks.pinnedNativeDir=<dir>` containing the needed asset files, which are verified in the same way. To change the engine, run `libtorrent4j-security-rebuild.yml`, reproduce it independently, then update the pins and publish a new tag. Never replace an existing release. [#2660](https://github.com/gamesbyian/Chunks/issues/2660)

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


> **Signed-release workflow supply chain (2026-10-31):** The trusted-main `release-apk.yml` job references immutable reviewed commits for checkout, Java/Node setup, Gradle setup and artifact upload, with offline tests rejecting unreviewed action revisions. This constrains action-tag drift and does not authorize a signing dispatch or demonstrate publisher-key/device acceptance. The trusted-main signing job reads the pre-provisioned repository signing secrets and public certificate pin; it accepts no signing credentials as dispatch inputs. The general security and verification requirements remain in [CI-POLICY](CI-POLICY.md).

## Downloadable APK in GitHub Releases

A dedicated [Publish Chunks installable Android debug APK](../.github/workflows/publish-debug-apk.yml) workflow builds and JVM-tests the exact checked-out `main` SHA, verifies the Android versionName suffix, produces a paired SHA-256 receipt and publishes both files as assets of an immutable pre-release tag `android-debug-<12-character-source-SHA>`. The workflow is **manual-only on `main`**. Editing its YAML or merging source does not automatically create a public pre-release; use an explicit dispatch after the relevant exact-head tests pass. The release asset URL remains valid until a newer manually requested debug test release replaces it; routine CI APKs are never uploaded.

The GitHub release files are `chunks-debug.apk`, `chunks-preview.apk` (side-by-side install), and `CHUNKS-BUILD-SHA256.txt`. Gradle itself may still produce `app-debug.apk` internally; publication workflows copy and rename the distributable APKs. All uploaded APK filenames must contain `chunks`. They must be kept together when running `sha256sum -c CHUNKS-BUILD-SHA256.txt` or the physical-handset preflight. These are development builds **signed with the Android debug key**, not signed publisher-authentic releases, verified handset compatibility, or ready-for-production APKs. Do not expose server credentials or infer real torrent/seeding acceptance merely because the APK installs.

## Debug APK identity and device evidence

The `Chunks Android foundation` workflow embeds the **exact Git commit checked out by the runner** into the debug APK's Android `versionName` as `0.1.0-dev+<12 hex digits>`. Developer-built APKs without `CHUNKS_SOURCE_SHA` keep `0.1.0-dev`, which intentionally carries no source claim.

Routine `Chunks Android foundation` CI verifies the compiled APK's embedded source version and computes a SHA-256 receipt, but **does not upload an APK**. Build and test results remain in the workflow logs and summaries. The manually dispatched `publish-debug-apk.yml` produces the debug-channel owner-test APKs in GitHub Releases: `chunks-debug.apk`, the separately installable `chunks-preview.apk`, and `CHUNKS-BUILD-SHA256.txt`. Keep the files together and run `sha256sum -c CHUNKS-BUILD-SHA256.txt` before installing.

Each successfully published owner-test release supersedes older `android-debug-<sha12>` prereleases. Manual debug publications are serialized across **all source SHAs**, not merely duplicate requests for one SHA, so a late older build cannot race a newer build's release-retirement step. GitHub concurrency only permits one running and one pending operation per group; an additional dispatch can replace the pending request, so this is a serialized latest-request workflow rather than an archival queue. The workflow retires only older matching debug test releases after the new release is verified present; no source commit, test evidence, signed production release or unrelated tag is deleted. Previously uploaded Actions artifacts continue to expire on their original schedules. The workflow verifies that the APK manifest exposes the expected revision **before** publishing the requested test release. On a handset, Android Settings → Apps → Chunks → App info reports its version. Compare the suffix with the receipt and record the device model, actual Android release/API, artifact workflow run, APK digest, tested remote/engine mode and the sequence of visible outcomes. The suffix identifies the **built checkout**, which for pull requests is GitHub's temporary merge-ref commit; it is not automatically the PR head or the eventual squash-merge commit. For a beta APK from `main`, dispatch the workflow on the `main` branch and verify the exact checkout recorded in its receipt; the job rejects other refs and has no arbitrary source-commit input.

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

## Historical build evidence

<a id="magnet-qualified-preview-identity"></a>

The former magnet-preview identity section is preserved in [the dated build history](BUILD-HISTORY-2026-11-09.md#magnet-qualified-preview-identity); it identifies historical bytes only.

Early compile, synthetic RPC and installed UI checkpoints are preserved in [BUILD-HISTORY-2026-11-09.md](BUILD-HISTORY-2026-11-09.md#recovered-second-verified-source). Their source commits, artifact names and acceptance gaps describe those runs only. Use the live queue and exact candidate receipts for current qualification.

## Reproduce the Local RAR worker overlay

The main-only debug, preview and signed release distribution workflows prepare the worker before Gradle and require both ABI libraries, the pinned notice and APK alignment before publication. Use `-Pchunks.archiveDistribution=true` alongside the overlay property for distribution builds. Do not pass a test JNI directory. Ordinary development builds without the overlay continue to report the worker as unavailable. The packaging checks do not establish ARM64 execution, password support or signed upgrade acceptance.

On Linux, use Gradle 9.3.1 and an UnRAR checkout containing `cacdcb8cbe1813b6151e3f92f2ccec7afe4d6a41` and Android NDK `27.3.13750724`. The build helper archives the pinned source, applies the verified descriptor patch and publishes both ABI binaries and the pinned notice into a new overlay. The same link step is used by installed archive qualification.

```sh
bash tools/build_rar_worker_overlay.sh build "$ANDROID_HOME/ndk/27.3.13750724" "$UNRAR_CHECKOUT" "$NEW_OVERLAY"
gradle :app:assembleDebug -PchunksArchiveWorkerOverlay="$NEW_OVERLAY"
```

For unsigned regular-release qualification, use `:app:assembleRelease` with `-Pchunks.archiveReleaseQualification=true` and `-Pchunks.releaseShrink=true`, then run `python3 tools/verify_native_dependency_notices.py --require-rar-worker` against the APK. Publisher-signed upgrades and physical ABI execution are separate release gates.

## Persistent-signature owner APK updates

**Use [Build signed Chunks release APK (manual)](../.github/workflows/release-apk.yml) for all future owner-installed Chunks updates.** This is a new, opt-in channel distinct from the historical `publish-debug-apk.yml` test channel. Debug / Preview builds are not suitable for updating this signed install. The package remains `io.github.gamesbyian.chunks`. The workflow automatically assigns `versionCode = github.run_number` (monotonically increasing *for this workflow*) and `versionName = 0.1.0-alpha.<run_number>`. It verifies the packaged manifest, signing scheme, immutable signing certificate, and exact source commit before uploading `chunks.apk` and `CHUNKS-RELEASE-SHA256.txt` as a 30-day Actions artifact. Only a manual dispatch with `publish_prerelease=true` also publishes a new GitHub prerelease `android-update-v<versionCode>`; it never replaces or deletes an older signed update release.

**Owner-authorized PR-based artifact request:** For an explicitly requested owner APK, update [OWNER-APK-REQUEST.md](OWNER-APK-REQUEST.md) with a unique request entry and merge the small PR into `main` using the repository owner's account. Only the exact marker path on a `main` push can select this route; the job also requires the owner actor and an actual marker change in the resulting commit before accessing signing secrets. No PR job signs, and the request file is never executed. The push route always skips public release publication and publication-only JVM tests. Keep using the same workflow filename, run-number sequence, existing secrets and public certificate pin. Ordinary source merges and workflow edits do not request a signing build. The merged source commit/tree and the request event are recorded in the receipt.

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

1. Finish provisioning and manually dispatch the signed release workflow on `main`. Confirm all steps pass and download `chunks.apk` with its checksum file from the successful Actions artifact (or the manually requested `android-update-v…` prerelease).
2. For **this one transition only**, uninstall the old *debug-signed* ordinary Chunks (after safely handling any local app-owned torrent data). Then install this **signed** `chunks.apk` and configure rTorrent/TMDB again. Installing over a debug-signed app usually fails on certificate mismatch; **do not attempt to force it**.
3. On subsequent builds, dispatch the **same** workflow or merge an explicit owner request, download the new `chunks.apk` and open/install it over the running Chunks **without uninstalling**. Android keeps the app's sandboxed data and stored settings when package identity, certificate and version progression are compatible. Test that both remote connection and TMDB credentials survived before declaring the update path accepted.

The signing contract protects upgrades but cannot guarantee against a future app bug that deletes or fails to migrate stored credentials. Changes to persistence must be covered by old-populated-data migration tests. The app is pre-alpha; security/physical Android device acceptance remain separate release gates.

**Version caveat:** GitHub's `run_number` increases for each invocation of this workflow. Never manually ship APKs under this same signing identity using larger versionCodes than those assigned by this channel. If you do, later lower-numbered updates will be rejected until the version sequence is advanced deliberately.


## Owner APK delivery boundary

When offering a verified APK to the owner, qualify two independent public magnets and verify source/artifact digest and installed-byte identity. Public APK names contain `chunks` and have a SHA-256 receipt. Physical, protected and signed tiers remain distinct; never ask the owner to install an APK for diagnosis. This applies to actual APK delivery, not ordinary feature integration.

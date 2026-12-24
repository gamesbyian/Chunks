import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "io.github.gamesbyian.chunks"
    compileSdk = 37
    defaultConfig {
        // GitHub CI debug signing keys need not match between builds.
        // CHUNKS_SIDE_BY_SIDE=1 produces a separately installable preview app:
        // never require uninstalling a previous Chunks with app-owned torrents.
        val sideBySide = providers.environmentVariable("CHUNKS_SIDE_BY_SIDE").orNull == "1"
        val previewSuffix = providers.environmentVariable("CHUNKS_PREVIEW_SUFFIX").orNull ?: "preview"
        require(previewSuffix.matches(Regex("[a-z][a-z0-9_]{1,60}"))) { "Invalid preview application identity" }
        applicationId = if (sideBySide) "io.github.gamesbyian.chunks.$previewSuffix"
                        else "io.github.gamesbyian.chunks"
        // System-owned app identity (launcher, Settings and notification attribution) stays short.
        // Debug/QA side-by-side installs retain distinct labels to avoid testing the wrong APK.
        resValue("string", "chunks_app_name", if (!sideBySide) "Chunks"
            else if (previewSuffix.startsWith("magnet")) "Chunks Magnet Preview" else "Chunks Preview")
        // Full descriptive product/Play listing title is deliberately NOT the Android app label.
        // Store metadata is independently configured in Play Console; this resource is the
        // source-controlled branding contract for About/release metadata consumers.
        resValue("string", "chunks_product_name", "Chunks Torrent Client & Remote")
        minSdk = 29
        targetSdk = 37
        // Release builds supply a monotonically increasing code; dev stays 1.
        versionCode = providers.environmentVariable("CHUNKS_VERSION_CODE").orNull
            ?.toIntOrNull()?.takeIf { it in 1..2_100_000_000 } ?: 1
        // CI provides the actual checked-out commit, including the synthetic PR merge
        // commit when applicable. Local builds without this environment variable
        // retain the plain development version and must not invent provenance.
        val builtCommit = providers.environmentVariable("CHUNKS_SOURCE_SHA").orNull
            ?.trim()?.takeIf { it.matches(Regex("[0-9a-fA-F]{40}")) }?.take(12)
        // A release workflow may supply a plain semantic version instead.
        val releaseName = providers.environmentVariable("CHUNKS_VERSION_NAME").orNull
            ?.trim()?.takeIf { it.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(-[0-9A-Za-z.]+)?")) }
        versionName = releaseName ?: ("0.1.0-dev" + (builtCommit?.let { "+$it" } ?: ""))
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // Release signing is opt-in and secret-driven: all four values must come
    // from the environment (CI secrets), never from the repository. Without
    // them assembleRelease yields only an *unsigned* APK, which the release
    // workflow refuses to publish.
    val releaseKeystore = providers.environmentVariable("CHUNKS_RELEASE_KEYSTORE").orNull
    val releaseStorePassword = providers.environmentVariable("CHUNKS_RELEASE_STORE_PASSWORD").orNull
    val releaseKeyAlias = providers.environmentVariable("CHUNKS_RELEASE_KEY_ALIAS").orNull
    val releaseKeyPassword = providers.environmentVariable("CHUNKS_RELEASE_KEY_PASSWORD").orNull
    val releaseSigningAvailable = listOf(releaseKeystore, releaseStorePassword,
        releaseKeyAlias, releaseKeyPassword).all { !it.isNullOrEmpty() }
    signingConfigs {
        if (releaseSigningAvailable) create("release") {
            storeFile = file(releaseKeystore!!)
            // Owner-update keystore is PKCS#12, produced on the trusted owner machine.
            storeType = "pkcs12"
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildTypes {
        getByName("release") {
            // Not shrunk by default until the assembled release candidate has passed the
            // release-shrink smoke: libtorrent4j is JNI and R8 mistakes only show up at runtime.
            // -Pchunks.releaseShrink=true builds the REAL release variant with its own R8
            // configuration (obfuscation on, no QA keep rules) so that exact artifact can be
            // measured and smoke-tested; qaMinified does not validate this shrink.
            val releaseShrink = providers.gradleProperty("chunks.releaseShrink").orNull == "true"
            isMinifyEnabled = releaseShrink
            isShrinkResources = releaseShrink
            isDebuggable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseSigningAvailable) signingConfig = signingConfigs.getByName("release")
        }
        // Debug-signed copy of the intended release shrinking, so instrumented
        // tests can run against R8 output. Never published.
        create("qaMinified") {
            initWith(getByName("debug"))
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro",
                "proguard-qa-rules.pro")
            testProguardFiles("proguard-test-rules.pro")
            matchingFallbacks += "debug"
        }
    }
    // qaMinified reuses the debug-only test fixtures (documents provider) so
    // the same instrumented suite can run against the shrunk build.
    sourceSets.getByName("qaMinified") {
        kotlin.srcDir("src/debug/java")
        manifest.srcFile("src/debug/AndroidManifest.xml")
    }
    // Test helpers shared by Robolectric JVM tests and installed instrumentation
    // (e.g. LazyComposeActions), so the same interaction contract is tested once on the JVM.
    val distributionWorker = providers.gradleProperty("chunks.archiveDistribution").orNull == "true"
    val workerOverlay = providers.gradleProperty("chunksArchiveWorkerOverlay").orNull
    require(!distributionWorker || !workerOverlay.isNullOrBlank()) {
        "Distribution builds require a prepared archive worker"
    }
    workerOverlay?.let { overlay ->
        val qualifyUnsigned = providers.gradleProperty("chunks.archiveReleaseQualification").orNull == "true"
        require(!qualifyUnsigned || !releaseSigningAvailable) {
            "Archive release qualification requires an unsigned release build"
        }
        require(!distributionWorker || providers.gradleProperty("chunksArchiveTestJni").orNull == null) {
            "Distribution builds cannot include archive test probes"
        }
        val variants = if (qualifyUnsigned || distributionWorker) listOf("debug", "qaMinified", "release")
            else listOf("debug", "qaMinified")
        for (variant in variants) {
            sourceSets.getByName(variant) {
                jniLibs.srcDir(file(overlay).resolve("lib"))
                assets.srcDir(file(overlay).resolve("assets"))
            }
        }
    }
    sourceSets.getByName("test") { kotlin.srcDir("src/sharedTest/java") }
    sourceSets.getByName("androidTest") {
        kotlin.srcDir("src/sharedTest/java")
        assets.srcDir("src/test/resources/media-fixtures/embedded")
        providers.gradleProperty("chunksArchiveTestJni").orNull?.let { jniLibs.srcDir(it) }
    }
    // Instrumented tests normally target debug; the minified smoke workflow
    // passes -Pchunks.testBuildType=qaMinified.
    testBuildType = providers.gradleProperty("chunks.testBuildType").getOrElse("debug")
    packaging.resources.merges += setOf("META-INF/LICENSE.txt", "META-INF/NOTICE.txt")
    buildFeatures { compose = true; resValues = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
/**
 * Dependency assurance #2660 (O123): download the native libtorrent4j libraries named in
 * app/native/libtorrent4j-native.properties from this repository's pinned release and
 * refuse any byte whose SHA-256 differs from the pin. `-Pchunks.pinnedNativeDir=<dir>`
 * reads the same three assets from a local directory instead; they are verified identically.
 */
abstract class FetchPinnedLibtorrent4jNative : DefaultTask() {
    @get:InputFile abstract val lock: RegularFileProperty
    @get:Optional @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val localAssets: DirectoryProperty
    @get:OutputDirectory abstract val jniLibs: DirectoryProperty
    @get:OutputDirectory abstract val desktop: DirectoryProperty

    @TaskAction fun fetch() {
        val pins = lock.get().asFile.readLines().filter { '=' in it && !it.startsWith("#") }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        val tag = requireNotNull(pins["release_tag"]?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) }) { "release_tag" }
        val assets = listOf(
            Triple("libtorrent4j-android-arm64.so", "android_arm64_v8a_sha256", jniLibs.get().dir("arm64-v8a")),
            Triple("libtorrent4j-android-x86_64.so", "android_x86_64_sha256", jniLibs.get().dir("x86_64")),
            Triple("libtorrent4j-linux-x86_64.so", "linux_x86_64_sha256", desktop.get().dir("lib/x86_64")))
        for ((asset, key, target) in assets) {
            val pinned = requireNotNull(pins[key]?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }) { "missing pin $key" }
            val bytes = localAssets.orNull?.file(asset)?.asFile?.readBytes() ?: download(
                "https://github.com/gamesbyian/Chunks/releases/download/$tag/$asset")
            val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            if (actual != pinned) throw GradleException("$asset sha256 $actual does not match pinned $pinned; refusing it")
            val out = target.file("libtorrent4j.so").asFile
            out.parentFile.mkdirs()
            val partial = File(out.parentFile, "libtorrent4j.so.partial")
            partial.writeBytes(bytes)
            if (!partial.renameTo(out)) { out.delete(); check(partial.renameTo(out)) { "cannot place $out" } }
        }
    }

    /** Transient network failures (timeouts, resets, 5xx, 429) are retried; the SHA-256 pin decides acceptance. */
    private fun download(url: String): ByteArray {
        var attempt = 0
        while (true) {
            try { return downloadOnce(url) } catch (failure: Exception) {
                val transient = failure is java.io.IOException ||
                    (failure is RetryableDownload)
                if (!transient || ++attempt >= 4) throw failure
                logger.warn("$url attempt $attempt failed (${failure.javaClass.simpleName}); retrying")
                Thread.sleep(15_000L * attempt)
            }
        }
    }

    private class RetryableDownload(message: String) : GradleException(message)

    private fun downloadOnce(url: String): ByteArray {
        val limit = 64 * 1024 * 1024
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        connection.instanceFollowRedirects = true
        try {
            val code = connection.responseCode
            if (code == 429 || code in 500..599) throw RetryableDownload("$url returned HTTP $code")
            if (code != 200) throw GradleException("$url returned HTTP $code")
            connection.inputStream.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buffer.write(chunk, 0, n)
                    if (buffer.size() > limit) throw GradleException("$url exceeds $limit bytes")
                }
                return buffer.toByteArray()
            }
        } finally { connection.disconnect() }
    }
}

val fetchPinnedLibtorrent4jNative = tasks.register<FetchPinnedLibtorrent4jNative>("fetchPinnedLibtorrent4jNative") {
    lock.set(layout.projectDirectory.file("native/libtorrent4j-native.properties"))
    val projectRoot = rootProject.layout.projectDirectory
    localAssets.set(providers.gradleProperty("chunks.pinnedNativeDir").map(projectRoot::dir))
    jniLibs.set(layout.buildDirectory.dir("pinned-native/jniLibs"))
    desktop.set(layout.buildDirectory.dir("pinned-native/desktop"))
}
// The JVM tests select this jar by the "libtorrent4j-linux" name (DesktopLibtorrent).
val pinnedLibtorrent4jLinuxJar = tasks.register<Jar>("pinnedLibtorrent4jLinuxJar") {
    from(fetchPinnedLibtorrent4jNative.flatMap { it.desktop })
    archiveFileName.set("libtorrent4j-linux-pinned.jar")
    destinationDirectory.set(layout.buildDirectory.dir("pinned-native/jar"))
}
androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(fetchPinnedLibtorrent4jNative,
            FetchPinnedLibtorrent4jNative::jniLibs)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.hierynomus:sshj:0.50.0")
    implementation("com.google.re2j:re2j:1.8")
    // Bounded public torrent HTTPS only: pin validated DNS and guard the actual TCP endpoint.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.google.zxing:core:3.5.4")
    // Isolated 7z verification uses the exact decoder and supporting inputs qualified together.
    implementation("org.apache.commons:commons-compress:1.28.0") { isTransitive = false }
    implementation("commons-io:commons-io:2.20.0")
    implementation("org.apache.commons:commons-lang3:3.18.0")
    implementation("org.tukaani:xz:1.10")
    // Password-protected ZIP members (ZipCrypto and WinZip AES); Apache-2.0, no dependencies.
    implementation("net.lingala.zip4j:zip4j:2.11.6")
    // Local engine: Arvid Norberg libtorrent via libtorrent4j (not rTorrent's libTorrent).
    // Java API from Maven; the native libraries are the pinned Chunks rebuild (OpenSSL 3.5.10),
    // fetched and digest-verified by fetchPinnedLibtorrent4jNative, never the upstream
    // libtorrent4j-android-*/-linux jars (#2660). The upstream jars carry only libtorrent4j.so.
    val libtorrent4j = "2.1.0-39"
    implementation("org.libtorrent4j:libtorrent4j:$libtorrent4j")
    testImplementation(files(pinnedLibtorrent4jLinuxJar))
    testImplementation("junit:junit:4.13.2")
    // Real org.json for plain-JVM (non-Robolectric) tests that drive the real
    // libtorrent engine together with the JSON remote-client adapters.
    testImplementation("org.json:json:20240303")
    // JVM screenshots of real Compose UI (Robolectric native graphics) for
    // visual review against docs/design/reference-images; never a device claim.
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.77.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.77.0")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    // Android 10's system storage-permission dialog is outside the app's UI.
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    add("qaMinifiedImplementation", "androidx.compose.ui:ui-test-manifest")
}
tasks.withType<Test>().configureEach {
    // libtorrent4j's native library installs its own signal handlers. The JVM relies on
    // SIGSEGV for stack guards and implicit null checks, so without signal chaining a
    // later ordinary test (e.g. deep XML parsing) kills the test JVM with exit 139.
    val signalChaining = File(System.getProperty("java.home"), "lib/libjsig.so")
    // Each Robolectric sandbox loads its own copy of that library, and its built-in C++ runtime
    // exports process-wide symbols. Under a JDK that brings no shared libstdc++ (Temurin), the
    // second copy cannot format numbers and sends trackers a truncated request. One shared
    // runtime, loaded first, serves every copy. Android's build exports no such symbols.
    if (System.getProperty("os.name") == "Linux") environment("LD_PRELOAD",
        listOfNotNull(signalChaining.absolutePath.takeIf { signalChaining.isFile }, "libstdc++.so.6").joinToString(":"))
    // JVM screenshots (visual review only) are written under app/build/chunks-visual.
    systemProperty("roborazzi.test.record", "true")
}

/**
 * Prevent silent source drift: SVG is canonical, the runtime Android
 * VectorDrawable is a reproducible rendering, and the old PNG is reference-only.
 * This check requires no Node installation for ordinary Gradle builds;
 * CI additionally runs the deterministic generator's --check mode.
 */
abstract class VerifyChunksLauncherArtwork : DefaultTask() {
    @get:InputFile abstract val artwork: RegularFileProperty
    @get:InputFile abstract val sourceSvg: RegularFileProperty
    @get:InputFile abstract val referencePng: RegularFileProperty
    @get:InputFile abstract val adaptiveXml: RegularFileProperty
    @get:InputFile abstract val manifest: RegularFileProperty
    @get:Input abstract val referencePngBlob: Property<String>

    @TaskAction
    fun verify() {
        fun gitBlob(bytes: ByteArray): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
            sha1.update(("blob ${bytes.size}" + 0.toChar()).toByteArray(Charsets.UTF_8))
            sha1.update(bytes)
            return sha1.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
        val svg = sourceSvg.get().asFile.readBytes()
        check(svg.size in 1_000..100_000 && String(svg, Charsets.UTF_8).contains("<svg ")) {
            "Canonical Chunks SVG source is missing or invalid"
        }
        val reference = referencePng.get().asFile.readBytes()
        check(gitBlob(reference) == referencePngBlob.get()) {
            "Historical owner-supplied PNG reference was modified"
        }
        val vector = artwork.get().asFile.readText()
        check(vector.contains("<vector ") &&
            vector.contains("SOURCE_SVG_GIT_BLOB=${gitBlob(svg)}") &&
            vector.contains("<gradient ") && vector.contains("<clip-path ")) {
            "Android vector is stale or malformed; run node tools/generate_launcher_vector.cjs"
        }
        val icon = adaptiveXml.get().asFile.readText()
        check(icon.contains("@drawable/chunks_launcher_artwork") &&
            !icon.contains("@drawable/ic_chunks_foreground") &&
            !icon.contains("@drawable/ic_chunks_monochrome")) {
            "Adaptive launcher foreground must consume the SVG-derived native vector"
        }
        val app = manifest.get().asFile.readText()
        val quote = 34.toChar().toString()
        check(app.contains("android:icon=" + quote + "@mipmap/ic_launcher" + quote) &&
            app.contains("android:roundIcon=" + quote + "@mipmap/ic_launcher" + quote)) {
            "Application and round icons must both use ic_launcher"
        }
    }
}

val verifyChunksLauncherArtwork by tasks.registering(VerifyChunksLauncherArtwork::class) {
    group = "verification"
    description = "Verify SVG-derived native vector and preserved reference PNG"
    artwork.set(layout.projectDirectory.file("src/main/res/drawable/chunks_launcher_artwork.xml"))
    sourceSvg.set(layout.projectDirectory.file("../docs/design/approved/chunks-app-icon-master.svg"))
    referencePng.set(layout.projectDirectory.file("../docs/design/approved/chunks-app-icon-master.png"))
    adaptiveXml.set(layout.projectDirectory.file("src/main/res/mipmap-anydpi-v26/ic_launcher.xml"))
    manifest.set(layout.projectDirectory.file("src/main/AndroidManifest.xml"))
    referencePngBlob.set("03a8677e9c90f4b455e67683fcc4a2b79517b1ea")
}
tasks.named("preBuild").configure { dependsOn(verifyChunksLauncherArtwork) }


/** Real CFF source-of-truth font may be copied into Android resources, never silently forked. */
val verifyChunksWordmarkFont by tasks.registering {
    group = "verification"
    description = "Verify packaged Chunks display OTF and OFL license are byte-identical to repo masters"
    val sourceFont = rootProject.file("assets/fonts/experimental/consolidated/ChunksReferencePanel-ExtraBold-Consolidated.otf")
    val packagedFont = project.file("src/main/res/font/chunks_extrabold.otf")
    val sourceLicense = rootProject.file("assets/fonts/source/OFL.txt")
    val packagedLicense = project.file("src/main/assets/licenses/Baloo2-OFL.txt")
    inputs.files(sourceFont, packagedFont, sourceLicense, packagedLicense)
    doLast {
        check(sourceFont.readBytes().contentEquals(packagedFont.readBytes())) {
            "Android approved ExtraBold is stale: packaged OTF must match reference-panel consolidated source"
        }
        check(sourceLicense.readBytes().contentEquals(packagedLicense.readBytes())) {
            "Bundled modified-font OFL license must remain byte-identical to its source"
        }
    }
}
tasks.named("preBuild").configure { dependsOn(verifyChunksWordmarkFont) }

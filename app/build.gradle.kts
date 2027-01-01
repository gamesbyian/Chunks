import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.InputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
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
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Tests use non-ASCII file names, which the JVM can only create under a UTF-8 locale.
        unitTests.all { it.environment("LC_ALL", "C.UTF-8") }
    }
    // Run weekly, not per change. An error that the baseline does not list fails it; warnings are in the report.
    lint {
        baseline = file("lint-baseline.xml")
        ignoreTestSources = true
        checkReleaseBuilds = false
        // A matter of style, and two that the weekly dependency listing already answers.
        disable += setOf("UseKtx", "GradleDependency", "NewerVersionAvailable")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
data class PinnedNativeAsset(val name: String, val digestKey: String, val outputDirectory: String)

enum class PinnedNativeTarget(val assets: List<PinnedNativeAsset>) {
    ANDROID(listOf(
        PinnedNativeAsset("libtorrent4j-android-arm64.so", "android_arm64_v8a_sha256", "arm64-v8a"),
        PinnedNativeAsset("libtorrent4j-android-x86_64.so", "android_x86_64_sha256", "x86_64")
    )),
    LINUX(listOf(PinnedNativeAsset("libtorrent4j-linux-x86_64.so", "linux_x86_64_sha256", "lib/x86_64")))
}

/** Stream the pinned native libraries required by one build target into their existing output layout. */
abstract class FetchPinnedLibtorrent4jNative : DefaultTask() {
    @get:InputFile abstract val lock: RegularFileProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val localAssets: ConfigurableFileCollection
    @get:Input abstract val nativeTarget: Property<PinnedNativeTarget>
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun fetch() {
        val pins = mutableMapOf<String, String>()
        lock.get().asFile.forEachLine { line ->
            if (!line.startsWith("#") && '=' in line) {
                val key = line.substringBefore('=')
                require(pins.put(key, line.substringAfter('=')) == null) { "Duplicate native lock key" }
            }
        }
        val tag = requireNotNull(pins["release_tag"]?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) }) { "release_tag" }
        val supplied = localAssets.files.associateBy { it.name }
        for ((asset, key, directory) in nativeTarget.get().assets) {
            val pin = requireNotNull(pins[key]?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }) { "missing pin $key" }
            val target = output.file("$directory/libtorrent4j.so").get().asFile.toPath()
            Files.createDirectories(target.parent)
            val partial = Files.createTempFile(target.parent, "libtorrent4j-", ".partial")
            try {
                val local = supplied[asset]
                val actual = if (local != null) local.inputStream().use { stage(it, partial, asset) }
                else download("https://github.com/gamesbyian/Chunks/releases/download/$tag/$asset") { input ->
                    stage(input, partial, asset)
                }
                if (actual != pin) throw GradleException("$asset sha256 $actual does not match pinned $pin; refusing it")
                try {
                    Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(partial)
            }
        }
    }

    private fun stage(input: InputStream, partial: Path, asset: String): String {
        val limit = 64 * 1024 * 1024
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newOutputStream(partial).use { staged ->
            val chunk = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                if (count == 0) throw IOException("Native asset read made no progress")
                total += count
                if (total > limit) throw GradleException("$asset exceeds $limit bytes")
                digest.update(chunk, 0, count)
                staged.write(chunk, 0, count)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    /** Retry transient network failures. The digest still determines acceptance. */
    private fun download(url: String, stage: (InputStream) -> String): String {
        var attempt = 0
        while (true) {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 30_000
                connection.readTimeout = 60_000
                connection.instanceFollowRedirects = true
                val code = connection.responseCode
                if (code == 429 || code in 500..599) throw RetryableDownload("$url returned HTTP $code")
                if (code != 200) throw GradleException("$url returned HTTP $code")
                return connection.inputStream.use(stage)
            } catch (failure: Exception) {
                val retryable = failure is IOException || failure is RetryableDownload
                if (!retryable || ++attempt >= 4) throw failure
                logger.warn("$url attempt $attempt failed (${failure.javaClass.simpleName}); retrying")
            } finally {
                connection.disconnect()
            }
            Thread.sleep(15_000L * attempt)
        }
    }

    private class RetryableDownload(message: String) : GradleException(message)
}

fun registerPinnedNative(name: String, target: PinnedNativeTarget, directory: String) =
    tasks.register<FetchPinnedLibtorrent4jNative>(name) {
        lock.set(layout.projectDirectory.file("native/libtorrent4j-native.properties"))
        val projectRoot = rootProject.layout.projectDirectory
        localAssets.from(providers.gradleProperty("chunks.pinnedNativeDir").map { configured ->
            val localDirectory = projectRoot.dir(configured)
            target.assets.map { localDirectory.file(it.name) }
        }.orElse(emptyList()))
        nativeTarget.set(target)
        output.set(layout.buildDirectory.dir("pinned-native/$directory"))
    }

val fetchPinnedAndroid = registerPinnedNative("fetchPinnedLibtorrent4jAndroid", PinnedNativeTarget.ANDROID, "jniLibs")
val fetchPinnedLinux = registerPinnedNative("fetchPinnedLibtorrent4jLinux", PinnedNativeTarget.LINUX, "desktop")
tasks.register("fetchPinnedLibtorrent4jNative") { dependsOn(fetchPinnedAndroid, fetchPinnedLinux) }

// The JVM tests select this jar by the "libtorrent4j-linux" name (DesktopLibtorrent).
val pinnedLibtorrent4jLinuxJar = tasks.register<Jar>("pinnedLibtorrent4jLinuxJar") {
    from(fetchPinnedLinux.flatMap { it.output })
    archiveFileName.set("libtorrent4j-linux-pinned.jar")
    destinationDirectory.set(layout.buildDirectory.dir("pinned-native/jar"))
}
/**
 * The guide and kits that a person can hand to their own assistant (app/src/aya). Button names and help texts come from the
 * message catalog and the value rules from the app's own codecs, so they cannot differ from the version they are built into.
 * AYA refuses a file whose app and version are not exactly the installed ones.
 */
abstract class GenerateAyaAssets : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val templates: DirectoryProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val catalog: RegularFileProperty
    @get:Input abstract val appId: Property<String>
    @get:Input abstract val appVersion: Property<String>
    @get:Input abstract val sourceRevision: Property<String>
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun generate() {
        val source = templates.get().asFile
        val root = JsonSlurper().parse(catalog.get().asFile) as Map<*, *>
        val messages = (root["messages"] as Map<*, *>).entries.associate { it.key as String to it.value as List<*> }
        fun english(id: String): String {
            val row = messages[id] ?: throw GradleException("app/src/aya names an unknown message: $id")
            if (row.size > 3) throw GradleException("app/src/aya cannot fill in the parameters of $id")
            return row[0] as String
        }
        val facts = mapOf("app_id" to appId.get(), "app_version" to appVersion.get(), "source_revision" to sourceRevision.get(),
            "catalog_revision" to root["catalog"] as String)
        val token = Regex("\\{\\{([a-z_]+)(?::([a-z0-9_.]+))?\\}\\}")
        fun fill(text: String, extra: Map<String, String> = emptyMap()): String = token.replace(text) { found ->
            val (name, value) = found.destructured
            when {
                name == "text" -> english(value)
                name == "example" -> source.resolve(value).readText().trimEnd()
                else -> extra[name] ?: facts[name] ?: listOf("generated/$name.md", "$name.md").map(source::resolve).firstOrNull { it.isFile }
                    ?.readText()?.trimEnd() ?: throw GradleException("app/src/aya has an unknown field: ${found.value}")
            }
        }
        val target = output.get().asFile.resolve("aya").apply { deleteRecursively(); mkdirs() }
        for (name in listOf("guide.md", "settings-kit.md")) target.resolve(name).writeText(fill(source.resolve(name).readText()))
        val kit = source.resolve("translation-kit.md").readText()
        PARTS.forEachIndexed { part, (file, title) ->
            val pieces = mutableListOf(mutableListOf<String>())
            var size = 0
            messages.entries.filter { (it.value[2] as Number).toInt() == part }.sortedBy { it.key }.forEach { (id, row) ->
                val line = JsonOutput.toJson(id) + ": " + JsonOutput.toJson(listOf(row[0], row[1])).unicode()
                if (size + line.length > PIECE) { pieces += mutableListOf<String>(); size = 0 }
                pieces.last() += line
                size += line.length
            }
            pieces.forEachIndexed { index, lines ->
                target.resolve("translation-$file-${index + 1}.md").writeText(fill(kit, mapOf(
                    "piece" to english(title) + if (pieces.size == 1) "" else " ${index + 1} of ${pieces.size}",
                    "count" to lines.size.toString(), "catalog" to lines.joinToString(",\n", "{\n", "\n}"))))
            }
        }
    }

    /** JsonOutput writes every other letter as an escape, which costs a reader more than the letter. */
    private fun String.unicode() = Regex("(?<!\\\\)\\\\u([0-9a-f]{4})").replace(this) { match ->
        val letter = match.groupValues[1].toInt(16).toChar()
        if (letter.isISOControl()) match.value else letter.toString()
    }

    private companion object {
        /** An assistant reads and answers one piece at a time. */
        const val PIECE = 100_000
        /** In the order of LanguageTemplate.Part. */
        val PARTS = listOf("everyday" to "l10n.part.everyday", "device" to "l10n.part.device", "engine" to "l10n.part.work",
            "clients" to "l10n.part.clients", "discover" to "l10n.part.discover")
    }
}

androidComponents {
    onVariants { variant ->
        val aya = tasks.register<GenerateAyaAssets>("generateAyaAssets${variant.name.replaceFirstChar(Char::uppercase)}") {
            templates.set(layout.projectDirectory.dir("src/aya"))
            catalog.set(layout.projectDirectory.file("src/main/assets/language/catalog.json"))
            appId.set(variant.applicationId)
            appVersion.set(variant.outputs.single().versionName)
            sourceRevision.set(providers.environmentVariable("CHUNKS_SOURCE_SHA").orElse("local build without a recorded revision"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(aya, GenerateAyaAssets::output)
        variant.sources.jniLibs?.addGeneratedSourceDirectory(fetchPinnedAndroid, FetchPinnedLibtorrent4jNative::output)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(project(":aya"))
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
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
    // fetched and digest-verified for the relevant build target, never the upstream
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
        fun gitBlob(file: File): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
            sha1.update(("blob ${file.length()}" + 0.toChar()).toByteArray(Charsets.UTF_8))
            file.inputStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    sha1.update(buffer, 0, count)
                }
            }
            return HexFormat.of().formatHex(sha1.digest())
        }
        val svg = sourceSvg.get().asFile
        check(svg.length() in 1_000L..100_000L && svg.readText().contains("<svg ")) {
            "Canonical Chunks SVG source is missing or invalid"
        }
        check(gitBlob(referencePng.get().asFile) == referencePngBlob.get()) {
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
        check(Files.mismatch(sourceFont.toPath(), packagedFont.toPath()) == -1L) {
            "Android approved ExtraBold is stale: packaged OTF must match reference-panel consolidated source"
        }
        check(Files.mismatch(sourceLicense.toPath(), packagedLicense.toPath()) == -1L) {
            "Bundled modified-font OFL license must remain byte-identical to its source"
        }
    }
}
tasks.named("preBuild").configure { dependsOn(verifyChunksWordmarkFont) }

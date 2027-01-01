package io.github.gamesbyian.chunks

import android.app.Instrumentation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.create.SharedCreateDocument
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentInfo

/**
 * Installed Android task and actual ACTION_SEND → Create torrent alias.
 * Uses a disposable debug DocumentsProvider, so this does not claim that a
 * physical Pixel's Files/Drive share sheet or third-party grants have passed.
 * The recreation case stops at review. Export cases build definitions without adding or seeding.
 */
@RunWith(AndroidJUnit4::class)
class InstalledCreateShareHandoffInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val base get() = FixtureDocumentsProvider.baseDir(context)

    @Before fun prepare() { base.deleteRecursively(); base.mkdirs() }
    @After fun clean() { base.deleteRecursively() }

    private fun document(): Uri {
        val tree = FixtureDocumentsProvider.treeUri(context)
        val root = DocumentsContract.buildDocumentUriUsingTree(
            tree, DocumentsContract.getTreeDocumentId(tree))
        val uri = requireNotNull(DocumentsContract.createDocument(
            context.contentResolver, root, "text/plain", "create-share-fixture.txt"))
        context.contentResolver.openOutputStream(uri, "wt").use {
            requireNotNull(it).write("A local file; no torrent should exist yet.".toByteArray())
        }
        return uri
    }

    private fun createShare(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
        component = ComponentName(context.packageName, SharedCreateDocument.ALIAS)
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newUri(context.contentResolver, "reviewed file", uri)
        // A cold external share must enter a clean Chunks task. Recreation must
        // not replay this one-shot Intent or silently perform Create/Seed.
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or
            Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun ready() {
        compose.waitUntil(60_000) {
            compose.onAllNodes(hasText("create-share-fixture.txt", substring = true))
                .fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(hasText("Make it shareable.", substring = true))
                    .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Torrent created").assertDoesNotExist()
        compose.onNodeWithText("Not seeding yet").assertDoesNotExist()
    }

    @Test fun externalCreateShareStaysInReadOnlyReviewAfterActivityRecreation() {
        val uri = document()
        ActivityScenario.launch<MainActivity>(createShare(uri)).use { scenario ->
            ready()
            scenario.onActivity {
                assertFalse("Create review may not finish the Chunks task", it.isFinishing)
            }
            scenario.recreate()
            ready()
            scenario.onActivity {
                assertFalse("Recreated Create review may not finish Chunks", it.isFinishing)
            }
        }
    }
    @Test fun installedCreateReadsARealFolderAndSharesOnlyVerifiedAlignedMetainfo() {
        val folder = File(base, "Aligned folder fixture").apply { assertTrue(mkdir()) }
        val first = ByteArray(4_101) { (it % 239).toByte() }
        val second = ByteArray(7_231) { (it % 163).toByte() }
        val firstFile = File(folder, "a.bin").apply { writeBytes(first) }
        val secondFile = File(folder, "b.bin").apply { writeBytes(second) }
        val exportFolder = OwnedDiagnosticExportProvider.folder(context)
        val before = exportFolder.list()?.toSet().orEmpty()
        val picker = DebugFixtureFolderPicker(folder.name, listOf(firstFile.name, secondFile.name), "aligned-create")
        fun activate(label: String) = LazyComposeActions.activateOnce(compose, hasText(label) and hasClickAction())
        fun waitText(label: String) = compose.waitUntil(25_000) {
            compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
        }

        var exported: File? = null
        try {
            ActivityScenario.launch<MainActivity>(createShare(document())).use { scenario ->
                ready()
                fun focused(): Boolean {
                    var result = false
                    scenario.onActivity { result = it.hasWindowFocus() }
                    return result
                }
                picker.requireForeground("before-aligned-folder-launch", ::focused)
                activate("Choose a folder")
                picker.choose()
                picker.requireForeground("after-aligned-folder-grant", ::focused)
                waitText(folder.name)
                compose.onNodeWithText("Torrent created").assertDoesNotExist()
                assertEquals(before, exportFolder.list()?.toSet().orEmpty())
                val mirror = "https://mirror.example/public/"
                val related = "3b".repeat(20)
                val publicSeries = "Fixture season"
                LazyComposeActions.replaceText(compose, hasText("HTTPS web seeds (optional, one per line)"), mirror)
                activate("Public torrent links (BEP 38)…")
                LazyComposeActions.replaceText(compose, hasText("Similar torrent v1 hashes, one per line"), related)
                LazyComposeActions.replaceText(compose, hasText("Public collection names, one per line"), publicSeries)
                activate("Align each file to a piece boundary")
                activate("Create torrent")
                waitText("12283 virtual padding bytes")
                waitText("Similar torrent · $related")
                waitText("Public collection · $publicSeries")
                waitText("Web seeds included in the .torrent only · 1")
                waitText("Not seeding yet")
                assertEquals(before, exportFolder.list()?.toSet().orEmpty())
                picker.requireForeground("before-aligned-hash-copy", ::focused)
                val sentinel = "before copy"
                scenario.onActivity {
                    it.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(InformationClipboard.plainTextClip(sentinel, sensitive = true))
                }
                // Even a fixture clipboard write may open the Android preview.
                // Re-establish the actual app focus before the single Copy click.
                picker.requireForeground("after-aligned-clipboard-sentinel", ::focused)
                scenario.onActivity {
                    val clipboard = it.getSystemService(ClipboardManager::class.java)
                    assertEquals(sentinel, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                }
                activate("Copy created info hash")
                var copiedHash: String? = null
                ForegroundFocusWitness.atBoundary(ForegroundFocusWitness.Stage.CREATE_HASH_READBACK,
                    UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()), context.packageName, ::focused) {
                    compose.waitUntil(5_000) {
                        scenario.onActivity { activity ->
                            val clipboard = activity.getSystemService(ClipboardManager::class.java)
                            copiedHash = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                            if (copiedHash?.matches(Regex("[a-f0-9]{40}")) == true) {
                                assertTrue(clipboard.primaryClipDescription?.extras
                                    ?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                            }
                        }
                        copiedHash?.matches(Regex("[a-f0-9]{40}")) == true
                    }
                }
                // Copy may show Android's clipboard overlay after the clipboard already changed.
                picker.requireForeground("before-aligned-export-review", ::focused)
                activate("Share or save .torrent file")
                // The tracker and web seed are disclosed before anything is exported.
                waitText("Review .torrent disclosure")
                assertEquals(before, exportFolder.list()?.toSet().orEmpty())
                ForegroundFocusWitness.atBoundary(ForegroundFocusWitness.Stage.CREATE_EXPORT_READBACK,
                    UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()), context.packageName, ::focused) {
                    activate("Share or save reviewed file")
                    compose.waitUntil(15_000) {
                        val new = exportFolder.listFiles().orEmpty().filter {
                            it.name !in before && it.name.startsWith("chunks-created-") && it.extension == "torrent"
                        }
                        exported = new.singleOrNull()?.takeIf { it.length() > 0 }
                        exported != null
                    }
                }
                val bytes = requireNotNull(exported).readBytes()
                val info = TorrentInfo.bdecode(bytes)
                assertTrue(info.isValid)
                assertEquals(listOf(publicSeries), info.collections())
                assertEquals(listOf(related), info.similarTorrents().map { it.toHex().lowercase(Locale.ROOT) })
                val root = org.libtorrent4j.Entry.bdecode(bytes)
                assertEquals(listOf(mirror), root.dictionary().getValue("url-list").list().map { it.string() })
                val storage = info.files()
                val padding = (0 until storage.numFiles()).single(storage::padFileAt)
                val payload = (0 until storage.numFiles()).filterNot(storage::padFileAt)
                assertEquals(listOf(firstFile.name, secondFile.name), payload.map { storage.filePath(it).substringAfterLast('/') })
                assertEquals(listOf(0L, 16_384L), payload.map(storage::fileOffset))
                assertEquals(listOf(first.size.toLong(), second.size.toLong()), payload.map(storage::fileSize))
                assertEquals(12_283L, storage.fileSize(padding))
                assertEquals(2, info.numPieces())
                fun sha1(data: ByteArray) = MessageDigest.getInstance("SHA-1").digest(data)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                assertEquals(sha1(first.copyOf(16_384)), info.hashForPiece(0).toHex().lowercase(Locale.ROOT))
                assertEquals(sha1(second), info.hashForPiece(1).toHex().lowercase(Locale.ROOT))
                val hash = info.infoHashes().v1.toHex().lowercase(Locale.ROOT)
                assertEquals(hash, copiedHash)
                assertTrue(requireNotNull(exported).name.startsWith("chunks-created-$hash-"))
                assertNull(LocalEngineHolder.current()?.status(hash))
                assertArrayEquals(first, firstFile.readBytes())
                assertArrayEquals(second, secondFile.readBytes())
                assertEquals(setOf(firstFile.name, secondFile.name), folder.list()?.toSet())
            }
        } finally {
            exported?.delete()
        }
    }

    @Test fun installedLocalTrackerAdvertisesOnlyTheVerifiedSeedAndClosesOnBackground() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val permission = android.Manifest.permission.ACCESS_LOCAL_NETWORK
        val grantNeeded = Build.VERSION.SDK_INT >= 37 &&
            context.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED
        if (grantNeeded) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        val name = "lan-tracker-${UUID.randomUUID()}.bin"
        val payload = ByteArray(32_769) { (it % 251).toByte() }
        val tree = FixtureDocumentsProvider.treeUri(context)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val source = requireNotNull(DocumentsContract.createDocument(context.contentResolver, root,
            "application/octet-stream", name))
        requireNotNull(context.contentResolver.openOutputStream(source, "wt")).use { it.write(payload) }
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val fixture = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), payload.size.toLong(), payload::inputStream))))
        val exactHash = (fixture as TorrentMetainfoBuilder.Result).infoHashV1
        var row: io.github.gamesbyian.chunks.engine.LocalTransferStatus? = null
        var copy: File? = null
        fun activate(label: String) = LazyComposeActions.activateOnce(compose, hasText(label) and hasClickAction())
        try {
            ActivityScenario.launch<MainActivity>(createShare(source)).use { scenario ->
                compose.waitUntil(60_000) {
                    compose.onAllNodes(hasText(name, substring = true)).fetchSemanticsNodes().isNotEmpty()
                }
                activate("Create torrent")
                compose.waitUntil(30_000) {
                    compose.onAllNodes(hasText("Torrent created")).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Info hash $exactHash").assertExists()
                assertNull(LocalEngineHolder.current()?.status(exactHash))
                activate("Seed a copy on this device")
                activate("Copy and seed")
                compose.waitUntil(60_000) {
                    compose.onAllNodes(hasText("Verified a copy on this device")).fetchSemanticsNodes().isNotEmpty()
                }
                val engine = requireNotNull(LocalEngineHolder.current())
                val seeded = requireNotNull(engine.status(exactHash))
                row = seeded
                assertEquals(io.github.gamesbyian.chunks.engine.LocalTransferState.SEEDING, seeded.state)
                val ownedCopy = File(seeded.savePath, name)
                copy = ownedCopy
                assertArrayEquals(payload, ownedCopy.readBytes())
                activate("Check seed and peer activity")
                compose.waitUntil(15_000) {
                    compose.onAllNodes(hasText("Last check · Seeding", substring = true)).fetchSemanticsNodes().isNotEmpty()
                }
                activate("More sharing options")
                // The review answers once from what is true at the tap, and refuses without Wi-Fi or an open port.
                val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
                // Separate waits, so a failure names the missing condition by its line.
                fun onLocalNetwork(): Boolean {
                    val network = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                    return network != null && (network.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                        network.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))
                }
                // An emulator can stay on mobile data (#2118). Join its own Wi-Fi, as a person would, only if it has.
                if (!onLocalNetwork() && Build.HARDWARE in setOf("ranchu", "goldfish")) {
                    for (command in listOf("cmd wifi set-wifi-enabled enabled", "cmd wifi connect-network AndroidWifi open"))
                        android.os.ParcelFileDescriptor.AutoCloseInputStream(
                            instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
                }
                compose.waitUntil(30_000) { onLocalNetwork() }
                compose.waitUntil(30_000) { engine.transportStatus()?.verified == true }
                compose.waitUntil(30_000) { engine.listenPortIfBound() != null }
                val transport = requireNotNull(engine.transportStatus())
                assertTrue("The device must accept TCP peers without a proxy",
                    !transport.proxied && transport.effective.acceptTcp)
                activate("Review local tracker")
                activate("Copy announce URL")
                var endpoint: URI? = null
                compose.waitUntil(10_000) {
                    scenario.onActivity {
                        val copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                        if (copied?.startsWith("http://") == true && "/announce/" in copied &&
                            clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) {
                            endpoint = URI(copied)
                        }
                    }
                    endpoint != null
                }
                val url = requireNotNull(endpoint)
                val query = exactHash.chunked(2).joinToString("") { "%$it" }
                fun announce(path: String = url.rawPath): ByteArray? = try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(url.host, url.port), 1_500)
                        socket.soTimeout = 2_000
                        val request = "GET $path?info_hash=$query&peer_id=abcdefghijklmnopqrst&port=51413&compact=1 HTTP/1.1\r\n" +
                            "Host: ${url.host}\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
                        socket.getInputStream().readBytes()
                    }
                } catch (_: IOException) { null }
                assertNull("no listener before explicit Start", announce())
                activate("Start local tracker")
                compose.waitUntil(20_000) {
                    compose.onAllNodes(hasText("Tracker running", substring = true)).fetchSemanticsNodes().isNotEmpty()
                }
                assertTrue(String(requireNotNull(announce("/announce/wrong"))).startsWith("HTTP/1.1 404"))
                val response = requireNotNull(announce())
                assertTrue(String(response).startsWith("HTTP/1.1 200"))
                val port = requireNotNull(engine.reachability(exactHash)?.listenPort)
                val endpointBytes = url.host.split('.').map { it.toInt().toByte() }.toByteArray() +
                    byteArrayOf((port shr 8).toByte(), port.toByte())
                assertArrayEquals(endpointBytes, response.takeLast(7).take(6).toByteArray())
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                assertNull("no tracker after backgrounding", announce())
                assertEquals(io.github.gamesbyian.chunks.engine.LocalTransferState.SEEDING, engine.status(exactHash)?.state)
                assertArrayEquals(payload, requireNotNull(context.contentResolver.openInputStream(source)).use { it.readBytes() })
                assertArrayEquals(payload, ownedCopy.readBytes())
                println("CHUNKS_LAN_TRACKER_INSTALLED: staged=closed wrong_token=404 seed_endpoint=verified background=closed seed_bytes=${payload.size}")
            }
        } finally {
            val reviewed = row
            if (reviewed != null && LocalEngineHolder.current()?.removeKeepingDataIfMatching(reviewed.infoHash,
                    reviewed.name, reviewed.savePath, reviewed.nativeReviewToken) == true) {
                copy?.takeIf { it.name == name && it.readBytes().contentEquals(payload) }?.delete()
            }
            if (grantNeeded) instrumentation.uiAutomation.revokeRuntimePermission(context.packageName, permission)
        }
    }

    @Test fun aSharedDocumentCreatesAReadOnlyPureV2ExportWithTheExactPayloadRoot() {
        val source = document()
        val resolver = context.contentResolver
        fun original() = requireNotNull(resolver.openInputStream(source)).use { it.readBytes() }
        val expected = original()
        val folder = OwnedDiagnosticExportProvider.folder(context)
        val before = folder.list()?.toSet().orEmpty()
        var exported: File? = null
        fun activate(label: String) = LazyComposeActions.activateOnce(compose, hasText(label) and hasClickAction())
        try {
            ActivityScenario.launch<MainActivity>(createShare(source)).use {
                ready()
                activate("BitTorrent v2 only")
                activate("Create torrent")
                compose.waitUntil(25_000) {
                    compose.onAllNodes(hasText("Copy v2 info hash")).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Copy v1 info hash").assertDoesNotExist()
                compose.onNodeWithText("Seed a copy on this device").assertExists()
                assertEquals(before, folder.list()?.toSet().orEmpty())
                // Sharing is refused while Chunks is not in front, so a tap then would be dropped.
                compose.waitUntil(15_000) { it.state == androidx.lifecycle.Lifecycle.State.RESUMED }
                activate("Share or save .torrent file")
                compose.waitUntil(15_000) {
                    exported = folder.listFiles().orEmpty().singleOrNull { file ->
                        file.name !in before && file.name.startsWith("chunks-created-") &&
                            file.extension == "torrent" && file.length() > 0
                    }
                    exported != null
                }
                val file = requireNotNull(exported)
                val uri = Uri.Builder().scheme("content").authority(OwnedDiagnosticExportProvider.authority(context))
                    .appendPath(file.name).build()
                val bytes = requireNotNull(resolver.openInputStream(uri)).use { input -> input.readBytes() }
                assertArrayEquals(file.readBytes(), bytes)
                try {
                    resolver.openFileDescriptor(uri, "rw")?.close()
                    throw AssertionError("Expected the export provider to refuse write access")
                } catch (_: SecurityException) {
                    // The owned provider rejects every mode other than read.
                }
                val definition = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes)
                val hash = requireNotNull(definition.identity.v2)
                assertNull(definition.identity.v1)
                assertTrue(file.name.startsWith("chunks-created-$hash-"))
                val native = TorrentInfo.bdecode(bytes)
                assertTrue(native.isValid)
                assertFalse(native.infoHashes().hasV1())
                assertEquals(hash, native.infoHashes().swig().getV2().to_hex().lowercase(Locale.ROOT))
                assertEquals(expected.size.toLong(), definition.files.single().length)
                assertTrue(requireNotNull(definition.piece(0, 0)).matches(expected))
                assertArrayEquals(expected, original())
                assertNull(LocalEngineHolder.current()?.status(hash.take(40)))
            }
        } finally {
            exported?.delete()
        }
    }
    /** Observe a real chooser start without blocking or substituting a result.
     * Require the app's post-start success notice and use the actual granted URI.
     */
    private fun awaitPublicFeedHandoff(
        mime: String, success: String, export: () -> Unit
    ): Uri {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val launches = ConcurrentLinkedQueue<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action == Intent.ACTION_CHOOSER) launches.add(Intent(intent))
                return null // Never block or replace the actual Android start.
            }
        }
        val resolved = requireNotNull(
            Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime), null)
                .resolveActivity(context.packageManager)
        ) { "Public export: system chooser could not be resolved" }
        check(resolved.packageName != context.packageName)
        // A framework chooser alias and the modular Android sharesheet can
        // differ on the Google APIs guest. Never dismiss arbitrary external UI.
        val chooserComponents = setOf(
            resolved,
            ComponentName("android", "com.android.internal.app.ChooserActivity"),
            ComponentName("com.android.intentresolver", "com.android.intentresolver.ChooserActivity")
        )
        fun focusedComponent(): ComponentName? {
            val raw = runCatching { device.executeShellCommand("dumpsys -t 5 window displays") }
                .getOrNull()?.takeIf { it.length <= 4 * 1024 * 1024 && "DUMP TIMEOUT" !in it }
                ?: return null
            val line = raw.lineSequence().map(String::trim)
                .filter { it.startsWith("mCurrentFocus=") }.singleOrNull() ?: return null
            return Regex("""(?:^|[\s'"])([A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+)(?=[}\s'"]|$)""")
                .find(line)?.groupValues?.get(1)?.let(ComponentName::unflattenFromString)
        }
        val beforeFiles = OwnedDiagnosticExportProvider.folder(context).list()?.toSet().orEmpty()
        var dispatchReturned = false
        var outcome = "unavailable"
        // Distinguish a truthful refusal from a missing observed launch. Read
        // only fixed notices; a missing root or throwing lookup is unavailable.
        fun observeAppOutcome(): String = runCatching {
            fun shown(label: String) = compose.onAllNodes(hasText(label))
                .fetchSemanticsNodes().size == 1
            when {
                shown(success) -> "handed-off"
                shown("This creation review has changed. Nothing was shared.") ||
                    shown("The saved review changed. Nothing was shared.") ||
                    shown("The saved collection changed. Nothing was shared. Reload and review again.") -> "stale"
                shown("Could not hand off the reviewed manifest. Nothing will be retried automatically.") ||
                    shown("Android handoff could not be confirmed. No automatic retry.") -> "refused"
                else -> "pending"
            }
        }.getOrDefault("unavailable")
        var chooserSeen = false
        var backSent = false
        var backEvent: Boolean? = null
        var noticeSeen = false
        var surface = "unavailable"
        instrumentation.addMonitor(monitor)
        try {
            export()
            dispatchReturned = true
            val deadline = SystemClock.elapsedRealtime() + 15_000L
            // Drive the same Compose readiness machinery used by the other
            // Create actions until a launch or terminal app notice is observed.
            // Never call the export action again. A notice without the actual
            // monitored intent is a failure, not an alternative acceptance.
            compose.waitUntil(15_000) {
                if (launches.isNotEmpty()) true
                else {
                    if (device.currentPackageName == context.packageName) {
                        surface = "app"
                        outcome = observeAppOutcome()
                    }
                    outcome in setOf("handed-off", "stale", "refused")
                }
            }
            assertTrue("Public export: terminal app notice without a monitored chooser start", launches.isNotEmpty())
            while (SystemClock.elapsedRealtime() <= deadline) {
                check(launches.size <= 1) { "Public export: multiple chooser starts" }
                val focused = focusedComponent()
                surface = when {
                    focused in chooserComponents -> "chooser"
                    focused?.packageName == context.packageName -> "app"
                    focused == null && device.currentPackageName == context.packageName -> "app"
                    focused == null -> "unavailable"
                    else -> "other"
                }
                if (launches.size == 1 && surface == "chooser" && !backSent) {
                    chooserSeen = true
                    // Recheck the exact owner immediately before the sole Back.
                    if (focusedComponent() == focused) {
                        backSent = true
                        // A false window-content event result is not proof that
                        // the Back failed to dispatch. Require the actual outcome.
                        backEvent = device.pressBack()
                    }
                } else if (launches.size == 1 && surface == "app") {
                    outcome = observeAppOutcome()
                    noticeSeen = outcome == "handed-off"
                    if (noticeSeen || outcome == "stale" || outcome == "refused") break
                }
                SystemClock.sleep(200L)
            }
            assertTrue("Public export: one real chooser start and successful handoff were not observed", noticeSeen)
            assertEquals("Public export: exact chooser start count", 1, launches.size)
            val chooser = launches.single()
            @Suppress("DEPRECATION")
            val send = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals(mime, send.type)
            @Suppress("DEPRECATION")
            val uri = requireNotNull(send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            assertTrue("Public export: exact owned content URI", uri.scheme == "content" &&
                uri.authority == OwnedDiagnosticExportProvider.authority(context) &&
                uri.pathSegments.size == 1 && uri.query == null && uri.fragment == null)
            val clip = requireNotNull(send.clipData)
            assertEquals(1, clip.itemCount)
            assertTrue("Public export: stream and clip grant identify the same URI", uri == clip.getItemAt(0).uri)
            for (intent in listOf(chooser, send)) {
                assertTrue("Public export: read grant missing",
                    intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                assertEquals("Public export: unexpected write grant", 0,
                    intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            return uri
        } catch (failure: Throwable) {
            // Snapshot only bounded counts and the fixed result labels. No
            // filenames, URI, exception message or user-entered text is logged.
            val exportCount = runCatching {
                OwnedDiagnosticExportProvider.folder(context).list()?.count {
                    it !in beforeFiles && it.startsWith("chunks-public-share-")
                }?.coerceAtMost(3)
            }.getOrNull()
            val diagnostic = "CHUNKS_SAFE_DIAG public-feed-handoff launches=" + launches.size.coerceAtMost(3) +
                " chooserSeen=$chooserSeen backSent=$backSent backEvent=" + (backEvent ?: "unavailable") +
                " noticeSeen=$noticeSeen surface=$surface dispatched=$dispatchReturned outcome=$outcome files=" +
                (exportCount ?: "unavailable")
            android.util.Log.i("ChunksFocusWitness", diagnostic)
            throw AssertionError(diagnostic, failure)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    /** The one new owned result must match the actual handed-off URI. */
    private fun completedPublicFeed(folder: File, before: Set<String>, extension: String, uri: Uri): File {
        val matching = folder.listFiles().orEmpty().filter {
            it.name !in before && it.name.startsWith("chunks-public-share-") && it.extension == extension
        }
        assertEquals("Public export: exact new file count after handoff", 1, matching.size)
        val file = matching.single()
        assertTrue("Public export: completed filename matches the actual granted URI", uri.lastPathSegment == file.name)
        assertTrue("Public export: completed file is not a nonempty regular file", file.isFile && file.length() > 0)
        return file
    }

    @Test fun publicFeedHandoffExportsOnlyTheReviewedManifestWithoutStartingASeed() {
        val source = document()
        val resolver = context.contentResolver
        fun original() = requireNotNull(resolver.openInputStream(source)).use { it.readBytes() }
        val expected = original()
        val folder = OwnedDiagnosticExportProvider.folder(context)
        val before = folder.list()?.toSet().orEmpty()
        var exported: File? = null
        fun activate(label: String) = LazyComposeActions.activateOnce(compose, hasText(label) and hasClickAction())
        try {
            ActivityScenario.launch<MainActivity>(createShare(source)).use {
                ready()
                LazyComposeActions.replaceText(compose, hasText("Trackers (optional, one per line)"),
                    "https://tracker.example/announce?passkey=fixture-secret")
                activate("Create torrent")
                compose.waitUntil(25_000) {
                    compose.onAllNodes(hasText("Torrent created")).fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(before, folder.list()?.toSet().orEmpty())
                activate("More sharing options")
                LazyComposeActions.replaceText(compose, hasText("Public title"), "Reviewed fixture")
                activate("Review public feed entry")
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasText("Reviewed public entry")).fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(before, folder.list()?.toSet().orEmpty())
                val uri = awaitPublicFeedHandoff("application/json",
                    "Feed file handed to Android for sharing or saving. No feed was hosted or published.") {
                    activate("Export reviewed feed file")
                }
                exported = completedPublicFeed(folder, before, "json", uri)
                val file = requireNotNull(exported)
                assertEquals("application/json", resolver.getType(uri))
                val beforeRead = file.readBytes()
                val output = requireNotNull(resolver.openInputStream(uri)).use { input -> input.readBytes() }
                assertEquals("Public export: provider byte count", beforeRead.size, output.size)
                assertArrayEquals(beforeRead, output)
                assertArrayEquals("Completed export changed during provider read", beforeRead, file.readBytes())
                try {
                    resolver.openFileDescriptor(uri, "rw")?.close()
                    throw AssertionError("Expected a read-only manifest")
                } catch (_: SecurityException) {
                    // All writes must be refused by the existing owned export provider.
                }
                val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
                    io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(
                        "create-share-fixture.txt",
                        listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(
                            listOf("create-share-fixture.txt"), expected.size.toLong()
                        ) { java.io.ByteArrayInputStream(expected) })
                    )
                )
                val native = TorrentInfo.bdecode(built.torrent)
                assertTrue(native.isValid)
                val hash = native.infoHashes().v1.toHex().lowercase(Locale.ROOT)
                val json = org.json.JSONObject(output.toString(Charsets.UTF_8))
                val items = json.getJSONArray("entries")
                assertEquals("chunks-public-share-manifest", json.getString("format"))
                assertEquals(1, json.getInt("version"))
                assertEquals(1, items.length())
                val item = items.getJSONObject(0)
                assertEquals("Reviewed fixture", item.getString("title"))
                assertEquals("magnet:?xt=urn:btih:" + hash, item.getString("magnet"))
                assertEquals("export-only", item.getString("publication"))
                assertEquals("unverified", item.getString("availability"))
                assertFalse(output.toString(Charsets.UTF_8).contains("fixture-secret"))
                assertFalse(output.toString(Charsets.UTF_8).contains("tracker.example"))
                assertFalse(output.toString(Charsets.UTF_8).contains("create-share-fixture.txt"))
                assertArrayEquals(expected, original())
                assertNull(LocalEngineHolder.current()?.status(hash))
            }
        } finally {
            exported?.delete()
        }
    }

    @Test fun savedPublicCollectionReopensAfterRecreationAndExportsExactlyTwoReviewedEntries() {
        val store = io.github.gamesbyian.chunks.create.PublicShareCollectionStore(context)
        val before = requireNotNull(store.observe()).entries.associate { it.shareId to it.bytes() }
        val source = document()
        val unique = java.util.UUID.randomUUID().toString()
        val titles = listOf("Saved share A " + unique, "Saved share B " + unique)
        val ownedIds = mutableListOf<String>()
        val expectedMagnets = mutableListOf<String>()
        val resolver = context.contentResolver
        val folder = OwnedDiagnosticExportProvider.folder(context)
        val beforeExports = folder.list()?.toSet().orEmpty()
        var exported: File? = null
        var primary: Throwable? = null

        fun activate(label: String) = LazyComposeActions.activateOnce(compose, hasText(label) and hasClickAction())
        fun waitText(label: String) = compose.waitUntil(25_000) {
            compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
        }
        fun createAndSave(index: Int, manage: Boolean) {
            val data = (unique + " public fixture " + index).toByteArray()
            requireNotNull(resolver.openOutputStream(source, "wt")).use { it.write(data) }
            val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
                io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(
                    "create-share-fixture.txt", listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(
                        listOf("create-share-fixture.txt"), data.size.toLong()
                    ) { java.io.ByteArrayInputStream(data) })
                )
            )
            val hash = TorrentInfo.bdecode(built.torrent).infoHashes().v1.toHex().lowercase(Locale.ROOT)
            val id = "urn:chunks:share:1:" + hash + ":"
            assertFalse(id in before || id in ownedIds)
            ownedIds += id
            expectedMagnets += "magnet:?xt=urn:btih:" + hash
            ActivityScenario.launch<MainActivity>(createShare(source)).use { scenario ->
                ready()
                activate("Create torrent")
                waitText("Torrent created")
                activate("More sharing options")
                LazyComposeActions.replaceText(compose, hasText("Public title"), titles[index])
                activate("Review public feed entry")
                waitText("Reviewed public entry")
                activate("Save reviewed public entry")
                waitText("Saved on this device. Nothing was published.")
                assertEquals(titles[index], requireNotNull(store.observe()).entries.single { it.shareId == id }.title)
                assertEquals(beforeExports, folder.list()?.toSet().orEmpty())
                assertNull(LocalEngineHolder.current()?.status(hash))

                if (manage) {
                    // Discard the whole Create composition. No automatic save, selection or export on recreation.
                    scenario.recreate()
                    waitText("Manage saved public shares")
                    activate("Manage saved public shares")
                    waitText(titles[0])
                    waitText(titles[1])
                    compose.onNodeWithText("Export selected public entries").assertDoesNotExist()
                    activate(titles[0])
                    activate("Revise selected public entry")
                    LazyComposeActions.replaceText(compose, hasText("Revised public title"), "Revised " + titles[0])
                    activate("Review revised entry")
                    waitText("Title: Revised " + titles[0])
                    activate("Save reviewed revision")
                    waitText("Revised " + titles[0])
                    val reopened = requireNotNull(store.observe())
                    assertEquals("Revised " + titles[0], reopened.entries.single { it.shareId == ownedIds[0] }.title)
                    assertEquals(expectedMagnets[0], reopened.entries.single { it.shareId == ownedIds[0] }.magnet)
                    assertEquals(titles[1], reopened.entries.single { it.shareId == ownedIds[1] }.title)
                    activate("Revised " + titles[0])
                    activate(titles[1])
                    activate("Review selected public entries (2)")
                    waitText("Review exactly these 2 public entries for export")
                    assertEquals(beforeExports, folder.list()?.toSet().orEmpty())
                    val uri = awaitPublicFeedHandoff("application/json",
                        "Selected feed file handed to Android. No feed was published.") {
                        activate("Export selected public entries")
                    }
                    exported = completedPublicFeed(folder, beforeExports, "json", uri)
                    val file = requireNotNull(exported)
                    assertEquals("application/json", resolver.getType(uri))
                    val beforeRead = file.readBytes()
                    val output = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
                    assertEquals("Public export: provider byte count", beforeRead.size, output.size)
                    assertArrayEquals(beforeRead, output)
                    assertArrayEquals("Completed export changed during provider read", beforeRead, file.readBytes())
                    val rows = org.json.JSONObject(output.toString(Charsets.UTF_8)).getJSONArray("entries")
                    assertEquals(2, rows.length())
                    assertEquals(ownedIds, List(2) { rows.getJSONObject(it).getString("id") })
                    assertEquals(expectedMagnets, List(2) { rows.getJSONObject(it).getString("magnet") })
                    assertEquals("Revised " + titles[0], rows.getJSONObject(0).getString("title"))
                    assertEquals(titles[1], rows.getJSONObject(1).getString("title"))
                    assertEquals("unverified", rows.getJSONObject(0).getString("availability"))
                    assertEquals("export-only", rows.getJSONObject(1).getString("publication"))
                    try {
                        resolver.openFileDescriptor(uri, "rw")?.close()
                        throw AssertionError("Expected a read-only collection")
                    } catch (_: SecurityException) { }
                }
            }
            assertArrayEquals(data, requireNotNull(resolver.openInputStream(source)).use { it.readBytes() })
        }

        try {
            assertTrue(before.size <= 30)
            createAndSave(0, false)
            createAndSave(1, true)
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                exported?.let { assertTrue(it.delete()) }
                // Retire only this test's unique public entries. Do not clear the saved collection.
                for (id in ownedIds) {
                    val current = requireNotNull(store.observe())
                    if (current.entries.any { it.shareId == id }) {
                        assertEquals(io.github.gamesbyian.chunks.create.PublicShareCollectionStore.Result.VERIFIED,
                            store.remove(current, id) { true })
                    }
                }
                val after = requireNotNull(store.observe()).entries.associate { it.shareId to it.bytes() }
                assertEquals(before.keys, after.keys)
                before.forEach { (id, bytes) -> assertArrayEquals(bytes, requireNotNull(after[id])) }
            } catch (cleanup: Throwable) {
                if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
            }
        }
    }

    @Test fun currentPublicCreateCanHandOffAReadOnlyAtomFeedForExistingDiscoveryReaders() {
        val source = document()
        val resolver = context.contentResolver
        val original = requireNotNull(resolver.openInputStream(source)).use { it.readBytes() }
        val folder = OwnedDiagnosticExportProvider.folder(context)
        val before = folder.list()?.toSet().orEmpty()
        var exported: File? = null
        fun activate(label: String) = LazyComposeActions.activateOnce(compose, hasText(label) and hasClickAction())
        try {
            ActivityScenario.launch<MainActivity>(createShare(source)).use {
                ready()
                LazyComposeActions.replaceText(compose, hasText("Trackers (optional, one per line)"),
                    "https://tracker.example/announce?passkey=fixture-secret")
                activate("Create torrent")
                compose.waitUntil(25_000) {
                    compose.onAllNodes(hasText("Torrent created")).fetchSemanticsNodes().isNotEmpty()
                }
                activate("More sharing options")
                LazyComposeActions.replaceText(compose, hasText("Public title"), "Reviewed & public Atom")
                activate("Review public feed entry")
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasText("Reviewed public entry")).fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(before, folder.list()?.toSet().orEmpty())
                val uri = awaitPublicFeedHandoff("application/atom+xml",
                    "Feed file handed to Android for sharing or saving. No feed was hosted or published.") {
                    activate("Export reviewed Atom feed")
                }
                exported = completedPublicFeed(folder, before, "atom", uri)
                val file = requireNotNull(exported)
                assertEquals("application/atom+xml", resolver.getType(uri))
                val beforeRead = file.readBytes()
                val output = requireNotNull(resolver.openInputStream(uri)).use { input -> input.readBytes() }
                assertEquals("Public export: provider byte count", beforeRead.size, output.size)
                assertArrayEquals(beforeRead, output)
                assertArrayEquals("Completed export changed during provider read", beforeRead, file.readBytes())
                val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
                    io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(
                        "create-share-fixture.txt", listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(
                            listOf("create-share-fixture.txt"), original.size.toLong()
                        ) { java.io.ByteArrayInputStream(original) })
                    )
                )
                val hash = TorrentInfo.bdecode(built.torrent).infoHashes().v1.toHex().lowercase(Locale.ROOT)
                val received = (io.github.gamesbyian.chunks.discovery.FeedParser.parse(output) as
                    io.github.gamesbyian.chunks.discovery.FeedParse.Parsed).entries.single()
                assertEquals("Reviewed & public Atom", received.title)
                assertEquals("magnet:?xt=urn:btih:" + hash, received.magnet)
                assertTrue(received.addable)
                assertFalse(received.conflictingIdentity)
                assertNull(received.seeders)
                assertFalse(output.toString(Charsets.UTF_8).contains("fixture-secret"))
                assertFalse(output.toString(Charsets.UTF_8).contains("tracker.example"))
                try {
                    resolver.openFileDescriptor(uri, "rw")?.close()
                    throw AssertionError("Expected read-only Atom feed")
                } catch (_: SecurityException) { }
                assertArrayEquals(original, requireNotNull(resolver.openInputStream(source)).use { it.readBytes() })
                assertNull(LocalEngineHolder.current()?.status(hash))
            }
        } finally {
            exported?.delete()
        }
    }

    @Test fun publicFeedBackgroundCallerStillChecksRetiredAuthorityOnAndroidMainBeforeAnyExport() {
        val bytes = "Public feed authority fixture".toByteArray()
        val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(
                "feed-authority.txt",
                listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(
                    listOf("feed-authority.txt"), bytes.size.toLong()
                ) { java.io.ByteArrayInputStream(bytes) })
            )
        )
        val review = io.github.gamesbyian.chunks.create.PublicShareManifest.review(
            built, false, "Public fixture", "", java.time.Instant.EPOCH
        )
        val folder = OwnedDiagnosticExportProvider.folder(context)
        val before = folder.list()?.toSet().orEmpty()
        val checks = java.util.concurrent.atomic.AtomicInteger()
        val onMain = java.util.concurrent.atomic.AtomicBoolean()
        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Default) {
            assertFalse(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            try {
                io.github.gamesbyian.chunks.create.shareReviewedPublicFeed(
                    context, review, io.github.gamesbyian.chunks.create.PublicShareExportFormat.JSON
                ) {
                    checks.incrementAndGet()
                    onMain.set(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
                    false
                }
                throw AssertionError("Retired public review must not hand off")
            } catch (_: IllegalStateException) {
                // The original review was refused before any private file was prepared.
            }
        }
        assertEquals(1, checks.get())
        assertTrue("The review must be checked on Android's actual main Looper", onMain.get())
        assertEquals(before, folder.list()?.toSet().orEmpty())
    }

}

package io.github.gamesbyian.chunks

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.File
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h2400dp")
class RemoteFilesOnThisDeviceTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val tag = REMOTE_PATHS_TAG
    private val picked = Uri.parse("content://com.example.share/tree/home")
    private val pickerRequest = AtomicInteger(-1)

    @Before fun clean() { context.getSharedPreferences(RemotePathRuleStore.PREFS, 0).edit().clear().commit() }

    /** Reads only; every write a client could take fails the test. */
    private class Client(val torrent: ClientTorrent, val metainfo: ByteArray) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val reads = AtomicInteger()
        @Volatile var readOnMain = false
        override val reportsMetainfo get() = true
        override suspend fun torrent(hash: String): ClientTorrent? {
            reads.incrementAndGet(); readOnMain = readOnMain || android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
            return torrent.takeIf { it.hash == hash }
        }
        override suspend fun metainfo(hash: String) = metainfo.takeIf { hash == torrent.hash }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("no write")
        override suspend fun setStarted(hash: String, started: Boolean) = error("no write")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("no write")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("no write")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("no write")
        override suspend fun recheck(hash: String) = error("no write")
    }

    /** Capture the request so the real registry can deliver the result while the controls are hidden. */
    private val registry = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                check(pickerRequest.compareAndSet(-1, requestCode))
            }
        }
    }

    private fun returnSelectedFolder() {
        val request = pickerRequest.getAndSet(-1)
        check(request >= 0)
        registry.activityResultRegistry.dispatchResult(request, android.app.Activity.RESULT_OK, Intent().setData(picked))
    }

    private fun waitForStatus(text: String) = rule.waitUntil(10_000) {
        rule.onAllNodesWithTag("$tag.status").fetchSemanticsNodes().any { node ->
            node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }?.any { t -> text in t.text } == true
        }
    }

    @Test fun foundFilesAreCopiedToAChosenFolderHere() {
        LocalFolderDeliveries.restart(); StandingFolderDeliveries.restart(); RemoteFolderCopies.restart()
        val bytes = ByteArray(1_500_000).also(Random(8)::nextBytes)
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show",
            listOf(TorrentMetainfoBuilder.Entry(listOf("film.mkv"), bytes.size.toLong()) { bytes.inputStream() }), pieceLength = 16 * 1024))
        val client = Client(ClientTorrent(fx.infoHashV1, "Show", ClientRunState.SEEDING, fx.totalBytes, fx.totalBytes,
            0, 0, "/downloads/tv"), fx.torrent)
        val share = temp.newFolder("server")
        val source = "Show/film.mkv"
        File(share, "tv/$source").apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        val card = temp.newFolder("card")
        val chosen = io.github.gamesbyian.chunks.storage.WritableTreeProvider.install(card)
        assertTrue(RemotePathRuleStore(context).add("studio", RemotePathRule("/downloads", picked.toString(),
            RemotePathRule.Proof(fx.infoHashV1, 1, 2, 1000L))))
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme {
                    RemoteFilesOnThisDevice(fx.infoHashV1, "Studio", "studio", true, client,
                        treeFactory = { _, _ -> FileMappedTree(share) }, copyOwner = DetailCopyOwner("studio", "studio") { true })
                }
            }
        }
        fun click(tag: String) {
            rule.waitUntil(15_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(tag).performClick()
        }
        rule.waitUntil(15_000) { rule.onAllNodesWithText("Find on this device").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Find on this device").performClick()
        click("$REMOTE_COPY_TAG.open")
        rule.onNodeWithTag("$REMOTE_COPY_TAG.confirm").assertIsNotEnabled()
        click("$REMOTE_COPY_TAG.choose")
        registry.activityResultRegistry.dispatchResult(pickerRequest.getAndSet(-1), android.app.Activity.RESULT_OK, Intent().setData(chosen))
        rule.waitUntil(15_000) { rule.onAllNodesWithText("Choose another folder").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("nothing is written before the copy is confirmed", 0, card.list()!!.size)
        rule.onNodeWithTag("$REMOTE_COPY_TAG.confirm").assertIsEnabled()
        click("$REMOTE_COPY_TAG.confirm")
        rule.waitUntil(15_000) { rule.onAllNodesWithText("Clear this result").fetchSemanticsNodes().isNotEmpty() }
        val copied = card.walk().single { it.isFile }
        assertEquals("film.mkv", copied.name)
        assertTrue(bytes.contentEquals(copied.readBytes()))
        click("$REMOTE_COPY_TAG.forget")
        rule.waitUntil(15_000) { rule.onAllNodesWithTag("$REMOTE_COPY_TAG.open").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(copied.isFile)
    }

    @Test fun mappedMediaRequiresFullProofAndExplicitFreshReadBeforeInspectingTracks() {
        val bytes = javaClass.classLoader!!.getResource("media-fixtures/embedded/tracks.mkv")!!.readBytes()
        val sidecar = "<b>Notes</b>\u202E".toByteArray()
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show",
            listOf(TorrentMetainfoBuilder.Entry(listOf("tracks.mkv"), bytes.size.toLong()) { bytes.inputStream() },
                TorrentMetainfoBuilder.Entry(listOf("other.txt"), sidecar.size.toLong()) { sidecar.inputStream() }),
            pieceLength = 16 * 1024))
        val client = Client(ClientTorrent(fx.infoHashV1, "Show", ClientRunState.SEEDING, fx.totalBytes, fx.totalBytes,
            0, 0, "/downloads/tv"), fx.torrent)
        val folder = temp.newFolder("share")
        val file = File(folder, "tv/Show/tracks.mkv")
        file.parentFile!!.mkdirs()
        file.writeBytes(bytes)
        File(folder, "tv/Show/other.txt").writeBytes(sidecar)
        val tree = FileMappedTree(folder)
        val store = RemotePathRuleStore(context)
        assertTrue(store.add("studio", RemotePathRule("/downloads", picked.toString(),
            RemotePathRule.Proof(fx.infoHashV1, 1, 2, 1000L))))
        val owner = DetailCopyOwner("studio") { true }
        rule.setContent {
            ChunksTheme {
                RemoteFilesOnThisDevice(fx.infoHashV1, "Studio", "studio", true, client,
                    treeFactory = { _, _ -> tree }, copyOwner = owner)
            }
        }
        fun waitFor(text: String) = rule.waitUntil(15000) {
            rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        fun click(text: String) { waitFor(text); rule.onNodeWithText(text).performClick() }
        val review = "Review media · Show/tracks.mkv"
        click("Find on this device")
        click("Verify all bytes of Show/other.txt")
        waitFor("Review text · Show/other.txt")
        rule.onNodeWithText(review).assertDoesNotExist()
        click("Compare or copy checksums for this mapped file")
        waitFor("Copy SHA256SUMS for this mapped file")
        tree.opened.clear()
        click("Check every piece")
        click(review)
        assertEquals(2, tree.opened.size)
        click("Read and compare file")
        click("Inspect media")
        waitFor("Show 5 tracks")
        assertEquals(3, tree.opened.size)
        assertEquals("tracks.mkv", tree.opened.last())
        click("Close")
        file.writeBytes(ByteArray(bytes.size))
        click(review)
        click("Read and compare file")
        waitFor("Could not confirm this file. Check every piece again before inspecting it.")
        rule.onNodeWithText("Inspect media").assertDoesNotExist()
        assertEquals(4, tree.opened.size)
        click("Close")
        click("Review text · Show/other.txt")
        assertEquals(4, tree.opened.size)
        click("Read and compare file")
        waitFor("<b>Notes</b>�")
        waitFor("Copy text preview")
        rule.onNodeWithText("Inspect media").assertDoesNotExist()
        assertEquals("other.txt", tree.opened.last())
        click("Close")
        click(review)
        assertTrue(store.remove("studio", "/downloads"))
        click("Read and compare file")
        waitFor("Could not confirm this file. Check every piece again before inspecting it.")
        assertEquals(5, tree.opened.size)
    }

    /** A v2 job's hash is only the client's name for it. The panel reads the exact registration and offers its checked bytes. */
    @Test fun aV2JobIsFoundThroughItsOwnRegistrationAndOffersCheckedBytes() {
        val bytes = ByteArray(40_000) { it.toByte() }
        val made = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("Show",
            listOf(TorrentMetainfoBuilder.Entry(listOf("clip.bin"), bytes.size.toLong()) { bytes.inputStream() }),
            pieceLength = 16 * 1024), true)
        val identity = io.github.gamesbyian.chunks.model.TorrentIdentity(null, made.infoHashV2)
        val locator = requireNotNull(identity.v2).take(40)
        val row = ClientTorrent(locator, "Show", ClientRunState.SEEDING, made.totalBytes, made.totalBytes, 0, 0, "/downloads/tv")
        val client = Client(row.copy(hash = "0".repeat(40)), made.torrent)
        val folder = temp.newFolder("typed-share")
        File(folder, "tv/clip.bin").apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        assertTrue(RemotePathRuleStore(context).add("studio", RemotePathRule("/downloads", picked.toString(),
            RemotePathRule.Proof(locator, 1, 1, 1000L))))
        rule.setContent {
            ChunksTheme {
                RemoteFilesOnThisDevice(locator, "Studio", "studio", true, client, metainfo = { made.torrent },
                    registered = identity, transfer = { row }, treeFactory = { _, _ -> FileMappedTree(folder) },
                    copyOwner = DetailCopyOwner("studio", "studio") { true })
            }
        }
        rule.waitUntil(15_000) { rule.onAllNodesWithText("Check every piece").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Check every piece").performClick()
        waitForStatus("All 3 pieces match the torrent.")
        rule.onNodeWithText("Open, share or save checked bytes · clip.bin").assertExists()
        assertEquals("never looked up by its shortened hash", 0, client.reads.get())
    }

    @Test fun laterPagesAndSearchOpenOnlyTheOriginalProviderNode() {
        val files = (1..23).map { number ->
            val name = if (number == 22) "sequel.mkv" else "episode$number.mkv"
            MappingCheck.Found("Series/$name", MappedTree.Node("$number", name, false, 5,
                "content://example/document/$number", "video/x-matroska"))
        }
        var opened: MappingCheck.Found? = null
        rule.setContent { MappedFileResults(files) { opened = it } }
        rule.onNodeWithText("More mapped files").performClick()
        rule.onNodeWithText("Open Series/episode23.mkv").performClick()
        rule.runOnIdle { assertTrue(opened === files.last()) }
        rule.onNodeWithTag("$tag.search").performTextReplacement("sequel")
        rule.waitUntil(5000) { rule.onAllNodesWithTag("$tag.open").fetchSemanticsNodes().size == 1 }
        rule.onNodeWithTag("$tag.open").performClick()
        rule.runOnIdle { assertTrue(opened === files[21]) }
    }

    @Test fun documentReturnsDuringPrivacyReloadAndNeedsFreshConfirmation() {
        val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384), v2Only = true).torrent
        val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
        val job = io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity(
            requireNotNull(identity.v2).take(40), identity, 42, "/jobs")
        var admitted by mutableStateOf<Boolean?>(true)
        var requests = 0
        var matched: MatchedRunDocument? = null
        TestDocuments.register(picked, bytes)
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme {
                    val picker = rememberRunDocumentPicker(admitted)
                    if (admitted == true) androidx.compose.foundation.layout.Column {
                        val selection = RunWithDocument(picker, job, stop = false, enabled = true, ownerCurrent = { admitted == true }) {
                            assertEquals(job, it.registration)
                            requests++
                        }
                        androidx.compose.runtime.SideEffect { matched = selection }
                    }
                }
            }
        }
        rule.onNodeWithText("Choose matching .torrent").performClick()
        rule.runOnIdle { admitted = null }
        rule.onNodeWithText("Choose matching .torrent").assertDoesNotExist()
        rule.runOnIdle { returnSelectedFolder() }
        rule.waitForIdle()
        assertEquals(0, requests)
        rule.runOnIdle { admitted = true }
        val confirm = "Verify and start with document"
        rule.waitUntil(10_000) { rule.onAllNodes(hasText(confirm)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, requests)
        val retained = rule.runOnIdle { requireNotNull(matched).also { assertTrue(it.current()) } }
        rule.onNodeWithText(confirm).performClick()
        rule.runOnIdle {
            assertEquals(1, requests)
            assertFalse(retained.current())
        }
    }

    /** A button offered before the saved folders are read was taken away again, and a tap on it could be lost. */
    @Test fun setupIsOfferedOnlyOnceTheSavedFoldersAreRead() {
        val read = java.util.concurrent.CountDownLatch(1)
        val slow = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences {
                val saved = super.getSharedPreferences(name, mode)
                return object : android.content.SharedPreferences by saved {
                    override fun getString(key: String?, default: String?) = saved.getString(key, default)
                        .also { check(read.await(30, java.util.concurrent.TimeUnit.SECONDS)) }
                }
            }
        }
        val client = Client(ClientTorrent("a".repeat(40), "Show", ClientRunState.SEEDING, 1, 1, 0, 0, "/downloads/tv"), ByteArray(0))
        rule.setContent {
            ChunksTheme {
                RemoteFilesOnThisDevice("a".repeat(40), "Studio", "qb-studio", current = true, client = client,
                    storeFactory = { RemotePathRuleStore(slow) })
            }
        }
        try {
            rule.onNodeWithText("Checking file access options…").assertExists()
            rule.onNodeWithTag("$tag.setup").assertDoesNotExist()
        } finally { read.countDown() }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("$tag.setup").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Checking file access options…").assertDoesNotExist()
        rule.onNodeWithTag("$tag.setup").performClick()
        rule.onNodeWithTag("$tag.others").assertExists()
    }

    @Test fun aFolderIsSavedOnlyAfterItsPiecesMatchAndEachFindChecksAgain() {
        val files = linkedMapOf("e1.mkv" to ByteArray(60_000).also(Random(1)::nextBytes), "e1.srt" to ByteArray(4_321).also(Random(2)::nextBytes))
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show",
            files.map { (n, b) -> TorrentMetainfoBuilder.Entry(listOf(n), b.size.toLong()) { b.inputStream() } }, pieceLength = 16 * 1024))
        val share = temp.newFolder("share")
        files.forEach { (n, b) -> File(share, "tv/Show/$n").apply { parentFile!!.mkdirs() }.writeBytes(b) }
        val wrong = temp.newFolder("wrong")
        files.forEach { (n, b) -> File(wrong, "tv/Show/$n").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(b.size)) }
        var folder = wrong
        val client = Client(ClientTorrent(fx.infoHashV1, "Show", ClientRunState.SEEDING, fx.totalBytes, fx.totalBytes, 0, 0,
            "/downloads/tv"), fx.torrent)
        val trees = ArrayList<String>()
        var admitted by mutableStateOf<Boolean?>(true)
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme {
                    val picker = rememberRemotePathFolderPicker(admitted)
                    if (admitted == true) RemoteFilesOnThisDevice(fx.infoHashV1, "Studio", "qb-studio", current = true, client = client,
                        treeFactory = { _, uri -> trees += uri; FileMappedTree(folder) }, folderPicker = picker)
                }
            }
        }
        // The saved folder setup is read off the UI thread before its controls appear.
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("$tag.setup").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("$tag.find").assertIsNotEnabled()
        rule.onNodeWithTag("$tag.setup").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("$tag.others").performClick()
        rule.waitUntil(5_000) { client.reads.get() == 1 }
        rule.onNodeWithTag("$tag.test").assertIsNotEnabled()
        rule.onNodeWithTag("$tag.root").performTextReplacement("/downloads")
        rule.onNodeWithTag("$tag.choose").assertHeightIsAtLeast(48.dp).performClick()
        rule.runOnIdle { admitted = null }
        rule.onNodeWithTag(tag).assertDoesNotExist()
        rule.runOnIdle { returnSelectedFolder() }
        assertEquals(RemotePathRuleStore.Read.Rules(emptyList()), RemotePathRuleStore(context).read("qb-studio"))
        rule.runOnIdle { admitted = true }
        rule.onNodeWithTag("$tag.test").assertIsEnabled().assertHeightIsAtLeast(48.dp)

        // A folder with the same names but other bytes is refused and nothing is saved.
        rule.onNodeWithTag("$tag.test").performClick()
        waitForStatus("Not saved.")
        waitForStatus("do not match this torrent")
        assertEquals(RemotePathRuleStore.Read.Rules(emptyList()), RemotePathRuleStore(context).read("qb-studio"))
        assertTrue(rule.onAllNodesWithTag("$tag.open").fetchSemanticsNodes().isEmpty())

        folder = share
        rule.onNodeWithTag("$tag.test").performClick()
        waitForStatus("Saved.")
        val saved = (RemotePathRuleStore(context).read("qb-studio") as RemotePathRuleStore.Read.Rules).rules.single()
        assertEquals("/downloads", saved.remoteRoot); assertEquals(picked.toString(), saved.treeUri)
        assertEquals(fx.infoHashV1, saved.proof.infoHash)
        assertEquals(listOf(picked.toString(), picked.toString()), trees)
        assertEquals("another client has no folders", RemotePathRuleStore.Read.Rules(emptyList()), RemotePathRuleStore(context).read("qb-other"))

        rule.onAllNodesWithTag("$tag.open")[0].assertHeightIsAtLeast(48.dp).performClick()
        val app = shadowOf(context as Application)
        rule.waitUntil(5_000) { app.peekNextStartedActivity() != null }
        val opened = app.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertTrue(opened.data.toString().endsWith("tv/Show/e1.mkv"))
        assertTrue(opened.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

        folder = wrong
        rule.onAllNodesWithTag("$tag.open")[0].performClick()
        waitForStatus("Could not confirm the mapped file")
        assertEquals(null, app.peekNextStartedActivity())
        folder = share

        // Find repeats the proof each time: the folder changing under the rule is caught.
        rule.onNodeWithTag("$tag.find").assertIsEnabled().performClick()
        waitForStatus("Found 2 files here")
        File(share, "tv/Show/e1.srt").writeBytes(ByteArray(4_321))
        rule.onNodeWithTag("$tag.find").performClick()
        waitForStatus("do not match this torrent")
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("$tag.open").fetchSemanticsNodes().isEmpty() }

        rule.onNodeWithTag("$tag.remove").assertHeightIsAtLeast(48.dp).performClick()
        waitForStatus("no longer mapped")
        assertEquals(RemotePathRuleStore.Read.Rules(emptyList()), RemotePathRuleStore(context).read("qb-studio"))
        assertTrue("client reads stay off the main thread", !client.readOnMain)
    }

    @Test fun anActualPrivacyDenialDiscardsTheDraftAndTheOutstandingPickerResult() {
        var admitted by mutableStateOf<Boolean?>(true)
        lateinit var picker: RemotePathFolderPicker
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                picker = rememberRemotePathFolderPicker(admitted)
            }
        }
        rule.runOnIdle {
            picker.draft.expanded = true
            picker.draft.remoteRoot = "/downloads"
            picker.choose()
            admitted = false
        }
        rule.runOnIdle {
            returnSelectedFolder()
            admitted = true
        }
        rule.runOnIdle {
            assertFalse(picker.draft.expanded)
            assertEquals("", picker.draft.remoteRoot)
            assertNull(picker.draft.tree)
        }
    }
}

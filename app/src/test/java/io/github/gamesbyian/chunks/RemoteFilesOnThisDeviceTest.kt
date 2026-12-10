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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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
        rule.onNodeWithTag("$tag.find").assertIsNotEnabled()
        rule.onNodeWithTag("$tag.setup").assertHeightIsAtLeast(48.dp).performClick()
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
        val opened = shadowOf(context as Application).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertTrue(opened.data.toString().endsWith("tv/Show/e1.mkv"))
        assertTrue(opened.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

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

    @Test fun theMappedFileCanShowTechnicalFactsUntilItsDetailsOwnerIsLost() {
        val header = checkNotNull(javaClass.classLoader?.getResource("media-fixtures/embedded/tracks.mkv")).readBytes()
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("movie.mkv",
            listOf(TorrentMetainfoBuilder.Entry(listOf("movie.mkv"), header.size.toLong()) { header.inputStream() })))
        val folder = temp.newFolder("mapped-movie")
        File(folder, "movie.mkv").writeBytes(header)
        val tree = FileMappedTree(folder)
        val client = Client(ClientTorrent(fx.infoHashV1, "movie.mkv", ClientRunState.SEEDING,
            fx.totalBytes, fx.totalBytes, 0, 0, "/downloads"), fx.torrent)
        context.contentResolver.takePersistableUriPermission(picked, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val store = RemotePathRuleStore(context)
        assertTrue(store.add("qb-studio", RemotePathRule("/downloads", picked.toString(),
            RemotePathRule.Proof(fx.infoHashV1, 1, 1, 500L))))
        var current by mutableStateOf(true)
        val owner = DetailCopyOwner("exact-mapped-profile") { current }
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ChunksTheme {
                    RemoteFilesOnThisDevice(fx.infoHashV1, "Studio", "qb-studio", current, client,
                        treeFactory = { _, _ -> tree }, copyOwner = owner.takeIf { current })
                }
            }
        }
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Studio's /downloads is a folder on this device", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("$tag.find").assertIsEnabled().performClick()
        waitForStatus("Found 1 file here")
        val beforeInspection = tree.opened.size
        rule.onNodeWithText("Media details for movie.mkv").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Inspect media").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("Opening the review does not read the file again", beforeInspection, tree.opened.size)
        rule.onNodeWithText("Inspect media").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Matroska", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(tree.opened.size > beforeInspection)
        rule.onNodeWithText("Copy displayed media details").assertExists()
        rule.runOnIdle { current = false }
        rule.onNodeWithText("Matroska", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Copy displayed media details").assertDoesNotExist()
        rule.runOnIdle { current = true }
        rule.onNodeWithText("Matroska", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Media details for movie.mkv").assertDoesNotExist()
    }
}

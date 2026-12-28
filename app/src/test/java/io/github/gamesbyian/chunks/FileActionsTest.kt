package io.github.gamesbyian.chunks

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.util.Random
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Setting up a client's file access once, in settings or over the file that needs it, and then using its files. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w392dp-h1600dp-xhdpi")
class FileActionsTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app get() = shadowOf(context as Application)
    private val tag = REMOTE_PATHS_TAG
    private val privacy = "file-actions-test"
    private val names = linkedMapOf("A film & more.mkv" to ByteArray(40_000).also(Random(3)::nextBytes), "Notes.txt" to ByteArray(30_000).also(Random(4)::nextBytes))
    private val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Film",
        names.map { (path, b) -> TorrentMetainfoBuilder.Entry(listOf(path), b.size.toLong()) { b.inputStream() } }, pieceLength = 16 * 1024))
    private val web = FakeWebServer(linkedMapOf("/me/Film/A%20film%20%26%20more.mkv" to names.values.first(), "/me/Film/Notes.txt" to names.values.last()))
    private val basic = "Basic " + java.util.Base64.getEncoder().encodeToString("me:pw".toByteArray())

    @Before fun clean() {
        context.getSharedPreferences(RemotePathRuleStore.PREFS, 0).edit().clear().commit()
        listOf("video/x-matroska", "text/plain").forEach { FileApps.forget(context, it) }
        WebFolderReadRoutes.server = { web.reader() }
    }
    @After fun reset() {
        (RemotePathRuleStore(context).read("box") as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty().forEach {
            signOutServerRoute(it.treeUri); KeptServerSignIns.forget(context, it.treeUri) }
        WebFolderReadRoutes.server = { WebFolderReader() }
        LocalPayloadAccess.revokeAll(context)
    }

    private inner class Client : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        override val reportsMetainfo get() = true
        private val row = ClientTorrent(fx.infoHashV1, "Film", ClientRunState.SEEDING, fx.totalBytes, fx.totalBytes, 0, 0, "/home/me/downloads")
        override suspend fun torrent(hash: String) = row.takeIf { it.hash == hash }
        /** As rTorrent lists a transfer with a folder of its own. */
        override suspend fun torrents() = listOf(row.copy(downloadDirectory = "/home/me/downloads/Film"))
        override suspend fun metainfo(hash: String) = fx.torrent
        override suspend fun files(hash: String) = names.entries.mapIndexed { i, (path, b) ->
            ClientFile(i, "Film/$path", b.size.toLong(), b.size.toLong(), ClientFilePriority.NORMAL) }
        override suspend fun session() = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("no write")
        override suspend fun setStarted(hash: String, started: Boolean) = error("no write")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("no write")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("no write")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("no write")
        override suspend fun recheck(hash: String) = error("no write")
    }

    private fun shows(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun await(text: String) = rule.waitUntil("shows \"$text\"", 10_000) { shows(text) }
    private fun awaitTag(name: String) = rule.waitUntil("has $name", 10_000) { rule.onAllNodesWithTag(name).fetchSemanticsNodes().isNotEmpty() }
    private fun shoot(node: SemanticsNodeInteraction, name: String) = node.captureRoboImage("build/chunks-visual/files-$name.png")
    private fun rules() = (RemotePathRuleStore(context).read("box") as RemotePathRuleStore.Read.Rules).rules

    private fun settings() {
        val client = Client()
        rule.setContent { ChunksTheme(AppTheme.DARK) { Surface(color = ChunksColors.Background) {
            var open by remember { mutableStateOf(false) }
            Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
                FileAccessSection("box", open, { open = !open }, saved = { _, _ -> FileAccessClient("Seedbox", client) { client.metainfo(it) } })
            }
        } } }
    }

    private fun fill(address: String, user: String = "", password: String = "") {
        awaitTag("$tag.web")
        rule.onNodeWithTag("$tag.web").performScrollTo().performClick()
        rule.onNodeWithTag("$tag.web.folder").performTextReplacement(address)
        if (user.isEmpty()) return
        rule.onNodeWithTag("$tag.web.user").performTextReplacement(user)
        rule.onNodeWithTag("$tag.web.password").performTextReplacement(password)
    }

    @Test fun aClientsSettingsSetUpTestChangeAndRemoveItsFileAccess() {
        web.needs = basic
        settings()
        await("Not set up")
        rule.onNodeWithText("File access").performClick()
        awaitTag("$tag.setup")
        rule.onNodeWithTag("$tag.setup").performClick()
        await("/home/me/downloads")
        fill("https://box.example/me/?sort=name", "me", "wrong")
        shoot(rule.onRoot(), "settings-setup")
        rule.onNodeWithTag("$tag.web.test").performClick()
        await("Not saved.")
        assertEquals(emptyList<RemotePathRule>(), rules())
        rule.onNodeWithTag("$tag.web.password").performTextReplacement("pw")
        rule.onNodeWithTag("$tag.web.test").performClick()
        await("Saved.")
        val saved = rules().single()
        assertEquals("/home/me/downloads", saved.remoteRoot)
        assertFalse("pw" in saved.treeUri.removePrefix(WebFolder.PREFIX))
        await("Web address")
        shoot(rule.onRoot(), "settings-saved")
        rule.onNodeWithTag("$tag.retest").assertHeightIsAtLeast(48.dp).performScrollTo().performClick()
        await("It works.")

        // A change is saved only when it is proved. The old one stays until then.
        rule.onNodeWithTag("$tag.edit").performScrollTo().performClick()
        awaitTag("$tag.web.folder")
        rule.onNodeWithTag("$tag.web.folder").performTextReplacement("https://box.example/other/")
        rule.onNodeWithTag("$tag.web.password").performTextReplacement("pw")
        rule.onNodeWithTag("$tag.web.test").performClick()
        await("Not saved.")
        assertEquals(listOf(saved), rules())
        web.files.keys.toList().forEach { web.files[it.replace("/me/", "/other/")] = web.files.getValue(it) }
        rule.onNodeWithTag("$tag.web.password").performTextReplacement("pw")
        rule.onNodeWithTag("$tag.web.test").performClick()
        await("Saved.")
        assertEquals("https://box.example/other/", WebFolder.of(rules().single().treeUri)!!.base)
        assertFalse("the replaced one is signed out", serverSignedIn(saved.treeUri))
        rule.onNodeWithTag("$tag.remove").performScrollTo().performClick()
        await("no longer mapped")
        assertEquals(emptyList<RemotePathRule>(), rules())
    }

    private fun files(protect: Boolean = false) {
        if (protect) assertTrue(TransferPrivacyPolicyStore(context).setMode(privacy, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
        rule.setContent { ChunksTheme(AppTheme.DARK) { Surface(color = ChunksColors.Background) {
            val client = remember { Client() }
            RemoteFileActions("box", "Seedbox", fx.infoHashV1, client, current = true, owner = remember { DetailCopyOwner(Any(), privacyScope = privacy) { true } }) {
                Column(Modifier.padding(12.dp)) {
                    names.entries.forEachIndexed { i, (path, b) -> androidx.compose.foundation.layout.Row {
                        Text(path, Modifier.weight(1f)); FileActionsButton(ListedFile(i, "Film/$path", b.size.toLong(), if (i == 0) null else b.size.toLong())) } }
                    FileActionsButton(ListedFile(9, "Film/later.mkv", 100, 5))
                }
            }
        } } }
    }
    private fun use(index: Int, use: FileUse) {
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.$index").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.${use.name}").performClick()
    }
    private fun started(): Intent {
        rule.waitUntil(10_000) { app.peekNextStartedActivity() != null }
        return app.nextStartedActivity
    }
    private fun player(label: String, name: String, mime: String, scheme: String = "content") {
        val component = ComponentName("com.example.$name", "com.example.$name.Play")
        shadowOf(context.packageManager).apply {
            addOrUpdateActivity(ActivityInfo().apply { packageName = component.packageName; this.name = component.className
                exported = true; nonLocalizedLabel = label; applicationInfo = android.content.pm.ApplicationInfo().also { it.packageName = component.packageName } })
            addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT); addDataScheme(scheme); addDataType(mime) })
        }
    }

    @Test fun openingBeforeSetupAsksForItOnceAndReturnsToTheFile() {
        files()
        use(0, FileUse.OPEN)
        await("no way to read its files yet")
        rule.onNodeWithTag("$tag.setup").performClick()
        await("/home/me/downloads")
        fill("https://box.example/me/")
        shoot(rule.onNode(isDialog()), "setup-over-file")
        rule.onNodeWithTag("$tag.web.test").performScrollTo().performClick()
        await("Saved.")
        assertNull(app.peekNextStartedActivity())
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.again").performClick()
        val opened = started()
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("no app reads the web address itself, so Chunks reads it", "content", opened.data!!.scheme)
        assertTrue(opened.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals("video/x-matroska", opened.type)
        assertEquals(null, opened.component)
        assertTrue("nothing was downloaded whole", web.sent < 300_000)
    }

    private fun setUp(user: String = "", password: String = "") {
        val folder = (WebFolder.review("https://box.example/me/", user) as WebFolder.Review.Folder).folder
        assertTrue(signInServerRoute(folder.encode(), password))
        assertTrue(RemotePathRuleStore(context).add("box", RemotePathRule("/home/me/downloads", folder.encode(), RemotePathRule.Proof(fx.infoHashV1, 2, 2, 1))))
    }

    @Test fun aPublicFolderIsPlayedByItsOwnAddressAndAnAccountNeverLeavesChunks() {
        player("Player", "player", "video/*", "https")
        setUp()
        files()
        use(0, FileUse.OPEN)
        assertEquals("https://box.example/me/Film/A%20film%20%26%20more.mkv", started().data.toString())
        use(0, FileUse.LINK)
        await("Whoever has this link can read the file.")
        assertEquals("https://box.example/me/Film/A%20film%20%26%20more.mkv",
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun anAccountIsKeptOutOfWhatOtherAppsGetAndARefusedOneAsksAgain() {
        web.needs = basic
        player("Player", "player", "video/*", "https")
        setUp("me", "pw")
        files()
        use(0, FileUse.OPEN)
        val opened = started()
        assertEquals("content", opened.data!!.scheme)
        assertFalse("box.example" in opened.toUri(0) || "pw" in opened.data.toString())
        web.needs = "changed"
        use(0, FileUse.SHARE)
        await("refused the sign-in")
        rule.onNodeWithTag("$tag.signin.password").assertIsEnabled()
        assertNull(app.peekNextStartedActivity())
    }

    @Test fun aChosenAppIsUsedForItsKindUntilItIsGone() {
        player("Good player", "good", "video/*"); player("Reader", "reader", "text/*")
        setUp()
        files()
        use(0, FileUse.OPEN_WITH)
        await("Good player")
        assertFalse("only apps for this kind", shows("Reader"))
        shoot(rule.onNode(isDialog()), "open-with")
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.always").performClick()
        rule.onNodeWithText("Good player").performClick()
        assertEquals("com.example.good", started().component!!.packageName)
        use(0, FileUse.OPEN)
        assertEquals("com.example.good", started().component!!.packageName)
        use(1, FileUse.OPEN)
        assertEquals("other kinds are not affected", null, started().component)
        shadowOf(context.packageManager).removeActivity(ComponentName("com.example.good", "com.example.good.Play"))
        use(0, FileUse.OPEN)
        assertEquals(null, started().component)
    }

    @Test fun unfinishedGoneAndProtectedFilesSaySoAndPropertiesNeedNothing() {
        setUp()
        files(protect = true)
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.9").performClick()
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.OPEN").assertIsNotEnabled()
        shoot(rule.onNodeWithText("Properties"), "menu-row")
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.PROPERTIES").performClick()
        await("Film")
        rule.onNodeWithText("Close").performClick()
        use(0, FileUse.OPEN)
        await("unlocked without protection")
        assertNull(app.peekNextStartedActivity())
        rule.onNodeWithText("Close").performClick()
        web.files.remove("/me/Film/Notes.txt")
        use(1, FileUse.DOWNLOAD)
        awaitTag("$FILE_ACTIONS_TAG.notice")
    }
}

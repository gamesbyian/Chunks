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
import androidx.compose.ui.test.hasScrollAction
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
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

    @Test fun remoteFileDialogKeepsTheActionsOfEachEntryPoint() {
        val openWithApps = mutableStateOf(true)
        val file = RemoteHandoffFile("Film/Notes.txt", 40L, null, privacy, { true }) {
            error("A dialog review must not read payload bytes")
        }
        rule.setContent {
            ChunksTheme {
                if (openWithApps.value) RemoteFileHandoffDialog(file, "Seedbox") {}
                else RemoteFileDownloadDialog(file, "Seedbox") {}
            }
        }
        await("Use Notes.txt")
        rule.onNodeWithText("Open with…").assertExists()
        rule.onNodeWithText("Share…").assertExists()
        rule.onNodeWithText("Save a copy to Downloads").assertExists()
        rule.runOnIdle { openWithApps.value = false }
        await("Download Notes.txt")
        rule.onNodeWithText("Open with…").assertDoesNotExist()
        rule.onNodeWithText("Share…").assertDoesNotExist()
        rule.onNodeWithText("Save a copy to Downloads").assertExists()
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

    private fun settings(client: TorrentClient = Client()) {
        rule.setContent { ChunksTheme(AppTheme.DARK) { Surface(color = ChunksColors.Background) {
            var open by remember { mutableStateOf(false) }
            Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
                FileAccessSection("box", open, { open = !open }, saved = { _, _ -> FileAccessClient("Seedbox", client) { client.metainfo(it) } })
            }
        } } }
    }

    private fun fill(address: String, user: String = "", password: String = "") {
        awaitTag("$tag.web.folder")
        rule.onNodeWithTag("$tag.web.folder").performScrollTo().performTextReplacement(address)
        if (user.isEmpty()) return
        rule.onNodeWithTag("$tag.web.user").performTextReplacement(user)
        rule.onNodeWithTag("$tag.web.password").performTextReplacement(password)
    }

    @Test fun aClientsSettingsSetUpTestChangeAndRemoveItsFileAccess() {
        web.needs = basic
        val exact = Client()
        val unusedReads = java.util.concurrent.atomic.AtomicInteger()
        val client = object : TorrentClient by exact {
            override suspend fun torrents(): List<ClientTorrent> {
                val first = exact.torrents().single()
                val larger = requireNotNull(first.totalBytes) + 1
                return listOf(first, first.copy(hash = "b".repeat(40), totalBytes = larger, completedBytes = larger))
            }

            override suspend fun torrent(hash: String): ClientTorrent? {
                if (hash != fx.infoHashV1) unusedReads.incrementAndGet()
                return exact.torrent(hash)
            }
        }
        settings(client)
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
        await("Open and stream: Ready · Find moved files: Setup needed")
        rule.onNodeWithText("https://box.example", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("$tag.advanced").performScrollTo().performClick()
        awaitTag("$tag.retest")
        shoot(rule.onRoot(), "settings-saved")
        rule.onNodeWithTag("$tag.retest").assertHeightIsAtLeast(48.dp).performScrollTo().performClick()
        await("It works.")
        assertEquals("A matching folder needs only the first transfer’s exact read", 0, unusedReads.get())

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

    private fun files(protect: Boolean = false, label: String = "Seedbox", text: Float = 1f, theme: AppTheme = AppTheme.DARK) {
        if (protect) assertTrue(TransferPrivacyPolicyStore(context).setMode(privacy, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
        rule.setContent { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, text)) { ChunksTheme(theme) { Surface(color = ChunksColors.Background) {
            val client = remember { Client() }
            RemoteFileActions("box", label, fx.infoHashV1, client, current = true, owner = remember { DetailCopyOwner(Any(), privacyScope = privacy) { true } }) {
                Column(Modifier.padding(12.dp)) {
                    names.entries.forEachIndexed { i, (path, b) -> androidx.compose.foundation.layout.Row {
                        Text(path, Modifier.weight(1f)); FileActionsButton(ListedFile(i, "Film/$path", b.size.toLong(), if (i == 0) null else b.size.toLong())) } }
                    FileActionsButton(ListedFile(9, "Film/later.mkv", 100, 5))
                }
            }
        } } } }
    }
    private fun use(index: Int, use: FileUse) {
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.$index").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.${use.name}").performClick()
    }
    private fun started(): Intent {
        rule.waitUntil(10_000) { app.peekNextStartedActivity() != null }
        return app.nextStartedActivity
    }
    private fun icon(app: String, icon: android.graphics.drawable.Drawable) =
        shadowOf(context.packageManager).addActivityIcon(ComponentName("com.example.$app", "com.example.$app.Play"), icon)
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
        await("Set up streaming")
        await("Chunks needs to reach its downloads folder")
        await("/home/me/downloads")
        fill("https://box.example/me/")
        shoot(rule.onNode(isDialog()), "setup-over-file")
        rule.onNodeWithTag("$tag.web.test").performScrollTo().performClick()
        val opened = started()
        rule.waitForIdle()
        assertNull("the request is carried out once", app.peekNextStartedActivity())
        assertTrue("its setup is gone", rule.onAllNodesWithTag("$FILE_ACTIONS_TAG.setup").fetchSemanticsNodes().isEmpty())
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("no app reads the web address itself, so Chunks reads it", "content", opened.data!!.scheme)
        assertTrue(opened.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals("video/x-matroska", opened.type)
        assertEquals(null, opened.component)
        assertTrue("nothing was downloaded whole", web.sent < 300_000)
    }

    @Test @Config(sdk = [35], qualifiers = "w392dp-h800dp-xhdpi")
    fun aLongAddressNeverFillsTheSetupAndEveryActionCanBeReached() {
        files(label = "Remote · reader @ https://seedbox-17.a-rather-long-provider-name.example:8443/reader/rutorrent/plugins/httprpc/action.php")
        use(0, FileUse.OPEN)
        await("seedbox-17.a-rather-long-provider-name.example")
        assertFalse("the control address stays out of it", shows("action.php"))
        apart("setup-long-address")
        rule.onNodeWithTag("$tag.others").performScrollTo().performClick()
        for (each in listOf("$tag.sftp", "$tag.webdav", "$tag.choose")) rule.onNodeWithTag(each).performScrollTo().assertHeightIsAtLeast(48.dp)
        apart("setup-others")
    }

    @Test @Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi")
    fun setupAndChooserStayUsableOnASmallScreenWithVeryLargeText() {
        player("Good player", "good", "video/*")
        files(text = 2f, theme = AppTheme.LIGHT)
        use(0, FileUse.OPEN_WITH)
        await("/home/me/downloads")
        apart("setup-320-200pct")
        fill("https://box.example/me/")
        rule.onNodeWithTag("$tag.web.test").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        await("Stream with")
        await("Good player")
        assertNull("the chooser that was asked for, not a launch", app.peekNextStartedActivity())
        apart("stream-with-320-200pct")
    }

    /** The dialog's own actions neither cover each other nor its content. */
    private fun apart(name: String) {
        rule.waitForIdle()
        shoot(rule.onNode(isDialog()), name)
        val actions = listOf("Select text", "Not now", "Close", "Try again").flatMap { rule.onAllNodesWithText(it).fetchSemanticsNodes() }.map { it.boundsInRoot }
        assertTrue(actions.size >= 2)
        for ((i, a) in actions.withIndex()) for (b in actions.drop(i + 1)) assertFalse("$a over $b", a.overlaps(b))
        val body = rule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().map { it.boundsInRoot }.first { it.height > 100 }
        for (a in actions) assertTrue("$body over $a", body.bottom <= a.top + 1)
    }

    @Test fun aClientsOwnSignInIsOfferedOnlyForItsOwnServerAndOnlyWhenChosen() {
        val login = io.github.gamesbyian.chunks.rpc.RemoteCredentials("https://box.example/RPC2", "me", "pw")
        fun at(address: String) = (WebFolder.review(address, "") as WebFolder.Review.Folder).folder
        assertTrue(sameServer(login, at("https://box.example/me/")))
        assertTrue(sameServer(login, at("https://BOX.example:443/")))
        for (other in listOf("https://box.example:8443/me/", "https://files.box.example/me/", "https://example/me/")) assertFalse(other, sameServer(login, at(other)))
        assertFalse("never from a client reached without encryption",
            sameServer(io.github.gamesbyian.chunks.rpc.RemoteCredentials("http://box.example/RPC2", "me", "pw"), at("https://box.example/me/")))
        val sent = ArrayList<Pair<String?, String>>()
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            WebFolderReadSetup(true, "", "", "Seedbox", login) { route, secret -> sent += WebFolder.of(route)?.user to secret }
        } } }
        rule.onNodeWithTag("$tag.web.folder").performTextReplacement("https://elsewhere.example/me/")
        rule.onNodeWithTag("$tag.web.own").assertDoesNotExist()
        rule.onNodeWithTag("$tag.web.folder").performTextReplacement("https://box.example/me/")
        rule.onNodeWithTag("$tag.web.test").performClick()
        rule.onNodeWithTag("$tag.web.own").performClick()
        rule.onNodeWithTag("$tag.web.test").performClick()
        // Another address starts without it again.
        rule.onNodeWithTag("$tag.web.folder").performTextReplacement("https://box.example/other/")
        rule.onNodeWithTag("$tag.web.test").performClick()
        rule.waitForIdle()
        assertEquals(listOf<Pair<String?, String>>("" to "", "me" to "pw", "" to ""), sent)
    }

    @Test fun clientsAreNamedShortly() {
        assertEquals("Wood", shortClientName("Remote · Wood"))
        assertEquals("Wood", shortClientName("Wood"))
        assertEquals("box.example", shortClientName("Remote · me @ https://box.example/RPC2"))
        assertEquals("box.example", shortClientName("https://box.example/RPC2"))
    }

    @Test fun changingTheFileOwnerCancelsItsInFlightRead() {
        val owner = mutableStateOf("first")
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val old = FileSource("first client", remote = true, read = {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        })
        val current = FileSource("second client", remote = true, read = {
            FileReading.Refused("Second client was read.")
        })
        val file = ListedFile(0, "Film.mkv", 100, 100)
        rule.setContent {
            ChunksTheme {
                FileActionsHost(if (owner.value == "first") old else current, owner.value) {
                    FileActionsButton(file)
                }
            }
        }
        use(0, FileUse.OPEN)
        rule.waitUntil(10_000) { started.isCompleted }
        rule.runOnIdle { owner.value = "second" }
        rule.waitUntil(10_000) { cancelled.isCompleted }
        use(0, FileUse.OPEN)
        await("Second client was read.")
    }

    @Test fun anotherAppsIconKeepsItsColoursAndProportionsInsideOneSteadyOutline() {
        val red = android.graphics.drawable.ColorDrawable(android.graphics.Color.RED)
        val adaptive = AppIcons.draw(android.graphics.drawable.AdaptiveIconDrawable(red, null), 80)!!
        assertEquals("an adaptive icon fills its outline", android.graphics.Color.RED, adaptive.getPixel(1, 1))
        val wide = android.graphics.drawable.GradientDrawable().apply { setColor(android.graphics.Color.BLUE); setSize(200, 100) }
        val legacy = AppIcons.draw(wide, 80)!!
        assertEquals("another one is whole, with room round it", 0, legacy.getPixel(2, 40))
        assertEquals(android.graphics.Color.BLUE, legacy.getPixel(40, 40))
        assertEquals("and is not stretched", 0, legacy.getPixel(40, 20))
        assertNull(AppIcons.read(context, ComponentName("gone.app", "gone.app.Play"), 80))
        val one = AppIcons.outline(ComponentName("a.b", "a.b.Play"))
        assertEquals("one app, one outline", one, AppIcons.outline(ComponentName("a.b", "a.b.Other")))
        assertFalse(one == AppIcons.outline(ComponentName("a.c", "a.b.Play")))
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
        icon("good", android.graphics.drawable.AdaptiveIconDrawable(android.graphics.drawable.ColorDrawable(0xFFFF8800.toInt()), null))
        setUp()
        files()
        use(0, FileUse.OPEN_WITH)
        await("Good player")
        assertFalse("only apps for this kind", shows("Reader"))
        assertEquals("the app's own icon beside its name", 1, rule.onAllNodesWithTag("app-mark", useUnmergedTree = true).fetchSemanticsNodes().size)
        shoot(rule.onNode(isDialog()), "open-with")
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.always").performClick()
        rule.onNodeWithText("Good player").performClick()
        assertEquals("com.example.good", started().component!!.packageName)
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.0").performClick()
        await("Stream in Good player")
        shoot(rule.onNodeWithTag("$FILE_ACTIONS_TAG.OPEN"), "stream-in")
        rule.onNodeWithTag("$FILE_ACTIONS_TAG.OPEN").performClick()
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

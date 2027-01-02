package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LocalFolderDeliveryPanelTest {
    @get:Rule val compose = createComposeRule()
    private val hash = "a".repeat(40)
    private val app get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private class Keys : SealingKeys {
        private val secret = javax.crypto.spec.SecretKeySpec(ByteArray(32) { (it * 5 + 3).toByte() }, "AES")
        override fun encryptionKey() = secret
        override fun decryptionKey(): javax.crypto.SecretKey? = secret
        override fun erase() = Unit
    }

    @Before fun clean() { LocalFolderDeliveries.restart(); LocalFolderDeliveries.keys = Keys() }
    @After fun forget() {
        LocalFolderDeliveries.rules.keys.toList().forEach { LocalFolderDeliveries.forget(app, it) }
        LocalFolderDeliveries.restart()
        StandingFolderDeliveries.restart()
    }

    private fun row(progress: Int) = LocalTransferStatus(infoHash = hash, name = "Show", state = LocalTransferState.DOWNLOADING,
        stopped = false, progressPpm = progress, wantedBytes = 10, doneBytes = 5, payloadDownloadedBytes = 0,
        payloadUploadedBytes = 0, peers = 0, metadataKnown = true,
        savePath = "/tmp", error = null, addedAtEpochMillis = 7, nativeReviewToken = "token")

    private fun type(tag: String, value: String) =
        compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.$tag").performScrollTo().performTextReplacement(value)

    @Test fun replacingOrFinishingAWebSignInRetiresTheExactInMemoryGrant() {
        val route = LocalFolderDeliveries.DavRoute("https://dav.example/collection/", "fixture").encode()
        val rule = FolderDeliveryRecord.Rule("reviewed-delivery", hash, null, route, "Completed",
            unmetered = false, charging = false)
        assertTrue(LocalFolderDeliveries.confirm(app, rule, "first", keepPassword = false))
        val first = requireNotNull(LocalFolderDeliveries.serverSignIn(app, rule))
        assertTrue(first.live())
        assertTrue(LocalFolderDeliveries.signIn(app, rule.owner, "second"))
        assertFalse(first.live())
        val current = requireNotNull(LocalFolderDeliveries.serverSignIn(app, rule))
        assertTrue(current.live())

        LocalFolderDeliveries.finished(app, rule.copy(id = "unrelated"))
        assertTrue(current.live())
        LocalFolderDeliveries.finished(app, rule)
        assertFalse(current.live())
        assertEquals(null, LocalFolderDeliveries.serverSignIn(app, rule))
    }

    @Test fun editingTheDestinationReplansNamesWithoutReadingTheTransferAgain() {
        val folder = mutableStateOf("Season 02")
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val source = {
            reads.incrementAndGet()
            listOf("x.1x05.mkv")
        }
        compose.setContent { ChunksTheme { DeliveryNames(true, "plex-preview", folder.value, source) {} } }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("No file here needs another name.").fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { folder.value = "Season 01" }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("x.1x05.mkv → x.s01e05.mkv").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, reads.get())
    }

    @Test fun theMostSpecificStandingRuleSetsUpOneDeliveryAndRemovalEndsIt() {
        StandingFolderDeliveries.restart()
        fun route(folder: String) = requireNotNull(WebDavReadRoutes.route("https://nas.example/$folder/", "me"))
        val place = LocalArchiveRule.Place(LocalPlaceKind.APP_STORAGE, "/tmp")
        val films = LocalArchiveRule.Collection("Films")
        val wide = StandingFolderDeliveries.Standing(route("all"), null, unmetered = true, charging = false)
        val near = StandingFolderDeliveries.Standing(route("tmp"), place, unmetered = false, charging = true)
        val named = StandingFolderDeliveries.Standing(route("films"), films, unmetered = false, charging = false)
        listOf(wide, near, named).forEach { assertTrue(StandingFolderDeliveries.add(app, it, "secret")) }
        fun one(n: Int, path: String, name: String = "Show") = row(500_000).copy(infoHash = "%040x".format(n), savePath = path, name = name)
        val film = one(1, "/tmp")
        assertTrue(TransferCollectionStore(app).add(TransferCollectionStore.LOCAL_ENGINE_SCOPE, film.localRecordIdentity(), "Films"))
        val rows = listOf(film, one(2, "/tmp/sub"), one(3, "/other", "a/b"), one(4, "/other", ".."), one(5, "/other", "AB"),
            // Data that was only checked, and a finished transfer from before.
            one(6, "/other").copy(state = io.github.gamesbyian.chunks.engine.LocalTransferState.SEEDING, progressPpm = 1_000_000,
                doneBytes = row(500_000).wantedBytes, payloadDownloadedBytes = 0, addedAtEpochMillis = System.currentTimeMillis()),
            one(7, "/other").copy(state = io.github.gamesbyian.chunks.engine.LocalTransferState.SEEDING, progressPpm = 1_000_000,
                doneBytes = row(500_000).wantedBytes, payloadDownloadedBytes = 5))
        StandingFolderDeliveries.arm(app, rows) { true }
        val made = LocalFolderDeliveries.rules.values.associateBy { it.hash.toInt(16) }
        assertEquals(mapOf(1 to named.id, 2 to near.id, 3 to wide.id, 4 to wide.id, 5 to wide.id), made.mapValues { it.value.standing })
        assertEquals(listOf("Show", "Show", "ab", rows[3].infoHash, "AB (00000000)"), (1..5).map { made.getValue(it).folder })
        assertTrue(made.getValue(2).charging && made.getValue(3).unmetered)
        // Everything saved reads back, and an ended delivery stays ended.
        val saved = StandingFolderDeliveries.rules
        assertEquals(saved, StandingFolderDeliveries.decode(StandingFolderDeliveries.encode(saved!!)))
        LocalFolderDeliveries.forget(app, made.getValue(1).owner)
        StandingFolderDeliveries.restart()
        StandingFolderDeliveries.load(app)
        StandingFolderDeliveries.arm(app, rows) { true }
        assertEquals(4, LocalFolderDeliveries.rules.size)
        assertTrue(StandingFolderDeliveries.remove(app, wide.id))
        assertEquals(listOf(near.id), LocalFolderDeliveries.rules.values.map { it.standing })
        // Turning off remembered sign-ins stops new ones until the password is entered.
        assertTrue(LocalFolderDeliveries.forgetPasswords(app))
        StandingFolderDeliveries.arm(app, listOf(one(8, "/tmp"))) { true }
        assertEquals(StandingFolderDeliveries.PASSWORD_NEEDED, StandingFolderDeliveries.rules!!.single { it.id == near.id }.problem)
        assertEquals(1, LocalFolderDeliveries.rules.size)
        // An unreadable record sets nothing up and can be cleared.
        java.io.File(app.noBackupFilesDir, "standing-folder-deliveries.json").writeText("{")
        StandingFolderDeliveries.restart()
        StandingFolderDeliveries.load(app)
        assertEquals(null, StandingFolderDeliveries.rules)
        assertFalse(StandingFolderDeliveries.add(app, wide, "secret"))
        assertTrue(StandingFolderDeliveries.reset(app))
    }

    @Test fun aChangedStandingRuleKeepsItsServerAndWhatItAlreadySetUp() {
        StandingFolderDeliveries.restart()
        fun route(folder: String) = requireNotNull(WebDavReadRoutes.route("https://nas.example/$folder/", "me"))
        val rule = StandingFolderDeliveries.Standing(route("all"), null, unmetered = false, charging = false)
        val other = StandingFolderDeliveries.Standing(route("music"), null, unmetered = false, charging = false)
        assertTrue(StandingFolderDeliveries.add(app, rule, "secret") && StandingFolderDeliveries.add(app, other, "secret"))
        val place = LocalArchiveRule.Place(LocalPlaceKind.APP_STORAGE, "/tmp")
        StandingFolderDeliveries.arm(app, listOf(row(500_000))) { true }
        val saved = StandingFolderDeliveries.rules!!.first()
        assertEquals(1, saved.seen.size)
        for (address in listOf("https://nas.example:444/new/", "https://evil.example/new/", "http://nas.example/new/"))
            assertEquals(address, null, StandingFolderDeliveries.sameServer(rule.route, address))
        assertEquals(route("new"), StandingFolderDeliveries.sameServer(rule.route, "https://NAS.example:443/new")?.let { route("new") })
        // Another server, the same rule twice, or one that changed meanwhile.
        assertFalse(StandingFolderDeliveries.edit(app, saved, saved.copy(route = requireNotNull(WebDavReadRoutes.route("https://evil.example/new/", "me")))))
        assertFalse(StandingFolderDeliveries.edit(app, saved, saved.copy(route = requireNotNull(WebDavReadRoutes.route("https://nas.example/new/", "you")))))
        assertFalse(StandingFolderDeliveries.edit(app, saved, saved.copy(route = other.route)))
        assertFalse(StandingFolderDeliveries.edit(app, saved.copy(charging = true), saved.copy(unmetered = true)))
        assertTrue(StandingFolderDeliveries.edit(app, saved, saved.copy(route = route("new"), scope = place, unmetered = true,
            files = FolderDeliveryRecord.Files.MUSIC)))
        val changed = StandingFolderDeliveries.rules!!.first()
        assertEquals(saved.seen, changed.seen)
        val kept = LocalFolderDeliveries.rules.getValue(hash)
        assertEquals(listOf(rule.route, FolderDeliveryRecord.Files.ALL, true), listOf(kept.route, kept.files, kept.unmetered))
        // A step that began under the earlier conditions cannot bring them back.
        assertTrue(LocalFolderDeliveries.update(app, kept.copy(unmetered = false)))
        assertTrue(LocalFolderDeliveries.rules.getValue(hash).unmetered)
        val next = row(500_000).copy(infoHash = "b".repeat(40))
        StandingFolderDeliveries.arm(app, listOf(row(500_000), next)) { true }
        assertEquals(route("new") to FolderDeliveryRecord.Files.MUSIC,
            LocalFolderDeliveries.rules.getValue(next.infoHash).let { it.route to it.files })
    }

    @Test fun aStandingRuleIsChangedOnScreen() {
        StandingFolderDeliveries.restart()
        assertTrue(StandingFolderDeliveries.add(app, StandingFolderDeliveries.Standing(
            requireNotNull(WebDavReadRoutes.route("https://nas.example/media/", "me")), null, false, false), "secret"))
        compose.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { StandingFolderDeliverySection() } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("$STANDING_DELIVERY_TAG.change").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("$STANDING_DELIVERY_TAG.change").performScrollTo().performClick()
        val confirm = compose.onNodeWithTag("$STANDING_DELIVERY_TAG.change_confirm")
        confirm.performScrollTo().assertIsNotEnabled()
        type("standing_change_root", "https://other.example/films")
        confirm.assertIsNotEnabled()
        type("standing_change_root", "https://nas.example/films")
        compose.onNodeWithTag("$STANDING_DELIVERY_TAG.change_unmetered").performScrollTo().performClick()
        confirm.performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { StandingFolderDeliveries.rules!!.single().unmetered }
        compose.waitForIdle()
        compose.onNodeWithText("Every download on this device → me · https://nas.example/films/ · Unmetered only").assertExists()
        compose.onNodeWithTag("$STANDING_DELIVERY_TAG.change").assertExists()
    }

    @Test fun aStandingRuleIsSetUpAndStoppedInAutomation() {
        StandingFolderDeliveries.restart()
        compose.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { StandingFolderDeliverySection() } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("$STANDING_DELIVERY_TAG.open").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("$STANDING_DELIVERY_TAG.open").performScrollTo().performClick()
        compose.onNodeWithTag("$STANDING_DELIVERY_TAG.webdav").performScrollTo().performClick()
        type("standing_address", "http://nas.example/media/")
        type("standing_user", "me")
        type("password", "secret")
        val confirm = compose.onNodeWithTag("$STANDING_DELIVERY_TAG.confirm")
        confirm.assertIsNotEnabled()
        type("standing_address", "https://nas.example/media")
        confirm.performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { StandingFolderDeliveries.rules?.size == 1 }
        compose.onNodeWithText("Every download on this device → me · https://nas.example/media/").assertExists()
        compose.onNodeWithText("0 waiting or sending, 0 delivered").assertExists()
        compose.onNodeWithText("Stop delivering these").performScrollTo().performClick()
        compose.waitUntil(5_000) { StandingFolderDeliveries.rules?.isEmpty() == true }
    }

    @Test fun automaticCopiesFromAServerAreSetUpContinuedAndStopped() {
        val tree = io.github.gamesbyian.chunks.storage.WritableTreeProvider.install(
            java.nio.file.Files.createTempDirectory("chunks-card").toFile())
        val registry = object : androidx.activity.result.ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>,
                input: I, options: androidx.core.app.ActivityOptionsCompat?) {
                dispatchResult(requestCode, android.app.Activity.RESULT_OK, android.content.Intent().setData(tree))
            }
        }
        val owner = object : androidx.activity.result.ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        StandingFolderDeliveries.restart(); RemoteStandingCopies.restart()
        val source = StandingCopySource("studio", "Studio", "binding", RemotePathRule("/data",
            requireNotNull(WebDavReadRoutes.route("https://nas.example/media/", "me")), RemotePathRule.Proof(hash, 1, 1, 1)))
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides owner) {
                Column(Modifier.verticalScroll(rememberScrollState())) { RemoteStandingCopySection { listOf(source) } }
            }
        }
        fun click(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("$STANDING_COPY_TAG.open").fetchSemanticsNodes().isNotEmpty() }
        click("$STANDING_COPY_TAG.open")
        click("$STANDING_COPY_TAG.choose")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Folder: My card").fetchSemanticsNodes().isNotEmpty() }
        val confirm = compose.onNodeWithTag("$STANDING_COPY_TAG.confirm")
        confirm.assertIsNotEnabled()
        type("password", "secret")
        click("$STANDING_COPY_TAG.plex")
        confirm.performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { RemoteStandingCopies.rules?.size == 1 }
        val rule = RemoteStandingCopies.rules!!.single()
        assertEquals("secret", LocalFolderDeliveries.standingPassword(app, rule.id))
        compose.onNodeWithText("Studio · /data → My card · Unmetered only · Named for Plex").assertExists()
        // The saved client is another one now, so the rule stops. It can only be removed.
        kotlinx.coroutines.runBlocking { RemoteStandingCopies.tick(app, "studio", "changed", { true }) { error("not read") } }
        compose.waitForIdle()
        compose.onNodeWithText(RemoteStandingCopies.CLIENT_CHANGED.text).assertExists()
        compose.onNodeWithText("Continue copying").assertDoesNotExist()
        compose.onNodeWithText("Stop copying these").performScrollTo().performClick()
        compose.waitUntil(5_000) { RemoteStandingCopies.rules?.isEmpty() == true }
        compose.waitUntil(5_000) { LocalFolderDeliveries.standingPassword(app, rule.id) == null }
    }

    @Test fun aChosenFolderNeedsNoSignInAndIsGivenBackAfterItsLastUse() {
        val tree = io.github.gamesbyian.chunks.storage.WritableTreeProvider.install(
            java.nio.file.Files.createTempDirectory("chunks-card").toFile())
        val registry = object : androidx.activity.result.ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>,
                input: I, options: androidx.core.app.ActivityOptionsCompat?) {
                dispatchResult(requestCode, android.app.Activity.RESULT_OK, android.content.Intent().setData(tree))
            }
        }
        val owner = object : androidx.activity.result.ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        StandingFolderDeliveries.restart()
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides owner) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalFolderDeliveryPanel(row(500_000))
                    StandingFolderDeliverySection()
                }
            }
        }
        fun click(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()
        fun kept() = app.contentResolver.persistedUriPermissions.map { it.uri }
        click("$FOLDER_DELIVERY_TAG.chosen")
        compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.chosen_confirm").assertIsNotEnabled()
        click("$FOLDER_DELIVERY_TAG.choose")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Folder: My card").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(kept().isEmpty())
        click("$FOLDER_DELIVERY_TAG.chosen_confirm")
        compose.waitUntil(5_000) { LocalFolderDeliveries.rules[hash] != null }
        compose.onNodeWithText("My card/Show").assertExists()
        // A standing rule for the same folder.
        click("$STANDING_DELIVERY_TAG.open")
        click("$STANDING_DELIVERY_TAG.chosen")
        click("$STANDING_DELIVERY_TAG.choose")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Folder: My card").fetchSemanticsNodes().isNotEmpty() }
        click("$STANDING_DELIVERY_TAG.confirm")
        compose.waitUntil(5_000) { StandingFolderDeliveries.rules?.size == 1 }
        compose.onNodeWithText("Every download on this device → My card").assertExists()
        val other = row(500_000).copy(infoHash = "b".repeat(40), name = "Other?")
        StandingFolderDeliveries.arm(app, listOf(other)) { true }
        assertEquals("Other?", LocalFolderDeliveries.rules.getValue("b".repeat(40)).folder)
        compose.onNodeWithText("End this delivery").performScrollTo().performClick()
        compose.waitUntil(5_000) { hash !in LocalFolderDeliveries.rules }
        assertEquals(listOf(tree), kept())
        compose.onNodeWithText("Stop delivering these").performScrollTo().performClick()
        compose.waitUntil(5_000) { StandingFolderDeliveries.rules?.isEmpty() == true && kept().isEmpty() }
        assertTrue(LocalFolderDeliveries.rules.isEmpty())
    }

    @Test fun differentFilesAreReplacedOnlyWhenChosen() {
        val held = mapOf("a.mkv" to io.github.gamesbyian.chunks.storage.FolderDelivery.Held(1_000, "a".repeat(64)),
            "b.srt" to io.github.gamesbyian.chunks.storage.FolderDelivery.Held(20, "b".repeat(64)))
        val rule = FolderDeliveryRecord.Rule(hash, hash, 7, LocalFolderDeliveries.DavRoute("https://nas.example/m/", "me").encode(),
            "Show", unmetered = false, charging = false, phase = FolderDeliveryRecord.Phase.REVIEW,
            state = io.github.gamesbyian.chunks.storage.FolderDelivery.State(
                io.github.gamesbyian.chunks.storage.FolderDelivery.Folder.CREATED, held = held))
        assertTrue(LocalFolderDeliveries.confirm(app, rule, "secret", keepPassword = false))
        compose.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { LocalFolderDeliveryPanel(row(500_000)) } }
        val replace = compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.replace")
        replace.assertIsNotEnabled()
        compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.different.b.srt").performScrollTo().performClick()
        replace.performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { LocalFolderDeliveries.rules[hash]?.state?.replace == setOf("b.srt") }
        assertEquals(FolderDeliveryRecord.Phase.WAITING, LocalFolderDeliveries.rules[hash]?.phase)
        compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.replace").assertDoesNotExist()
    }

    @Test fun aRuleNeedsAnExactServerAndPasswordAndCanBeEnded() {
        compose.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { LocalFolderDeliveryPanel(row(500_000)) } }
        compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.open").performClick()
        val confirm = compose.onNodeWithTag("$FOLDER_DELIVERY_TAG.confirm")
        type("server", "nas.example:2222")
        type("user", "me")
        type("root", "/srv/media")
        type("password", "secret")
        confirm.assertIsNotEnabled()
        type("pin", "SHA256:" + "A".repeat(43))
        type("folder", "../out")
        confirm.assertIsNotEnabled()
        type("folder", "Show")
        confirm.performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { LocalFolderDeliveries.rules[hash] != null }
        compose.onNodeWithText("Waiting for the download to finish").assertExists()
        assertEquals("Show", LocalFolderDeliveries.rules[hash]?.folder)
        compose.onNodeWithText("End this delivery").performScrollTo().performClick()
        compose.waitUntil(5_000) { LocalFolderDeliveries.rules.isEmpty() }
        assertTrue(java.io.File(app.noBackupFilesDir, "folder-deliveries").listFiles().orEmpty().isEmpty())
    }
}

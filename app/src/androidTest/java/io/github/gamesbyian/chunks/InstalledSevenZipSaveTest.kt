package io.github.gamesbyian.chunks

import android.net.Uri
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Canonical Local Details with actual verified pieces, isolated decoder and platform Downloads. */
@RunWith(AndroidJUnit4::class)
class InstalledSevenZipSaveTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun detailsVerifiesAndPublishesOneExactEncryptedMemberWithoutReplay() =
        saveExactMember("checked-volumes.b64", "payload.bin", 2300,
            "345475a88a87a0920938777d89bde1074337a7b1f5c26b1e99a9d9fe692b149b",
            "Review save to Downloads")

    @Test fun detailsPublishesOnlyTheExplicitlySelectedMemberOfAnEncryptedSolidArchive() {
        val content = "Verified second member\n".toByteArray()
        saveExactMember("checked-members.b64", "second.txt", content.size, sha256(content),
            "Review save for second.txt", sibling = "first.txt")
    }

    private fun saveExactMember(
        fixture: String, member: String, size: Int, digest: String, reviewAction: String,
        sibling: String? = null
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "chunks-7z-save-fixture-").toFile()
        val title = "Encrypted volume fixture"
        val source = File(root, title).apply { check(mkdir()) }
        val volumes = instrumentation.context.assets.open("chunks/sevenzip/$fixture").bufferedReader()
            .use { it.readLines() }.mapIndexed { index, data ->
                val name = if (sibling == null) "fixture.7z.00" + (index + 1) else "fixture.7z"
                name to Base64.decode(data, Base64.DEFAULT)
            }
        require(volumes.size == if (sibling == null) 3 else 1)
        val sourceFiles = volumes + ("other.7z" to byteArrayOf(7, 3, 11))
        sourceFiles.forEach { (name, bytes) -> File(source, name).writeBytes(bytes) }
        val request = TorrentMetainfoBuilder.Request(
            title, sourceFiles.map { (name, bytes) ->
                TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }
            }, pieceLength = 16_384, private = true
        )
        val torrent = TorrentMetainfoBuilder.build(request, onProgress = {}, isCancelled = { false }).torrent
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        val journal = OwnedMediaStorePublicationJournal.journalRoot(context).toFile()
        fun receipts() = journal.list().orEmpty().filter { it.matches(Regex("[0-9a-f]{32}\\.log")) }.toSet()
        val before = receipts()
        var created: Uri? = null
        try {
            engine.start()
            val added = engine.addStoppedChecked(torrent, root) as LocalAddResult.AddedStopped
            val hash = added.status.infoHash
            assertTrue(engine.beginStoppedVerification(hash))
            rule.waitUntil(35_000) {
                val state = engine.status(hash)
                state != null && state.stopped && !state.stopsAfterCheck &&
                    state.state != LocalTransferState.CHECKING && state.progressPpm == 1_000_000
            }
            val checkedToken = requireNotNull(engine.status(hash)).nativeReviewToken
            val port = EngineLocalDetailsPort(engine)
            val archives = requireNotNull(port.sevenZipReview(hash)).groups
            assertEquals(2, archives.size)
            val (exact, decoy) = archives
            assertEquals(volumes.map { it.first }, exact.files.map { it.path.substringAfterLast('/') })
            assertEquals("other.7z", decoy.files.single().path.substringAfterLast('/'))
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalDetailsOperations(hash, current = true, stale = false, engine = { port },
                            copyOwner = DetailCopyOwner(hash) { engine.status(hash)?.nativeReviewToken == checkedToken })
                    }
                }
            }
            rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).performScrollTo().performClick()
            tap("Review 7z archive volumes…")
            val selectedArchive = rule.onNodeWithTag("chunks.local.7z.selected-archive", useUnmergedTree = true)
            await("Archive 1 of 2")
            selectedArchive.assertTextEquals(exact.path)
            await("Check 7z headers")
            tap("Check 7z headers")
            await("Review 7z contents check")
            tap("Review 7z contents check")
            password("Archive password (optional)")
            tap("Verify archive contents")
            await("Verified $member · $size bytes\nSHA-256 $digest")
            sibling?.let { await("Review save for $it") }
            assertEquals(before, receipts())

            tap(reviewAction)
            await("Save verified archive file")
            assertEquals(before, receipts())
            tap("Cancel save review")
            rule.onNodeWithText("Save verified archive file").assertDoesNotExist()
            assertEquals(before, receipts())
            tap(reviewAction)
            await("Save verified archive file")
            LazyComposeActions.activateOnce(rule, hasText("Next archive") and hasClickAction())
            await("Archive 2 of 2")
            selectedArchive.assertTextEquals(decoy.path)
            rule.onNodeWithText("Save verified archive file").assertDoesNotExist()
            assertEquals(before, receipts())
            LazyComposeActions.activateOnce(rule, hasText("Previous archive") and hasClickAction())
            await("Archive 1 of 2")
            selectedArchive.assertTextEquals(exact.path)
            rule.onNodeWithText("Save verified archive file").assertDoesNotExist()
            tap("Check 7z headers")
            await("Review 7z contents check")
            tap("Review 7z contents check")
            password("Archive password (optional)")
            tap("Verify archive contents")
            await("Verified $member · $size bytes\nSHA-256 $digest")
            tap(reviewAction)
            password("Re-enter archive password if required")
            tap("Save verified archive file")
            await("Saved to Downloads / Chunks Exports", substring = true)

            val name = (receipts() - before).single()
            val id = name.removeSuffix(".log")
            val evidence = requireNotNull(OwnedMediaStorePublicationJournal.parse(id, File(journal, name).readLines()))
            val output = Uri.parse(requireNotNull(evidence.rowUri))
            created = output
            assertEquals(OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED,
                OwnedMediaStorePublicationJournal.assess(context, id).verdict)
            val bytes = requireNotNull(context.contentResolver.openInputStream(output)).use { it.readBytes() }
            assertEquals(size, bytes.size)
            assertEquals(digest, sha256(bytes))

            tap(reviewAction)
            password("Re-enter archive password if required")
            tap("Save verified archive file")
            await("This exact archive file was already saved.")
            assertEquals(before + name, receipts())
            sourceFiles.forEach { (name, expected) -> assertArrayEquals(expected, File(source, name).readBytes()) }
            val after = requireNotNull(engine.status(hash))
            assertEquals(checkedToken, after.nativeReviewToken)
            assertTrue(after.stopped)
        } finally {
            try {
                created?.let { assertEquals(1, context.contentResolver.delete(it, null, null)) }
            } finally {
                engine.close()
                root.deleteRecursively()
            }
        }
    }

    private fun sha256(content: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(content)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun await(text: String, substring: Boolean = false) {
        rule.waitUntil(45_000) { rule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()

    private fun password(label: String) {
        rule.onNode(hasText(label) and hasSetTextAction()).performScrollTo()
            .performTextReplacement("chunks-fixture-only")
    }
}

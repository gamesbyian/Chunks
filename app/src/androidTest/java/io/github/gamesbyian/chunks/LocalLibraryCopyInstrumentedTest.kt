package io.github.gamesbyian.chunks

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.model.ZipExtractionStatus
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.libtorrent4j.TorrentBuilder

/**
 * A finished local transfer remains intact and seeding when publication is
 * refused. The disposable provider fixture is not proof for vendor providers.
 */
@RunWith(AndroidJUnit4::class)
class LocalLibraryCopyInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val base get() = FixtureDocumentsProvider.baseDir(context)
    private lateinit var work: File
    private var destination: File? = null
    private var engine: LocalTorrentEngine? = null
    private var retainedJournal: File? = null
    private var retainedProviderFile: File? = null
    private val priorJournalContents = "Unresolved prior publication"

    @Before fun setUp() {
        work = Files.createTempDirectory(context.filesDir.toPath(), "library-copy-test-").toFile()
    }

    @After fun tearDown() {
        val failures = mutableListOf<Throwable>()
        fun cleanup(action: () -> Unit) {
            runCatching(action).exceptionOrNull()?.let(failures::add)
        }
        cleanup {
            engine?.let { owned ->
                owned.close()
                assertEquals("Retire the library fixture listener", 0, owned.listenPort())
                assertNull("Retire the library fixture inventory", owned.completeIdentityInventory())
            }
        }
        if (failures.isEmpty() && ::work.isInitialized) {
            cleanup { assertTrue("Remove the owned source backing", work.deleteRecursively() && !work.exists()) }
        }
        cleanup {
            destination?.let { owned ->
                assertTrue("Remove the owned provider subtree", owned.deleteRecursively() && !owned.exists())
            }
        }
        retainedProviderFile?.let { previousOutput ->
            cleanup {
                assertEquals("Preserve the sibling provider file through fixture teardown",
                    priorJournalContents, previousOutput.takeIf { it.isFile }?.readText())
            }
            cleanup { assertTrue("Remove only the injected provider file", !previousOutput.exists() || previousOutput.delete()) }
        }
        retainedJournal?.let { journal ->
            cleanup {
                assertEquals("Preserve the prior publication journal through fixture teardown",
                    priorJournalContents, journal.takeIf { it.isFile }?.readText())
            }
            // The test injected this prior owner's journal; the Copy fixture itself must preserve it.
            cleanup { assertTrue("Remove only the injected journal", !journal.exists() || journal.delete()) }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun createDestination(): Pair<File, Uri> {
        assertTrue(base.isDirectory || base.mkdirs())
        val directory = Files.createTempDirectory(base.toPath(), "library-copy-destination-").toFile()
        destination = directory
        val rootId = DocumentsContract.getTreeDocumentId(FixtureDocumentsProvider.treeUri(context))
        val tree = DocumentsContract.buildTreeDocumentUri(
            FixtureDocumentsProvider.authority(context), "$rootId/${directory.name}"
        )
        return directory to tree
    }

    private fun startEngine(): LocalTorrentEngine =
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also {
            engine = it
            it.start()
        }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $what")
            // The v2 rule advances app coroutines only while the test idles through it (#901).
            runCatching { rule.waitForIdle() }
            Thread.sleep(100)
        }
    }

    @Test fun finishedTransferCopyIsRefusedAndKeepsSeeding() {
        val root = File(work, "Library fixture").apply { mkdirs() }
        val random = Random(11)
        val payload = linkedMapOf(
            "Episode 1.bin" to ByteArray(200_000).also { random.nextBytes(it) },
            "Extras/notes.txt" to "notes".toByteArray()
        )
        for ((path, bytes) in payload) File(root, path).apply { parentFile?.mkdirs() }.writeBytes(bytes)
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()
        val local = startEngine()
        val added = (local.addStopped(torrent, work) as LocalAddResult.AddedStopped).status
        local.resume(added.infoHash)
        waitFor("seeding") { local.status(added.infoHash)?.state == LocalTransferState.SEEDING }

        val status = requireNotNull(local.status(added.infoHash))
        val source = assertNotNullAndGet(LocalLibraryCopySource.of(local, status))
        assertEquals(setOf("Episode 1.bin", "Extras/notes.txt"), source.files.map { it.outputPath }.toSet())

        val (target, tree) = createDestination()
        assertEquals("The SAF tree resolves to the owned fixture", target.name,
            LocalZipExtraction.destinationLabel(context, tree))
        val sibling = File.createTempFile("library-copy-sibling-", ".bin", base)
        retainedProviderFile = sibling
        sibling.writeText(priorJournalContents)
        // An existing folder of the same name must survive untouched.
        assertTrue(File(target, "Library fixture").mkdir())
        val previousOutput = File(target, "Library fixture/Episode 1.bin")
        previousOutput.writeText("user's own")
        val journals = File(context.filesDir, "library-copies")
        assertTrue(journals.isDirectory || journals.mkdirs())
        val journal = File(journals, "${UUID.randomUUID().toString().replace("-", "")}.log")
        assertTrue(journal.createNewFile())
        retainedJournal = journal
        journal.writeText(priorJournalContents)
        val earlierJournals = requireNotNull(journals.list()).toSet()

        val result = LocalZipExtraction.copyFinished(context, source.sourceRoot, source.files, status.name, tree,
            allowUnknownFreeSpace = true) { false }
        assertEquals(result.reason, ZipExtractionStatus.BLOCKED, result.status)
        assertNull(result.folderName)
        assertTrue(!File(target, "Library fixture (2)").exists())
        for ((path, bytes) in payload) {
            assertArrayEquals(path, bytes, File(root, path).readBytes())
        }
        assertEquals("user's own", previousOutput.readText())
        assertEquals("Refused Copy added no journal", earlierJournals, requireNotNull(journals.list()).toSet())
        assertEquals(priorJournalContents, journal.readText())
        assertEquals(LocalTransferState.SEEDING, local.status(added.infoHash)?.state)
    }

    @Test fun unfinishedTransferOffersNoCopySource() {
        val root = File(work, "Unfinished").apply { mkdirs() }
        File(root, "a.bin").writeBytes(ByteArray(40_000).also { Random(5).nextBytes(it) })
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()
        val elsewhere = File(work, "empty destination").apply { mkdirs() }
        val local = startEngine()
        val added = (local.addStopped(torrent, elsewhere) as LocalAddResult.AddedStopped).status
        assertNull(LocalLibraryCopySource.of(local, requireNotNull(local.status(added.infoHash))))
    }

    @Test fun copyReviewUsesCopyWording() {
        rule.setContent {
            MaterialTheme {
                LocalZipExtractionConfirm(
                    LocalZipExtractionPlan("Library fixture", "Downloads", "Library fixture", 200_005, 2,
                        Long.MAX_VALUE / 4, copy = true),
                    onConfirm = {}, onDismiss = {})
            }
        }
        rule.onNodeWithText("Review copy").assertExists()
        rule.onNodeWithText("Transfer: Library fixture").assertExists()
        rule.onNodeWithText("Copy to new folder").assertIsEnabled()
        rule.onNodeWithText("The downloaded originals stay where they are and keep seeding.", substring = true).assertExists()
    }

    private fun <T : Any> assertNotNullAndGet(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}

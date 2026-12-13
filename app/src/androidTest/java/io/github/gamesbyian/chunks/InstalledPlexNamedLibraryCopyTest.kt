package io.github.gamesbyian.chunks

import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class InstalledPlexNamedLibraryCopyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun reviewedNamePublishesOneVerifiedCopyAndOldRegistrationCannotPublishAgain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "plex-named-copy").toFile()
        val sourceName = "Show.Name.1x05.720p.HDTV.mkv"
        val proposed = "Show.Name.s01e05.720p.HDTV.mkv"
        val bytes = instrumentation.context.assets.open("tracks.mkv").use { it.readBytes() }
        val source = root.resolve(sourceName).apply { writeBytes(bytes) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        val result = AtomicReference<LocalSingleLibraryMediaStoreCopy.Result>()
        val resolver = context.contentResolver
        val journal = OwnedMediaStorePublicationJournal.journalRoot(context).toFile()
        fun receipts() = journal.listFiles().orEmpty().map { it.name }.toSet()
        try {
            engine.start()
            val metainfo = TorrentBuilder().path(source).pieceSize(16_384).generate().entry().bencode()
            fun register(boundary: String): LocalTransferStatus {
                val added = engine.addStopped(metainfo, root)
                assertTrue("$boundary Add must register a stopped job", added is LocalAddResult.AddedStopped)
                return (added as LocalAddResult.AddedStopped).status
            }
            val original = register("Initial")
            val hash = original.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
            val ready = requireNotNull(engine.status(hash))
            val originalReceipts = receipts()
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalLibraryCopyPanel(ready, engineProvider = { engine }, onResult = result::set)
                    }
                }
            }
            fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            press("Review a copy with a suggested Plex name")
            val suggestion = hasText("Suggested copy name · $proposed", substring = true)
            rule.waitUntil(15_000) { rule.onAllNodes(suggestion).fetchSemanticsNodes().size == 1 }
            assertEquals(originalReceipts, receipts())
            assertArrayEquals(bytes, source.readBytes())
            press("Create named Downloads copy")
            rule.waitUntil(35_000) { result.get() != null }
            val published = requireNotNull(result.get())
            assertEquals(LocalSingleLibraryMediaStoreCopy.State.COPIED, published.state)
            val uri = requireNotNull(published.publishedUri)
            val actualName = requireNotNull(published.publishedName)
            val stem = Regex.escape(proposed.substringBeforeLast('.'))
            assertTrue(Regex("$stem-[0-9a-f]{32}\\.mkv").matches(actualName))
            val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.IS_PENDING)
            requireNotNull(resolver.query(uri, columns, null, null, null)).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(actualName, cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
            }
            assertArrayEquals(bytes, requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() })
            assertArrayEquals(bytes, source.readBytes())
            assertEquals(LocalTransferState.SEEDING, engine.status(hash)?.state)
            assertEquals(original.nativeReviewToken, engine.status(hash)?.nativeReviewToken)
            val publishedReceipts = receipts()
            assertEquals(1, (publishedReceipts - originalReceipts).size)

            val oldReview = requireNotNull(LocalSingleLibraryMediaStoreCopy.reviewPlexCopy(engine, ready))
            assertTrue(engine.removeKeepingData(hash))
            // The visible row can retire before libtorrent releases its exact old handle.
            Log.i("ChunksPlexStages", "CHUNKS_SAFE_DIAG plex-replacement stage=remove-requested " +
                "visible_retired=${engine.status(hash) == null} drained=${engine.retiredNativeHandleDrained(hash)}")
            rule.waitUntil(20_000) { engine.status(hash) == null && engine.retiredNativeHandleDrained(hash) }
            Log.i("ChunksPlexStages", "CHUNKS_SAFE_DIAG plex-replacement stage=before-add visible_retired=true drained=true")
            val fresh = register("Replacement")
            assertTrue(fresh.nativeReviewToken != oldReview.nativeReviewToken)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
            val refused = LocalSingleLibraryMediaStoreCopy.copyReviewedPlex(context, engine, oldReview) { false }
            assertEquals(LocalSingleLibraryMediaStoreCopy.State.BLOCKED, refused.state)
            assertEquals(publishedReceipts, receipts())
            assertArrayEquals(bytes, source.readBytes())
        } finally {
            result.get()?.publishedUri?.let { resolver.delete(it, null, null) }
            engine.close()
            root.deleteRecursively()
        }
    }
}

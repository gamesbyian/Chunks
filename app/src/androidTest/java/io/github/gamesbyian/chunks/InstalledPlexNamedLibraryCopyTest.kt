package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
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
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class InstalledPlexNamedLibraryCopyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun removeOwnedPublication(resolver: ContentResolver, uri: Uri) {
        assertEquals("Delete the exact fixture publication", 1, resolver.delete(uri, null, null))
        val columns = arrayOf(MediaStore.MediaColumns._ID)
        val cursor = if (Build.VERSION.SDK_INT < 30) {
            resolver.query(MediaStore.setIncludePending(uri), columns, null, null, null)
        } else resolver.query(uri, columns, Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }, null)
        requireNotNull(cursor).use {
            assertFalse("The deleted fixture publication was still present", it.moveToFirst())
        }
    }

    private fun retireFixture(
        engine: LocalTorrentEngine,
        root: File?,
        primary: Throwable? = null,
        removePublication: () -> Unit
    ) {
        val failures = mutableListOf<Throwable>()
        runCatching(removePublication).exceptionOrNull()?.let(failures::add)
        val closed = runCatching {
            engine.close()
            assertEquals("The Plex fixture retained its native listener", 0, engine.listenPort())
            assertNull("The Plex fixture retained a running inventory", engine.completeIdentityInventory())
        }
        closed.exceptionOrNull()?.let(failures::add)
        if (closed.isSuccess && root != null) {
            runCatching {
                assertTrue(root.deleteRecursively())
                assertFalse(root.exists())
            }.exceptionOrNull()?.let(failures::add)
        }
        if (primary != null) failures.forEach(primary::addSuppressed)
        else MultipleFailureException.assertEmpty(failures)
    }

    @Test fun publicationDeletionFailureStillRetiresItsNativeListenerAndScratch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        var root: File? = null
        var primary: Throwable? = null
        try {
            val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "plex-retirement").toFile()
                .also { root = it }
            scratch.resolve("owned.bin").writeBytes(byteArrayOf(1, 2, 3))
            engine.start()
            rule.waitUntil(10_000) { engine.listenPort() > 0 }
            val address = InetSocketAddress("127.0.0.1", engine.listenPort())
            Socket().use { it.connect(address, 1_000) }

            val refused = IOException("Injected MediaStore deletion failure")
            val cleanup = runCatching { retireFixture(engine, scratch) { throw refused } }.exceptionOrNull()
            assertSame("The provider failure must still be reported by its owner", refused, cleanup)
            assertFalse("The fixture scratch must be retired independently", scratch.exists())
            try {
                Socket().use { it.connect(address, 1_000) }
                fail("The retired receiver still accepts new connections")
            } catch (_: ConnectException) {
                // Independent listener readback after the failed provider operation.
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            retireFixture(engine, root, primary) {}
        }
    }

    @Test fun reviewedNamePublishesOneVerifiedCopyAndOldRegistrationCannotPublishAgain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val sourceName = "Show.Name.1x05.720p.HDTV.mkv"
        val proposed = "Show.Name.s01e05.720p.HDTV.mkv"
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        val result = AtomicReference<LocalSingleLibraryMediaStoreCopy.Result>()
        val resolver = context.contentResolver
        val journal = OwnedMediaStorePublicationJournal.journalRoot(context).toFile()
        fun receipts() = journal.listFiles().orEmpty().map { it.name }.toSet()
        var fixtureRoot: File? = null
        var primary: Throwable? = null
        try {
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "plex-named-copy").toFile()
                .also { fixtureRoot = it }
            val bytes = instrumentation.context.assets.open("tracks.mkv").use { it.readBytes() }
            val source = root.resolve(sourceName).apply { writeBytes(bytes) }
            engine.start()
            val metainfo = TorrentBuilder().path(source).pieceSize(16_384).generate().entry().bencode()
            fun register() = (engine.addStopped(metainfo, root) as LocalAddResult.AddedStopped).status
            val original = register()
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
            // Removal drops the visible row before the native owner releases its path claim.
            rule.waitUntil(20_000) { engine.status(hash) == null && engine.retiredNativeHandleDrained(hash) }
            val fresh = register()
            assertTrue(fresh.nativeReviewToken != oldReview.nativeReviewToken)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
            val refused = LocalSingleLibraryMediaStoreCopy.copyReviewedPlex(context, engine, oldReview) { false }
            assertEquals(LocalSingleLibraryMediaStoreCopy.State.BLOCKED, refused.state)
            assertEquals(publishedReceipts, receipts())
            assertArrayEquals(bytes, source.readBytes())
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            retireFixture(engine, fixtureRoot, primary) {
                result.get()?.publishedUri?.let { removeOwnedPublication(resolver, it) }
            }
        }
    }
}

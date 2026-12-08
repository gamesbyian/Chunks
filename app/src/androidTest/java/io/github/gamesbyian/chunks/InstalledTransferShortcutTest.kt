package io.github.gamesbyian.chunks

import android.content.Intent
import android.os.Build
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledTransferShortcutTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun duplicateNamesReopenTheExactStoppedTransferAtLargeText() {
        assumeTrue("Requires the disposable shortcut campaign",
            InstrumentationRegistry.getArguments().getString("chunksTransferShortcuts") == "authorized" &&
                Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val native = LocalEngineHolder.get(context)
        val store = TransferShortcuts(context)
        assertEquals(TransferShortcuts.Snapshot(), store.read())
        assertTrue(native.list().isEmpty())
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "installed-shortcuts").toFile()
        val added = mutableListOf<UnifiedTransferKey>()
        val markers = mutableMapOf<File, ByteArray>()
        val name = "Same native fixture.bin"

        fun visible(target: SemanticsMatcher) = rule.onAllNodes(target).fetchSemanticsNodes().isNotEmpty()
        fun reveal(target: SemanticsMatcher) = rule.waitUntil(30_000) {
            rule.mainClock.advanceTimeBy(1_200)
            if (!visible(target)) runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(target) }
            visible(target)
        }
        fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun backToTransfers() = LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
        fun openShortcuts() {
            val filters = hasTestTag(ChunksSemantics.TRANSFERS_FILTER_SORT)
            reveal(filters)
            val expanded = filters and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")
            if (!visible(expanded)) LazyComposeActions.activateOnce(rule, filters)
            val closed = hasText("Pinned and recent transfers")
            val opened = hasText("Hide transfer shortcuts")
            reveal(closed or opened)
            if (visible(closed)) action("Pinned and recent transfers")
            reveal(hasText("Pinned transfers"))
        }
        fun assertExactDetails(key: UnifiedTransferKey) {
            val show = hasText("Show technical details")
            val hide = hasText("Hide technical details")
            reveal(show or hide)
            if (visible(show)) action("Show technical details")
            reveal(hasText("Exact infohash: ${key.infoHash}"))
        }

        try {
            for (index in 1..2) {
                val folder = File(root, "place-$index").apply { check(mkdir()) }
                val bytes = ByteArray(16_384 + index * 127) { index.toByte() }
                val marker = File(folder, "existing-unrelated.bin").apply { writeBytes(bytes) }
                markers[marker] = bytes
                val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                    listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                    trackerTiers = emptyList(), private = true, pieceLength = 16_384))
                val result = native.addStoppedChecked(torrent.torrent, folder) as LocalAddResult.AddedStopped
                added += UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, result.status.infoHash)
            }
            val registrations = native.list().associate { it.infoHash to it.nativeReviewToken }
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                scenario.onActivity { assertTrue(it.resources.configuration.fontScale >= 1.9f) }
                backToTransfers()
                for (key in added) {
                    val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.local.${key.infoHash}")
                    reveal(details)
                    LazyComposeActions.activateOnce(rule, details)
                    action("Pin transfer")
                    rule.waitUntil(10_000) { store.read()?.pins?.contains(key) == true }
                    backToTransfers()
                }
                openShortcuts()
                action("Clear recent transfers")
                rule.waitUntil(10_000) { store.read() == TransferShortcuts.Snapshot(added) }
                val second = added.last()
                action("Info hash ${second.infoHash}")
                assertExactDetails(second)
                rule.waitUntil(10_000) { store.read()?.recent == listOf(second) }
                scenario.recreate()
                assertExactDetails(second)
                backToTransfers()
                openShortcuts()
                assertEquals(listOf(second), store.read()?.recent)
                val first = added.first()
                action("Info hash ${first.infoHash}")
                assertExactDetails(first)
                rule.waitUntil(10_000) { store.read() == TransferShortcuts.Snapshot(added, listOf(first, second)) }
            }
            assertEquals(registrations, native.list().associate { it.infoHash to it.nativeReviewToken })
            assertTrue(native.list().all { it.stopped && it.doneBytes == 0L })
            markers.forEach { (file, bytes) ->
                assertArrayEquals(bytes, file.readBytes())
                assertEquals(listOf(file.name), file.parentFile?.list()?.toList())
            }
        } finally {
            added.forEach { key ->
                store.setPinned(key, false) { true }
                native.removeKeepingData(key.infoHash)
            }
            store.clearRecents()
            root.deleteRecursively()
        }
    }
}

package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledTransferDisplayPortabilityTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun transfersCopiesPresentationOnlyAndAppliesItAfterAnExactReview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val native = LocalEngineHolder.get(context)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "installed-view-portability").toFile()
        val store = CombinedViewPreferences(context)
        val prior = store.load()
        val scope = EnvironmentViewScope.Only(setOf(EnvironmentSnapshots.LOCAL))
        val initial = UnifiedTransferQuery(
            scope = scope, filter = UnifiedTransferFilter.STOPPED, sortKey = UnifiedSortKey.SIZE,
            direction = UnifiedSortDirection.DESCENDING, groupByStatus = true,
            rowPresentation = TransferRowPresentation(true, setOf(TransferRowField.SIZE_BYTES), TransferRowDensity.COMPACT))
        val applied = initial.copy(sortKey = UnifiedSortKey.NAME, direction = UnifiedSortDirection.ASCENDING,
            groupByStatus = false, groupByEnvironment = true, rowPresentation = TransferRowPresentation(
                false, setOf(TransferRowField.ADDED_DATE), TransferRowDensity.ROOMY))
        val expectedExport = "CHUNKS-TRANSFER-DISPLAY-V1\n*;SIZE;DESCENDING;2;ALL;1;SIZE_BYTES;COMPACT"
        val incoming = "CHUNKS-TRANSFER-DISPLAY-V1\n*;NAME;ASCENDING;1;ALL;0;ADDED_DATE;ROOMY"
        val name = "Private named view"
        val hashes = mutableListOf<String>()
        fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun visible(label: String) = rule.onAllNodes(hasText(label, substring = true)).fetchSemanticsNodes().isNotEmpty()

        try {
            assertTrue(store.save(initial))
            assertTrue(store.saveNamed(name, initial))
            val saved = requireNotNull(store.namedViews()).single()
            assertEquals(name, saved.name)
            assertEquals(initial, saved.query)
            assertTrue(!saved.pinned)
            for (i in 1..2) {
                val filename = "private-portable-fixture-$i.bin"
                val bytes = ByteArray(16_384 + i * 31) { i.toByte() }
                val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(filename,
                    listOf(TorrentMetainfoBuilder.Entry(listOf(filename), bytes.size.toLong()) { bytes.inputStream() }),
                    trackerTiers = emptyList(), private = true, pieceLength = 16_384))
                val result = native.addStoppedChecked(torrent.torrent, root) as LocalAddResult.AddedStopped
                hashes += result.status.infoHash
            }
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                val filter = hasTestTag(ChunksSemantics.TRANSFERS_FILTER_SORT)
                rule.waitUntil(20_000) {
                    if (rule.onAllNodes(filter).fetchSemanticsNodes().isEmpty())
                        runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(filter) }
                    rule.onAllNodes(filter).fetchSemanticsNodes().size == 1
                }
                val expanded = filter and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")
                if (rule.onAllNodes(expanded).fetchSemanticsNodes().isEmpty())
                    LazyComposeActions.activateOnce(rule, filter)
                rule.onNode(expanded).fetchSemanticsNode()
                action("Transfer display preferences")
                action("Review display export")
                assertTrue(visible(expectedExport))
                val device = UiDevice.getInstance(instrumentation)
                var recovered = false
                rule.waitUntil(15_000) {
                    var focused = false
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                    focused
                }
                action("Copy display preferences")
                rule.waitUntil(10_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expectedExport }
                action("Hide display export")

                val field = hasSetTextAction() and hasText("Display preferences text")
                LazyComposeActions.replaceText(rule, field, incoming.replace("\n*", "\nlocal"))
                action("Review display import")
                assertTrue(visible("These display preferences could not be read."))
                assertEquals(initial, store.load())
                LazyComposeActions.replaceText(rule, field, incoming)
                action("Review display import")
                assertTrue(visible("Proposed:") && visible("Roomy"))
                assertEquals(initial, store.load())
                action("Cancel display import")
                assertEquals(initial, store.load())

                LazyComposeActions.replaceText(rule, field, incoming)
                action("Review display import")
                action("Apply display preferences")
                rule.waitUntil(20_000) { store.load() == applied }
                assertEquals(saved, store.namedViews()?.single())
            }
            assertEquals(hashes.toSet(), native.list().map { it.infoHash }.toSet())
            assertTrue(native.list().all { it.stopped && it.payloadDownloadedBytes == 0L })
            assertTrue(root.list().orEmpty().isEmpty())
        } finally {
            store.namedViews()?.filter { it.name == name }?.forEach(store::removeNamed)
            store.save(prior)
            hashes.forEach(native::removeKeepingData)
            root.deleteRecursively()
        }
    }
}

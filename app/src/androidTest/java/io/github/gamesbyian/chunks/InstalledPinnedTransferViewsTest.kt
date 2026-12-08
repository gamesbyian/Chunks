package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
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
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledPinnedTransferViewsTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun mainTransfersPinsAndReopensTheExactViewAtLargeText() {
        assumeTrue("Requires the disposable large-text runtime campaign",
            InstrumentationRegistry.getArguments().getString("chunksPinnedViews") == "authorized" &&
                Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val native = LocalEngineHolder.get(context)
        assertTrue(native.list().isEmpty())
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "installed-pinned-views").toFile()
        val store = CombinedViewPreferences(context)
        val original = store.load()
        val exact = UnifiedTransferQuery(scope = EnvironmentViewScope.Only(setOf(EnvironmentSnapshots.LOCAL)),
            filter = UnifiedTransferFilter.STOPPED, sortKey = UnifiedSortKey.SIZE,
            direction = UnifiedSortDirection.DESCENDING, groupByStatus = true,
            rowPresentation = TransferRowPresentation(fields = setOf(TransferRowField.SIZE_BYTES),
                density = TransferRowDensity.COMPACT))
        val added = mutableListOf<String>()
        val name = "Stopped Cafe\u0301 fixtures"
        fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun contains(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        fun revealCount() {
            rule.waitUntil(30_000) {
                rule.mainClock.advanceTimeBy(1_200)
                runCatching {
                    rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("2 transfers", substring = true))
                    rule.onAllNodes(hasText("2 transfers", substring = true)).fetchSemanticsNodes().isNotEmpty()
                }.getOrDefault(false)
            }
        }
        fun openViews() {
            val filter = hasTestTag(ChunksSemantics.TRANSFERS_FILTER_SORT)
            rule.waitUntil(20_000) {
                rule.mainClock.advanceTimeBy(1_200)
                if (rule.onAllNodes(filter).fetchSemanticsNodes().isEmpty())
                    runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(filter) }
                rule.onAllNodes(filter).fetchSemanticsNodes().size == 1
            }
            val expanded = filter and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")
            if (rule.onAllNodes(expanded).fetchSemanticsNodes().isEmpty())
                LazyComposeActions.activateOnce(rule, filter)
            rule.onNode(expanded).fetchSemanticsNode()
            val views = hasText("Saved views") or hasText("Hide saved views")
            rule.waitUntil(20_000) {
                if (rule.onAllNodes(views).fetchSemanticsNodes().isEmpty())
                    runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(views) }
                rule.onAllNodes(views).fetchSemanticsNodes().size == 1
            }
            if (!contains("Hide saved views")) action("Saved views")
        }

        try {
            assertTrue(store.save(exact))
            assertTrue(requireNotNull(store.namedViews()).isEmpty())
            for (index in 1..2) {
                val entry = "disposable-stopped-$index.bin"
                val bytes = ByteArray(16_384 + index * 37) { index.toByte() }
                val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(entry,
                    listOf(TorrentMetainfoBuilder.Entry(listOf(entry), bytes.size.toLong()) { bytes.inputStream() }),
                    trackerTiers = emptyList(), private = true, pieceLength = 16_384))
                val result = native.addStoppedChecked(torrent.torrent, directory) as LocalAddResult.AddedStopped
                added += result.status.infoHash
            }
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                scenario.onActivity { assertTrue(it.resources.configuration.fontScale >= 1.9f) }
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                revealCount()
                openViews()
                LazyComposeActions.replaceText(rule, hasText("View name") and hasSetTextAction(), name)
                action("Save current view")
                action("Pin $name")
                rule.waitUntil(10_000) { store.namedViews()?.singleOrNull()?.pinned == true }
                val saved = requireNotNull(store.namedViews()).single()
                assertEquals(exact, saved.query)
                assertTrue(saved.pinned)

                val clipboard = context.getSystemService(ClipboardManager::class.java)
                val approved = "$name\n1 selected client\nStopped\n" +
                    "Size · Largest first · By status · Compact rows · Rows with artwork · Exact size\nPinned"
                action("Review $name")
                rule.onNode(hasText("Use pinned $name")).assertDoesNotExist()
                action("Copy saved view settings")
                rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == approved }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                assertTrue(store.namedCatalog()?.recent?.isEmpty() == true)
                assertEquals(exact, store.load())
                assertTrue(store.setNamedPinned(saved, false))
                val sentry = "Unrelated clipboard contents"
                rule.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", sentry)) }
                action("Copy saved view settings")
                assertEquals(sentry, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                assertTrue(store.setNamedPinned(saved.copy(pinned = false), true))
                action("Done reviewing view")

                // An active search is transient and must never be restored with a named view.
                LazyComposeActions.replaceText(rule, hasTestTag(ChunksSemantics.TRANSFERS_SEARCH), "absent-fixture",
                    useUnmergedTree = true)
                val noMatches = hasText("No transfers to show in this view.", substring = true)
                rule.waitUntil(20_000) {
                    rule.mainClock.advanceTimeBy(1_200)
                    runCatching {
                        rule.onNode(hasScrollToIndexAction()).performScrollToNode(noMatches)
                        rule.onAllNodes(noMatches).fetchSemanticsNodes().size == 1
                    }.getOrDefault(false)
                }
                openViews()
                action("Use pinned $name")
                revealCount()
                rule.waitUntil(10_000) { store.namedCatalog()?.recent?.singleOrNull()?.id == saved.id }
                scenario.recreate()
                revealCount()
                openViews()
                action("Reopen $name")
                action("Clear recent views")
                rule.waitUntil(10_000) { store.namedCatalog()?.recent?.isEmpty() == true }
                assertEquals(saved, store.namedViews()?.singleOrNull())
                action("Use pinned $name")
                revealCount()
                assertEquals(exact, store.load())
            }
            assertEquals(added.toSet(), native.list().map { it.infoHash }.toSet())
            assertTrue(native.list().all { it.stopped && it.doneBytes == 0L })
            assertTrue(directory.list().orEmpty().isEmpty())
        } finally {
            store.namedViews()?.forEach { if (it.name == name) store.removeNamed(it) }
            store.save(original)
            added.forEach(native::removeKeepingData)
            directory.deleteRecursively()
        }
    }
}

package io.github.gamesbyian.chunks

import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CombinedTransferSearchTest {
    @get:Rule val rule = createComposeRule()

    @Test fun progressPollKeepsSettledSearchMembershipAndUpdatesCurrentRows() {
        val environment = EnvironmentId("fixture")
        val rows = (1..130).map { index ->
            val key = UnifiedTransferKey.of(environment, index.toString(16).padStart(40, '0'))
            val name = if (index == 130) "The.Office.S02E04" else "Other $index"
            UnifiedTransferObservation(key, name, name, 1000, 0, true, 0, 0, 0)
        }
        val original = EnvironmentTransferSnapshot(environment, EnvironmentAvailability.LIVE, true, 1, rows)
        val source = mutableStateOf(original)
        val justPolled = AtomicBoolean()
        val pendingDuringPoll = AtomicBoolean()
        val resultRow = AtomicReference<UnifiedTransferObservation?>()
        rule.setContent {
            val result = rememberCombinedTransferSearch(
                listOf(source.value), UnifiedTransferQuery(search = "offcie S02E04"), emptyMap())
            Text("Progress ${result?.transfers?.singleOrNull()?.progressPpm ?: "pending"}")
            SideEffect {
                if (justPolled.get() && result == null) pendingDuringPoll.set(true)
                resultRow.set(result?.transfers?.singleOrNull())
            }
        }
        rule.waitUntil(10_000) { resultRow.get()?.key == rows.last().key }

        rule.runOnIdle {
            justPolled.set(true)
            source.value = original.copy(transfers = rows.map { it.copy(progressPpm = 100_000) })
        }
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Progress 100000").fetchSemanticsNodes().size == 1
        }

        assertEquals(rows.last().key, resultRow.get()?.key)
        // The selected-file panel depends on a settled result. A pure progress poll
        // must not take it out of composition and cancel an independent metadata read.
        assertFalse(pendingDuringPoll.get())
    }

    @Test fun collectionsNarrowTheViewIncludingNestedOnesAndAreSearchable() {
        val environment = EnvironmentId("fixture")
        val rows = (1..4).map { index ->
            val key = UnifiedTransferKey.of(environment, index.toString(16).padStart(40, '0'))
            UnifiedTransferObservation(key, "Item $index", "Item $index", 1000, 0, true, 0, 0, 0)
        }
        val source = EnvironmentTransferSnapshot(environment, EnvironmentAvailability.LIVE, true, 1, rows)
        val memberships = mapOf(
            rows[0].key to listOf("Movies / Sci-fi"),
            rows[1].key to listOf("Movies"),
            rows[2].key to listOf("Music"))
        val chosen = AtomicReference<List<UnifiedTransferKey>?>()
        val searched = AtomicReference<List<UnifiedTransferKey>?>()
        val loading = AtomicReference<Any?>("unset")
        rule.setContent {
            chosen.set(rememberCombinedTransferSearch(listOf(source), UnifiedTransferQuery(), emptyMap(),
                memberships, "movies")?.transfers?.map { it.key })
            searched.set(rememberCombinedTransferSearch(listOf(source), UnifiedTransferQuery(search = "sci-fi"), emptyMap(),
                memberships)?.transfers?.map { it.key })
            loading.set(rememberCombinedTransferSearch(listOf(source), UnifiedTransferQuery(), emptyMap(), null, "Movies"))
        }
        rule.runOnIdle {
            assertEquals(listOf(rows[0].key, rows[1].key), chosen.get())
            assertEquals(listOf(rows[0].key), searched.get())
            // Memberships not read yet: the chosen collection shows the pending state, never every row.
            assertNull(loading.get())
        }
    }

    @Test fun collectionProjectionRetiresPriorAccountAndReadsMembershipEdits() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TransferCollectionStore(context)
        val hash = "a".repeat(40)
        val scopes = mutableStateOf("first-account")
        val leaked = AtomicBoolean()
        check(store.add("first-account", hash, "First"))
        check(store.add("second-account", hash, "Second"))
        rule.setContent {
            val scope = scopes.value
            val memberships = rememberCollectionMemberships(store, scope, setOf(hash))
            val names = memberships?.get(hash)
            Text(names?.joinToString() ?: "Waiting for collections")
            SideEffect {
                if (scope == "second-account" && names?.contains("First") == true) leaked.set(true)
            }
        }
        fun shows(names: String) = rule.waitUntil(10_000) {
            rule.onAllNodesWithText(names).fetchSemanticsNodes().size == 1
        }
        shows("First")
        rule.runOnIdle { scopes.value = "second-account" }
        shows("Second")
        rule.runOnIdle { check(store.add("second-account", hash, "New")) }
        shows("New, Second")
        assertFalse(leaked.get())
    }

    @Test fun collectionChipsCountNestedMembersAndChooseOne() {
        val environment = EnvironmentId("fixture")
        val a = UnifiedTransferKey.of(environment, "1".padStart(40, '0'))
        val b = UnifiedTransferKey.of(environment, "2".padStart(40, '0'))
        val picked = AtomicReference<String?>("none")
        rule.setContent {
            CombinedCollectionChips(mapOf(a to listOf("Movies / Sci-fi"), b to listOf("Movies")), null) { picked.set(it) }
        }
        rule.onNodeWithText("Movies · 2").performClick()
        rule.runOnIdle { assertEquals("Movies", picked.get()) }
        rule.onNodeWithText("Movies / Sci-fi · 1").assertExists()
        rule.onNodeWithText("Any collection").assertExists()
    }

    @Test fun aClientsOwnLabelNarrowsTheViewAndNoLabelsShowNoChips() {
        val environment = EnvironmentId("fixture")
        fun row(index: Int, labels: List<String>?) = UnifiedTransferObservation(
            UnifiedTransferKey.of(environment, index.toString(16).padStart(40, '0')), "Item $index", "Item $index", 1000, 0, true, 0, 0, 0,
            clientLabels = labels)
        val rows = listOf(row(1, listOf("tv", "keep")), row(2, listOf("keep")), row(3, emptyList()), row(4, null))
        val source = EnvironmentTransferSnapshot(environment, EnvironmentAvailability.LIVE, true, 1, rows)
        val view = CombinedSessionView()
        val shown = AtomicReference<List<String>?>()
        rule.setContent {
            shown.set(rememberCombinedTransferSearch(listOf(source), UnifiedTransferQuery(), emptyMap(), label = view.label)
                ?.transfers?.map { it.displayName })
            androidx.compose.foundation.layout.Column {
                CombinedLabelChips(listOf(source), view.label) { view.label = it }
                CombinedLabelChips(listOf(source.copy(transfers = rows.drop(2))), null) {}
            }
        }
        rule.onNodeWithText("tv · 1").assertExists()
        rule.onNodeWithText("keep · 2").performClick()
        rule.runOnIdle {
            assertEquals(listOf("Item 1", "Item 2"), shown.get())
            assertEquals("Viewing: All · Started · labelled keep", combinedViewingLabel("All", "Started", null, null, view.label))
            view.showAll()
        }
        rule.runOnIdle { assertEquals(4, shown.get()?.size) }
    }

    @Test fun aChosenTypeNarrowsTheViewAndWaitsForClassification() {
        val environment = EnvironmentId("fixture")
        val rows = (1..3).map { index ->
            val key = UnifiedTransferKey.of(environment, index.toString(16).padStart(40, '0'))
            UnifiedTransferObservation(key, "Item $index", "Item $index", 1000, 0, true, 0, 0, 0)
        }
        val source = EnvironmentTransferSnapshot(environment, EnvironmentAvailability.LIVE, true, 1, rows)
        val types = mapOf(rows[0].key to io.github.gamesbyian.chunks.media.MediaTypeGroup.TV,
            rows[1].key to io.github.gamesbyian.chunks.media.MediaTypeGroup.MOVIES)
        val tv = AtomicReference<List<UnifiedTransferKey>?>()
        val pending = AtomicReference<Any?>("unset")
        rule.setContent {
            tv.set(rememberCombinedTransferSearch(listOf(source), UnifiedTransferQuery(), emptyMap(),
                types = types, type = io.github.gamesbyian.chunks.media.MediaTypeGroup.TV)?.transfers?.map { it.key })
            pending.set(rememberCombinedTransferSearch(listOf(source), UnifiedTransferQuery(), emptyMap(),
                types = null, type = io.github.gamesbyian.chunks.media.MediaTypeGroup.TV))
        }
        rule.runOnIdle {
            assertEquals(listOf(rows[0].key), tv.get())
            assertNull(pending.get())
        }
    }

    @Test fun aTransfersOwnFilesDecideItsTypeOnlyForTheNameTheyWereReadUnder() {
        val environment = EnvironmentId("fixture")
        val folder = UnifiedTransferKey.of(environment, "a".repeat(40))
        val renamed = UnifiedTransferKey.of(environment, "b".repeat(40))
        val rows = listOf(UnifiedTransferObservation(folder, "Hackers (1995)", "Hackers (1995)", 1000, 0, true, 0, 0, 0),
            UnifiedTransferObservation(renamed, "Holiday 2019", "Holiday 2019", 1000, 0, true, 0, 0, 0))
        val source = EnvironmentTransferSnapshot(environment, EnvironmentAvailability.LIVE, true, 1, rows)
        val kinds = mutableStateOf(emptyMap<io.github.gamesbyian.chunks.media.MediaTransferKey, Pair<String, io.github.gamesbyian.chunks.media.MediaKind>>())
        val seen = AtomicReference<Map<UnifiedTransferKey, io.github.gamesbyian.chunks.media.MediaTypeGroup>?>()
        rule.setContent {
            val types = rememberCombinedMediaTypes(listOf(source), emptyMap(), kinds.value)
            Text("Types ${types?.values}")
            SideEffect { seen.set(types) }
        }
        rule.waitUntil(10_000) { seen.get() != null }
        assertEquals(io.github.gamesbyian.chunks.media.MediaTypeGroup.OTHER, seen.get()!![folder])
        rule.runOnIdle {
            kinds.value = mapOf(
                io.github.gamesbyian.chunks.media.MediaTransferKey.of(folder) to ("Hackers (1995)" to io.github.gamesbyian.chunks.media.MediaKind.MOVIE),
                // Read under an earlier name: no longer this transfer's evidence.
                io.github.gamesbyian.chunks.media.MediaTransferKey.of(renamed) to ("Old name" to io.github.gamesbyian.chunks.media.MediaKind.IMAGE))
        }
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("MOVIES", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(io.github.gamesbyian.chunks.media.MediaTypeGroup.MOVIES, seen.get()!![folder])
        assertEquals(io.github.gamesbyian.chunks.media.MediaTypeGroup.OTHER, seen.get()!![renamed])
    }

    @Test fun typeGroupsFollowTheFixedOrderWithTypelessRowsLastUnheaded() {
        val environment = EnvironmentId("fixture")
        val rows = (1..4).map { index ->
            val key = UnifiedTransferKey.of(environment, index.toString(16).padStart(40, '0'))
            UnifiedTransferObservation(key, "Item $index", "Item $index", 1000, 0, true, 0, 0, 0)
        }
        val source = EnvironmentTransferSnapshot(environment, EnvironmentAvailability.LIVE, true, 1, rows)
        val result = io.github.gamesbyian.chunks.model.UnifiedTransferCatalog.query(listOf(source), UnifiedTransferQuery())
        val groups = combinedTypeGroups(result, mapOf(rows[0].key to io.github.gamesbyian.chunks.media.MediaTypeGroup.MUSIC,
            rows[1].key to io.github.gamesbyian.chunks.media.MediaTypeGroup.MOVIES, rows[2].key to io.github.gamesbyian.chunks.media.MediaTypeGroup.MUSIC))
        // Type-less rows (adult or unresolved) come last with no named, counted heading.
        assertEquals(listOf("Movies" to 1, "Music" to 2, "" to 1), groups.map { it.first to it.second.size })
    }
}

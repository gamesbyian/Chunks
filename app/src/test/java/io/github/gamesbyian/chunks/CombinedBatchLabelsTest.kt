package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientLabelField
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O014: one label for several transfers, reviewed first and then changed one at a time on each client. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class CombinedBatchLabelsTest {
    @get:Rule val rule = createComposeRule()

    /** Tags on the first client; one existing-only category besides them on the other. */
    private class Client(val both: Boolean) : TorrentClient by RemotePeerBansTest.BanClient(emptySet()) {
        val tags = mutableMapOf<String, List<String>>()
        val category = mutableMapOf<String, String>()
        val writes = mutableListOf<String>()
        var lost: String? = null
        override val reportsLabels get() = true
        override suspend fun labels(hash: String) = listOfNotNull(
            ClientLabelField("category", true, listOfNotNull(category[hash]), listOf("movies", "tv"), createdFirst = true).takeIf { both },
            ClientLabelField("tag", false, tags[hash].orEmpty(), emptyList()))
        override suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean) {
            writes += hash
            if (hash == lost) throw IOException("reply lost")
            if (fresh.single) { if (on) category[hash] = label else category -= hash } else tags[hash] = fresh.with(label, on)
        }
    }

    private val one = Client(both = false)
    private val two = Client(both = true)
    private fun hash(n: Int) = "$n".repeat(40)
    private fun row(client: String, n: Int) = UnifiedTransferObservation(UnifiedTransferKey.of(EnvironmentId(client), hash(n)),
        "Job $n", "Job $n", null, null, null, null, null, null)
    private val rows = listOf(row("a", 1), row("a", 2), row("b", 3), row("gone", 4))
    private var owned = true
    private val connections = listOf("a" to one, "b" to two).map { (id, client) ->
        ProtocolMoveTarget(id, "Client $id", null, ownerCurrent = { owned }) { ClientOperations(client) } }
    private fun review(label: String, on: Boolean, category: Boolean = false) = runBlocking {
        BatchLabels.review(rows, connections.associateBy { it.id }, label, on, category) }
    private fun run(plan: BatchLabelPlan, current: () -> Boolean = { true }) = runBlocking { BatchLabels.run(plan, current, waitMs = 1) }

    @Test fun eachTransferIsReviewedOnItsOwnClientAndAnUnconfirmedOneEndsTheBatch() {
        one.tags[hash(1)] = listOf("keep")
        val added = review("keep", true)
        assertEquals(listOf(hash(2), hash(3)), added.steps.map { it.hash })
        assertEquals(listOf("Job 1: not changed. It already has this tag.", "Job 2 on Client a: gets this tag.",
            "Job 3 on Client b: gets this tag.", "Job 4: not changed. Its client is not connected."), added.lines)
        assertTrue(one.writes.isEmpty() && two.writes.isEmpty())
        assertEquals(listOf("Labels confirmed on 2 of 2 transfers."), run(added))
        assertEquals(listOf("keep"), two.tags[hash(3)])

        // Someone else's change since the review is passed over; it is not a reason to stop.
        val off = review("keep", false)
        one.tags[hash(1)] = listOf("keep", "theirs")
        assertEquals(2, run(off).size)
        assertEquals(listOf(listOf("keep", "theirs"), emptyList<String>(), emptyList()), listOf(one.tags[hash(1)], one.tags[hash(2)], two.tags[hash(3)]))

        val next = review("new", true)
        one.lost = hash(1)
        val before = one.writes.size
        assertEquals("The batch stopped here. 2 not sent.", run(next).last())
        assertEquals(before + 1, one.writes.size)
        owned = false
        assertEquals("The connection or this view changed. 3 not sent.", run(next).last())
        assertEquals(before + 1, one.writes.size)
    }

    @Test fun aReplacedOrNewCategoryIsNamedInTheReview() {
        two.category[hash(3)] = "tv"
        val plan = review("movies", true, category = true)
        assertTrue("Job 3 on Client b: category changes from tv." in plan.lines)
        run(plan)
        assertEquals("movies", two.category[hash(3)])
        assertEquals(null, two.tags[hash(3)])
        assertTrue("Job 3 on Client b: category changes from movies. It is created there first, without a folder or rules." in
            review("books", true, category = true).lines)
    }

    @Test fun nothingIsSentBeforeTheReviewIsConfirmed() {
        var done: Pair<List<String>, Set<String>>? = null
        rule.setContent { val scope = rememberCoroutineScope(); ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            CombinedBatchLabels(rows, listOf("keep"), offersCategory = true, enabled = true, connections = { connections }, scope = scope,
                current = { true }, onRunning = {}, onDone = { lines, touched -> done = lines to touched })
        } } }
        rule.onNodeWithTag("$BATCH_LABELS_TAG.add").assertIsNotEnabled()
        rule.onNodeWithText("keep").performClick()
        rule.onNodeWithTag("$BATCH_LABELS_TAG.add").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("$BATCH_LABELS_TAG.confirm").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Add “keep” on 3 of 4 transfers, one at a time. The first unconfirmed result stops the batch.").assertExists()
        assertTrue(one.writes.isEmpty() && two.writes.isEmpty())
        rule.onNodeWithTag("$BATCH_LABELS_TAG.confirm").performScrollTo().performClick()
        rule.waitUntil(10_000) { done != null }
        assertEquals(listOf("Labels confirmed on 3 of 3 transfers.") to setOf("a", "b"), done)
    }
}

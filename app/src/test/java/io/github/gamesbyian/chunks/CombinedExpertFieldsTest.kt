package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.ReportedTransferFacts
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import io.github.gamesbyian.chunks.model.TrackerFacts
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferCatalog
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CombinedExpertFieldsTest {
    @get:Rule val rule = createComposeRule()
    private val device = EnvironmentId("local")
    private val server = EnvironmentId("server-1")
    private fun row(env: EnvironmentId) = UnifiedTransferObservation(UnifiedTransferKey.of(env, "a".repeat(40)),
        "Sample", "Sample", null, null, null, null, null, null)
    private val full = row(device).copy(sizeBytes = 100, remainingWantedBytes = 60, peers = 7, reportedSaveFolder = "/data",
        swarm = SwarmHealthFacts("Test", 7, 3, 20, 9, null, 1250), trackers = TrackerFacts.of(3, 1, 0, 1), clientLabels = listOf("tv", "keep"))
    private fun source(env: EnvironmentId, vararg rows: UnifiedTransferObservation) =
        EnvironmentTransferSnapshot(env, EnvironmentAvailability.LIVE, true, 1L, rows.toList())

    @Test fun everyFieldShowsTheClientsOwnValueAndUnknownIsNeverZero() {
        // The added date is not a card field any more: every expanded card shows it.
        rule.setContent { CombinedExpertRowFields(full, TransferRowField.entries.toSet()) }
        rule.onNodeWithText(listOf("Exact size · 100 bytes", "Connected peers · 7",
            "Remaining bytes · 60 bytes", "Connected seeds · 3", "Tracker-reported seeds · 20",
            "Tracker-reported leechers · 9", "Available copies · 1.25",
            "Tracker status · 1 working, 0 updating, 1 failing, 1 not contacted", "Save folder · /data",
            "Info hash · " + "a".repeat(40), "Client labels · tv, keep", "Finished date · Not reported",
            "Uploaded bytes · Not reported", "Last activity · Not reported", "Place in the client's queue · Not reported").joinToString("\n")).assertIsDisplayed()
        assertEquals(listOf(TransferRowField.INFO_HASH), TransferRowField.entries.filter { it.reported(row(server)) != null })
    }

    @Test fun aSearchFindsAClientsOwnLabelsAndNoneIsNotUnknown() {
        val labelled = row(server).copy(clientLabels = listOf("tv/new", "Keep"))
        val other = row(server).copy(key = UnifiedTransferKey.of(server, "b".repeat(40)), clientLabels = emptyList())
        fun found(search: String) = UnifiedTransferCatalog.query(listOf(source(server, labelled, other)),
            UnifiedTransferQuery(search = search)).transfers
        assertEquals(listOf(labelled), found("keep"))
        assertEquals(listOf(labelled), found("tv/new"))
        assertEquals(2, found("Sample").size)
        assertEquals("None", TransferRowField.CLIENT_LABELS.reported(other))
        assertNull(TransferRowField.CLIENT_LABELS.reported(row(server)))
    }

    @Test fun reportedLabelsKeepTheirTextAndAnOddReportIsUnknown() {
        val labels = io.github.gamesbyian.chunks.model.ReportedTransferFacts::labels
        assertEquals(listOf("a", "b c"), labels(org.json.JSONArray("""["a"," b c ","","a"]""")))
        assertEquals(emptyList<String>(), labels(""))
        for (odd in listOf(null, 3, org.json.JSONArray("[1]"), "x".repeat(2_000), org.json.JSONObject.NULL)) assertNull(labels(odd))
    }

    @Test fun aLocalLocatorIsNeverShownAsAnInfoHash() {
        assertNull(TransferRowField.INFO_HASH.reported(row(device).copy(localIdentityUnresolved = true)))
    }

    @Test fun sortAndFieldChoicesNeverShareALabel() {
        val sorts = CombinedSortChoices.map { it.second }
        val shown = TransferRowField.entries.map { it.label() }
        assertEquals(emptyList<String>(), (sorts + shown).groupBy { it }.filterValues { it.size > 1 }.keys.toList())
    }

    @Test fun missingFactsNameOnlyClientsThatReportNone() {
        val labels = mapOf(device to "This device", server to "Seedbox")
        val query = UnifiedTransferQuery(sortKey = UnifiedSortKey.AVAILABILITY, filter = UnifiedTransferFilter.TRACKER_ERROR,
            rowPresentation = TransferRowPresentation(fields = setOf(TransferRowField.CONNECTED_SEEDS, TransferRowField.INFO_HASH)))
        assertEquals(listOf("Seedbox: Availability, Tracker status, Connected seeds"),
            unreportedFacts(listOf(source(device, full, row(device).copy(key = UnifiedTransferKey.of(device, "b".repeat(40)))),
                source(server, row(server))), labels, query))
        assertEquals(emptyList<String>(), unreportedFacts(listOf(source(server)), labels, query))
        assertEquals(emptyList<String>(), unreportedFacts(listOf(source(server, row(server))), labels, UnifiedTransferQuery()))
    }

    @Test fun everyNewChoiceSurvivesSavingAndMovingToAnotherDevice() {
        for (key in UnifiedSortKey.entries) for (filter in UnifiedTransferFilter.entries) {
            val query = UnifiedTransferQuery(sortKey = key, direction = UnifiedSortDirection.DESCENDING, filter = filter,
                rowPresentation = TransferRowPresentation(true, TransferRowField.entries.toSet(), TransferRowDensity.STANDARD))
            assertEquals(query, CombinedViewPreferences.decode(CombinedViewPreferences.encode(query)))
            val scoped = PortableViewScope(true, 64 - 1, filter, PortableTransferDisplay.applyTo(UnifiedTransferQuery(), query))
            assertEquals(scoped, PortableViewScope.parse(scoped.encode()))
        }
        assertEquals(UnifiedSortKey.entries.toSet(), CombinedSortChoices.map { it.first }.toSet())
    }

    @Test fun remoteRatioAndDateAcceptOnlyRealValues() {
        fun ratio(text: String) = ReportedTransferFacts.ratioThousandths(JSONObject("{\"v\":$text}").opt("v"))
        fun added(text: String) = ReportedTransferFacts.addedAtMillis(JSONObject("{\"v\":$text}").opt("v"))
        assertEquals(1_235L, ratio("1.2349"))
        assertEquals(0L, ratio("0"))
        for (odd in listOf("-1", "-2.0", "9999", "\"1.5\"", "null", "true")) assertNull(odd, ratio(odd))
        assertNull(ReportedTransferFacts.ratioThousandths(Double.NaN))
        assertEquals(1_700_000_000_000L, added("1700000000"))
        assertEquals(1_700_000_000_000L, added("1700000000.75"))
        for (odd in listOf("0", "-1", "1700000000000", "\"1700000000\"", "null")) assertNull(odd, added(odd))
        assertNull(ReportedTransferFacts.addedAtMillis(null))
    }
}

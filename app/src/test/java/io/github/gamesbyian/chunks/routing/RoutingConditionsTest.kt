package io.github.gamesbyian.chunks.routing

import io.github.gamesbyian.chunks.media.MediaConfidence
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.routing.RoutingCondition.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RoutingConditionsTest {
    private fun evaluate(vararg conditions: RoutingCondition, files: List<String>? = listOf("MOVIES/Example.MKV"),
                         hosts: Set<String>? = emptySet(), name: String = "Example.mkv",
                         confidence: MediaConfidence = MediaConfidence.MEDIUM): SmartRoutingEvaluator.Result =
        SmartRoutingEvaluator(name, files, hosts, null, null, null).evaluate(conditions.toList(), confidence)

    @Test fun unobservedInventoryRemainsUnknownAndAKnownMismatchWins() {
        val video = Extension("mkv")
        assertEquals(RoutingRuleStatus.MISSING_EVIDENCE, evaluate(video, files = null).status)
        assertEquals(setOf(RoutingEvidenceField.FILES), evaluate(video, files = null).missing)
        assertEquals(RoutingRuleStatus.NOT_MATCHED, evaluate(video, files = emptyList()).status)
        assertEquals(RoutingRuleStatus.NOT_MATCHED, evaluate(video, NameContains("music"), files = null).status)
    }

    @Test fun aDisprovedRuleDoesNotClassifyItsFileInventory() {
        var reads = 0
        val files = object : AbstractList<String>() {
            override val size = 100
            override fun get(index: Int): String {
                reads++
                return "Show S01E01 $index.mkv"
            }
        }
        val rejected = evaluate(DisplayName("Unknown alias"), NameContains("other series"),
            Kind(MediaKind.TV_EPISODE), files = files)
        assertEquals(RoutingRuleStatus.NOT_MATCHED, rejected.status)
        assertEquals(emptySet<RoutingEvidenceField>(), rejected.missing)
        assertEquals(0, reads)
    }

    @Test fun fileConditionsUseLeafSuffixesAndWholeFolderSegments() {
        assertEquals(RoutingRuleStatus.MATCHED, evaluate(Extension(".mkv"), Folder("movies")).status)
        assertEquals(RoutingRuleStatus.NOT_MATCHED, evaluate(Extension("mkv"), files = listOf("Movies/fake.mkv.exe")).status)
        assertEquals(RoutingRuleStatus.NOT_MATCHED, evaluate(Folder("movies"), files = listOf("NotMovies/fake.mkv")).status)
        assertEquals(RoutingRuleStatus.MATCHED, evaluate(Folder("movies"), files = listOf("MOVIES\\feature.mkv")).status)
        assertEquals(RoutingRuleStatus.MATCHED, evaluate(EveryExtension("mkv"), files = listOf("a.MKV", "b.mkv")).status)
        assertEquals(RoutingRuleStatus.NOT_MATCHED, evaluate(EveryExtension("mkv"), files = listOf("a.MKV", "b")).status)
    }

    @Test fun trackerConditionsMatchOnlyTheExactCanonicalHost() {
        val tracker = TrackerHost("tracker.example.org")
        assertEquals(RoutingRuleStatus.MATCHED, evaluate(tracker, hosts = setOf("TRACKER.EXAMPLE.ORG.")).status)
        assertEquals(RoutingRuleStatus.NOT_MATCHED, evaluate(tracker, hosts = setOf("tracker.example.org.other.test")).status)
        assertEquals(RoutingRuleStatus.MISSING_EVIDENCE, evaluate(tracker, hosts = null).status)
        assertThrows(IllegalArgumentException::class.java) { TrackerHost("https://tracker.example.org/secret") }
    }

    @Test fun typedClassificationUsesLocalEvidenceAndTitleConditionsKeepTheirConfidence() {
        assertEquals(RoutingRuleStatus.MATCHED, evaluate(Kind(MediaKind.TV_EPISODE),
            name = "Babylon.5.S02E07.mkv", files = listOf("Babylon.5.S02E07.mkv")).status)
        assertEquals(RoutingRuleStatus.LOW_CONFIDENCE,
            evaluate(NameContains("example"), confidence = MediaConfidence.HIGH).status)
    }

    @Test fun aGroupMatchesAnyOfItsValuesWhileAllOtherConditionsStillApply() {
        val types = AnyOf(listOf(Extension("mp4"), Extension("mkv")))
        val files = List(3) { "$it.mkv" }
        assertEquals(RoutingRuleStatus.MATCHED, evaluate(types, MinimumFiles(3), MaximumFiles(3), files = files).status)
        assertEquals(RoutingRuleStatus.NOT_MATCHED, evaluate(types, NameContains("music"), files = files).status)
        assertEquals(RoutingRuleStatus.NOT_MATCHED, evaluate(types, MaximumFiles(2), files = files).status)
        assertEquals(RoutingRuleStatus.MISSING_EVIDENCE, evaluate(types, files = null).status)
        assertThrows(IllegalArgumentException::class.java) { AnyOf(listOf(Extension("mkv"))) }
        assertThrows(IllegalArgumentException::class.java) { AnyOf(listOf(Extension("mkv"), Extension("mkv"))) }
        assertThrows(IllegalArgumentException::class.java) { AnyOf(listOf(Extension("mkv"), NameContains("x"))) }
        assertThrows(IllegalArgumentException::class.java) { AnyOf(listOf(types, types)) }
    }
}

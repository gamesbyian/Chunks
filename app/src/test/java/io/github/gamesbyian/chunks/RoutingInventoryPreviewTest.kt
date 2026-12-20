package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.*
import io.github.gamesbyian.chunks.routing.RoutingCondition
import org.junit.Assert.*
import org.junit.Test

class RoutingInventoryPreviewTest {
    @Test fun winningUnavailableAccountCannotBeReplacedOrInferredFromAnAlias() {
        val local = EnvironmentSnapshots.LOCAL
        val target = "b".repeat(64)
        val labels = mapOf(local.value to "Phone", target to "Library")
        val row = UnifiedTransferObservation(UnifiedTransferKey.of(local, "a".repeat(40)),
            "book.epub", "show.S01E02.mkv", 512, null, null, null, null, null, metadataPending = false)
        val first = SmartRoutingPreview.Rule("episodes", 2, SmartRoutingPreview.Kind.TV, 90, target,
            listOf(RoutingCondition.MinimumBytes(512)))
        val policy = SmartRoutingPolicyStore.Policy(true, rules = listOf(first,
            first.copy(id = "later", priority = 1, targetEnvironmentId = local.value)))
        assertTrue(inventoryRoute(policy, row, labels).contains("Review job copy to Library"))
        assertTrue(inventoryRoute(policy, row, labels - target).contains("Destination unavailable"))
        assertTrue(inventoryRoute(policy, row, labels - local.value).contains("Source inventory unavailable"))
        assertEquals("Metadata unconfirmed", inventoryRoute(policy, row.copy(metadataPending = null), labels))
        assertEquals("Leave in place by policy", inventoryRoute(policy.copy(leaveInPlace = true), row, labels))
        assertTrue(inventoryRoute(policy, row.copy(sizeBytes = null), labels).contains("Missing size"))
        assertTrue(inventoryRoute(policy, row.copy(displayName = "x".repeat(300)), labels).contains("Library"))
    }

    @Test fun onlyOneFullyObservedRosterCanSupplyFileConditions() {
        val key = UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, "b".repeat(40))
        val row = UnifiedTransferObservation(key, "Alias", "Folder", 512, null, null, null, null, null,
            metadataPending = false)
        val source = SelectedFileSearch.SourceResult(key, SelectedFileSearch.Coverage.OBSERVED, 2)
        val files = listOf("Folder/a.flac", "Folder/b.flac").mapIndexed { i, path ->
            SelectedFileSearch.Match(key, "Local", "Alias", i, path, 256, null, 100,
                io.github.gamesbyian.chunks.rpc.ClientFilePriority.NORMAL)
        }
        val exact = SelectedFileSearch.Result(files, listOf(source))
        assertNull(routingFiles(exact.copy(matches = files.take(1)), row))
        assertNull(routingFiles(exact.copy(matches = listOf(files.first(), files.first())), row))
        assertNull(routingFiles(exact.copy(sources = listOf(source.copy(coverage = SelectedFileSearch.Coverage.LIMITED))), row))
        assertNull(routingFiles(exact, row.copy(metadataPending = true)))
        val input = requireNotNull(routingFiles(exact, row))
        val target = "d".repeat(64)
        val rule = SmartRoutingPreview.Rule("tracks", 1, SmartRoutingPreview.Kind.MUSIC, 90, target,
            listOf(RoutingCondition.Folder("Folder"), RoutingCondition.FileCount(2), RoutingCondition.EveryExtension("flac")))
        val policy = SmartRoutingPolicyStore.Policy(true, rules = listOf(rule,
            rule.copy(id = "other", conditions = listOf(RoutingCondition.TrackerHost("hidden.example")))))
        val report = fileRuleReport(policy, input, 0, mapOf(target to "Library"))
        assertTrue(report.contains("Matches this rule") && report.contains("Library"))
        val missing = fileRuleReport(policy, input, 1, emptyMap())
        assertTrue(missing.contains("Missing trackers") && missing.contains("Destination unavailable"))
        assertFalse(missing.contains("hidden.example") || report.contains("a.flac"))
    }
}

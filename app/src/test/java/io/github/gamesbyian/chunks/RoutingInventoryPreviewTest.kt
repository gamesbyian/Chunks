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
}

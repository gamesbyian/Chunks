package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingRule
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PortableSeedingRulesTest {
    private val saved = SeedingRule("one", "My private site", true, setOf("tracker.example.org"), true,
        SeedingPolicy(ratioGoal = BigDecimal("2.0")), setOf("local", "remote:secret-account"), true)

    @Test fun rulesTravelInOrderWithoutClientsAndArriveApplyingToNone() {
        val second = saved.copy(id = "two", name = "Ratio", nameIsCustom = false,
            trackerDomains = setOf("other.example.net"), privateOnly = null)
        val empty = saved.copy(id = "three", trackerDomains = emptySet())
        val export = PortableSeedingRules.encode(listOf(saved, second, empty))!!
        assertEquals(2 to 1, export.included to export.left)
        assertTrue("secret-account" !in export.text && "local" !in export.text)
        val entries = PortableSeedingRules.decode(export.text)!!
        assertEquals(listOf("My private site", null), entries.map { it.name })
        assertTrue(entries[0].matches(saved) && entries[1].matches(second))
        val imported = entries[0].rule(setOf("local"))
        assertTrue(imported.environments.isEmpty() && !imported.includeFutureEnvironments)
        assertTrue(!imported.appliesTo("local"))
        assertTrue(imported.id != saved.id && imported.nameIsCustom)
    }

    @Test fun oneBadEntryOrAnyOtherDocumentRefusesEverything() {
        val text = PortableSeedingRules.encode(listOf(saved))!!.text
        assertNull(PortableSeedingRules.decode(text.replace("tracker.example.org", "https://tracker.example.org/a")))
        assertNull(PortableSeedingRules.decode(PortableSeedingTemplate.encode(saved)!!))
        assertNull(PortableSeedingRules.decode("{}"))
    }
}

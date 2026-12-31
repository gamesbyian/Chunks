package io.github.gamesbyian.chunks.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionMembershipRulesTest {
    @Test fun membershipsAreManyToManyAndCaseInsensitiveWithoutRenamingFiles() {
        val names = linkedSetOf<String>()
        assertTrue(CollectionMembershipRules.addValidatedName(names,
            requireNotNull(CollectionMembershipRules.cleanName("  Star Trek  "))))
        assertTrue(CollectionMembershipRules.addValidatedName(names, "Science Fiction"))
        assertTrue(CollectionMembershipRules.addValidatedName(names, "STAR TREK"))
        assertEquals(setOf("Star Trek", "Science Fiction"), names)
        assertEquals(setOf("Science Fiction"), CollectionMembershipRules.removeValidatedName(names, "star trek"))
        assertTrue(CollectionMembershipRules.removeValidatedName(names, "missing").size == 2)
    }

    @Test fun rejectsControlSpoofingBlankAndOversizedNames() {
        for (invalid in listOf("", "   ", "bad\nname", "bidi\u202Ereversal",
            "a".repeat(81), "🔥".repeat(65))) {
            assertNull(invalid, CollectionMembershipRules.cleanName(invalid))
        }
        assertEquals("Star Trek: TNG", CollectionMembershipRules.cleanName(" Star Trek: TNG "))
        assertEquals("🎬 Movies", CollectionMembershipRules.cleanName("🎬 Movies"))
    }

    @Test fun boundsMembershipCountAndDoesNotDiscardExistingChoices() {
        val full = (1..CollectionMembershipRules.MAX_PER_TRANSFER)
            .mapTo(linkedSetOf()) { "My collection $it" }
        val before = full.toSet()
        assertFalse(CollectionMembershipRules.addValidatedName(full, "another one"))
        assertTrue(CollectionMembershipRules.addValidatedName(full, "MY COLLECTION 1"))
        assertEquals(before, full)
        assertEquals(full.size - 1, CollectionMembershipRules.removeValidatedName(full, "my collection 5").size)
    }

    @Test fun namesAreOrderedForAccessiblePredictablePresentation() {
        assertEquals(listOf("Books", "Movies", "Star Trek"),
            CollectionMembershipRules.ordered(setOf("Star Trek", "Movies", "Books")))
        assertFalse(CollectionMembershipRules.ordered(setOf("bad\u202E")).isNotEmpty())
    }
}

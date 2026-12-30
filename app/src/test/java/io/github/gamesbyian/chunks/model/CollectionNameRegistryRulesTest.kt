package io.github.gamesbyian.chunks.model

import org.junit.Assert.*
import org.junit.Test

class CollectionNameRegistryRulesTest {
    @Test fun pasteOnlyOffersNewNamesAndRejectsTheWholeInvalidBatch() {
        assertEquals(listOf("Books", "Video"), CollectionNameRegistryRules.additions(
            listOf("Music"), " Video \r\nMUSIC\nBooks\nbooks\n\n"))
        assertNull(CollectionNameRegistryRules.additions(emptyList(), "Good\nbad\u202Ename"))
        val almostFull = (1..255).map { "Collection $it" }
        assertNull(CollectionNameRegistryRules.additions(almostFull, "Books\nVideo"))
        assertEquals(listOf("Books"), CollectionNameRegistryRules.additions(almostFull, "Books\nBOOKS"))
    }

    @Test fun emptyCollectionsRemainNamesEvenWithNoMembers() {
        val empty = CollectionNameRegistryRules.add(emptyList(), " Star Trek ")!!
        assertEquals(listOf("Star Trek"), empty)
        assertEquals(empty, CollectionNameRegistryRules.add(empty, "STAR TREK"))
        assertEquals(listOf("Books", "Star Trek"),
            CollectionNameRegistryRules.add(empty, "Books"))
    }

    @Test fun confirmedNamesKeepArrivalPriorityAndExistingSpelling() {
        val existing = CollectionMembershipRules.ordered((1..254).map { "Collection $it" })
        val confirmed = listOf("COLLECTION 1", " invalid\u202Ename", " Zulu ", "ZULU", "Áudio", "Archives")

        assertEquals(CollectionMembershipRules.ordered(existing + listOf("Zulu", "Áudio")),
            CollectionNameRegistryRules.registerConfirmed(existing, confirmed))
    }

    @Test fun namesRespectValidationAndBoundedRegistry() {
        assertNull(CollectionNameRegistryRules.add(emptyList(), "bad\u202Ename"))
        assertNull(CollectionNameRegistryRules.add(emptyList(), "   "))
        val full = (1..CollectionNameRegistryRules.MAX_NAMES).map { "Collection $it" }
        assertNull(CollectionNameRegistryRules.add(full, "Another"))
        assertEquals(CollectionNameRegistryRules.MAX_NAMES,
            CollectionNameRegistryRules.add(full, "COLLECTION 1")!!.size)
    }
}

package io.github.gamesbyian.chunks.l10n

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class JoinedPhrasesTest {
    @After fun english() { ActiveLanguage.chosen = null }

    @Test fun wordsAreJoinedAsBeforeInEnglish() {
        assertEquals("", joinedWithAnd(emptyList()))
        assertEquals("a", joinedWithOr(listOf("a")))
        assertEquals("a and b and c", joinedWithAnd(listOf("a", "b", "c")))
        assertEquals("a or b", joinedWithOr(listOf("a", "b")))
    }

    @Test fun aLanguageChoosesTheJoiningWordAndItsOrder() {
        ActiveLanguage.chosen = InstalledLanguage("custom-de", "Deutsch", "de", false,
            mapOf("l10n.both" to "{first} und {second}", "l10n.either" to "{second} oder {first}"),
            MessageNumbers.English)
        assertEquals("a und b", joinedWithAnd(listOf("a", "b")))
        assertEquals("b oder a", joinedWithOr(listOf("a", "b")))
    }
}

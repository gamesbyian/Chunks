package io.github.gamesbyian.chunks.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSearchQueryTest {
    private val options = LocalSearchQuery.Domain.OPTIONS
    private val files = LocalSearchQuery.Domain.FILES

    @Test fun readableWordsAllowCommonTyposAndIncompletePrefixes() {
        for ((query, candidate) in listOf(
            "bandwdith" to "Bandwidth",
            "throtle" to "Throttle",
            "subtitels" to "Subtitles",
            "subttitles" to "Subtitles",
            "bandxidth" to "Bandwidth",
            "bandwd" to "Bandwidth"
        )) {
            assertNotNull(query, LocalSearchQuery(query, options).cost(candidate))
        }
        assertNull(LocalSearchQuery("cat", options).cost("Car"))
        val query = LocalSearchQuery("bandwidth", options)
        assertTrue(requireNotNull(query.cost("Bandwidth")) < requireNotNull(query.cost("bandwdith")))
    }

    @Test fun normalizedWordsCanSpanAuthorizedFieldsInAnyOrder() {
        val query = LocalSearchQuery("Café office The", options)
        assertNotNull(query.cost("The.Office", "CAFE\u0301"))
        assertNull(query.cost("The.Office", "Elsewhere"))
        assertNotNull(LocalSearchQuery("C++", files).cost("Books/C++ Guide.pdf"))
        assertNull(LocalSearchQuery("C++", files).cost("Books/C Guide.pdf"))
    }

    @Test fun fuzzyPrefixAndTranspositionKeepTheirCostsAcrossDifferentCandidates() {
        val query = LocalSearchQuery("abcdefghij subttitles", options)
        val candidate = "zzzzzzzzzz abcedfghixuffix subtitles"
        assertEquals(10, query.cost(candidate))
        assertEquals(10, query.cost("subtitles", "abcedfghixuffix", "zzzzzzzzzz"))
        assertNull(query.cost("xbcdefghijuffix subtitles"))
        assertNull(query.cost("abcedfghixuffix unrelated"))
    }

    @Test fun episodeAndExtensionTokensNeverMatchByApproximation() {
        val path = "/shared/The.Office.S02E04.1080p.mkv"
        assertNotNull(LocalSearchQuery("office the S02E04", files).cost(path))
        assertNotNull(LocalSearchQuery("offcie .mkv", files).cost(path))
        assertNull(LocalSearchQuery("office S02E05", files).cost(path))
        assertNull(LocalSearchQuery("office .mvk", files).cost(path))
        assertNull(LocalSearchQuery(".mkv", files).cost("The.Office.mkva"))
        assertNull(LocalSearchQuery("flca", files).cost("Music/Track.flac"))
        assertNotNull(LocalSearchQuery(".mkv\toffcie S02E04", files).cost(path))
        assertNull(LocalSearchQuery(".mkv offcie S02E04", files).cost("mkv/The.Office.S02E04.mp4"))
        assertNull(LocalSearchQuery("offcie .mvk S02E04", files).cost("mvk/The.Office.S02E04.mp4"))
        assertNotNull(LocalSearchQuery("files.zip Archive.mkv", files).cost("Season/files.zip Archive.mkv"))
    }

    @Test fun identifiersInObservedPathsAreLiteral() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val path = "Folder/$hash.txt"
        assertNotNull(LocalSearchQuery("456789ABC", files).cost(path))
        assertNull(LocalSearchQuery("0123456789abcdef0123456789abcdef01234568", files).cost(path))
    }
}

package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Test

class PlexDeliveryNamesTest {
    private fun changes(vararg paths: String, folder: String = "Pack") = PlexDeliveryNames.changes(paths.toList(), folder)

    @Test fun onlyDocumentedChangesAreMadeAndSubtitlesFollow() {
        assertEquals(mapOf("The.Matrix.1999.1080p.mkv" to "The.Matrix.(1999).1080p.mkv", "The.Matrix.1999.1080p.en.srt" to "The.Matrix.(1999).1080p.en.srt"),
            changes("The.Matrix.1999.1080p.mkv", "The.Matrix.1999.1080p.en.srt", "readme.txt"))
        // The subtitle listed before its video gives the same names.
        assertEquals(changes("a.1x02.mkv", "a.1x02.srt"), changes("a.1x02.srt", "a.1x02.mkv"))
        assertEquals("a.s01e02.srt", changes("a.1x02.srt", "a.1x02.mkv")["a.1x02.srt"])
        assertEquals(emptyMap<String, String>(), changes("Show.s01e01.mkv", "2012.1999.2001.mkv", "Untitled.mkv", "notes.txt"))
    }

    @Test fun aSeasonFolderMovesAsAWholeOrNotAtAll() {
        assertEquals(mapOf("Staffel 02/x.s02e01.mkv" to "Season 02/x.s02e01.mkv", "Staffel 02/x.s02e01.de.srt" to "Season 02/x.s02e01.de.srt",
            "Staffel 02/cover.jpg" to "Season 02/cover.jpg", "Staffel 02/x.2x02.mkv" to "Season 02/x.s02e02.mkv"),
            changes("Staffel 02/x.s02e01.mkv", "Staffel 02/x.s02e01.de.srt", "Staffel 02/cover.jpg", "Staffel 02/x.2x02.mkv", "Extras/y.jpg"))
        // Season 3 in the folder for season 2, a folder that has the name already, and folders inside it.
        assertEquals(emptyMap<String, String>(), changes("Staffel 02/x.s02e01.mkv", "Staffel 02/x.s03e01.mkv"))
        assertEquals(emptyMap<String, String>(), changes("Staffel 02/x.s02e01.mkv", "season 02/x.s02e02.mkv"))
        assertEquals(emptyMap<String, String>(), changes("Staffel 02/x.s02e01.mkv", "Staffel 02/Bonus/y.jpg"))
        assertEquals(emptyMap<String, String>(), changes("Staffel 02/x.s02e01.mkv", "season 02/Bonus/deep/y.jpg"))
    }

    @Test fun nothingIsRenamedOntoAnotherFileOrAgainstItsFolder() {
        assertEquals(emptyMap<String, String>(), changes("Film.1999.mkv", "film.(1999).mkv"))
        assertEquals(emptyMap<String, String>(), changes("x.1x05.mkv", folder = "Season 02"))
        assertEquals(mapOf("x.1x05.mkv" to "x.s01e05.mkv"), changes("x.1x05.mkv", folder = "Season 01"))
        val long = "x.1x05." + "é".repeat(122) + ".mkv"
        assertEquals(emptyMap<String, String>(), changes(long))
    }
}

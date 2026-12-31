package io.github.gamesbyian.chunks.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaRecognizerTest {
    private fun r(name: String, vararg files: Pair<String, Long?>) =
        MediaRecognizer.recognize(name, files.map { MediaFileHint(it.first, it.second) })

    @Test fun sceneMovieWithYearAndTechnicalTokens() {
        val x = r("The.Matrix.1999.1080p.BluRay.x264-GROUP.mkv")
        assertEquals(MediaKind.MOVIE, x.kind); assertEquals("The Matrix", x.title); assertEquals(1999, x.year)
        assertEquals(MediaConfidence.MEDIUM, x.confidence)
        assertEquals("The.Matrix.1999.1080p.BluRay.x264-GROUP.mkv", x.raw)
    }

    @Test fun numericTitlesKeepTheirNumberAndUseTheLaterYear() {
        assertEquals("1917" to 2019, r("1917.2019.2160p.UHD.mkv").let { it.title to it.year })
        assertEquals("2012" to 2009, r("2012 (2009) 720p.mp4").let { it.title to it.year })
        assertEquals("Blade Runner 2049" to 2017, r("Blade.Runner.2049.2017.1080p.WEB-DL.mkv").let { it.title to it.year })
        val noYear = r("1917.1080p.mkv")
        assertEquals("1917", noYear.title); assertNull(noYear.year); assertEquals(MediaKind.VIDEO, noYear.kind)
    }

    @Test fun sequelsStayDistinct() {
        val two = r("Back.to.the.Future.Part.II.1989.1080p.mkv"); val three = r("Back.to.the.Future.Part.III.1990.1080p.mkv")
        assertEquals("Back to the Future Part II", two.title); assertEquals("Back to the Future Part III", three.title)
        assertTrue(MediaText.similarity(two.title!!, three.title!!) < 1.0)
    }

    @Test fun editionsAreRecordedAndCutFromTitle() {
        val x = r("Blade.Runner.1982.The.Final.Cut.REMASTERED.1080p.BluRay.mkv")
        assertEquals("Blade Runner", x.title); assertEquals(1982, x.year)
        assertEquals(listOf("Final Cut", "Remastered"), x.editions)
        val lotr = r("The Lord of the Rings The Fellowship of the Ring (2001) Extended Edition 2160p.mkv")
        assertEquals("The Lord of the Rings The Fellowship of the Ring", lotr.title); assertEquals(listOf("Extended"), lotr.editions)
    }

    @Test fun titlesContainingFormerlyAmbiguousTokensSurvive() {
        assertEquals("Mad Max Fury Road", r("Mad.Max.Fury.Road.2015.1080p.mkv").title)
        assertEquals("Charlottes Web", r("Charlottes.Web.2006.720p.mkv").title)
        assertEquals("Real Steel", r("Real.Steel.2011.1080p.BluRay.mkv").title)
    }

    @Test fun tvEpisodeWithEpisodeTitle() {
        val x = r("Babylon.5.S02E07.Soul.Mates.1080p.WEB-DL.mkv")
        assertEquals(MediaKind.TV_EPISODE, x.kind); assertEquals("Babylon 5", x.title)
        assertEquals(2, x.season); assertEquals(7, x.episode); assertEquals("Soul Mates", x.episodeTitle)
        assertEquals(MediaConfidence.HIGH, x.confidence)
    }

    @Test fun adjacentEpisodesAndMultiEpisodeRanges() {
        assertEquals(2, r("Show.S01E02.720p.mkv").episode); assertEquals(3, r("Show.S01E03.720p.mkv").episode)
        val multi = r("Show.S01E02E03.720p.mkv")
        assertEquals(2, multi.episode); assertEquals(3, multi.lastEpisode)
        assertEquals(5 to 12, r("The Office 5x12 HDTV.avi").let { it.season to it.episode })
    }

    @Test fun seasonPacksFromNameOrFileComposition() {
        val pack = r("Our.Planet.S01.2160p.NF.WEB-DL")
        assertEquals(MediaKind.TV_SEASON, pack.kind); assertEquals(1, pack.season); assertEquals("Our Planet", pack.title)
        val folder = r("Shogun Season 1 Complete")
        assertEquals(MediaKind.TV_SEASON, folder.kind); assertEquals("Shogun", folder.title)
        val byFiles = r("Some Show", "Some Show/ep1.S01E01.mkv" to 900L, "Some Show/ep2.S01E02.mkv" to 900L, "Some Show/x.nfo" to 1L)
        assertEquals(MediaKind.TV_SEASON, byFiles.kind)
    }

    @Test fun animeAbsoluteNumberingIsFlaggedAmbiguous() {
        val x = r("[SubsPlease] Frieren - 12 (1080p) [ABCD1234].mkv")
        assertEquals(MediaKind.TV_EPISODE, x.kind); assertEquals("Frieren", x.title); assertEquals(12, x.absoluteEpisode)
        assertTrue("absolute-episode-number" in x.ambiguities)
    }

    @Test fun musicAlbumFromCompositionWithArtistSplit() {
        val x = r("Radiohead - OK Computer (1997) [FLAC]", "01 Airbag.flac" to 30_000_000L,
            "02 Paranoid Android.flac" to 50_000_000L, "cover.jpg" to 400_000L, "rip.log" to 2_000L)
        assertEquals(MediaKind.MUSIC_ALBUM, x.kind); assertEquals("Radiohead", x.artist)
        assertEquals("OK Computer", x.title); assertEquals(1997, x.year); assertEquals(MediaConfidence.MEDIUM, x.confidence)
    }

    @Test fun unicodeAndNonLatinTitlesArePreserved() {
        val x = r("Amélie.2001.1080p.BluRay.mkv"); assertEquals("Amélie", x.title)
        val jp = r("千と千尋の神隠し (2001) 1080p.mkv"); assertEquals("千と千尋の神隠し", jp.title); assertEquals(2001, jp.year)
        val ru = r("Сталкер.1979.1080p.mkv"); assertEquals("Сталкер", ru.title)
    }

    @Test fun booksComicsAndAudiobooks() {
        val book = r("Frank Herbert - Dune.epub"); assertEquals(MediaKind.BOOK, book.kind)
        val comic = r("The Incredible Hulk 331 (1987).cbz")
        assertEquals(MediaKind.COMIC, comic.kind); assertEquals(331, comic.issue); assertEquals("The Incredible Hulk", comic.title)
        val ab = r("Stephen King - Carrie (Unabridged)", "Carrie.m4b" to 300_000_000L)
        assertEquals(MediaKind.AUDIOBOOK, ab.kind); assertEquals("Stephen King", ab.artist); assertEquals("Carrie", ab.title)
    }

    @Test fun explicitBookAndComicFormatTokensInFolderNamesClassifyWithoutFiles() {
        // Like "[FLAC]" for music: an explicit format token is a clear local cue for a pack/folder name.
        val book = r("Frank Herbert - Dune (epub)")
        assertEquals(MediaKind.BOOK, book.kind); assertEquals("Frank Herbert", book.artist); assertEquals("Dune", book.title)
        assertEquals(MediaKind.BOOK, r("Andy Weir - Project Hail Mary [EPUB MOBI AZW3]").kind)
        val comic = r("Saga 054 (2018) (Digital) (cbz)")
        assertEquals(MediaKind.COMIC, comic.kind); assertEquals(54, comic.issue); assertEquals("Saga", comic.title)
        // A video name or actual file composition still wins over a stray format word.
        assertEquals(MediaKind.MOVIE, r("Hackers.1995.1080p.BluRay.x264.mkv").kind)
        assertEquals(MediaKind.MUSIC_ALBUM, r("Some Pack (epub)", "a.flac" to 30L, "b.flac" to 30L).kind)
        // A bare title remains unknown: nothing is blindly classified for online lookup.
        assertEquals(MediaKind.UNKNOWN, r("Frank Herbert - Dune").kind)
    }

    @Test fun collectionYearRangeIsNotAReleaseYear() {
        val x = r("The Incredible Hulk (1987-1998)", "Hulk 331.cbz" to 30L, "Hulk 332.cbz" to 30L)
        assertEquals(MediaKind.COMIC, x.kind); assertEquals(1987..1998, x.yearRange); assertNull(x.year)
    }

    @Test fun softwareArchivesAndUnknownAbstain() {
        assertEquals(MediaKind.SOFTWARE, r("F-Droid-1.20.apk").kind)
        assertEquals(MediaKind.DISC_IMAGE, r("ubuntu-24.04-desktop-amd64.iso").kind)
        assertEquals(MediaKind.ARCHIVE, r("backup.7z").kind)
        val unknown = r("random_stuff")
        assertEquals(MediaKind.UNKNOWN, unknown.kind); assertEquals(MediaConfidence.NONE, unknown.confidence)
        val mixed = r("Mixed", "a.mkv" to 10L, "b.flac" to 10L, "c.epub" to 10L)
        assertEquals(MediaKind.UNKNOWN, mixed.kind)
    }

    @Test fun gamesNeedPlatformOrGroupEvidence() {
        assertEquals(MediaKind.GAME, r("Hollow.Knight.v1.5-GOG").kind)
        assertEquals(MediaKind.GAME, r("Some Game [FitGirl Repack]", "setup.exe" to 10L, "data.bin" to 1000L).kind)
    }

    @Test fun fileCompositionKeepsTheWeightAndDisplayRulesForIncompleteMetadata() {
        val weighted = r("Sample folder", "long.mkv" to 900L, "short.flac" to 10L, "short.mp3" to 10L)
        assertEquals(MediaKind.VIDEO, weighted.kind)
        assertTrue("Mostly .mkv files (1 of 3)" in weighted.evidence)
        val byCount = r("Sample folder", "long.mkv" to 900L, "short.flac" to null, "short.mp3" to 10L)
        assertEquals(MediaKind.MUSIC_ALBUM, byCount.kind)
        assertTrue("Mostly .flac/.mp3 files (2 of 3)" in byCount.evidence)
        assertEquals(MediaKind.ADULT, r("Sample folder", "short.flac" to 10L, "NSFW/blob" to null).kind)
        assertEquals(MediaKind.UNKNOWN, r("Sample folder", "empty.mkv" to 0L, "empty.flac" to 0L).kind)
    }

    @Test fun adultMarkersAreSensitiveAndNeverLookupable() {
        val x = r("Something.XXX.1080p.mp4")
        assertEquals(MediaKind.ADULT, x.kind); assertTrue(x.isSensitive)
        assertTrue(MediaQuerySanitizer.fromRecognition(x) is MediaQueryDecision.Refused)
    }

    @Test fun siteTagsAndReleaseGroupsAreStripped() {
        assertEquals("Dune Part Two", r("www.SomeTracker.org - Dune.Part.Two.2024.1080p.mkv").title)
        assertEquals("Frieren", r("[Erai-raws] Frieren - 03 [1080p].mkv").title)
    }

    @Test fun deterministicAndLosslessRawPreservation() {
        val name = "  Odd__Name..S03E04..ÄÖÜ.mkv"
        assertEquals(MediaRecognizer.recognize(name), MediaRecognizer.recognize(name))
        assertEquals(name, MediaRecognizer.recognize(name).raw)
        assertEquals(name, MediaRecognizer.recognize(name).interpretation.raw)
    }

    @Test fun releaseNameConventionsClassifyComicsMagazinesSoftwareAndGamesWithoutFiles() {
        fun k(n: String) = r(n).let { Triple(it.kind, it.title, it.year) }
        assertEquals(Triple(MediaKind.COMIC, "Saga", 2012), k("Saga v01 (2012) (Digital) (Zone-Empire)"))
        assertEquals(1, r("Saga v01 (2012) (Digital) (Zone-Empire)").volume)
        assertEquals(Triple(MediaKind.MAGAZINE, "National Geographic USA", 2024), k("National Geographic USA - January 2024.pdf"))
        assertEquals(Triple(MediaKind.MAGAZINE, "The Economist", 2024), k("The Economist - 13 January 2024.pdf"))
        assertEquals(MediaKind.MAGAZINE to 310, r("Linux Format Issue 310 2024").let { it.kind to it.issue })
        assertEquals(Triple(MediaKind.SOFTWARE, "Blender", null), k("Blender 4.1 Linux x64"))
        assertEquals(MediaKind.SOFTWARE to "Adobe Photoshop", r("Adobe Photoshop 2024 v25.0 x64").let { it.kind to it.title })
        assertEquals(Triple(MediaKind.GAME, "Baldurs Gate 3", null), k("Baldurs.Gate.3-RUNE"))
        assertEquals(MediaKind.DOCUMENT, r("Learn Python Programming 2nd Edition (2019) PDF").kind)
        // A title word that is also a group name, and a plain film folder, are not reclassified.
        assertEquals(MediaKind.UNKNOWN, r("Rune Factory Soundtrack Notes").kind)
        assertEquals(MediaKind.UNKNOWN, r("Interstellar (2014)").kind)
        assertEquals(MediaKind.MOVIE, r("Paris.January.2024.1080p.WEB-DL.mkv").kind)
    }

    @Test fun futureNumbersAreTitlesAndYearShapedNumbersAreNotEpisodes() {
        assertEquals(Triple(MediaKind.GAME, "Cyberpunk 2077", null), r("Cyberpunk.2077.v2.1-GOG").let { Triple(it.kind, it.title, it.year) })
        val album = r("Taylor Swift - 1989 (Taylor's Version) 2023 FLAC")
        assertEquals(MediaKind.MUSIC_ALBUM, album.kind)
        assertEquals("Taylor Swift", album.artist); assertNull(album.absoluteEpisode); assertEquals(2023, album.year)
        assertTrue(album.title!!.startsWith("1989"))
        // "Complete" only marks a TV pack.
        assertEquals("Beethoven" to "Complete Symphonies - Karajan",
            r("Beethoven - Complete Symphonies - Karajan (1963) [FLAC]").let { it.artist to it.title })
        assertEquals("The Office US", r("The Office (US) Complete Series 720p").title)
        // Anime absolute numbering still parses.
        assertEquals(5, r("[SubsPlease] Sousou no Frieren - 05 (1080p) [ABCD1234].mkv").absoluteEpisode)
    }

    @Test fun multiWorkPacksAreClassifiedButNeverLookedUpAsOneWork() {
        for (name in listOf("Pink Floyd - Discography (1967-2014) [FLAC]", "Star Wars Complete Saga 1-9 1080p BluRay x264",
            "Stephen King - 50 Book Collection [EPUB]", "Led Zeppelin - The Complete Studio Recordings (1993) [10CD Box Set] FLAC")) {
            val x = r(name)
            assertTrue(name, "multi-work-pack" in x.ambiguities)
            assertEquals(name, MediaConfidence.NONE, x.confidence)
            assertTrue(name, MediaQuerySanitizer.fromRecognition(x) is MediaQueryDecision.Refused)
        }
        assertEquals(MediaKind.MUSIC_ALBUM, r("Pink Floyd - Discography (1967-2014) [FLAC]").kind)
        // One file's tags never turn a discography into that one album.
        val disco = r("Pink Floyd - Discography (1967-2014) [FLAC]")
        assertEquals(disco, MediaRecognizer.withEmbeddedTags(disco, io.github.gamesbyian.chunks.media.inspection.EmbeddedMediaTags(
            io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat.entries.first(), artist = "Pink Floyd",
            album = "The Piper at the Gates of Dawn", year = 1967)))
        // A single show's complete pack is still that show.
        assertTrue("multi-work-pack" !in r("The Office (US) Complete Series 720p").ambiguities)
    }

    @Test fun aMultiSeasonPackLooksUpTheSeriesAndDatedIssuesAndEditionsParse() {
        val pack = r("Breaking Bad Season 1-5 Complete 1080p")
        assertEquals(MediaKind.TV_SEASON, pack.kind); assertTrue("multi-season-pack" in pack.ambiguities)
        val q = (MediaQuerySanitizer.fromRecognition(pack) as MediaQueryDecision.Allowed).query
        assertEquals(MediaKind.TV_SERIES, q.kind); assertNull(q.season)
        assertEquals(1, (MediaQuerySanitizer.fromRecognition(r("Breaking Bad Season 1 1080p")) as MediaQueryDecision.Allowed).query.season)
        assertEquals(MediaKind.MAGAZINE to "The New Yorker", r("The New Yorker Magazine - March 4, 2024").let { it.kind to it.title })
        assertEquals(MediaKind.MAGAZINE to "Wired USA", r("Wired USA Magazine - 05.2024").let { it.kind to it.title })
        assertEquals("05.2024", r("Wired USA Magazine - 05.2024").issueDate)
        // A date alone is not a periodical: personal documents are never promoted to an online lookup.
        for (n in listOf("Bank Statement 03-2024.pdf", "Payslip 11.2023.pdf", "Invoice March 4, 2024.pdf", "Invoice March 4, 2024", "Statement 03-2024"))
            assertTrue(n, r(n).kind != MediaKind.MAGAZINE)
        // "Collection" alone, and an anime episode after a season word, are single works.
        assertTrue("multi-work-pack" !in r("Seven Samurai 1954 Criterion Collection 1080p BluRay x264").ambiguities)
        assertTrue("multi-work-pack" !in r("Halo The Master Chief Collection [FitGirl Repack]").ambiguities)
        val anime = r("[Erai-raws] Mushoku Tensei Season 2 - 05 [1080p].mkv")
        assertEquals(2, anime.season); assertNull(anime.lastSeason)
        assertTrue("multi-season-pack" !in anime.ambiguities)
        assertEquals(MediaKind.SOFTWARE, r("Microsoft Office 2021 Pro Plus x64 Multilanguage").kind)
        val album = r("Daft Punk - Random Access Memories (10th Anniversary Edition) (2023) [24Bit-88.2kHz] FLAC")
        assertEquals("Random Access Memories", album.title); assertEquals(listOf("10th Anniversary Edition"), album.editions)
        val compilation = r("VA - Ministry of Sound Annual 2024 (3CD) FLAC")
        assertNull(compilation.artist); assertEquals("Ministry of Sound Annual", compilation.title)
        assertNull(r("Various Artists - Pure Jazz (2001) [FLAC]").artist)
        assertEquals("Vangelis", r("Vangelis - Blade Runner (1994) [FLAC]").artist)
    }

    @Test fun detailsFactsFromTheNameDescribePacksVolumesAndDatedIssues() {
        fun facts(n: String) = io.github.gamesbyian.chunks.media.ui.recognizedFacts(
            TransferMediaUiState(MediaTransferKey("local|" + "a".repeat(40)), r(n)))
        assertEquals("From name: Seasons 1–5 pack", facts("Breaking Bad Season 1-5 Complete 1080p"))
        assertEquals(5, r("Breaking Bad Season 1-5 Complete 1080p").lastSeason)
        assertEquals("From name: Season 2 pack", facts("Breaking Bad Season 2 1080p"))
        assertEquals("From name: Volume 1", facts("Saga v01 (2012) (Digital) (Zone-Empire)"))
        assertEquals("From name: Issue of 13 January 2024", facts("The Economist - 13 January 2024.pdf"))
        assertEquals("From name: Episode 5", facts("[SubsPlease] Sousou no Frieren - 05 (1080p) [ABCD1234].mkv"))
        assertTrue(facts("Pink Floyd - Discography (1967-2014) [FLAC]")!!.contains("Several works"))
        assertTrue(r("The Economist - 13 January 2024.pdf").evidence.none { it.startsWith("Absolute episode") })
        // Several episode files make a season pack: never labelled as one episode.
        val episode = r("[SubsPlease] Sousou no Frieren - 05 (1080p) [ABCD1234].mkv")
        assertNull(io.github.gamesbyian.chunks.media.ui.recognizedFacts(TransferMediaUiState(MediaTransferKey("local|" + "a".repeat(40)),
            episode.copy(kind = MediaKind.TV_SEASON))))
    }
}

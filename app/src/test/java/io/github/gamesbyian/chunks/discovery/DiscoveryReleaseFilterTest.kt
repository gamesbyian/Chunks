package io.github.gamesbyian.chunks.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F06.14 release/quality filters: title-stated attributes, positive and negative preview. */
class DiscoveryReleaseFilterTest {
    private val uhd = "Open.Film.2023.2160p.WEB-DL.DDP5.1.HDR.H.265-GRP"
    private val fhd = "Open Film 2023 1080p BluRay x264"
    private val hd = "Open.Film.2023.720p.HDTV.XviD"
    private val cam = "Open Film 2023 HDCAM x264"
    private val bare = "Open Film 2023"

    @Test fun audioFiltersRespectChannelsMultipleTagsAndMissingEvidence() {
        assertTrue(DiscoveryFilter.parse("audio:ddp").matches(uhd))
        assertTrue(DiscoveryFilter.parse("audio:eac3").matches("Film E-AC-3"))
        assertFalse(DiscoveryFilter.parse("audio:ac3").matches("Film E-AC-3"))
        assertTrue(DiscoveryFilter.parse("audio:truehd audio:atmos").matches("Film.TrueHD.7.1.Atmos"))
        assertFalse(DiscoveryFilter.parse("-audio:flac").matches("Album FLAC"))
        assertTrue(DiscoveryFilter.parse("-audio:aac").matches(bare))
        assertEquals("the title does not state its audio format", DiscoveryFilter.parse("audio:opus").explain("Octopus"))
    }

    @Test fun titlesStateTheirAttributesAndOmittedOnesAreUnknown() {
        val a = ReleaseTags.of(uhd)
        assertEquals(2160, a.resolution); assertEquals(ReleaseTags.Codec.HEVC, a.codec)
        assertEquals(ReleaseTags.Source.WEB, a.source); assertTrue(a.hdr)
        assertEquals("2160p (4K) · H.265/HEVC · WEB · HDR · Dolby Digital Plus", a.summary())
        val b = ReleaseTags.of(fhd)
        assertEquals(1080, b.resolution); assertEquals(ReleaseTags.Codec.H264, b.codec); assertEquals(ReleaseTags.Source.BLURAY, b.source)
        assertEquals(ReleaseTags.Source.CAM, ReleaseTags.of(cam).source)
        val none = ReleaseTags.of(bare)
        assertNull(none.resolution); assertNull(none.codec); assertNull(none.source); assertNull(none.summary())
        // Words inside other words are not attributes: "2023" is not a resolution, "webcam" not a source.
        assertNull(ReleaseTags.of("Webcam tips 1080").resolution)
        assertNull(ReleaseTags.of("Webcam tips 1080").source)
    }

    @Test fun releaseTermsKeepAndHideWithAReasonForEveryHiddenTitle() {
        val f = DiscoveryFilter.parse("open min:1080p -source:cam")
        assertTrue(f.matches(uhd)); assertTrue(f.matches(fhd))
        assertEquals("not resolution 1080p or higher", f.explain(hd))
        assertEquals("the title does not state its resolution", f.explain(bare))
        assertEquals("the title does not state its resolution", f.explain(cam))
        assertEquals("excluded: source CAM/telesync", DiscoveryFilter.parse("-source:cam").explain(cam))
        assertEquals("missing \"open\"", f.explain("Other 2160p WEB"))
        assertEquals("Showing listings with \"open\", resolution 1080p or higher. Hiding source CAM/telesync. " +
            "Listings with unknown required attributes are hidden.", f.describe())

        val codec = DiscoveryFilter.parse("codec:x265")
        assertTrue(codec.matches(uhd)); assertFalse(codec.matches(fhd)); assertFalse(codec.matches(bare))
        assertTrue("an unstated codec is not excluded", DiscoveryFilter.parse("-codec:x264").matches(bare))
        assertTrue(DiscoveryFilter.parse("max:720p").matches(hd)); assertFalse(DiscoveryFilter.parse("max:720p").matches(fhd))
        assertTrue(DiscoveryFilter.parse("res:1080p").matches(fhd)); assertFalse(DiscoveryFilter.parse("res:1080p").matches(uhd))
        assertTrue(DiscoveryFilter.parse("hdr:no").matches(fhd)); assertFalse(DiscoveryFilter.parse("hdr:no").matches(uhd))
        assertFalse(DiscoveryFilter.parse("-hdr:yes").matches(uhd))
    }

    @Test fun termsThatAreNotUnderstoodAreShownAndIgnoredAndOldFiltersAreUnchanged() {
        val f = DiscoveryFilter.parse("min:999p codec:mpeg2 hdr:maybe open")
        assertEquals(listOf("min:999p", "codec:mpeg2", "hdr:maybe"), f.invalid)
        assertTrue(f.terms.isEmpty())
        assertTrue(f.matches(bare))
        // Unknown keys stay plain words, as before release terms existed.
        val word = DiscoveryFilter.parse("s01:e02 -beta")
        assertEquals(listOf("s01:e02"), word.include); assertEquals(listOf("beta"), word.exclude)
        assertTrue(word.invalid.isEmpty())
        assertTrue(DiscoveryFilter.parse(" - ").isEmpty)
        assertNull(DiscoveryFilter.parse("").describe())
    }

    @Test fun calendarWindowsKeepWholeUtcDaysAndInvalidSavedFiltersCannotMatchEverything() {
        val midnight = java.time.Instant.parse("2024-02-29T00:00:00Z").toEpochMilli()
        fun entry(at: Long?) = FeedEntry("k", "Open Film", null, null, null, null, at, null)
        val date = "age:2024-02-29"
        val exact = DiscoveryFilter.parse(date)
        assertTrue(exact.matches(entry(midnight), 0))
        assertFalse(exact.matches(entry(midnight - 1), 0))
        assertTrue(DiscoveryFilter.parse("-$date").matches(entry(null), 0))
        assertFalse(DiscoveryFilter.parse("-$date").matches(entry(midnight), 0))
        assertEquals("the feed does not state when it was published", exact.explain(entry(null), 0))
        val range = "age:2024-02-28..2024-02-29"
        val window = DiscoveryFilter.parse(range)
        assertTrue(window.matches(entry(midnight - 86_400_000), 0))
        assertTrue(window.matches(entry(midnight + 86_399_999), 0))
        assertEquals("not published from 2024-02-28 through 2024-02-29 (UTC)", window.explain(entry(midnight + 86_400_000), 0))
        val watch = DiscoveryWatchPolicy.AlertConditions(listOf(range))
        assertTrue(watch.accepts(DiscoveryWatchPolicy.filterIdentity(range), entry(midnight), 0, "example.org"))
        for (bad in listOf("age:2023-02-29", "age:2024-03-01..2024-02-29", "age:2024-02-29..")) {
            assertEquals(listOf(bad), DiscoveryFilter.parse(bad).invalid)
            assertFalse(DiscoveryWatchPolicy.AlertConditions(listOf("Film $bad")).accepts(null, entry(midnight), 0, "example.org"))
        }
    }

    @Test fun ageTermsUseTheFeedDateAndAnUndatedItemIsHidden() {
        val now = 1_000L * 86_400_000
        fun entry(published: Long?) = FeedEntry("k$published", "Open Film 1080p", "magnet:?xt=urn:btih:" + "a".repeat(40),
            null, null, null, published, null)
        val week = DiscoveryFilter.parse("age:7d")
        assertTrue(week.matches(entry(now - 6 * 86_400_000), now))
        assertTrue("a future date counts as just published", week.matches(entry(now + 60_000), now))
        assertEquals("not published in the last 7 days", week.explain(entry(now - 8 * 86_400_000), now))
        assertEquals("the feed does not state when it was published", week.explain(entry(null), now))
        assertTrue(DiscoveryFilter.parse("-age:24h").matches(entry(now - 2 * 86_400_000), now))
        assertEquals("excluded: published in the last hour",
            DiscoveryFilter.parse("-age:1h").explain(entry(now - 60_000), now))
        assertEquals(listOf("age:0d", "age:400w", "age:7y"), DiscoveryFilter.parse("age:0d age:400w age:7y").invalid)
    }

    @Test fun languageTermsUseOnlyLanguagesTheTitleNames() {
        val fr = "Open.Film.2023.MULTi.TRUEFRENCH.1080p.WEB.x264"
        assertEquals(setOf(ReleaseTags.Language.FRENCH, ReleaseTags.Language.MULTI), ReleaseTags.of(fr).languages)
        assertTrue(DiscoveryFilter.parse("lang:french").matches(fr))
        assertEquals("not language German", DiscoveryFilter.parse("lang:german").explain(fr))
        assertEquals("the title does not state its language", DiscoveryFilter.parse("lang:english").explain(fhd))
        assertTrue("an unnamed language is not excluded", DiscoveryFilter.parse("-lang:french").matches(fhd))
        assertFalse(DiscoveryFilter.parse("-lang:french").matches(fr))
        assertEquals(listOf("lang:klingon"), DiscoveryFilter.parse("lang:klingon").invalid)
        assertTrue(ReleaseTags.of(fr).summary()!!.endsWith("French, Multiple languages"))
    }

    @Test fun providerFactsAndEpisodePairsAreEvaluatedOnTheSameListing() {
        val item = FeedEntry("id:one", "Open Show S01E01 S02E02 1080p", null, null, null,
            700L * 1024 * 1024, null, "TV Show", seeders = 9, categoryCodes = setOf("5000", "5030"))
        val host = "source.example"
        val matching = DiscoveryFilter.parse("provider:source.example category:5030 minsize:500MiB maxsize:1GiB minseeds:8 episode:s02e02")
        assertTrue(matching.matches(item, 0, host))
        assertEquals("not provider source.example", matching.explain(item, 0, "other.example"))
        assertEquals("the listing does not state its size", matching.explain(item.copy(sizeBytes = null), 0, host))
        assertEquals("not at least 8 seeders", matching.explain(item.copy(seeders = 7), 0, host))
        assertEquals("not season 1 episode 2", DiscoveryFilter.parse("episode:s01e02").explain(item, 0, host))
        assertTrue(DiscoveryFilter.parse("category:tv_show season:2 episode:2").matches(item, 0, host))
    }

    @Test fun expertPatternsPreserveEscapesAndHaveBoundedSyntax() {
        assertTrue(DiscoveryFilter.parse("regex:^open\\s+film\\s+\\d+").matches(fhd))
        assertTrue(DiscoveryFilter.parse("regex:^\\D+").matches(hd))
        assertFalse(DiscoveryFilter.parse("regex:^(a+)+b$").matches("a".repeat(300)))
        val refused = listOf("regex:(a)\\1", "regex:(?:a{999}){999}", "regex:" + "a".repeat(101))
        assertEquals(refused, DiscoveryFilter.parse(refused.first()).invalid +
            DiscoveryFilter.parse(refused[1]).invalid + DiscoveryFilter.parse(refused.last()).invalid)
    }
}

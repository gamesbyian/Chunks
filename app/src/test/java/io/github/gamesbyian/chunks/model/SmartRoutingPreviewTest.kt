package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.model.SmartRoutingPreview.Classification
import io.github.gamesbyian.chunks.model.SmartRoutingPreview.Destination
import io.github.gamesbyian.chunks.model.SmartRoutingPreview.Evidence
import io.github.gamesbyian.chunks.model.SmartRoutingPreview.Kind
import io.github.gamesbyian.chunks.model.SmartRoutingPreview.Outcome
import io.github.gamesbyian.chunks.model.SmartRoutingPreview.Rule
import io.github.gamesbyian.chunks.routing.RoutingCondition
import org.junit.Assert.*
import org.junit.Test

/** Pure planning gates. They neither instantiate the local device engine nor send RPCs. */
class SmartRoutingPreviewTest {
    private val local = Destination("local", true, true, true)
    private val server = Destination("rtorrent:account-a", true, true, true)
    private val inaccessible = Destination("rtorrent:account-b", false, true, true)
    private fun rule(id: String, priority: Int, kind: Kind, target: String,
                     minimum: Int = 80) = Rule(id, priority, kind, minimum, target)

    @Test fun wholeInventoryConditionsNeedEveryMemberAndCompleteEvidence() {
        val count = requireNotNull(SmartRoutingConditionInput.FILE_COUNT.parse("2"))
        val type = requireNotNull(SmartRoutingConditionInput.EVERY_EXTENSION.parse(".mp3"))
        val rule = Rule("pair", 1, null, 80, local.environmentId, listOf(count, type))
        fun choose(files: List<String>, complete: Boolean = true) = SmartRoutingPreview.decide(
            Evidence("song.mp3", files, completeFileList = complete), listOf(rule), listOf(local)).outcome
        val pair = listOf("disc/a.MP3", "disc/b.mp3")
        assertEquals(Outcome.PROPOSED, choose(pair))
        assertEquals(Outcome.ASK, choose(pair, false))
        assertEquals(Outcome.ASK, choose(emptyList()))
        assertEquals(Outcome.ASK, choose(pair.take(1)))
        assertEquals(Outcome.ASK, choose(listOf("a.mp3", "cover.jpg")))
        assertNull(SmartRoutingConditionInput.FILE_COUNT.parse("2001"))
        assertNull(SmartRoutingConditionInput.EVERY_EXTENSION.parse("a/b"))
    }

    @Test fun orderedRulesReadTheExactFileExtensionsOncePerDecision() {
        var fileReads = 0
        val files = object : AbstractList<String>() {
            override val size = 2_000
            override fun get(index: Int): String {
                fileReads++
                return "$index.mkv"
            }
        }
        val evidence = Evidence("Clips.2000.1080p", files)
        fileReads = 0
        val everyVideo = RoutingCondition.EveryExtension("mkv")
        val alternatives = List(200) { n ->
            Rule("earlier-$n", n + 1, null, 80, local.environmentId,
                listOf(everyVideo, RoutingCondition.NameContains("missing-$n")))
        }
        val fallbackRule = Rule("video", 0, null, 80, server.environmentId, listOf(everyVideo))
        val decision = SmartRoutingPreview.decide(evidence, alternatives + fallbackRule, listOf(local, server))
        assertEquals(Outcome.PROPOSED, decision.outcome)
        assertEquals("video", decision.ruleId)
        assertEquals(4_000, fileReads)
    }

    @Test fun knownEpisodeIsClassifiedLocallyWithoutExternalMetadata() {
        val result = SmartRoutingPreview.classify(Evidence("Unrelated title",
            listOf("Show.S02E05.1080p.mkv")))
        assertEquals(Kind.TV, result.kind)
        assertEquals(96, result.confidence)
        assertEquals(listOf("file-extensions", "episode-pattern"), result.signals)
    }

    @Test fun ambiguousAndUnknownTorrentsAskInsteadOfInventingDestination() {
        val mixed = SmartRoutingPreview.classify(Evidence("bundle",
            listOf("music.flac", "readme.pdf")))
        assertNull(mixed.kind)
        assertTrue(mixed.ambiguous)
        assertEquals(Outcome.ASK, SmartRoutingPreview.decide(Evidence("bundle",
            listOf("music.flac", "readme.pdf")),
            listOf(rule("music", 100, Kind.MUSIC, local.environmentId)),
            listOf(local)).outcome)
        assertEquals(Outcome.ASK,
            SmartRoutingPreview.decide(Evidence("Unknown"),
                listOf(rule("archive", 1, Kind.ARCHIVE, local.environmentId)),
                listOf(local)).outcome)
    }

    @Test fun classificationDistinguishesConfidentComicsFromGenericVideo() {
        assertEquals(90, SmartRoutingPreview.classify(Evidence("Comic", listOf("01.cbz"))).confidence)
        assertEquals(Kind.COMIC,
            SmartRoutingPreview.classify(Evidence("Comic", listOf("01.cbz"))).kind)
        assertEquals(65,
            SmartRoutingPreview.classify(Evidence("movie", listOf("movie.mkv"))).confidence)
        assertEquals(Outcome.ASK, SmartRoutingPreview.decide(
            Evidence("movie", listOf("movie.mkv")),
            listOf(rule("movie", 1, Kind.MOVIE, server.environmentId, 80)),
            listOf(server)).outcome)
    }

    @Test fun aFilmReleaseNamesItsYearAndQuality() {
        fun confidence(title: String, file: String) = SmartRoutingPreview.classify(Evidence(title, listOf(file))).confidence
        assertEquals(92, confidence("Heat (1995) [1080p]", "Heat.mkv"))
        assertEquals(92, confidence("pack", "Heat/Heat.1995.BluRay.mkv"))
        for (name in listOf("Heat 1995", "Heat 1080p", "Trip 2020-01-05 clips", "Heat19951080p"))
            assertEquals(name, 65, confidence(name, "clip.mkv"))
        assertEquals("an episode is never a film", Kind.TV,
            SmartRoutingPreview.classify(Evidence("Show.2019.S01E02.1080p", listOf("a.mkv"))).kind)
        for (kind in Kind.entries) assertTrue(SmartRoutingPreview.highestConfidence(kind) in 75..96)
    }

    @Test fun higherPriorityRuleWinsAndTiesHonorSavedUserOrder() {
        val evidence = Evidence("show", listOf("Show.S01E01.mkv"))
        val rules = listOf(
            rule("z", 10, Kind.TV, local.environmentId),
            rule("b", 20, Kind.TV, server.environmentId),
            rule("a", 20, Kind.TV, local.environmentId))
        val result = SmartRoutingPreview.decide(evidence, rules, listOf(local, server))
        assertEquals(Outcome.PROPOSED, result.outcome)
        assertEquals("b", result.ruleId)
        assertEquals(server.environmentId, result.destination?.environmentId)
        assertTrue(result.reason.contains("review-required"))
        // Reordering saved rules intentionally changes an equal-priority winner.
        val reordered = SmartRoutingPreview.decide(evidence, rules.reversed(),
            listOf(server, local))
        assertEquals("a", reordered.ruleId)
        assertEquals(local.environmentId, reordered.destination?.environmentId)
        // Reordering only destination inventory does not change a rule.
        assertEquals(result, SmartRoutingPreview.decide(evidence, rules,
            listOf(server, local)))
    }

    @Test fun matchingRuleWhoseExactAccountIsUnavailableNeverFallsThrough() {
        val evidence = Evidence("show", listOf("Show.S01E01.mkv"))
        val result = SmartRoutingPreview.decide(evidence,
            listOf(rule("highest", 99, Kind.TV, inaccessible.environmentId),
                rule("lower", 50, Kind.TV, local.environmentId)),
            listOf(inaccessible, local))
        assertEquals(Outcome.TARGET_UNAVAILABLE, result.outcome)
        assertEquals("highest", result.ruleId)
        assertNull(result.destination?.environmentId)
        assertEquals(Outcome.TARGET_UNAVAILABLE, SmartRoutingPreview.decide(
            evidence, listOf(rule("missing", 100, Kind.TV, "rtorrent:unknown")),
            listOf(local)).outcome)
    }

    @Test fun explicitAccountOverridesRulesButNeverBypassesCapabilitiesOrPlace() {
        val evidence = Evidence("show", listOf("Show.S01E01.mkv"))
        val rules = listOf(rule("auto", 100, Kind.TV, server.environmentId))
        val chosen = SmartRoutingPreview.decide(evidence, rules,
            listOf(local, server), explicitEnvironmentId = local.environmentId)
        assertEquals(Outcome.PROPOSED, chosen.outcome)
        assertNull(chosen.ruleId)
        assertEquals(local.environmentId, chosen.destination?.environmentId)
        val missingPlace = local.copy(placeKnown = false)
        assertEquals(Outcome.EXPLICIT_TARGET_UNAVAILABLE, SmartRoutingPreview.decide(
            evidence, rules, listOf(missingPlace, server),
            explicitEnvironmentId = local.environmentId).outcome)
        assertEquals(Outcome.EXPLICIT_TARGET_UNAVAILABLE, SmartRoutingPreview.decide(
            evidence, rules, listOf(local, local),
            explicitEnvironmentId = local.environmentId).outcome)
    }

    @Test fun confidenceThresholdIsStrictAndNeverCausesAutomaticFallback() {
        val evidence = Evidence("film.mkv")
        val low = rule("film", 100, Kind.MOVIE, local.environmentId, 66)
        assertEquals(Outcome.ASK, SmartRoutingPreview.decide(
            evidence, listOf(low), listOf(local)).outcome)
        assertEquals(Outcome.PROPOSED, SmartRoutingPreview.decide(
            evidence, listOf(low.copy(minimumConfidence = 65)), listOf(local)).outcome)
    }

    @Test fun audiobookContainerIsRecognizedButGenericDiscImageIsNotAProvenGame() {
        val audio = SmartRoutingPreview.classify(Evidence("Chapter one",
            listOf("Chapter 01.m4b")))
        assertEquals(Kind.AUDIOBOOK, audio.kind)
        assertEquals(95, audio.confidence)
        val disk = SmartRoutingPreview.classify(Evidence("unknown", listOf("image.iso")))
        assertNull(disk.kind)
        assertEquals(0, disk.confidence)
        assertEquals(Outcome.ASK, SmartRoutingPreview.decide(
            Evidence("unknown", listOf("image.iso")),
            listOf(rule("games", 100, Kind.GAME, local.environmentId)),
            listOf(local)).outcome)
    }

    @Test fun duplicateRuleIdsCannotSelectDifferentAccountsByCallerOrder() {
        val evidence = Evidence("show", listOf("Show.S01E01.mkv"))
        val left = rule("ambiguous", 50, Kind.TV, local.environmentId)
        val right = rule("ambiguous", 50, Kind.TV, server.environmentId)
        assertThrows(IllegalArgumentException::class.java) {
            SmartRoutingPreview.decide(evidence, listOf(left, right), listOf(local, server))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SmartRoutingPreview.decide(evidence, listOf(right, left), listOf(local, server))
        }
    }

    @Test fun evidenceAndRulesRejectMalformedOrUnboundedInputs() {
        assertThrows(IllegalArgumentException::class.java) {
            Evidence("bad\u0000tracker")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Evidence("large", List(2001) { "clip.mkv" })
        }
        assertThrows(IllegalArgumentException::class.java) {
            Rule("invalid", 1, Kind.TV, 101, local.environmentId)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Destination("remote:\u0000account", true, true, true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Rule("tab\tidentity", 1, Kind.TV, 95, local.environmentId)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Rule("id", 1, Kind.TV, 95, "remote:\u0000secret")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SmartRoutingPreview.decide(Evidence("x"), emptyList(),
                List(101) { Destination("server-${it}", true, true, true) })
        }
    }
}

package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.model.SmartRoutingPreview.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** O153: which real-world jobs an approved metadata-late Copy accepts, from their definition alone. */
class LateRouteDefinitionTest {
    private val owner = LocalJobRegistration("token", "/downloads")

    private fun text(value: String) = "${value.toByteArray().size}:$value"

    /** [files]: relative path to size. An empty path makes a single-file torrent named [name]. */
    private fun definition(name: String, files: List<Pair<String, Long>>, extra: String = ""): ByteArray {
        val total = files.sumOf { it.second }
        val piece = 4L shl 20
        val pieces = ((total + piece - 1) / piece).toInt() * 20
        val head = if (files.single0()) "d6:lengthi${total}e" else "d5:filesl" + files.joinToString("") { (path, size) ->
            "d6:lengthi${size}e4:pathl" + path.split('/').joinToString("", transform = ::text) + "ee"
        } + "e"
        return ("d4:info$head" + "4:name" + text(name) + "12:piece lengthi${piece}e6:pieces$pieces:").toByteArray() +
            ByteArray(pieces) { 7 } + (extra + "ee").toByteArray()
    }

    private fun List<Pair<String, Long>>.single0() = size == 1 && first().first.isEmpty()

    private fun prepare(kind: Kind, bytes: ByteArray, wantedBytes: Long? = null,
                        conditions: List<io.github.gamesbyian.chunks.routing.RoutingCondition> = emptyList()): LateRoute.Prepared? {
        val plan = TorrentMetainfoReader.preview(bytes)
        val rule = SmartRoutingPreview.Rule("rule", 0, kind, 60, "home", conditions)
        val policy = SmartRoutingPolicyStore.Read.Ready(1, SmartRoutingPolicyStore.Policy(true, rules = listOf(rule)))
        val source = ClientTorrent(plan.infoHashV1, plan.name, ClientRunState.STOPPED, wantedBytes ?: plan.sizeBytes, 0, 0, 0,
            "/downloads", localRegistration = owner)
        val session = ClientSessionInfo(TorrentClientKind.QBITTORRENT, "1", "/media",
            setOf(ClientCapability.ADD_TO_DIRECTORY, ClientCapability.ADD_STOPPED, ClientCapability.ADD_TORRENT_FILE))
        return LateRoute(plan.infoHashV1, owner, "home", "/media", policy, prepareLookup = { true }) { true }
            .prepare(source, ClientAddSource.TorrentFile(bytes), "home", session)
    }

    @Test fun ordinaryFilmsAndSeasonsOfAnySizeQualifyWithTheirSubtitles() {
        val film = "Le Voyage (2019) [1080p] [BluRay]"
        val folder = definition(film, listOf("Le.Voyage.2019.1080p.BluRay.mkv" to (9L shl 30), "Subs/Français.srt" to 90_000L, "release.nfo" to 900L))
        val prepared = requireNotNull(prepare(Kind.MOVIE, folder))
        assertEquals(92, prepared.evidence.confidence)
        assertNotNull(prepare(Kind.MOVIE, definition("Le.Voyage.2019.2160p.WEB-DL.mkv", listOf("" to (20L shl 30)))))
        assertNotNull(prepare(Kind.TV, definition("Show S02", (1..60).map { "Season 2/Show.S02E%02d.mkv".format(it) to (2L shl 30) })))
        assertNull("a video that names no film release could be anything", prepare(Kind.MOVIE, definition("holiday.mkv", listOf("" to (1L shl 30)))))
    }

    @Test fun anythingThatDoesNotBelongRefusesTheWholeJob() {
        val film = "Film.2020.1080p.WEBRip"
        val video = "Film.2020.1080p.WEBRip.mkv" to (2L shl 30)
        for (odd in listOf("setup.exe", "codec.bat", "extras.zip", "README"))
            assertNull(odd, prepare(Kind.MOVIE, definition(film, listOf(video, odd to 5_000L))))
        assertNull("some files are not wanted", prepare(Kind.MOVIE, definition(film, listOf(video, "Film.srt" to 5_000L)), wantedBytes = 2L shl 30))
        assertNull("a private job is never copied", prepare(Kind.MOVIE, definition(film, listOf(video), extra = "7:privatei1e")))
        assertNull("another kind", prepare(Kind.TV, definition(film, listOf(video))))
        assertTrue(runCatching { TorrentMetainfoReader.routedDefinition(definition(film, listOf("A.mkv" to 1L, "a.mkv" to 1L))) }.isFailure)
        assertTrue(runCatching { TorrentMetainfoReader.routedDefinition(definition(film, listOf("A" to 1L, "a/b.mkv" to 1L))) }.isFailure)
        assertTrue(runCatching { TorrentMetainfoReader.routedDefinition(definition(film,
            (0..TorrentMetainfoReader.MAX_ROUTED_FILES).map { "$it.mkv" to 1L })) }.isFailure)
    }

    @Test fun aRuleThatNoNameCanProveIsNotOffered() {
        fun eligible(kind: Kind) = LateRoute.eligible(SmartRoutingPolicyStore.Read.Ready(1, SmartRoutingPolicyStore.Policy(true,
            rules = listOf(SmartRoutingPreview.Rule("rule", 0, kind, 60, "home")))), "home").isNotEmpty()
        assertEquals(setOf(Kind.ARCHIVE, Kind.DOCUMENT, Kind.PICTURE), Kind.entries.filterNot(::eligible).toSet())
    }

    /** O152/O153: the hash proves the folders, the kind and that nothing is private, so rules may ask for them. */
    @Test fun folderKindAndPrivateConditionsAreDecidedFromTheVerifiedDefinition() {
        val show = definition("Show S02", (1..3).map { "Season 2/Show.S02E%02d.mkv".format(it) to (2L shl 30) })
        fun with(vararg conditions: io.github.gamesbyian.chunks.routing.RoutingCondition) = prepare(Kind.TV, show, conditions = conditions.toList())
        assertNotNull(with(io.github.gamesbyian.chunks.routing.RoutingCondition.Folder("season 2")))
        assertNull(with(io.github.gamesbyian.chunks.routing.RoutingCondition.Folder("season 3")))
        assertNotNull(with(io.github.gamesbyian.chunks.routing.RoutingCondition.PrivateTorrent(false)))
        assertNull(with(io.github.gamesbyian.chunks.routing.RoutingCondition.PrivateTorrent(true)))
        assertNotNull(with(io.github.gamesbyian.chunks.routing.RoutingCondition.Kind(io.github.gamesbyian.chunks.media.MediaKind.TV_SEASON)))
        assertNull(with(io.github.gamesbyian.chunks.routing.RoutingCondition.Kind(io.github.gamesbyian.chunks.media.MediaKind.MOVIE)))
        for (unproven in listOf(io.github.gamesbyian.chunks.routing.RoutingCondition.TrackerHost("example.org"),
                io.github.gamesbyian.chunks.routing.RoutingCondition.DisplayName("Mine")))
            assertTrue(runCatching { with(unproven) }.isFailure)
    }
}

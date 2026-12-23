package io.github.gamesbyian.chunks

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O072 / F13.01: the census of every place this app opens a network connection or resolves a name, each assigned
 * to one traffic class. The Local peer proxy and VPN required cover only [TrafficClass.PEERS]; their panels must
 * name every other class as not covered. A new network path fails here until it is classified, so the "not
 * covered" lists cannot silently fall behind the code.
 */
class NetworkTrafficCensusTest {
    enum class TrafficClass(val notCoveredPhrase: String?) {
        /** libtorrent's own peer, tracker and web seed sockets; native, so listed by hand below. */
        PEERS(null),
        LINKS(".torrent files or links you add"),
        DISCOVERY("Discover feeds and indexers"),
        MEDIA("artwork lookups"),
        REMOTE_CLIENTS("remote clients"),
        MEDIA_MANAGERS("media managers"),
        INBOUND_LAN_TRACKER("the local network tracker"),
        WEBHOOKS("completion webhooks"),
        /** Test proxy talks only to the proxy the person entered. */
        PROXY_PROBE(null),
    }

    // The early hosted preflight reads the same exact source inventory.
    private val policy = JSONObject(
        (File("tools/network_traffic_census.json").takeIf { it.isFile }
            ?: File("../tools/network_traffic_census.json")).readText()
    )
    private val census = policy.getJSONObject("classified").let { entries ->
        entries.keys().asSequence().associateWith { TrafficClass.valueOf(entries.getString(it)) }
    }
    private val nativeEngine = policy.getString("native_engine")

    /** Callers of a classified transport that carry a different class than the transport's own file. */
    private val sharedTransportCallers = mapOf(
        "media/MediaManagerConnectionCheck.kt" to TrafficClass.MEDIA_MANAGERS,
        "discovery/DiscoveryFeedFetcher.kt" to TrafficClass.DISCOVERY,
        "TorrentLinkImport.kt" to TrafficClass.LINKS,
        "LocalCompletionWebhook.kt" to TrafficClass.WEBHOOKS,
    )

    /** Parses literals only, never resolves a name, so not traffic. */
    private val literalOnly = policy.getJSONArray("literal_only").let { paths ->
        (0 until paths.length()).map(paths::getString).toSet()
    }
    private val primitive = Regex(policy.getString("primitive"))

    private val root = File("src/main/java/io/github/gamesbyian/chunks").takeIf { it.isDirectory }
        ?: File("app/src/main/java/io/github/gamesbyian/chunks")

    private fun source(path: String) = File(root, path).readText()

    @Test fun everyNetworkPrimitiveIsInAClassifiedFile() {
        assertTrue(root.absolutePath, root.isDirectory)
        val found = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.filter { file ->
            file.readLines().any { line -> !line.trimStart().startsWith("//") && !line.trimStart().startsWith("*") && primitive.containsMatchIn(line) }
        }.map { it.relativeTo(root).invariantSeparatorsPath }.toSet()
        val classified = census.keys - nativeEngine
        assertEquals("unclassified network paths (add each to the census and to the not-covered copy)",
            emptySet<String>(), found - classified - literalOnly)
        assertEquals("census entries with no network primitive left (remove them)", emptySet<String>(), classified - found)
        assertEquals(emptySet<String>(), literalOnly - found)
        assertEquals(TrafficClass.PEERS, census[nativeEngine])
        assertTrue("the engine is libtorrent", source(nativeEngine).contains("org.libtorrent4j"))
    }

    @Test fun sharedTransportCallersAreClassifiedByWhatTheyCarry() {
        assertTrue(source("media/MediaManagerConnectionCheck.kt").contains("managerHttp(kind)"))
        assertTrue(Regex("fun managerHttp\\([^\n]*\n?[^\n]*PinnedServiceHttp").containsMatchIn(source("WebProxyRoute.kt")))
        assertTrue(source("discovery/DiscoveryFeedFetcher.kt").contains("TorrentLinkTransport"))
        assertTrue(source("TorrentLinkImport.kt").contains("TorrentLinkTransport"))
        sharedTransportCallers.keys.forEach { assertTrue(it, File(root, it).isFile) }
    }

    // Disclosure words must remain present; sentence case is presentation, not traffic authority.
    private fun namesTrafficClass(text: String, phrase: String) = text.contains(phrase, ignoreCase = true)

    @Test fun trafficDisclosureAllowsSentenceCaseButNotMissingClasses() {
        assertTrue(namesTrafficClass("Completion webhooks use a separate connection.", "completion webhooks"))
        assertTrue(namesTrafficClass("Media managers are not covered.", "media managers"))
        assertTrue("missing classes must still be refused",
            !namesTrafficClass("Remote clients are not covered.", "media managers"))
    }

    @Test fun theLocalNetworkPanelsNameEveryClassTheyDoNotCover() {
        val classes = (census.values + sharedTransportCallers.values).toSet()
        val notCovered = classes.mapNotNull { it.notCoveredPhrase }
        for (panel in listOf("LocalPeerProxySettings.kt", "LocalVpnRequiredSettings.kt")) {
            val text = source(panel).replace(Regex("\"\\s*\\+\\s*\""), "")
            notCovered.forEach { phrase -> assertTrue("$panel must name \"$phrase\" as not covered", namesTrafficClass(text, phrase)) }
        }
    }
}

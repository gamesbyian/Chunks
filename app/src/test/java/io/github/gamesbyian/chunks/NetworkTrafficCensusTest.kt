package io.github.gamesbyian.chunks

import java.io.File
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
        /** Test proxy talks only to the proxy the person entered. */
        PROXY_PROBE(null),
    }

    private val census = mapOf(
        "engine/LocalTorrentEngine.kt" to TrafficClass.PEERS,
        "PinnedTorrentLinkTransport.kt" to TrafficClass.LINKS,
        "discovery/ProwlarrConnect.kt" to TrafficClass.DISCOVERY,
        "media/MediaHttp.kt" to TrafficClass.MEDIA,
        "media/artwork/UserImageUrlPolicy.kt" to TrafficClass.MEDIA,
        "rpc/Aria2Rpc.kt" to TrafficClass.REMOTE_CLIENTS,
        "rpc/BitCometInventory.kt" to TrafficClass.REMOTE_CLIENTS,
        "rpc/DelugeReadOnlyRpc.kt" to TrafficClass.REMOTE_CLIENTS,
        "rpc/QBittorrentReadOnlyRpc.kt" to TrafficClass.REMOTE_CLIENTS,
        "rpc/RTorrentRemote.kt" to TrafficClass.REMOTE_CLIENTS,
        "rpc/RuTorrentDirectoryListing.kt" to TrafficClass.REMOTE_CLIENTS,
        "rpc/RuTorrentFileManager.kt" to TrafficClass.REMOTE_CLIENTS,
        "rpc/RuTorrentSourceMetainfo.kt" to TrafficClass.REMOTE_CLIENTS,
        "rpc/TransmissionReadOnlyRpc.kt" to TrafficClass.REMOTE_CLIENTS,
        "ServerToLocalCopyControl.kt" to TrafficClass.REMOTE_CLIENTS,
        "model/LocalReachability.kt" to TrafficClass.REMOTE_CLIENTS,
        "LocalPeerProxySettings.kt" to TrafficClass.PROXY_PROBE,
    )

    /** Callers of a classified transport that carry a different class than the transport's own file. */
    private val sharedTransportCallers = mapOf(
        "media/MediaManagerConnectionCheck.kt" to TrafficClass.MEDIA_MANAGERS,
        "discovery/DiscoveryFeedFetcher.kt" to TrafficClass.DISCOVERY,
        "TorrentLinkImport.kt" to TrafficClass.LINKS,
    )

    /** Parses literals only, never resolves a name, so not traffic. */
    private val literalOnly = setOf("engine/LocalPeerAddress.kt", "engine/LocalPeerBlocklist.kt")

    private val primitive = Regex(
        "openConnection\\(|OkHttpClient|\\b(SSL)?Socket\\(|DatagramSocket\\(|MulticastSocket\\(|ServerSocket\\(|" +
            "SocketChannel\\.open|DatagramChannel\\.open|\\.openStream\\(|InetAddress\\.getByName|getAllByName\\(|" +
            "WebView|DownloadManager|NsdManager|java\\.net\\.http\\.HttpClient")

    private val root = File("src/main/java/io/github/gamesbyian/chunks").takeIf { it.isDirectory }
        ?: File("app/src/main/java/io/github/gamesbyian/chunks")

    private fun source(path: String) = File(root, path).readText()

    @Test fun everyNetworkPrimitiveIsInAClassifiedFile() {
        assertTrue(root.absolutePath, root.isDirectory)
        val found = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.filter { file ->
            file.readLines().any { line -> !line.trimStart().startsWith("//") && !line.trimStart().startsWith("*") && primitive.containsMatchIn(line) }
        }.map { it.relativeTo(root).invariantSeparatorsPath }.toSet()
        val classified = census.keys - "engine/LocalTorrentEngine.kt"
        assertEquals("unclassified network paths (add each to the census and to the not-covered copy)",
            emptySet<String>(), found - classified - literalOnly)
        assertEquals("census entries with no network primitive left (remove them)", emptySet<String>(), classified - found)
        assertEquals(emptySet<String>(), literalOnly - found)
        assertTrue("the engine is libtorrent", source("engine/LocalTorrentEngine.kt").contains("org.libtorrent4j"))
    }

    @Test fun sharedTransportCallersAreClassifiedByWhatTheyCarry() {
        assertTrue(source("media/MediaManagerConnectionCheck.kt").contains("PinnedServiceHttp"))
        assertTrue(source("discovery/DiscoveryFeedFetcher.kt").contains("TorrentLinkTransport"))
        assertTrue(source("TorrentLinkImport.kt").contains("TorrentLinkTransport"))
        sharedTransportCallers.keys.forEach { assertTrue(it, File(root, it).isFile) }
    }

    @Test fun theLocalNetworkPanelsNameEveryClassTheyDoNotCover() {
        val classes = (census.values + sharedTransportCallers.values).toSet()
        val notCovered = classes.mapNotNull { it.notCoveredPhrase }
        for (panel in listOf("LocalPeerProxySettings.kt", "LocalVpnRequiredSettings.kt")) {
            val text = source(panel).replace(Regex("\"\\s*\\+\\s*\""), "")
            notCovered.forEach { phrase -> assertTrue("$panel must name \"$phrase\" as not covered", text.contains(phrase)) }
        }
    }
}

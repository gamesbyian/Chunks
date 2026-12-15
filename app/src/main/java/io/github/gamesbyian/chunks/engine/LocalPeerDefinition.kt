package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.SessionManager
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.torrent_flags_t

/** Read-only source review before Add. Never a pending transfer, resume record or command owner. */
internal class LocalPeerDefinition private constructor(private val topics: TorrentMagnetTopics, private val trackers: List<String>) {
    val digest: String = requireNotNull(topics.btmh)
    val requiredV1: String? get() = topics.btih
    val trackerHosts: List<String> get() = trackers.map { URI(it).host }
    override fun toString() = "Local peer metadata request"

    companion object {
        // Existing btmh-only link routing must never take over a pending hybrid Add.
        fun parse(text: String): LocalPeerDefinition? = forLocalReview(text)?.takeIf { it.requiredV1 == null }

        fun forLocalReview(text: String): LocalPeerDefinition? {
            return try {
                val topics = TorrentMagnetTopics.parse(text)
                if (topics.btmh == null) return null
                val trackers = mutableListOf<String>()
                for (field in text.substring(8).split('&')) {
                    if ('=' !in field) return null
                    val value = URLDecoder.decode(field.substringAfter('='), "UTF-8")
                    when (URLDecoder.decode(field.substringBefore('='), "UTF-8").lowercase()) {
                        "xt" -> if (!value.startsWith("urn:btmh:", true) &&
                            !value.startsWith("urn:btih:", true)) return null
                        "dn" -> Unit
                        "tr" -> {
                            if (trackers.size >= 16 || value in trackers || value.length > 2048 || value.any { it.code !in 33..126 }) return null
                            val uri = URI(value)
                            if (uri.scheme !in setOf("https", "http", "udp") || uri.host.isNullOrEmpty() ||
                                uri.userInfo != null || uri.fragment != null || uri.port > 65535 || uri.port == 0 ||
                                uri.scheme == "udp" && uri.port < 1) return null
                            trackers += value
                        }
                        else -> return null // Never discard file selection, exact sources or peer hints.
                    }
                }
                LocalPeerDefinition(topics, trackers.toList())
            } catch (_: IllegalArgumentException) { null }
            catch (_: java.net.URISyntaxException) { null }
        }
    }

    /** Look up the v2 swarm only. A proposed v1 is a required assertion on the
     * returned info bytes, never a second independently trusted swarm. */
    internal fun reviewedParameters(engine: LocalTorrentEngine): AddTorrentParams? {
        val params = AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btmh:1220$digest")
        val native = LocalResumeIdentity.read(params.infoHashes)
        if (native.v1 != null || native.v2 != digest) return null
        if (trackers.isNotEmpty()) {
            if (!trackers.all(engine::nativeTrackerUrlAdmitted)) return null
            params.trackers = trackers
            params.trackerTiers = trackers.indices.toList()
            if (params.trackers != trackers || params.trackerTiers != trackers.indices.toList()) return null
        }
        return params
    }

    fun open(engine: LocalTorrentEngine, session: SessionManager, place: File, peers: List<InetSocketAddress>): TorrentHandle? {
        if (peers.isEmpty() && trackers.isEmpty() && !session.isDhtRunning) return null
        val params = reviewedParameters(engine) ?: return null
        params.setSavePath(place.path)
        params.setFlags(torrent_flags_t().or_(TorrentFlags.UPLOAD_MODE).or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
            .or_(TorrentFlags.DUPLICATE_IS_ERROR).or_(TorrentFlags.APPLY_IP_FILTER))
        engine.constrainPeerExchange(params)
        if (peers.isNotEmpty()) params.peers(peers.map { TcpEndpoint(requireNotNull(it.address.hostAddress), it.port) })
        val error = error_code()
        val raw = session.swig().add_torrent(params.swig(), error)
        return if (error.value() == 0 && raw.is_valid) TorrentHandle(raw) else null
    }

    /** The metadata extension supplies info only. Missing external Merkle layers cannot be inferred. */
    fun read(handle: TorrentHandle, layerSource: List<ByteArray>?): (() -> ByteArray?)? {
        handle.pause()
        val state = handle.status()
        if (state.totalPayloadDownload() != 0L || state.totalPayloadUpload() != 0L) return null
        val info = handle.torrentFile() ?: return null
        if (layerSource != null) {
            val pending = LocalPeerLayers.capture(info, digest, layerSource.map { it.size }) ?: return null
            return { pending.rebuild(layerSource)?.let(::withRequestedTrackers) }
        }
        val raw = LocalResumeIdentity.verifiedInfoSection(info) ?: return null
        return { withRequestedTrackers(raw) }
    }

    /** Use the selected file only as a source of verified info and layers. Never inherit
     * its announcements, web seeds, private metadata or deletion authority. */
    fun matchDocument(document: ByteArray): ByteArray? {
        return try {
            val preview = TorrentMetainfoReader.reviewLocalFile(document)
            if (preview.isPrivate || !topics.matches(preview.identity)) return null
            withRequestedTrackers(TorrentMetainfoReader.trackerlessV2Copy(document, preview.identity))
        } catch (cancel: java.util.concurrent.CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
    }

    private fun withRequestedTrackers(raw: ByteArray): ByteArray? {
        // Tracker values are printable ASCII. Preserve the verified info and layers verbatim.
        val bytes = if (trackers.isEmpty()) raw else {
            val prefix = buildString {
                val first = trackers.first()
                append("d8:announce${first.length}:$first")
                if (trackers.size > 1) {
                    append("13:announce-listl")
                    for (url in trackers) append("l${url.length}:${url}e")
                    append('e')
                }
            }
            prefix.toByteArray() + raw.copyOfRange(1, raw.size)
        }
        val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
        return bytes.takeIf { topics.matches(preview.identity) && !preview.isPrivate && preview.trackerCount == trackers.size }
    }
}

/** The regular Local session owns routes, filter, proxy, limits and discovery.
 * Never hold the engine monitor while awaiting peers or retiring native work. */
internal class LocalPeerReview(private val engine: LocalTorrentEngine, private val session: SessionManager) {
    private var active: TorrentHandle? = null

    // Use the full native lookup too. A hybrid is indexed by v1, and a prefix can collide.
    private fun absent(identity: TorrentIdentity) = try {
        engine.exactStatus(identity) == null
    } catch (_: java.io.IOException) { false }

    fun fetch(request: LocalPeerDefinition, cache: File, peers: List<InetSocketAddress>, layerSource: List<ByteArray>?, current: () -> Boolean): ByteArray? {
        if (layerSource != null && !LocalPeerLayers.validSizes(layerSource.map { it.size })) return null
        val folder = Files.createTempDirectory(cache.canonicalFile.toPath(), "peer-review").toFile()
        var opened: TorrentHandle? = null
        var definition: (() -> ByteArray?)? = null
        var drained = false
        try {
            val handle = synchronized(engine) {
                if (active?.isValid == true || !current() || !absent(TorrentIdentity(null, request.digest))) return null
                // Before opening even a scratch handle, refuse an occupied btih
                // (including a pending magnet with no verified v2 yet).
                if (request.requiredV1 != null && !absent(TorrentIdentity(request.requiredV1, request.digest))) return null
                request.open(engine, session, folder, peers)?.also { active = it; opened = it } ?: return null
            }
            val end = System.nanoTime() + 30_000_000_000L
            while (System.nanoTime() < end) {
                synchronized(engine) {
                    if (!current() || !handle.isValid || handle.status().errorCode()?.isError != false) return null
                    if (handle.status().hasMetadata()) definition = request.read(handle, layerSource) ?: return null
                }
                if (definition != null) break
                Thread.sleep(100)
            }
        } finally {
            val handle = opened
            if (handle != null) {
                synchronized(engine) {
                    if (handle.isValid) {
                        try { handle.pause() } finally { session.remove(handle) }
                    }
                }
                val deadline = System.nanoTime() + 3_000_000_000L
                while (handle.isValid && System.nanoTime() < deadline) Thread.sleep(25)
                drained = !handle.isValid
                synchronized(engine) { if (active === handle && drained) active = null }
            }
            // Delete only our own empty scratch folder after native retirement.
            if (handle == null || drained) drained = folder.delete()
        }
        if (!drained || !synchronized(engine) { current() }) return null
        val bytes = definition?.invoke() ?: return null
        val owner = TorrentMetainfoReader.inspectV2(bytes).identity
        return bytes.takeIf { drained && synchronized(engine) { current() && absent(owner) } }
    }
}

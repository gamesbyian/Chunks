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
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.session
import org.libtorrent4j.swig.torrent_flags_t

/** Read-only source review before Add. Never a pending transfer, resume record or command owner. */
internal class LocalPeerDefinition private constructor(private val topics: TorrentMagnetTopics, private val trackers: List<String>,
    val selected: Set<Int>?, private val lookupTracker: Int? = null,
    private val mirrors: List<String> = emptyList()) {
    val trackerOnly get() = lookupTracker != null

    /** Narrow only the scratch lookup. Keep the original ordered tiers in the Add draft. */
    fun lookupVia(index: Int): LocalPeerDefinition? = if (index in trackers.indices)
        LocalPeerDefinition(topics, trackers, selected, index, mirrors) else null

    val digest: String = requireNotNull(topics.btmh)
    val requiredV1: String? get() = topics.btih
    val mirrorHosts: List<String> get() = mirrors.map { URI(it).host }
    val trackerHosts: List<String> get() = trackers.map { URI(it).host }
    override fun toString() = "Local peer metadata request"

    companion object {
        // Existing btmh-only link routing must never take over a pending hybrid Add.
        fun parse(text: String): LocalPeerDefinition? = forLocalReview(text)?.takeIf { it.requiredV1 == null }

        fun forLocalReview(text: String): LocalPeerDefinition? = inspect(text, allowSelection = false)

        // Only the interactive Local file picker can preserve and review a proposed selection.
        fun forLocalDraft(text: String): LocalPeerDefinition? = inspect(text, allowSelection = true)

        private fun inspect(text: String, allowSelection: Boolean): LocalPeerDefinition? {
            return try {
                val topics = TorrentMagnetTopics.parse(text)
                if (topics.btmh == null) return null
                val trackers = mutableListOf<String>()
                val mirrors = mutableListOf<String>()
                var selected: Set<Int>? = null
                for (field in text.substring(8).split('&')) {
                    if ('=' !in field) return null
                    val value = URLDecoder.decode(field.substringAfter('='), "UTF-8")
                    when (URLDecoder.decode(field.substringBefore('='), "UTF-8").lowercase()) {
                        "xt" -> if (!value.startsWith("urn:btmh:", true) &&
                            !value.startsWith("urn:btih:", true)) return null
                        "dn" -> Unit
                        "so" -> {
                            if (!allowSelection || selected != null) return null
                            selected = LocalMagnetSelection.forPicker(value) ?: return null
                        }
                        "ws" -> {
                            // Interactive Local review only. Never give a scratch lookup
                            // access to payload endpoints or widen the remote parser.
                            if (!allowSelection || mirrors.size >= 32 || value in mirrors ||
                                value.length > 2048 || value.any { it.code !in 33..126 }) return null
                            val uri = URI(value)
                            if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrEmpty() ||
                                uri.rawUserInfo != null || uri.rawFragment != null || uri.port == 0 ||
                                uri.port > 65535) return null
                            mirrors += value
                        }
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
                LocalPeerDefinition(topics, trackers.toList(), selected, mirrors = mirrors.toList())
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
        val endpoints = lookupTracker?.let { listOf(trackers[it]) } ?: trackers
        if (endpoints.isNotEmpty()) {
            if (!endpoints.all(engine::nativeTrackerUrlAdmitted)) return null
            params.trackers = endpoints
            params.trackerTiers = endpoints.indices.toList()
            if (params.trackers != endpoints || params.trackerTiers != endpoints.indices.toList()) return null
        }
        return params
    }

    fun open(engine: LocalTorrentEngine, session: session, place: File, peers: List<InetSocketAddress>,
             binding: Boolean): TorrentHandle? {
        val params = reviewedParameters(engine) ?: return null
        params.setSavePath(place.path)
        params.setFlags(torrent_flags_t().or_(TorrentFlags.UPLOAD_MODE).or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
            .or_(TorrentFlags.DUPLICATE_IS_ERROR).or_(TorrentFlags.APPLY_IP_FILTER))
        if (trackerOnly && peers.isNotEmpty()) return null
        if (binding || trackerOnly) {
            params.setFlags(params.flags.or_(TorrentFlags.DISABLE_LSD).or_(TorrentFlags.DISABLE_PEX))
            if (trackers.isNotEmpty()) params.setFlags(params.flags.or_(TorrentFlags.DISABLE_DHT))
        }
        engine.constrainPeerExchange(params)
        if (peers.isNotEmpty()) params.peers(peers.map { TcpEndpoint(requireNotNull(it.address.hostAddress), it.port) })
        val error = error_code()
        return try {
            val raw = session.add_torrent(params.swig(), error)
            if (error.value() == 0 && raw.is_valid) TorrentHandle(raw) else {
                raw.delete()
                null
            }
        } finally { error.delete() }
    }

    fun accepts(handle: TorrentHandle): Boolean {
        val state = handle.status()
        return state.errorCode()?.isError == false &&
            state.flags().and_(TorrentFlags.UPLOAD_MODE).non_zero() &&
            state.totalPayloadDownload() == 0L && state.totalPayloadUpload() == 0L
    }

    fun accepts(info: TorrentInfo): Boolean =
        info.isValid && !info.isPrivate && topics.matches(LocalResumeIdentity.read(info))

    /** Use the selected file only as a source of verified info and layers. Never inherit
     * its announcements, web seeds, private metadata or deletion authority. */
    fun matchDocument(document: ByteArray, copies: List<PieceBytes>? = null): ByteArray? {
        return try {
            val complete = if (copies == null) document else {
                val input = TorrentMetainfoReader.layerInput(document)
                if (!topics.matches(input.identity)) return null
                LocalPeerLayers.repair(input, copies) ?: return null
            }
            val preview = TorrentMetainfoReader.reviewLocalFile(complete)
            if (preview.isPrivate || !topics.matches(preview.identity)) return null
            withRequestedSources(TorrentMetainfoReader.trackerlessV2Copy(complete, preview.identity))
        } catch (cancel: java.util.concurrent.CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
    }

    internal fun withRequestedSources(raw: ByteArray): ByteArray? {
        // Tracker values are printable ASCII. Preserve the verified info and layers verbatim.
        val tracked = if (trackers.isEmpty()) raw else {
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
        val bytes = if (mirrors.isEmpty()) tracked else {
            // The canonical input contains only info and piece layers after announce.
            val tail = buildString {
                append("8:url-listl")
                for (url in mirrors) append("${url.length}:$url")
                append("ee")
            }
            tracked.copyOfRange(0, tracked.lastIndex) + tail.toByteArray()
        }
        val preview = try { TorrentMetainfoReader.reviewLocalFile(bytes) } catch (_: IllegalArgumentException) { return null }
        return bytes.takeIf { topics.matches(preview.identity) && !preview.isPrivate && preview.trackerCount == trackers.size }
    }
}

/** One disposable session uses the regular Local network policy. Keep its peer
 * connection exception out of the session that owns registered transfers. */
internal class LocalPeerReview(private val engine: LocalTorrentEngine) {
    private var active: session? = null
    private var generation = 0L

    /** Called under the engine monitor before replacing a network policy. */
    fun invalidate() {
        generation++
        retire()
    }

    private fun retire() {
        val native = active ?: return
        native.delete()
        active = null
    }

    // Use the full native lookup too. A hybrid is indexed by v1, and a prefix can collide.
    private fun absent(identity: TorrentIdentity) = try {
        engine.exactStatus(identity) == null
    } catch (_: java.io.IOException) { false }

    fun fetch(request: LocalPeerDefinition, cache: File, peers: List<InetSocketAddress>, layerSource: List<PieceBytes>?,
              binding: TorrentIdentity? = null, current: () -> Boolean): ByteArray? {
        if (layerSource != null && !LocalPeerLayers.validSizes(layerSource.map { it.size })) return null
        val folder = Files.createTempDirectory(cache.canonicalFile.toPath(), "peer-review").toFile()
        var opened: session? = null
        var token = -1L
        var peerLayers: LocalPeerLayerRead? = null
        var definition: (() -> ByteArray?)? = null
        var emptyScratch: Boolean
        try {
            val handle = synchronized(engine) {
                if (active != null || !current()) return null
                if (binding == null) {
                    if (!absent(TorrentIdentity(null, request.digest))) return null
                    // A pending btih magnet may already occupy this native owner.
                    if (request.requiredV1 != null && !absent(TorrentIdentity(request.requiredV1, request.digest))) return null
                } else if (request.digest != binding.v2 || request.requiredV1 != binding.v1 ||
                    request.trackerHosts.size > 1 || layerSource != null ||
                    (request.trackerHosts.isNotEmpty() && peers.isNotEmpty())) return null
                val native = engine.openPeerReviewSession(peers.isNotEmpty() || request.trackerHosts.isNotEmpty(),
                    trackerOnly = request.trackerOnly || binding != null && request.trackerHosts.isNotEmpty()) ?: return null
                active = native
                opened = native
                token = ++generation
                request.open(engine, native, folder, peers, binding = binding != null) ?: return null
            }
            val end = System.nanoTime() + 30_000_000_000L
            while (System.nanoTime() < end) {
                synchronized(engine) {
                    if (generation != token || !current() || !handle.isValid || !request.accepts(handle)) return null
                    val info = handle.torrentFile()
                    if (info != null) {
                        if (!request.accepts(info)) return null
                        if (layerSource != null) {
                            val selected = LocalPeerLayers.capture(info, request.digest, layerSource.map { it.size }) ?: return null
                            definition = { selected.rebuild(layerSource) }
                        } else {
                            val read = peerLayers ?: LocalPeerLayerRead.capture(info)?.also { peerLayers = it } ?: return null
                            val bytes = read.read(handle)
                            if (bytes != null && request.accepts(handle)) definition = { bytes }
                        }
                    }
                }
                if (definition != null) break
                Thread.sleep(100)
            }
        } finally {
            synchronized(engine) { if (opened != null && active === opened) retire() }
            // Delete only our own empty scratch folder after native retirement.
            emptyScratch = folder.delete()
        }
        if (!emptyScratch || !synchronized(engine) { token == generation && current() }) return null
        val raw = definition?.invoke() ?: return null
        // Existing jobs keep their own tracker roster. No passkey enters the rebuilt definition.
        val bytes = if (binding != null) raw else request.withRequestedSources(raw) ?: return null
        val owner = TorrentMetainfoReader.inspectV2(bytes).identity
        if (LocalResumeIdentity.verifyV2Definition(bytes, TorrentInfo.bdecode(bytes))?.identity != owner) return null
        return bytes.takeIf { synchronized(engine) {
            token == generation && current() && (binding?.let { it == owner } ?: absent(owner))
        } }
    }
}

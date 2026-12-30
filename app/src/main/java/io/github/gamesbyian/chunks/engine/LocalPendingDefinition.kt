package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.Priority
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.torrent_flags_t

/** Frozen, tracker-free definition. No URI, new peer, start intent or imported resume data. */
internal class LocalPendingDefinition private constructor(
    val engine: LocalTorrentEngine, val key: String, val token: String, val place: String,
    val identity: TorrentIdentity, val name: String, val size: Long,
    private val definition: ByteArray, private val witness: ByteArray
) {
    class Target(val key: String, val token: String, val place: String)
    fun bytes() = definition.copyOf()
    fun matches(digest: ByteArray) = digest.contentEquals(witness)

    companion object {
        fun review(engine: LocalTorrentEngine, key: String, token: String, place: String,
                   document: ByteArray, copies: List<PieceBytes>? = null): LocalPendingDefinition? {
            if (document.size !in 1..TorrentMetainfoReader.MAX_BYTES) return null
            return try {
                val digest = engine.stoppedRequestDigest(key, token, place) ?: return null
                val frozen = if (copies == null) document.copyOf() else {
                    val input = TorrentMetainfoReader.layerInput(document.copyOf())
                    if (input.identity.v1 != key) return null
                    val request = engine.pendingRequest(key, token, place) ?: return null
                    if (request.proposedV2 != null && input.identity.v2 != request.proposedV2) return null
                    LocalPeerLayers.repair(input, copies) ?: return null
                }
                val preview = TorrentMetainfoReader.reviewLocalFile(frozen)
                val id = preview.identity
                if (preview.isPrivate || id.v1 != key) return null
                val bytes = if (id.v2 == null) TorrentMetainfoReader.infoOnlyCopy(frozen).bytes
                    else TorrentMetainfoReader.trackerlessV2Copy(frozen, id)
                val proposal = LocalPendingDefinition(engine, key, token, place, id, preview.name,
                    preview.sizeBytes, bytes, digest)
                proposal.takeIf { engine.pendingSnapshot(it) != null }
            } catch (_: Exception) { null }
        }
    }

    class Snapshot(val paths: List<String>, val resume: ByteArray, val wanted: Set<Int>,
                   private val trackers: List<Pair<String, Int>>, private val seeds: Set<String>) {
        fun confirms(handle: org.libtorrent4j.TorrentHandle) =
            sameTrackerGroups(trackers, handle.trackerRoster()) &&
                handle.urlSeeds().toSet() == seeds
    }

    private fun seeds(params: AddTorrentParams): List<String>? {
        val urls = params.swig().url_seeds
        return try {
            if (urls.size !in 0..32) return null
            List(urls.size) { urls[it] }.takeIf { list ->
                list.distinct().size == list.size && list.all { engine.webSeedRefusal(it) == null }
            }
        } finally { urls.delete() }
    }

    /** Construct only a paused empty registration. Read it back through the pinned resume parser. */
    fun snapshot(request: LocalPendingMagnets.Entry): Snapshot? {
        val selected = LocalMagnetSelection.parse(request.magnet) ?: return null
        val info = TorrentInfo.bdecode(definition)
        if (!info.isValid || info.isPrivate || LocalResumeIdentity.read(info) != identity) return null
        val files = info.files()
        val count = files.numFiles()
        if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(count)) return null
        val chooseAll = selected.isEmpty
        val checkedIndices = if (chooseAll) null else ArrayList<Int>()
        val wanted = LinkedHashSet<Int>()
        val paths = ArrayList<String>()
        for (index in 0 until count) {
            if (files.padFileAt(index)) continue
            checkedIndices?.add(index)
            paths.add(files.filePath(index))
            if (chooseAll || selected[index]) wanted.add(index)
        }
        if (wanted.isEmpty() || !chooseAll && selected.cardinality() != wanted.size) return null
        val original = AddTorrentParams.parseMagnetUri(request.magnet)
        engine.admitNativeTrackersOnly(original)
        val params = AddTorrentParams()
        params.setTorrentInfo(info)
        info.withBorrowedHashes { params.setInfoHashes(it) }
        params.setSavePath(place)
        params.setFlags(torrent_flags_t().or_(TorrentFlags.PAUSED).or_(TorrentFlags.APPLY_IP_FILTER)
            .or_(TorrentFlags.DUPLICATE_IS_ERROR))
        engine.constrainPeerExchange(params)
        val mirrors = seeds(original) ?: return null
        if (mirrors.isNotEmpty()) params.setUrlSeeds(mirrors)
        val urls = original.trackers
        val tiers = original.trackerTiers
        if (urls.size != tiers.size) return null
        val groups = urls.zip(tiers)
        val expectedMirrors = mirrors.toSet()
        params.trackers = urls
        params.trackerTiers = tiers
        if (!chooseAll) params.filePriorities(Array(count) { if (it in wanted) Priority.DEFAULT else Priority.IGNORE })
        if (identity.v2 != null && !LocalResumeIdentity.installPieceLayers(params, definition, identity)) return null
        val native = engine.persistableResume(params) ?: return null
        val resume = LocalRetainedFileMap.amend(native, orderId = request.orderId, magnetWitness = witness) ?: return null
        val fields = LocalRetainedFileMap.Fields(resume)
        val error = error_code()
        val raw = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(resume), error) ?: return null
        val parsed = AddTorrentParams(raw)
        if (error.value() != 0 || parsed.savePath != place || LocalResumeIdentity.read(parsed.infoHashes) != identity ||
            LocalResumeIdentity.read(parsed.torrentInfo ?: return null) != identity ||
            !parsed.flags.and_(TorrentFlags.PAUSED).non_zero() ||
            !fields.matchesMagnetRequest(witness, false) ||
            fields.orderId() != request.orderId) return null
        if (checkedIndices != null) {
            val priorities = parsed.filePriorities() ?: return null
            if (priorities.size != count || checkedIndices.any { (priorities[it] != Priority.IGNORE) != (it in wanted) }) return null
        }
        val savedTrackers = parsed.savedTrackerRoster() ?: return null
        if (!sameTrackerGroups(groups, savedTrackers) || seeds(parsed)?.toSet() != expectedMirrors) return null
        return Snapshot(paths, resume, wanted, groups, expectedMirrors)
    }
}

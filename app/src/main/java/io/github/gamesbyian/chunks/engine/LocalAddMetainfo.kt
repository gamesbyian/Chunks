package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import org.libtorrent4j.AddTorrentParams
import java.util.BitSet
import org.libtorrent4j.TorrentInfo

/**
 * Inspects the exact definition that will be passed to native Add. It has no session, filesystem
 * or reservation authority. The engine keeps collision checks, claims and dispatch under its monitor.
 */
internal object LocalAddMetainfo {
    sealed interface Review {
        data class Valid(val info: TorrentInfo, val paths: List<String>) : Review
        data class Invalid(val reason: String) : Review
    }

    sealed interface MagnetReview {
        data class Valid(val params: AddTorrentParams, val selection: BitSet) : MagnetReview
        data class Invalid(val reason: String) : MagnetReview
    }

    /** Compare the client parser to the reviewed topics, without claiming the metadata was fetched. */
    fun reviewMagnet(magnet: String, v1: String): MagnetReview {
        val selection = LocalMagnetSelection.parse(magnet)
            ?: return MagnetReview.Invalid(LocalMagnetSelection.PROBLEM)
        val params = try { AddTorrentParams.parseMagnetUri(magnet) } catch (_: RuntimeException) {
            return MagnetReview.Invalid(tr("engine.local_torrent_engine.this_magnet_link_could_not_be_read",
                "This magnet link could not be read"))
        }
        val agreed = try {
            val topics = TorrentMagnetTopics.parse(magnet)
            val parsed = LocalResumeIdentity.read(params.infoHashes)
            parsed.v1 == v1 && topics.btih == v1 && topics.btmh == parsed.v2
        } catch (_: RuntimeException) { false }
        if (!agreed) return MagnetReview.Invalid(tr("engine.local_torrent_engine.the_magnets_exact_topics_could_not_be",
            "The magnet's exact topics could not be confirmed"))
        return MagnetReview.Valid(params, selection)
    }

    fun review(bytes: ByteArray, identity: TorrentIdentity?): Review {
        val info = try { TorrentInfo.bdecode(bytes) } catch (_: Exception) { null }
        if (info?.isValid != true)
            return Review.Invalid(tr("engine.local_torrent_engine.torrent_metadata_is_invalid", "Torrent metadata is invalid"))
        if (identity != null && LocalResumeIdentity.verifyV2Definition(bytes, info)?.identity != identity)
            return Review.Invalid(tr("engine.local_torrent_engine.the_torrent_definition_differs_from_the_reviewed",
                "The torrent definition differs from the reviewed identity or files"))
        val paths = try {
            val files = info.files()
            val count = files.numFiles()
            if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(count))
                return Review.Invalid(tr("engine.local_torrent_engine.torrent_payload_path_count_is_unsupported_nothing",
                    "Torrent payload path count is unsupported. Nothing added."))
            (0 until count).asSequence().filterNot(files::padFileAt).map(files::filePath).toList()
        } catch (_: Exception) {
            return Review.Invalid(tr("engine.local_torrent_engine.torrent_file_paths_could_not_be_inspected",
                "Torrent file paths could not be inspected. Nothing added."))
        }
        if (paths.isEmpty()) return Review.Invalid(tr("engine.local_torrent_engine.torrent_has_no_inspectable_payload",
            "Torrent has no inspectable payload"))
        return Review.Valid(info, paths)
    }
}

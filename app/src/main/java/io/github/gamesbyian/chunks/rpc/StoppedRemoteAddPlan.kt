package io.github.gamesbyian.chunks.rpc

import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** The folder syntax shared by explicit rTorrent Add and its saved or observed suggestions. */
internal fun rTorrentAddDestinationProblem(path: String): RTorrentDestinationProblem? = when {
    !path.startsWith('/') || path.length !in 2..1024 -> RTorrentDestinationProblem.NOT_ABSOLUTE
    path.splitToSequence('/').drop(1).any { it.isBlank() || it == "." || it == ".." } -> RTorrentDestinationProblem.SEGMENTS
    path.any { it.code < 32 || it in ",;=\\\"'\u0060\$()\\\\" } -> RTorrentDestinationProblem.CHARACTERS
    else -> null
}

internal enum class RTorrentDestinationProblem(private val message: Message) {
    NOT_ABSOLUTE(message("verified_add_screen.choose_a_specific_absolute_remote_destination",
        "Choose a specific absolute remote destination")),
    SEGMENTS(message("verified_add_screen.invalid_remote_destination_path", "Invalid remote destination path")),
    CHARACTERS(message("verified_add_screen.unsupported_characters_in_rtorrent_destination",
        "Unsupported characters in rTorrent destination"));
    val text: String get() = message.text
}

internal class RTorrentDestinationRefusal(val problem: RTorrentDestinationProblem) : IllegalArgumentException(problem.text)

/** A validated v1 Add target. Keep as a normal class: a data-class copy() bypasses private-constructor validation. */
class StoppedRemoteAddPlan private constructor(
    val source: String,
    val expectedInfoHash: String,
    val destination: String,
    val kind: Kind,
    /** True means omit d.directory.set. Empty destination means a native default not yet observed. */
    val useRemoteDefault: Boolean = false
) {
    enum class Kind { MAGNET, ARCHIVE_TORRENT_URL }

    /** False only for a magnet without any `tr` entry; a torrent address is not read here. */
    val namesTracker: Boolean get() = kind != Kind.MAGNET || TRACKER_PARAMETER.containsMatchIn(source)

    companion object {
        private val TRACKER_PARAMETER = Regex("[?&]tr(?:\\.[^=&]*)?=[^&]", RegexOption.IGNORE_CASE)
        private val hashPattern = Regex("[0-9a-fA-F]{40}")
        private fun validatePath(path: String): String {
            rTorrentAddDestinationProblem(path)?.let { throw RTorrentDestinationRefusal(it) }
            return path
        }

        private fun magnetIdentity(magnet: String): String {
            require(magnet.startsWith("magnet:?", ignoreCase = true) && magnet.length <= 8192 &&
                magnet.none { it.code < 32 }) { tr("common.expected_a_bounded_magnet_link", "Expected a bounded magnet link") }
            val xt = magnet.substringAfter('?').split('&')
                .mapNotNull { part ->
                    val raw = part.split('=', limit = 2)
                    if (raw.size != 2 || !raw[0].equals("xt", ignoreCase = true)) null
                    else URLDecoder.decode(raw[1], "UTF-8")
                }.filter { it.startsWith("urn:btih:", ignoreCase = true) }
            require(xt.size == 1) { tr("common.use_exactly_one_v1_magnet_identity", "Use exactly one v1 magnet identity") }
            val hash = xt.single().substring(9)
            require(hashPattern.matches(hash)) { tr("rpc.stopped_remote_add_plan.only_40_character_v1_info_hashes_supported",
                "Only 40-character v1 info hashes supported") }
            return hash.lowercase(Locale.ROOT)
        }

        fun fromMagnet(magnet: String, destination: String): StoppedRemoteAddPlan =
            StoppedRemoteAddPlan(magnet, magnetIdentity(magnet), validatePath(destination), Kind.MAGNET)

        /**
         * Leave the server's configured destination untouched. The observed
         * default, when available, is frozen and rechecked before writing.
         * Empty explicitly selects the native default without inventing a path;
         * exact-session readback must discover the actual payload directory.
         */
        fun fromMagnetAtRemoteDefault(magnet: String, observedDefault: String = ""): StoppedRemoteAddPlan {
            require(observedDefault.isEmpty() || RuTorrentDeleteData.safeDirectory(observedDefault, allowRoot = true)) {
                tr("rpc.stopped_remote_add_plan.invalid_observed_client_default", "Invalid observed client default")
            }
            return StoppedRemoteAddPlan(magnet, magnetIdentity(magnet),
                observedDefault, Kind.MAGNET, useRemoteDefault = true)
        }

        /** The expected hash MUST come from validated fixture metainfo, never a filename. */
        fun fromArchiveTorrent(
            torrentUrl: String, verifiedInfoHash: String, destination: String
        ): StoppedRemoteAddPlan {
            val uri = URI(torrentUrl)
            // This URL is executed by rTorrent on the SERVER, not fetched by
            // Android. Keep it on archive.org's ordinary HTTPS service. A
            // nondefault port or escaped separator/dot can change the path
            // after a reverse proxy performs another decoding pass.
            val rawPath = uri.rawPath.orEmpty()
            val segments = rawPath.split('/')
            val ambiguous = Regex("(?i)%(?:25|2e|2f|5c|0[0-9a-f]|1[0-9a-f]|7f)")
            require(uri.scheme.equals("https", true) &&
                uri.host.equals("archive.org", true) && uri.port in setOf(-1, 443) &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                rawPath.startsWith("/download/") && rawPath.endsWith(".torrent") &&
                segments.size >= 4 &&
                segments.drop(1).all { it.isNotBlank() && it != "." && it != ".." } &&
                !ambiguous.containsMatchIn(rawPath)) {
                tr("rpc.stopped_remote_add_plan.archive_test_input_must_be_a_direct",
                    "Archive test input must be a direct official .torrent URL")
            }
            require(hashPattern.matches(verifiedInfoHash)) { tr("rpc.stopped_remote_add_plan.expected_verified_v1_infohash",
                "Expected verified v1 infohash") }
            return StoppedRemoteAddPlan(torrentUrl, verifiedInfoHash.lowercase(Locale.ROOT),
                validatePath(destination), Kind.ARCHIVE_TORRENT_URL)
        }
    }
}

/** A load command acknowledgement is NOT evidence of a downloaded or moved file. */
sealed class RemoteAddOutcome {
    data class VerifiedStopped(val hash: String, val destination: String) : RemoteAddOutcome()
    data class AlreadyPresent(val hash: String) : RemoteAddOutcome()
    data class PendingVerification(val hash: String) : RemoteAddOutcome()
    data class Uncertain(val hash: String) : RemoteAddOutcome()
}

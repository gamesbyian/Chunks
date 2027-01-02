package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Whether a reviewed "delete files" may go ahead, and exactly which files it covers. Every decision is made from
 * values: nothing here can reach the session, a native handle or another transfer, and nothing is changed.
 *
 * The engine reads the values, asks for the claims of other transfers, and sends the one native request, all while it
 * holds its monitor. That stays together there because an answer is only as good as the handle it was read from: a
 * transfer replaced between the two would lose files nobody reviewed.
 */
internal object LocalDeleteAdmission {
    /** What the person saw and confirmed. */
    data class Review(
        val name: String, val savePath: String, val token: String,
        /** Set when the short hash is not enough to name the transfer, as for pure v2. */
        val full: TorrentIdentity? = null,
        /** The full-identity review also covers a transfer that is running. */
        val running: Boolean = false
    ) {
        val wellFormed: Boolean get() = name.isNotBlank() && savePath.startsWith("/") && token.isNotBlank()
    }

    /** The registration as it is now. */
    data class Registration(
        val key: String, val infoHash: String, val name: String, val savePath: String, val token: String,
        val stopped: Boolean, val verifiedV2: TorrentIdentity?
    )

    data class DeclaredFile(val path: String, val padding: Boolean)

    sealed interface Result
    data class Refused(val reason: String) : Result

    /** The files that were approved, and those that libtorrent's own deletion would also remove. */
    class Scope(
        val targets: List<File>, private val auxiliary: List<File>, private val padParent: File?,
        /** Names to compare with other transfers, as [LocalPayloadCollisionSurvey] spells them. */
        val targetKeys: Set<String>, val auxiliaryKeys: Set<String>, val relatives: List<String>
    ) : Result {
        val allKeys: Set<String> get() = targetKeys + auxiliaryKeys

        /** Looked at again right before the request: a file that appeared since would be deleted unreviewed. */
        fun auxiliaryStillAbsent(): Boolean =
            padParent?.let { !isOrdinaryFile(it) } != true && auxiliary.all { LocalExclusiveRename.absent(it.toPath()) }
    }

    fun staleReview(review: Review, now: Registration): Refused? =
        if (now.infoHash == now.key && now.name == review.name && now.savePath == review.savePath && now.token == review.token) null
        else Refused(tr("engine.local_torrent_engine.review_is_stale", "Review is stale"))

    /** [native] is the identity in the transfer's own definition. */
    fun wrongIdentity(review: Review, now: Registration, native: TorrentIdentity): Refused? = when {
        review.full == null -> if (native.v1 == now.key) null
            else Refused(tr("engine.local_torrent_engine.only_exact_v1_deletion_alerts_are_supported",
                "Only exact v1 deletion alerts are supported"))
        review.full != native || native.legacyLocator() != now.key || review.full != now.verifiedV2 ||
            !now.stopped && !review.running ->
            Refused(tr("engine.local_torrent_engine.the_verified_transfer_changed", "The verified transfer changed"))
        else -> null
    }

    private fun isOrdinaryFile(file: File) = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    /** Reads the files below [root]; refuses whatever cannot be told apart from something that was not approved. */
    fun scope(root: File, owner: TorrentIdentity, files: List<DeclaredFile>): Result {
        val relatives = files.filterNot { it.padding }.map { it.path }
        if (relatives.isEmpty()) return Refused(tr("engine.local_torrent_engine.no_payload_files", "No payload files"))
        // The pinned delete_files implementation also unlinks virtual pads and the
        // part file. These names are never included in the user's payload approval.
        val nativeExtras = buildSet {
            files.forEach { if (it.padding) add(it.path) }
            owner.v1?.let { add(".$it.parts") }
            owner.v2?.let { add(".${it.take(40)}.parts") }
        }
        val selected = when (val seen = LocalPayloadCollisionSurvey.ownership(root, relatives, requireSingleLinks = true)) {
            is LocalPayloadCollisionSurvey.Ownership.Known -> seen.keys
            is LocalPayloadCollisionSurvey.Ownership.Unknown -> return Refused(seen.problem)
        }
        // libtorrent synthesizes name/.pad/N even when name itself is the only
        // payload file. Its lstat returns ENOTDIR. Require the surveyed ordinary
        // file at both observations before excluding that unreachable child.
        val sole = relatives.singleOrNull()?.takeIf { owner.v2 != null && '/' !in it }
        val auxiliary = nativeExtras.filterNot { path ->
            sole != null && path.startsWith("$sole/.pad/") &&
                path.removePrefix("$sole/.pad/").toLongOrNull()?.let { it > 0L } == true
        }
        val padParent = if (auxiliary.size != nativeExtras.size) File(root, requireNotNull(sole)) else null
        if (padParent != null && !isOrdinaryFile(padParent))
            return Refused(tr("engine.local_torrent_engine.cannot_confirm_the_single_payload_file_above",
                "Cannot confirm the single payload file above the virtual pad"))
        if (LocalPayloadCollisionSurvey.inspect(root, auxiliary) !is LocalPayloadCollisionSurvey.Result.ClearAtObservation)
            return Refused(tr("engine.local_torrent_engine.a_padding_or_part_file_is_present",
                "A padding or part file is present or could not be checked. Remove and keep files instead."))
        val extra = LocalPayloadCollisionSurvey.ownershipKeys(root, auxiliary)
            ?: return Refused(tr("engine.local_torrent_engine.cannot_confirm_padding_and_part_file_ownership",
                "Cannot confirm padding and part file ownership"))
        if (extra.any { it in selected }) return auxiliaryOverlap
        return Scope(relatives.map { File(root, it) }, auxiliary.map { File(root, it) }, padParent, selected, extra, relatives)
    }

    val auxiliaryOverlap: Refused get() = Refused(tr("engine.local_torrent_engine.padding_or_part_file_overlaps_a_download",
        "Padding or part file overlaps a download"))
}

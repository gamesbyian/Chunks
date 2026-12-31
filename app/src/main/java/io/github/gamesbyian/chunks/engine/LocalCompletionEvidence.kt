package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.TorrentStatus
import io.github.gamesbyian.chunks.l10n.tr

/** Snapshot presentation only. The current selection cannot recover a pre-share selection. */
internal object LocalCompletionEvidence {
    @JvmOverloads
    fun hold(status: TorrentStatus, shareMode: Boolean = status.runFlags().shareMode): String? = when {
        shareMode ->
            tr("engine.local_completion_evidence.native_share_mode_is_active_ordinary_download",
                "Native share mode is active. Ordinary download completion is unavailable. Review saved file priorities.")
        status.hasMetadata() && status.isFinished && !status.isSeeding &&
            status.totalWanted() == 0L && status.total() > 0L ->
            tr("engine.local_completion_evidence.no_payload_is_selected_review_file_priorities",
                "No payload is selected. Review file priorities before treating this transfer as complete.")
        else -> null
    }

    fun verifiedProgress(done: Long, wanted: Long): Int {
        if (wanted <= 0L || done <= 0L) return 0
        if (done >= wanted) return 1_000_000
        if (done <= Long.MAX_VALUE / 1_000_000L) return (done * 1_000_000L / wanted).toInt()
        return (done.toBigInteger() * 1_000_000.toBigInteger() / wanted.toBigInteger()).toInt()
    }
}

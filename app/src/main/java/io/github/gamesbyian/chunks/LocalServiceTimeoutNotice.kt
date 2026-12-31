package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.l10n.tr

/**
 * What Chunks tells the user after Android's dataSync time limit (Android
 * 15+) requested a pause of local transfers. The service removes its ongoing
 * notification when it stops, so without this the pause would be silent.
 * Counts are only claims about readback-confirmed pauses; a privacy-locked
 * local scope gets no counts at all.
 */
internal object LocalServiceTimeoutNotice {
    const val NOTIFICATION_ID = 4102
    val TITLE: String get() = tr("local_service_timeout_notice.chunks_background_time_limit", "Chunks background time limit")

    /** [listed] is null when the running-transfer list itself could not be read. */
    data class PauseSummary(val listed: Int?, val confirmed: Int) {
        init { require(listed == null || confirmed in 0..listed) }
    }

    fun text(summary: PauseSummary, policy: TransferLockMode): String {
        val lead = tr("local_service_timeout_notice.androids_background_time_limit_was_reached",
            "Android's background time limit was reached.")
        if (policy != TransferLockMode.NEVER) return tr("local_service_timeout_notice.open_chunks_to_check_transfers_on_this",
            "{lead} Open Chunks to check transfers on this device.",
            lead)
        val listed = summary.listed
            ?: return tr("local_service_timeout_notice.chunks_tried_to_pause_transfers_on_this",
                "{lead} Chunks tried to pause transfers on this device but could not confirm it. Open Chunks to check.",
                lead)
        if (listed == 0) return tr("local_service_timeout_notice.no_transfers_were_running_on_this_device",
            "{lead} No transfers were running on this device.",
            lead)
        val noun = if (listed == 1) tr("common.transfer", "transfer") else tr("common.transfers_3", "transfers")
        return if (summary.confirmed == listed)
            tr("local_service_timeout_notice.chunks_paused_on_this_device_open_chunks",
                "{lead} Chunks paused {listed} {noun} on this device. Open Chunks to resume.",
                lead, listed, noun)
        else tr("local_service_timeout_notice.chunks_paused_of_could_not_be_confirmed",
            "{lead} Chunks paused {confirmed} of {listed} {noun}; {listed2} could not be confirmed. Open Chunks to check.",
            lead, summary.confirmed, listed, noun, listed - summary.confirmed)
    }
}

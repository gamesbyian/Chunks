package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTrackerSummary
import io.github.gamesbyian.chunks.l10n.tr

/** Plain-language tracker line for a local transfer card. Never shows URLs. */
internal object LocalTrackerSummaryText {
    fun describe(summary: LocalTrackerSummary?, stopped: Boolean, dhtEnabled: Boolean): String? = when {
        summary == null -> null
        summary.total == 0 -> if (dhtEnabled) tr("local_tracker_summary_text.no_trackers_peers_can_only_come_from",
            "No trackers: peers can only come from DHT or web sources.")
            else tr("local_tracker_summary_text.no_trackers_and_dht_is_off_peers",
                "No trackers and DHT is off: peers can only come from web sources.")
        stopped -> tr("local_tracker_summary_text.trackers_listed_contacted_after_start",
            "Trackers: {total} listed (contacted after Start).",
            summary.total)
        summary.working > 0 -> tr("local_tracker_summary_text.trackers_of_responding",
            "Trackers: {working} of {total} responding.",
            summary.working, summary.total)
        summary.updating > 0 -> tr("local_tracker_summary_text.trackers_contacting", "Trackers: contacting {total}…", summary.total)
        summary.failing > 0 -> tr("local_tracker_summary_text.trackers_none_of_responding_yet",
            "Trackers: none of {total} responding yet.",
            summary.total)
        else -> tr("local_tracker_summary_text.trackers_listed_not_contacted_yet",
            "Trackers: {total} listed, not contacted yet.",
            summary.total)
    }
}

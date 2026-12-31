package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.12 for a remote client: the outcome of that client's own latest announces for one exact transfer, as it
 * reports them, read once on request. Counts only: a tracker address (where a private tracker keeps a personal
 * passkey) is never returned, kept or shown. No announce is sent; the client's existing results are read.
 */
object RemoteTrackerStatus {
    const val MAX_TRACKERS = 1_000

    enum class Outcome { WORKING, UPDATING, FAILING, NOT_CONTACTED }

    /** Counts outcomes; more than [MAX_TRACKERS] rows is an error, never a truncated count. */
    class Builder {
        private var total = 0
        private var working = 0
        private var updating = 0
        private var failing = 0

        fun tracker(outcome: Outcome) {
            require(++total <= MAX_TRACKERS) { tr("model.remote_tracker_status.too_many_trackers_in_one_reply",
                "Too many trackers in one reply") }
            when (outcome) {
                Outcome.WORKING -> working++
                Outcome.UPDATING -> updating++
                Outcome.FAILING -> failing++
                Outcome.NOT_CONTACTED -> Unit
            }
        }

        fun build() = TrackerFacts(total, working, updating, failing)
    }
}

/** Plain-language lines for one remote client's tracker outcomes: tested facts, then what they mean. */
fun remoteTrackerLines(facts: TrackerFacts, clientLabel: String): List<String> = buildList {
    if (facts.total == 0) add(tr("model.remote_tracker_status.this_transfer_has_no_trackers_on_so",
        "This transfer has no trackers on {clientLabel}, so peers can come only from DHT, peer exchange or local discovery.",
        clientLabel))
    else {
        add(tr("model.remote_tracker_status.trackers_on_answered_their_latest_announce_announcing",
            "Trackers on {clientLabel}: {total}. {working} answered their latest announce, {updating} announcing now, {failing} " +
            "failed, {notContacted} not contacted yet.",
            clientLabel, facts.total, facts.working, facts.updating, facts.failing, facts.notContacted))
        when {
            facts.working > 0 -> add(tr("model.remote_tracker_status.tested_at_least_one_tracker_is_answering",
                "Tested: at least one tracker is answering {clientLabel} for this transfer.",
                clientLabel))
            facts.failing == facts.total -> add(tr("model.remote_tracker_status.tested_every_tracker_failed_its_latest_announce",
                "Tested: every tracker failed its latest announce, so no new peers are coming from trackers. A tracker may be down, " +
                "or unreachable from {clientLabel}.",
                clientLabel))
            else -> add(tr("model.remote_tracker_status.unknown_no_tracker_has_answered_yet_the",
                "Unknown: no tracker has answered yet. The first announce can take a minute."))
        }
    }
    add(tr("model.remote_tracker_status.read_from_the_client_now_tracker_addresses",
        "Read from the client now. Tracker addresses are not shown or kept. No announce was sent."))
}

/** A transfer-level tracker status without per-tracker counts or a timestamp. */
enum class LatestTrackerAnnounce {
    ANNOUNCE_OK, SENT, WARNING, ERROR
}

internal fun latestTrackerLines(report: LatestTrackerAnnounce, clientLabel: String): List<String> = listOf(
    when (report) {
        LatestTrackerAnnounce.ANNOUNCE_OK -> tr("model.remote_tracker_status.reports_announce_ok",
            "{clientLabel} reports Announce OK.",
            clientLabel)
        LatestTrackerAnnounce.SENT -> tr("model.remote_tracker_status.reports_that_it_sent_an_announce",
            "{clientLabel} reports that it sent an announce.",
            clientLabel)
        LatestTrackerAnnounce.WARNING -> tr("model.remote_tracker_status.reports_a_tracker_warning",
            "{clientLabel} reports a tracker warning.",
            clientLabel)
        LatestTrackerAnnounce.ERROR -> tr("model.remote_tracker_status.reports_a_tracker_error",
            "{clientLabel} reports a tracker error.",
            clientLabel)
    },
    tr("model.remote_tracker_status.provides_one_tracker_status_for_this_transfer",
        "{clientLabel} provides one tracker status for this transfer. Checking sends no announce.",
        clientLabel)
)

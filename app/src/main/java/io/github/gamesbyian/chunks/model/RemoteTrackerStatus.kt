package io.github.gamesbyian.chunks.model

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
            require(++total <= MAX_TRACKERS) { "Too many trackers in one reply" }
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
    if (facts.total == 0) add("This transfer has no trackers on $clientLabel, so peers can come only from DHT, " +
        "peer exchange or local discovery.")
    else {
        add("Trackers on $clientLabel: ${facts.total}. ${facts.working} answered their latest announce, " +
            "${facts.updating} announcing now, ${facts.failing} failed, ${facts.notContacted} not contacted yet.")
        when {
            facts.working > 0 -> add("Tested: at least one tracker is answering $clientLabel for this transfer.")
            facts.failing == facts.total -> add("Tested: every tracker failed its latest announce, so no new peers are " +
                "coming from trackers. A tracker may be down, or unreachable from $clientLabel.")
            else -> add("Unknown: no tracker has answered yet. The first announce can take a minute.")
        }
    }
    add("Read from the client now. Tracker addresses are not shown or kept. No announce was sent.")
}


/** Some clients expose one recent tracker report for the transfer, with no per-tracker counts. */
enum class LatestTrackerAnnounce {
    ANSWERED, SENT, WARNING, ERROR
}

internal fun latestTrackerLines(report: LatestTrackerAnnounce, clientLabel: String): List<String> = listOf(
    "Latest tracker report from $clientLabel: " + when (report) {
        LatestTrackerAnnounce.ANSWERED -> "a tracker answered."
        LatestTrackerAnnounce.SENT -> "an announce was sent."
        LatestTrackerAnnounce.WARNING -> "the client reported a warning."
        LatestTrackerAnnounce.ERROR -> "the client reported an error."
    },
    "$clientLabel reports one recent outcome for this transfer. Tracker addresses and messages are hidden."
)

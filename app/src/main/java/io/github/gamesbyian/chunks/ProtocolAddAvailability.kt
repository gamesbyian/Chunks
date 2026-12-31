package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.tr

/**
 * When the typed-client (Transmission, qBittorrent, Deluge) Add control may act. Pure, so every
 * condition has a JVM witness (A2611-08); the composable only supplies the facts.
 */
internal object ProtocolAddAvailability {
    /** The reason Add is unavailable, in the order a person would fix it; null when it can act. */
    fun unavailableReason(
        hasSession: Boolean,
        sessionProblem: Boolean,
        hasSource: Boolean,
        refusal: String?,
        supported: Boolean,
        folderValid: Boolean,
        attemptBusy: Boolean,
        mine: Boolean,
        aliasValid: Boolean,
        unresolved: Boolean,
        externalSourceReading: Boolean,
        readingTorrent: Boolean,
        linkFetching: Boolean,
        originalDeletionPending: Boolean,
        noFileChosen: Boolean
    ): String? = when {
        !mine || attemptBusy -> tr("protocol_add_availability.an_add_is_in_progress", "An Add is in progress.")
        unresolved -> tr("common.finish_the_previous_add_before_adding_another", "Finish the previous Add before adding another.")
        externalSourceReading || readingTorrent -> tr("common.waiting_for_source_review", "Waiting for source review.")
        linkFetching -> tr("protocol_add_availability.getting_the_torrent", "Getting the .torrent…")
        originalDeletionPending -> tr("common.finishing_the_previous_torrent_file", "Finishing the previous .torrent file.")
        !hasSource -> refusal ?: tr("common.add_a_magnet_or_torrent_link_or",
            "Add a magnet or torrent link, or open a .torrent, to continue.")
        !hasSession -> if (sessionProblem) tr("protocol_add_availability.this_client_is_not_reachable_check_the",
            "This client is not reachable. Check the connection.") else tr("protocol_add_availability.checking_this_client",
            "Checking this client…")
        !supported -> refusal ?: tr("protocol_add_availability.this_client_cannot_add_this_source", "This client cannot add this source.")
        !folderValid -> tr("protocol_add_availability.choose_a_folder_on_this_client", "Choose a folder on this client.")
        noFileChosen -> tr("protocol_add_availability.choose_at_least_one_file", "Choose at least one file.")
        !aliasValid -> tr("common.review_the_display_name", "Review the display name.")
        else -> null
    }
}

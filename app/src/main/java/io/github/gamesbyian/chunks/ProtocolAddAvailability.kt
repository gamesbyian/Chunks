package io.github.gamesbyian.chunks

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
        !mine || attemptBusy -> "An Add is in progress."
        unresolved -> "Finish the previous Add before adding another."
        externalSourceReading || readingTorrent -> "Waiting for source review."
        linkFetching -> "Getting the .torrent…"
        originalDeletionPending -> "Finishing the previous .torrent file."
        !hasSource -> refusal ?: "Add a magnet or torrent link, or open a .torrent, to continue."
        !hasSession -> if (sessionProblem) "This client is not reachable. Check the connection." else "Checking this client…"
        !supported -> refusal ?: "This client cannot add this source."
        !folderValid -> "Choose a folder on this client."
        noFileChosen -> "Choose at least one file."
        !aliasValid -> "Review the display name."
        else -> null
    }
}

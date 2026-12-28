package io.github.gamesbyian.chunks

/**
 * When the Local Add control may act, and why not. Pure, so every condition has a JVM witness
 * (A2611-08): the composable only supplies the current facts. The first unmet condition wins,
 * in the order a person would fix them.
 */
internal object LocalAddAvailability {
    fun pendingDraft(raw: String): MagnetDraftCheck {
        val draft = MagnetDraftCheck.inspect(raw)
        if (draft is MagnetDraftCheck.Valid &&
            io.github.gamesbyian.chunks.engine.LocalMagnetSelection.parse(draft.normalized) == null)
            return MagnetDraftCheck.Problem(io.github.gamesbyian.chunks.engine.LocalMagnetSelection.PROBLEM)
        return draft
    }

    /** The reason a typed or pasted magnet cannot be added yet, or null when it can. */
    fun magnetUnavailableReason(
        busy: Boolean,
        sourceReading: Boolean,
        inventoryReady: Boolean,
        settingsSaving: Boolean,
        hasVerifiedPlace: Boolean,
        draft: MagnetDraftCheck,
        aliasValid: Boolean,
        previousAttemptUnresolved: Boolean
    ): String? = when {
        busy -> "A local operation is in progress."
        sourceReading -> "Waiting for source review."
        !inventoryReady -> "Waiting for a fresh confirmed local transfer list."
        settingsSaving -> "Waiting for local settings to settle."
        !hasVerifiedPlace -> "Choose a verified local download location."
        draft is MagnetDraftCheck.Problem && draft.message != MagnetDraftCheck.V2_ONLY -> draft.message
        draft !is MagnetDraftCheck.Valid -> "Review a valid magnet."
        !aliasValid -> "Review the display name."
        previousAttemptUnresolved -> "Finish the previous Add before adding another."
        else -> null
    }

    /** The reason a reviewed .torrent cannot be added yet, or null when it can. */
    fun torrentUnavailableReason(
        hasReviewedTorrent: Boolean,
        hasDestination: Boolean,
        busy: Boolean,
        reviewedMetainfoCurrent: Boolean,
        aliasValid: Boolean,
        inventoryReady: Boolean,
        placeSaving: Boolean,
        hasVerifiedPlace: Boolean,
        previousAttemptUnresolved: Boolean,
        originalDocumentDeleting: Boolean
    ): String? = when {
        !hasReviewedTorrent || !reviewedMetainfoCurrent -> "Waiting for source review."
        previousAttemptUnresolved -> "Finish the previous Add before adding another."
        busy -> "A local operation is in progress."
        originalDocumentDeleting -> "Finishing the previous .torrent file."
        !inventoryReady -> "Waiting for a fresh confirmed local transfer list."
        placeSaving -> "Waiting for local settings to settle."
        !hasDestination || !hasVerifiedPlace -> "Choose a verified local download location."
        !aliasValid -> "Review the display name."
        else -> null
    }
}

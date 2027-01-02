package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import io.github.gamesbyian.chunks.l10n.tr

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
        busy -> tr("local_add_availability.a_local_operation_is_in_progress", "A local operation is in progress.")
        sourceReading -> tr("common.waiting_for_source_review", "Waiting for source review.")
        !inventoryReady -> tr("local_add_availability.waiting_for_a_fresh_confirmed_local_transfer",
            "Waiting for a fresh confirmed local transfer list.")
        settingsSaving -> tr("local_add_availability.waiting_for_local_settings_to_settle", "Waiting for local settings to settle.")
        !hasVerifiedPlace -> tr("local_add_availability.choose_a_verified_local_download_location",
            "Choose a verified local download location.")
        draft is MagnetDraftCheck.Problem && !draft.v2Only -> draft.message
        draft !is MagnetDraftCheck.Valid -> tr("local_add_availability.review_a_valid_magnet", "Review a valid magnet.")
        !aliasValid -> tr("common.review_the_display_name", "Review the display name.")
        previousAttemptUnresolved -> tr("common.finish_the_previous_add_before_adding_another",
            "Finish the previous Add before adding another.")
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
        !hasReviewedTorrent || !reviewedMetainfoCurrent -> tr("common.waiting_for_source_review", "Waiting for source review.")
        previousAttemptUnresolved -> tr("common.finish_the_previous_add_before_adding_another",
            "Finish the previous Add before adding another.")
        busy -> tr("local_add_availability.a_local_operation_is_in_progress", "A local operation is in progress.")
        originalDocumentDeleting -> tr("common.finishing_the_previous_torrent_file", "Finishing the previous .torrent file.")
        !inventoryReady -> tr("local_add_availability.waiting_for_a_fresh_confirmed_local_transfer",
            "Waiting for a fresh confirmed local transfer list.")
        placeSaving -> tr("local_add_availability.waiting_for_local_settings_to_settle", "Waiting for local settings to settle.")
        !hasDestination || !hasVerifiedPlace -> tr("local_add_availability.choose_a_verified_local_download_location",
            "Choose a verified local download location.")
        !aliasValid -> tr("common.review_the_display_name", "Review the display name.")
        else -> null
    }
}

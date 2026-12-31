package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.l10n.tr

/**
 * Client-neutral projection of an Add ticket for the user-facing receipt.
 *
 * The coordinator, never this projection, owns mutation authorization and
 * exact-session proof. Callers supply positive registration evidence only
 * when their adapter can attribute it to this submission. In particular,
 * finding a matching infohash after a lost RPC acknowledgement is NOT such
 * evidence. No network calls, engine casts, timers or retries belong here.
 */
internal enum class UniversalAddDisplayStage {
    SUBMITTING,
    REGISTERED_CHECKING,
    VERIFIED,
    SESSION_CONFIRMED,
    START_UNVERIFIED,
    UNCONFIRMED,
    NO_NEW_ADD
}

internal data class UniversalAddDisplay(
    val stage: UniversalAddDisplayStage,
    val title: String,
    val explanation: String,
    /** May show an exact-client transfer link only when the caller has the verified key. */
    val verifiedJobObserved: Boolean
)

internal object UniversalAddDisplayProjector {
    fun from(
        phase: UniversalAddCoordinator.Phase,
        clientLabel: String,
        submitting: Boolean = false,
        registrationFromThisSubmission: Boolean = false,
        knownNoWrite: Boolean = false
    ): UniversalAddDisplay? {
        val client = clientLabel.trim().ifEmpty { tr("common.this_client", "this client") }
        // Coordinator evidence always outranks a presentation-only busy flag.
        // In particular, Local's busy flag can describe another mutation after
        // Add was verified. Never regress that receipt to "Adding" or manufacture
        // a submitted command before beginSubmission actually issued a ticket.
        val stage = when (phase) {
            UniversalAddCoordinator.Phase.VERIFIED -> UniversalAddDisplayStage.VERIFIED
            UniversalAddCoordinator.Phase.SESSION_CONFIRMED -> UniversalAddDisplayStage.SESSION_CONFIRMED
            UniversalAddCoordinator.Phase.JOB_CONFIRMED_START_UNVERIFIED -> UniversalAddDisplayStage.START_UNVERIFIED
            UniversalAddCoordinator.Phase.REVIEWED -> if (knownNoWrite) UniversalAddDisplayStage.NO_NEW_ADD else return null
            UniversalAddCoordinator.Phase.WRITE_ATTEMPTED, UniversalAddCoordinator.Phase.READBACK_REQUIRED,
            UniversalAddCoordinator.Phase.OBSERVED_UNCERTAIN -> when {
                submitting -> UniversalAddDisplayStage.SUBMITTING
                registrationFromThisSubmission -> UniversalAddDisplayStage.REGISTERED_CHECKING
                else -> UniversalAddDisplayStage.UNCONFIRMED
            }
            UniversalAddCoordinator.Phase.EMPTY, UniversalAddCoordinator.Phase.AUTHORIZED -> return null
        }
        val title = when (stage) {
            UniversalAddDisplayStage.SUBMITTING -> tr("model.universal_add_display.adding_to", "Adding to {client}", client)
            UniversalAddDisplayStage.REGISTERED_CHECKING -> tr("model.universal_add_display.added_to", "Added to {client}", client)
            UniversalAddDisplayStage.VERIFIED -> tr("model.universal_add_display.added_to", "Added to {client}", client)
            UniversalAddDisplayStage.SESSION_CONFIRMED -> tr("model.universal_add_display.found_on", "Found on {client}", client)
            UniversalAddDisplayStage.START_UNVERIFIED -> tr("model.universal_add_display.start_not_confirmed_on",
                "Start not confirmed on {client}",
                client)
            UniversalAddDisplayStage.UNCONFIRMED -> tr("model.universal_add_display.couldnt_confirm_add_on",
                "Couldn't confirm Add on {client}",
                client)
            UniversalAddDisplayStage.NO_NEW_ADD -> tr("model.universal_add_display.nothing_added_to", "Nothing added to {client}", client)
        }
        val explanation = when (stage) {
            UniversalAddDisplayStage.SUBMITTING ->
                tr("model.universal_add_display.sending_the_transfer_and_checking_the_result",
                    "Sending the transfer and checking the result. Don't tap Add again.")
            UniversalAddDisplayStage.REGISTERED_CHECKING ->
                tr("model.universal_add_display.the_transfer_is_on_this_client_checking",
                    "The transfer is on this client. Checking its folder and Start setting.")
            UniversalAddDisplayStage.VERIFIED ->
                tr("model.universal_add_display.the_transfer_is_in_the_chosen_folder",
                    "The transfer is in the chosen folder, with your Start setting confirmed. Downloading depends on available peers.")
            UniversalAddDisplayStage.SESSION_CONFIRMED ->
                tr("model.universal_add_display.this_transfer_and_its_settings_are_present",
                    "This transfer and its settings are present. Chunks couldn't tell whether this attempt added it, so it wasn't " +
                    "sent again.")
            UniversalAddDisplayStage.START_UNVERIFIED ->
                tr("model.universal_add_display.the_transfer_is_in_the_chosen_folder_2",
                    "The transfer is in the chosen folder, but Chunks couldn't confirm whether it started. Add and Start weren't " +
                    "repeated.")
            UniversalAddDisplayStage.UNCONFIRMED ->
                tr("model.universal_add_display.chunks_couldnt_tell_whether_the_transfer_was",
                    "Chunks couldn't tell whether the transfer was added. Check this client's transfers before trying again. Chunks " +
                    "won't retry automatically.")
            UniversalAddDisplayStage.NO_NEW_ADD ->
                tr("model.universal_add_display.chunks_didnt_send_a_new_transfer_check",
                    "Chunks didn't send a new transfer. Check the message below before trying again.")
        }
        return UniversalAddDisplay(
            stage = stage,
            title = title,
            explanation = explanation,
            verifiedJobObserved = when (stage) {
                UniversalAddDisplayStage.VERIFIED, UniversalAddDisplayStage.SESSION_CONFIRMED,
                UniversalAddDisplayStage.START_UNVERIFIED -> true
                else -> false
            }
        )
    }
}

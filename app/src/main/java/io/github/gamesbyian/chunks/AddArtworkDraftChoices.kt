package io.github.gamesbyian.chunks

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One in-progress artwork choice for the local device, and one for each independently
 * authenticated server route + principal. Process memory only: source magnets,
 * signed links and account identifiers are never written to SavedState.
 *
 * This is presentation draft state, never Add submission authority. The
 * UniversalAddIntent freezes the selected value with the exact target and
 * source; the Add coordinator alone owns the attempted-write fence.
 */
internal class AddArtworkDraftChoices {
    private val local = mutableStateOf(true)
    private val serverChoices = mutableMapOf<String, MutableState<Boolean>>()
    private val protocolChoices = mutableMapOf<String, MutableState<Boolean>>()

    fun onLocal(): MutableState<Boolean> = local

    /** One saved protocol profile is one Add identity, never a shared cross-client opt-out. */
    fun onProtocol(exactProfileId: String): MutableState<Boolean> {
        require(exactProfileId.isNotBlank()) { tr("add_artwork_draft_choices.an_exact_protocol_profile_is_required",
            "An exact protocol profile is required") }
        return protocolChoices.getOrPut(exactProfileId) { mutableStateOf(true) }
    }

    /** The account scope includes the exact endpoint/numbered route AND principal. */
    fun onRemoteClient(exactAccountScope: String): MutableState<Boolean> {
        require(exactAccountScope.isNotBlank()) { tr("add_artwork_draft_choices.an_authenticated_add_account_is_required",
            "An authenticated Add account is required") }
        return serverChoices.getOrPut(exactAccountScope) { mutableStateOf(true) }
    }
}

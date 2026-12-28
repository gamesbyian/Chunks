package io.github.gamesbyian.chunks

/**
 * Restore only view/navigation state. Old local and server-only transfer routes
 * migrate to the one Combined-derived Transfers browser, never to a mutation
 * executor. The exact selected profile, login session, source/Place/Start,
 * private magnet and approval never enter SavedState.
 *
 * A restored universal Add destination is an EMPTY source shell; Android
 * Share/Open With is admitted only on a fresh Intent, never replayed here.
 */
internal object NavigationRestorePolicy {
    /**
     * A CREATE route is intentionally NOT saved in NavigationRestorePolicy:
     * after process death there is no retained Android grant/source to review.
     * On Activity recreation, however, an existing Activity-owned ViewModel
     * can still hold the unconsumed Share request or the already scanned
     * Create source. Resume that *read-only* review once on a restored
     * Transfers shell. Never replay the Intent or infer Create/Seed consent.
     */
    fun resumeRetainedCreateReview(
        restoredSection: String,
        incomingCreateAlreadyDispatched: Boolean,
        retainedRequest: Boolean,
        retainedSource: Boolean
    ): Boolean = restoredSection == "COMBINED" &&
        !incomingCreateAlreadyDispatched && (retainedRequest || retainedSource)

    fun restorableSection(name: String?): String = when (name) {
        "SERVER", "COMBINED", "MEDIA", "OPTIONS", "ADD_CHOOSE" -> name
        "LOCAL_ADD" -> "ADD_CHOOSE"
        "LOCAL", "TRANSFERS" -> "COMBINED"
        else -> "COMBINED"
    }
}

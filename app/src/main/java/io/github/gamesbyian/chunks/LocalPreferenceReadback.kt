package io.github.gamesbyian.chunks

/**
 * Save a device preference only after the running engine returns the exact requested value.
 * Without an engine the caller may save a preference for startup. Native failure propagates
 * before storage is touched. A failed save can leave live state uncertain.
 *
 * The saved preference can differ from the effective native value under an active policy.
 */
internal fun <T : Any> saveAfterLocalReadback(
    requested: T,
    applyToRunningEngine: ((T) -> T)?,
    savePreference: () -> Boolean
): Boolean {
    if (applyToRunningEngine != null && applyToRunningEngine(requested) != requested) return false
    return savePreference()
}

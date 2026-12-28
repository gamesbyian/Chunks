package io.github.gamesbyian.chunks.media

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Where one transfer's artwork work stands. A transfer that merely has no artwork is never listed. */
enum class MediaActivityStep(val active: Boolean = false) {
    /** Due, and waiting for its turn. */
    QUEUED(true),
    IDENTIFYING(true),
    RETRIEVING(true),
    FOUND,
    /** Answered: nothing matched, or the match has no artwork. */
    UNAVAILABLE,
    FAILED,
    /** Not possible now (offline, mobile data, power saver, provider limits, or revoked); tried again later. */
    DEFERRED
}

/**
 * What the controller's own lookups and downloads are doing, reported by the code that does them. One wave
 * collects the transfers worked on since everything was last settled, so counts are real. It starts no work.
 */
internal class MediaActivityLog {
    private val held = HashMap<MediaTransferKey, Int>()
    private val flow = MutableStateFlow<Map<MediaTransferKey, MediaActivityStep>>(emptyMap())
    val steps: StateFlow<Map<MediaTransferKey, MediaActivityStep>> get() = flow

    /** One lookup or download for [key]; close it with its outcome. Nested pieces settle with the last one. */
    fun begin(key: MediaTransferKey, step: MediaActivityStep): Piece {
        synchronized(held) {
            val newWave = held.isEmpty()
            held[key] = (held[key] ?: 0) + 1
            flow.update { (if (newWave) emptyMap() else it) + (key to step) }
        }
        return Piece(key)
    }

    inner class Piece internal constructor(private val key: MediaTransferKey) {
        private var open = true
        /** What this piece turned out to be; a piece that ends without one could not be done now. */
        var outcome: MediaActivityStep = MediaActivityStep.DEFERRED

        fun step(next: MediaActivityStep) = synchronized(held) { if (open) flow.update { it + (key to next) } }

        fun end() = synchronized(held) {
            if (!open) return@synchronized
            open = false
            val left = (held[key] ?: 1) - 1
            if (left > 0) held[key] = left
            else { held.remove(key); flow.update { it + (key to outcome) } }
        }
    }

    fun forget() = synchronized(held) { if (held.isEmpty()) flow.value = emptyMap() }
}

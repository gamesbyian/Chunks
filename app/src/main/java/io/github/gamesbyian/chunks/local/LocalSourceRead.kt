package io.github.gamesbyian.chunks.local

import kotlinx.coroutines.currentCoroutineContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.begin
import kotlinx.coroutines.Job

/**
 * The one cancellable read of a source (picked file, Android hand-off, HTTPS link or snapshot definition).
 * A newer read replaces the older one. Cancelling reads nothing back and consumes no queued URI.
 */
internal class LocalSourceRead {
    var job by mutableStateOf<Job?>(null)
        private set

    fun cancel() {
        val obsolete = job
        job = null
        obsolete?.cancel()
    }

    /** Takes over with the calling coroutine, cancelling any other. */
    suspend fun begin(): Job {
        val current = requireNotNull(currentCoroutineContext()[Job])
        job?.takeUnless { it === current }?.cancel()
        job = current
        return current
    }

    fun current(read: Job): Boolean = job === read

    fun finished(read: Job) { if (job === read) job = null }
}

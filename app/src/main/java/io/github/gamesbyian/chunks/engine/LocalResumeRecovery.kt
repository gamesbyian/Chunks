package io.github.gamesbyian.chunks.engine

/**
 * Transfer records on this device are not being saved, or a save has not been confirmed since.
 * [lastConfirmedAt] is the last save known to be durable in this engine session, if there was one.
 */
internal data class LocalSavingProblem(
    val since: Long,
    val lastConfirmedAt: Long?,
    /** When Chunks next tries by itself; null while it waits for the reopened records to be saved afresh. */
    val retryAt: Long?
)

/**
 * When to reopen an interrupted resume store, and when saving may be called healthy again. Reopening alone is not
 * enough: each live transfer that can be saved has to answer with a new checkpoint first, because the ones refused
 * meanwhile are gone and libtorrent no longer counts them as unsaved. Every wait is longer than the last until that
 * happens, so storage that keeps failing is not read from end to end over and over.
 *
 * It decides only timing and what is owed. The engine serializes the work itself with its own locks.
 */
internal class LocalResumeRecovery(private val now: () -> Long = System::currentTimeMillis) {
    private var since: Long? = null
    private var lastConfirmedAt: Long? = null
    private var attempts = 0
    private var retryAt: Long? = null
    private val owed = LinkedHashSet<String>()

    @get:Synchronized val problem: LocalSavingProblem?
        get() = since?.let { LocalSavingProblem(it, lastConfirmedAt, retryAt) }

    /** A save stopped confirming. Returns how long to wait before the next attempt. */
    @Synchronized fun interrupted(): Long {
        val time = now()
        if (since == null) since = time
        owed.clear()
        return postpone(time)
    }

    /** An attempt could not account for every record. */
    @Synchronized fun failed(): Long = postpone(now())

    private fun postpone(time: Long): Long {
        val wait = (FIRST_WAIT_MS shl attempts.coerceAtMost(MAX_DOUBLINGS)).coerceAtMost(LONGEST_WAIT_MS)
        attempts++
        retryAt = time + wait
        return wait
    }

    @Synchronized fun due(): Boolean = retryAt?.let { it <= now() } == true

    /** The records are readable and accounted for. [checkpoints] are the live transfers that must be saved again. */
    @Synchronized fun reopened(checkpoints: Collection<String>) {
        if (since == null) return
        retryAt = null
        owed.clear()
        owed += checkpoints
        settle()
    }

    @Synchronized fun confirmed() { lastConfirmedAt = now() }

    /** [key]'s checkpoint was answered while the store worked, whether or not there was something to save. */
    @Synchronized fun answered(key: String) {
        if (retryAt == null && owed.remove(key)) settle()
    }

    /** Transfers still owed a checkpoint; those no longer in [live] owe nothing. */
    @Synchronized fun owed(live: Set<String>): List<String> {
        if (retryAt == null && owed.retainAll(live)) settle()
        return owed.toList()
    }

    private fun settle() {
        if (owed.isNotEmpty()) return
        since = null
        attempts = 0
    }

    @Synchronized fun clear() {
        since = null
        lastConfirmedAt = null
        attempts = 0
        retryAt = null
        owed.clear()
    }

    companion object {
        const val FIRST_WAIT_MS = 2_000L
        const val LONGEST_WAIT_MS = 5 * 60_000L
        private const val MAX_DOUBLINGS = 8
    }
}

package io.github.gamesbyian.chunks.engine

/**
 * Transfer records on this device are not being saved, or a save has not been confirmed since.
 * [lastConfirmedAt] is the last save known to be durable in this engine session, if there was one.
 */
internal data class LocalSavingProblem(
    val lastConfirmedAt: Long?,
    /** Storage is still refusing, and Chunks tries again by itself. False once the records are only being saved afresh. */
    val retrying: Boolean,
    /** Transfers whose file layout has an unconfirmed save. Only the next engine start can tell which layout was saved. */
    val needRestart: Int = 0,
    val canCheckLayout: Boolean = false
)

/**
 * When to reopen an interrupted resume store, and when saving may be called healthy again. Reopening alone is not
 * enough: each live transfer that can be saved has to answer with a new checkpoint first, because the ones refused
 * meanwhile are gone and libtorrent no longer counts them as unsaved. Every wait is longer than the last until that
 * happens, so storage that keeps failing is not read from end to end over and over.
 *
 * It decides only timing and what is owed. The engine serializes the work itself with its own locks.
 */
internal class LocalResumeRecovery(
    private val now: () -> Long = System::currentTimeMillis,
    /** Waits are measured here, so setting the device's clock back cannot stretch one. */
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private var interrupted = false
    private var lastConfirmedAt: Long? = null
    private var attempts = 0
    private var retryAt: Long? = null
    private val owed = LinkedHashSet<String>()

    @get:Synchronized val problem: LocalSavingProblem?
        get() = if (interrupted) LocalSavingProblem(lastConfirmedAt, retrying = retryAt != null) else null

    /** A save stopped confirming. Returns how long to wait before the next attempt. */
    @Synchronized fun interrupted(): Long {
        interrupted = true
        owed.clear()
        return postpone()
    }

    /** An attempt could not account for every record. */
    @Synchronized fun failed(): Long = postpone()

    private fun postpone(): Long {
        val wait = (FIRST_WAIT_MS shl attempts.coerceAtMost(MAX_DOUBLINGS)).coerceAtMost(LONGEST_WAIT_MS)
        attempts++
        retryAt = elapsed() + wait
        return wait
    }

    @Synchronized fun due(): Boolean = retryAt?.let { it <= elapsed() } == true

    /** The records are readable and accounted for. [checkpoints] are the live transfers that must be saved again. */
    @Synchronized fun reopened(checkpoints: Collection<String>) {
        if (!interrupted) return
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
        interrupted = false
        attempts = 0
    }

    @Synchronized fun clear() {
        interrupted = false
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

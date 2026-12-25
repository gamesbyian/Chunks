package io.github.gamesbyian.chunks

/**
 * F02.08: one wording for something that failed and is tried again on its own. [nextAt] is the earliest time, because
 * Android and the device conditions may hold it longer. Causes are the fixed messages of their owner, never a server's text.
 */
internal object RetryStatus {
    fun line(failures: Int, cause: String?, nextAt: Long?, now: Long = System.currentTimeMillis(), limit: Int? = null,
             time: (Long) -> String = ::outcomeTime): String? {
        if (failures <= 0) return null
        val count = if (failures == 1) "Failed once" else "Failed $failures times in a row"
        val stops = limit?.let { ", and stops after $it" }.orEmpty()
        val next = nextAt?.let { if (it > now) " Next try no earlier than ${time(it)}." else " It is due to be tried again." }.orEmpty()
        return count + stops + "." + cause?.let { " ${it.trim().trimEnd('.')}." }.orEmpty() + next
    }
}

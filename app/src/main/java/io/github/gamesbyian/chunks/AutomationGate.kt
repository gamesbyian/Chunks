package io.github.gamesbyian.chunks

import java.util.concurrent.ConcurrentHashMap

/** One active automation pass for each exact saved profile across foreground and background. */
internal object AutomationGate {
    private val owners = ConcurrentHashMap<String, Lease>()

    /** Busy profiles defer to a later pass. Idle profiles retain no gate state. */
    fun tryAcquire(profileId: String): AutoCloseable? {
        val lease = Lease(profileId)
        return if (owners.putIfAbsent(profileId, lease) == null) lease else null
    }

    private class Lease(private val profileId: String) : AutoCloseable {
        override fun close() {
            owners.remove(profileId, this)
        }
    }
}

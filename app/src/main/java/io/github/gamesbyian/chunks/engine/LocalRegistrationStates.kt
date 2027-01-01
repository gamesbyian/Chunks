package io.github.gamesbyian.chunks.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * Everything the engine remembers in memory about one registered transfer, with how long each part lasts. Each part is
 * still read and written by name; only its ending is decided here, once, where the part is declared. Before this, every
 * path that retires a handle, removes a transfer or closes the session listed the parts itself and the lists differed.
 *
 * Thread-safe per entry, as the maps alone are. Changes that must agree are still made under the engine's monitor.
 */
internal class LocalRegistrationStates {
    enum class Ends {
        /** Describes one native handle: gone when the same transfer gets a new one. */
        WITH_HANDLE,
        /** Belongs to the listed transfer: kept through a new handle, gone when the transfer is removed. */
        WITH_JOB,
        /** A fence that only closing the session may lift. */
        WITH_SESSION
    }

    private class Part(val ends: Ends, val fence: Boolean, val states: ConcurrentHashMap<String, *>)
    private val parts = ArrayList<Part>()

    /** [fence] parts protect files or ids, so a closing session keeps them until native work has stopped. */
    fun <V : Any> map(ends: Ends, fence: Boolean = ends == Ends.WITH_SESSION): ConcurrentHashMap<String, V> =
        ConcurrentHashMap<String, V>().also { parts += Part(ends, fence, it) }

    fun set(ends: Ends, fence: Boolean = ends == Ends.WITH_SESSION): MutableSet<String> = map<Boolean>(ends, fence).keySet(true)

    /** The transfer stays listed but [key]'s current native handle is being replaced. */
    fun retireHandle(key: String) = retire(key) { it == Ends.WITH_HANDLE }

    /** The transfer itself is removed. */
    fun retireJob(key: String) = retire(key) { it != Ends.WITH_SESSION }

    private fun retire(key: String, over: (Ends) -> Boolean) { for (part in parts) if (over(part.ends)) part.states.remove(key) }

    /** The session is closing and its alerts must find no pending consent. Fences stay up. */
    fun closing() { for (part in parts) if (!part.fence) part.states.clear() }

    /** Native work has stopped. */
    fun closed() { for (part in parts) part.states.clear() }
}

/**
 * Why a transfer may not start. A refused path reservation of a restored transfer is the one reason a later reservation
 * clears by itself, so that is part of the reason and cannot outlive it or be taken for another.
 */
internal class LocalStartProblems(states: LocalRegistrationStates) {
    private class Problem(val text: String, val restoredPath: Boolean)
    private val problems = states.map<Problem>(LocalRegistrationStates.Ends.WITH_HANDLE)

    operator fun get(key: String): String? = problems[key]?.text
    operator fun set(key: String, text: String) { problems[key] = Problem(text, restoredPath = false) }
    fun containsKey(key: String) = problems.containsKey(key)
    fun remove(key: String) { problems.remove(key) }
    /** Removes only this exact reason. */
    fun remove(key: String, text: String) { problems.computeIfPresent(key) { _, held -> held.takeIf { it.text != text } } }

    fun refuseRestoredPath(key: String, text: String) { problems[key] = Problem(text, restoredPath = true) }
    /** The paths are reserved after all. Any other reason stays. */
    fun restoredPathReserved(key: String) { problems.computeIfPresent(key) { _, held -> held.takeUnless { it.restoredPath } } }
}

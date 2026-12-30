package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableIntStateOf

/** Replace and retire the previous exact sign-in in one step. Close any retired transport after leaving the lock. */
internal class ReadRouteSignIns<S : Any>(private val retire: (S) -> Unit) {
    private val sessions = HashMap<String, S>()
    private val changes = mutableIntStateOf(0)

    operator fun get(route: String): S? = synchronized(sessions) { sessions[route] }

    fun contains(route: String): Boolean {
        changes.intValue
        return get(route) != null
    }

    fun routes(): List<String> {
        changes.intValue
        return synchronized(sessions) { sessions.keys.sorted() }
    }

    fun replace(route: String, next: S?): S? = synchronized(sessions) {
        val previous = if (next == null) sessions.remove(route) else sessions.put(route, next)
        if (previous != null) retire(previous)
        if (previous != null || next != null) changes.intValue++
        previous
    }
}

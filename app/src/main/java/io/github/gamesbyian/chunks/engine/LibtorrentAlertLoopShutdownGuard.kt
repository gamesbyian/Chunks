package io.github.gamesbyian.chunks.engine

import java.util.concurrent.atomic.AtomicInteger
import org.libtorrent4j.SessionManager

/**
 * Dependency-assurance mitigation for a confirmed libtorrent4j 2.1.0-39 shutdown race
 * (upstream aldenml/libtorrent4j#303; Chunks #2662).
 *
 * `SessionManager.stop()` clears its `session` field from the caller's thread, then joins the
 * alert thread. That thread (`SessionManager-alertsLoop`) checks `session != null` and re-reads
 * the field for `wait_for_alert_ms`, `pop_alerts`, `postSessionStats` and `postTorrentUpdates`.
 * If the field is cleared between a check and its re-read, the thread throws an uncaught
 * [NullPointerException], which on Android terminates the whole process during engine shutdown.
 * The shipped bytecode has no handler for it.
 *
 * The thread's own exit condition is `session == null`, and `stop()` joins it before deleting the
 * native session, so letting this one exception end the thread is equivalent to its normal exit.
 * The guard therefore absorbs only a [NullPointerException] thrown on that exact thread, from one
 * of those exact frames, while Chunks has begun stopping this engine. Anything else is passed to
 * the thread's previous handler unchanged. No native code, fork or patched class is involved.
 *
 * Removal condition: an upstream release that reads the field once per iteration (or otherwise
 * fixes #303), after which [install] must stop finding the pinned field layout.
 */
internal class LibtorrentAlertLoopShutdownGuard(private val stopping: () -> Boolean) {
    /** Diagnostic: shutdown races absorbed in this process. */
    val absorbed = AtomicInteger()

    enum class Installation { INSTALLED, FIELD_ABSENT, THREAD_ABSENT }

    /** Attach to [manager]'s running alert thread. Call after `start()` returns. */
    fun install(manager: SessionManager): Installation {
        val field = try {
            SessionManager::class.java.getDeclaredField(ALERT_THREAD_FIELD).apply { isAccessible = true }
        } catch (_: ReflectiveOperationException) {
            return Installation.FIELD_ABSENT
        } catch (_: SecurityException) {
            return Installation.FIELD_ABSENT
        }
        if (field.type != Thread::class.java) return Installation.FIELD_ABSENT
        val thread = field.get(manager) as? Thread ?: return Installation.THREAD_ABSENT
        if (thread.name != ALERT_THREAD_NAME) return Installation.THREAD_ABSENT
        val previous = thread.uncaughtExceptionHandler
        thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { failed, error ->
            if (failed === thread && stopping() && isShutdownRace(error)) absorbed.incrementAndGet()
            else previous?.uncaughtException(failed, error) ?: failed.threadGroup?.uncaughtException(failed, error)
        }
        return Installation.INSTALLED
    }

    companion object {
        const val ALERT_THREAD_FIELD = "alertsLoop"
        const val ALERT_THREAD_NAME = "SessionManager-alertsLoop"
        private const val LOOP_CLASS = "org.libtorrent4j.SessionManager$5"
        private const val MANAGER_CLASS = "org.libtorrent4j.SessionManager"
        private val MANAGER_RACE_METHODS = setOf("postSessionStats", "postTorrentUpdates")

        /**
         * Exactly the race: a [NullPointerException] whose first frame is the alert loop itself, or
         * one of SessionManager's two stats methods called directly by it. A frame anywhere else
         * (a listener, the native binding, Chunks code) is a different failure and is never absorbed.
         */
        fun isShutdownRace(error: Throwable): Boolean {
            if (error !is NullPointerException || error.cause != null) return false
            val frames = error.stackTrace
            val top = frames.getOrNull(0) ?: return false
            if (top.className == LOOP_CLASS && top.methodName == "run") return true
            val caller = frames.getOrNull(1) ?: return false
            return top.className == MANAGER_CLASS && top.methodName in MANAGER_RACE_METHODS &&
                caller.className == LOOP_CLASS && caller.methodName == "run"
        }
    }
}

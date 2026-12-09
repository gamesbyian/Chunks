package io.github.gamesbyian.chunks.engine

import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.libtorrent4j.SessionManager

/**
 * Dependency assurance #2662: the libtorrent4j 2.1.0-39 alert-loop shutdown race is absorbed only
 * as that exact race, while stopping, on the real native session's own alert thread; every other
 * failure reaches the thread's previous handler unchanged.
 */
class LibtorrentAlertLoopShutdownGuardTest {
    @Before fun native() = DesktopLibtorrent.ensureLoaded()

    private fun npeAt(vararg frames: Pair<String, String>) = NullPointerException().apply {
        stackTrace = frames.map { (cls, method) -> StackTraceElement(cls, method, null, -1) }.toTypedArray()
    }

    private val loop = "org.libtorrent4j.SessionManager$5" to "run"

    @Test fun onlyTheExactRaceFramesAreRecognized() {
        assertTrue(LibtorrentAlertLoopShutdownGuard.isShutdownRace(npeAt(loop)))
        assertTrue(LibtorrentAlertLoopShutdownGuard.isShutdownRace(
            npeAt("org.libtorrent4j.SessionManager" to "postSessionStats", loop)))
        assertTrue(LibtorrentAlertLoopShutdownGuard.isShutdownRace(
            npeAt("org.libtorrent4j.SessionManager" to "postTorrentUpdates", loop)))
        // A listener, Chunks code or the native binding failing on that thread is a different defect.
        assertFalse(LibtorrentAlertLoopShutdownGuard.isShutdownRace(
            npeAt("io.github.gamesbyian.chunks.engine.LocalTorrentEngine$1" to "alert", loop)))
        assertFalse(LibtorrentAlertLoopShutdownGuard.isShutdownRace(
            npeAt("org.libtorrent4j.swig.libtorrent_jni" to "session_pop_alerts", loop)))
        // The stats methods called from anywhere else are not the loop race.
        assertFalse(LibtorrentAlertLoopShutdownGuard.isShutdownRace(
            npeAt("org.libtorrent4j.SessionManager" to "postSessionStats", "x.Y" to "z")))
        assertFalse(LibtorrentAlertLoopShutdownGuard.isShutdownRace(
            IllegalStateException().apply { stackTrace = arrayOf(StackTraceElement(loop.first, "run", null, -1)) }))
        assertFalse(LibtorrentAlertLoopShutdownGuard.isShutdownRace(
            NullPointerException().apply { initCause(RuntimeException()); stackTrace = npeAt(loop).stackTrace }))
        assertFalse(LibtorrentAlertLoopShutdownGuard.isShutdownRace(NullPointerException().apply { stackTrace = emptyArray() }))
    }

    @Test fun attachesToThePinnedAlertThreadAndDelegatesEverythingElse() {
        var stopping = false
        val guard = LibtorrentAlertLoopShutdownGuard { stopping }
        val manager = SessionManager(false)
        manager.start()
        try {
            val thread = SessionManager::class.java.getDeclaredField(LibtorrentAlertLoopShutdownGuard.ALERT_THREAD_FIELD)
                .apply { isAccessible = true }.get(manager) as Thread
            assertEquals(LibtorrentAlertLoopShutdownGuard.ALERT_THREAD_NAME, thread.name)
            val delegated = Collections.synchronizedList(mutableListOf<Throwable>())
            thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> delegated += error }
            assertEquals(LibtorrentAlertLoopShutdownGuard.Installation.INSTALLED, guard.install(manager))
            val handler = thread.uncaughtExceptionHandler
            val race = npeAt(loop)
            // Not stopping: even the exact race is a real crash and is delegated.
            handler.uncaughtException(thread, race)
            assertSame(race, delegated.single())
            stopping = true
            val other = IllegalStateException("listener failure")
            handler.uncaughtException(thread, other)
            assertSame(other, delegated.last())
            handler.uncaughtException(thread, race)
            assertEquals(2, delegated.size)
            assertEquals(1, guard.absorbed.get())
            // Another thread's exception is never absorbed, even with the race frames.
            handler.uncaughtException(Thread(), race)
            assertEquals(3, delegated.size)
        } finally {
            manager.stop()
        }
    }

    @Test fun theEngineAttachesTheGuardAndRepeatedStartCloseLeaksNoUncaughtException() {
        val escaped = Collections.synchronizedList(mutableListOf<Throwable>())
        val previousDefault = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> escaped += error }
        try {
            repeat(12) {
                LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                    engine.start()
                    assertEquals(LibtorrentAlertLoopShutdownGuard.Installation.INSTALLED,
                        engine.alertLoopGuardInstallation)
                }
            }
            assertTrue("$escaped", escaped.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousDefault)
        }
    }
}

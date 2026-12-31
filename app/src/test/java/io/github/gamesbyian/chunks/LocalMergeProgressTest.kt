package io.github.gamesbyian.chunks

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMergeProgressTest {
    @Test fun continuingAllowsTheNextPiece() {
        withPausedBoundary { progress, result ->
            progress.togglePause()
            assertFalse(result.get(5, TimeUnit.SECONDS))
        }
    }

    @Test fun cancellingRefusesTheNextPiece() {
        withPausedBoundary { progress, result ->
            progress.requestCancel()
            assertTrue(result.get(5, TimeUnit.SECONDS))
            assertTrue(progress.cancelled())
        }
    }

    @Test fun aPauseExpiresUnlessTheFolderSwitchAlreadyStarted() {
        val progress = LocalMergeProgress(pauseNanos = TimeUnit.MILLISECONDS.toNanos(20))
        progress.togglePause()
        assertTrue(progress.cancelled())
        progress.beginSwitch()
        assertFalse(progress.cancelled())
    }

    private fun withPausedBoundary(use: (LocalMergeProgress, FutureTask<Boolean>) -> Unit) {
        val progress = LocalMergeProgress()
        progress.togglePause()
        val result = FutureTask<Boolean> { progress.cancelled() }
        val worker = Thread(result).apply { isDaemon = true }
        worker.start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (worker.state != Thread.State.TIMED_WAITING && !result.isDone && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
            }
            assertTrue("the worker must reach the paused boundary", worker.state == Thread.State.TIMED_WAITING)
            use(progress, result)
        } finally {
            if (!result.isDone) result.cancel(true)
            worker.join(5_000)
        }
    }
}

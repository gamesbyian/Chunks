package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Progress and the pause gate for one reconstruction or active native piece import. */
internal class LocalMergeProgress(
    val importCount: Int? = null,
    private val pauseNanos: Long = TimeUnit.SECONDS.toNanos(30),
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    var dispatched by mutableStateOf(0)
    var read by mutableStateOf(0L)
    var switching by mutableStateOf(false)
        private set
    var pause by mutableStateOf(false)
        private set
    var cancel by mutableStateOf(false)
        private set

    fun togglePause() = lock.withLock {
        pause = !pause
        changed.signalAll()
    }

    fun requestCancel() = lock.withLock {
        cancel = true
        changed.signalAll()
    }

    fun beginSwitch() = lock.withLock {
        switching = true
        changed.signalAll()
    }

    /** Wait only at an existing copy or pre-dispatch boundary. A submitted piece still settles. */
    fun cancelled(): Boolean = lock.withLock {
        var remaining = pauseNanos
        while (pause && !cancel && !switching && remaining > 0) {
            remaining = changed.awaitNanos(remaining)
        }
        cancel || pause && !switching
    }
}

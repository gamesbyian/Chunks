package io.github.gamesbyian.chunks

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Owns the current Android run and serializes publication and finish on the main thread. */
internal class ScheduledJobRun(
    private val service: JobService,
    private val onRetired: () -> Unit = {}
) {
    private class Run(val params: JobParameters) {
        lateinit var job: Job
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var current: Run? = null

    fun start(params: JobParameters, work: suspend (active: () -> Boolean, publish: (() -> Unit) -> Unit) -> Unit): Boolean {
        val previous = current
        val run = Run(params)
        fun active() = current === run
        run.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (active()) work(::active) { apply ->
                    main.post { if (active()) apply() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A provider failure may end this run.
            } finally {
                main.post {
                    if (active()) {
                        current = null
                        service.jobFinished(params, false)
                        onRetired()
                    }
                }
            }
        }
        current = run
        previous?.job?.cancel()
        run.job.start()
        return true
    }

    fun stop(params: JobParameters): Boolean {
        val run = current
        // The Android stop callback carries a separately parcelled JobParameters.
        if (run != null && run.params.jobId == params.jobId) {
            current = null
            run.job.cancel()
            onRetired()
        }
        return false
    }

    fun close() {
        val running = current != null
        current = null
        scope.cancel()
        if (running) onRetired()
    }
}

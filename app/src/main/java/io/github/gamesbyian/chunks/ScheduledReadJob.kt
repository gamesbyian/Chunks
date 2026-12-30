package io.github.gamesbyian.chunks

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext

/** Owns the current Android run and serializes publication and finish on the main thread. */
internal class ScheduledReadJob(private val service: JobService) {
    private class Run(val params: JobParameters)

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var current: Run? = null

    fun start(params: JobParameters, read: (active: () -> Boolean, publish: (() -> Unit) -> Unit) -> Unit): Boolean {
        val run = Run(params)
        current = run
        fun active() = current === run
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            try {
                if (active()) read(::active) { apply ->
                    main.post { if (active()) apply() }
                }
            } catch (_: Exception) {
                // An unavailable provider may fail the read without ending the app process.
            } finally {
                main.post {
                    if (active()) {
                        current = null
                        service.jobFinished(params, false)
                    }
                }
            }
        }
        return true
    }

    fun stop(params: JobParameters): Boolean {
        // The Android stop callback carries a separately parcelled JobParameters.
        if (current?.params?.jobId == params.jobId) current = null
        return false
    }

    fun close() {
        current = null
    }
}

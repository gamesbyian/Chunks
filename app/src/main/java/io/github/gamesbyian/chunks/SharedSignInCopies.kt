package io.github.gamesbyian.chunks

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The private copies of shared files that hold readable passwords. A receiving app reads one soon after it opens, so a
 * copy can be opened for an hour and is then deleted. Android may run the deletion later than that, which is why an old
 * copy is also refused when it is opened. What a receiving app already has cannot be called back.
 */
internal object SharedSignInCopies {
    const val LIFETIME_MS = 60 * 60_000L
    const val JOB_ID = 4115
    private const val CLOCK_STEP_MS = 5 * 60_000L

    private fun holdsSignIns(name: String) = "$SIGN_IN_SUFFIX-" in name

    /** A little newer than [now] is a copy made meanwhile. Much newer is a clock set back, which could keep it for long. */
    fun expired(file: File, now: Long = System.currentTimeMillis()): Boolean =
        holdsSignIns(file.name) && now - file.lastModified() !in -CLOCK_STEP_MS until LIFETIME_MS

    /** Deletes expired copies and plans the next deletion while any copy is left. Blocking. */
    fun retire(context: Context, now: Long = System.currentTimeMillis()) {
        val copies = OwnedDiagnosticExportProvider.folder(context).listFiles { file -> holdsSignIns(file.name) }.orEmpty()
        val left = copies.filterNot { expired(it, now) && it.delete() }
        if (left.isNotEmpty()) schedule(context, left.minOf { (it.lastModified() + LIFETIME_MS - now).coerceIn(0, LIFETIME_MS) })
    }

    /** Call once the copy exists, and before anything can read it. */
    fun prepared(context: Context, name: String) { if (holdsSignIns(name)) schedule(context, LIFETIME_MS) }

    private fun schedule(context: Context, inMs: Long) {
        try {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            // A newer copy never postpones an older one's deletion.
            if (scheduler.getPendingJob(JOB_ID) != null && inMs == LIFETIME_MS) return
            scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, SharedSignInCopiesJobService::class.java))
                .setMinimumLatency(inMs).setOverrideDeadline(inMs + 10 * 60_000L).setPersisted(true).build())
        } catch (_: RuntimeException) { /* The next start or export deletes it, and it cannot be opened before then. */ }
    }
}

class SharedSignInCopiesJobService : JobService() {
    private val job = ScheduledJobRun(this)
    override fun onStartJob(params: JobParameters): Boolean = job.start(params) { _, _ ->
        withContext(Dispatchers.IO) { SharedSignInCopies.retire(applicationContext) }
    }
    override fun onStopJob(params: JobParameters): Boolean = job.stop(params)
    override fun onDestroy() {
        job.close()
        super.onDestroy()
    }
}

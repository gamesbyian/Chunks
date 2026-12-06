package io.github.gamesbyian.chunks

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.gamesbyian.chunks.model.TransferCollectionStore
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore

internal object LocalWatchedFolderBackground {
    const val JOB_ID = 4112
    private const val INTERVAL_MILLIS = 60 * 60_000L

    fun allowed(context: Context): Boolean =
        TransferPrivacyPolicyStore(context).mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER

    fun sync(context: Context, folder: LocalWatchedFolder): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        val selected = folder.selected()
        if (selected == null || !folder.backgroundStatus(selected).enabled) {
            scheduler.cancel(JOB_ID)
            return true
        }
        if (scheduler.getPendingJob(JOB_ID) != null) return true
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, LocalWatchedFolderJobService::class.java))
            .setPeriodic(INTERVAL_MILLIS)
            .setPersisted(true)
            .build()
        return scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
    }
}

/** A locally authorized folder is checked only when Android runs this job. */
class LocalWatchedFolderJobService : JobService() {
    @Volatile private var current: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        current = params
        val main = Handler(Looper.getMainLooper())
        Thread({
            try {
                val privacyRevision = TransferPrivacyPolicyStore.revision
                LocalWatchedFolder(applicationContext).checkInBackground {
                    current === params && LocalWatchedFolderBackground.allowed(applicationContext) &&
                        TransferPrivacyPolicyStore.revision == privacyRevision
                }
            } catch (_: RuntimeException) {
                // A failed local read must leave the app process and its saved consent intact.
            } finally {
                main.post {
                    if (current === params) {
                        current = null
                        jobFinished(params, false)
                    }
                }
            }
        }, "chunks-local-folder-check").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        current = null
        return false
    }
}

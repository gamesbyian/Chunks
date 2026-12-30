package io.github.gamesbyian.chunks

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore

internal object LocalWatchedFolderBackground {
    const val JOB_ID = 4112
    private const val INTERVAL_MILLIS = 60 * 60_000L

    fun allowed(context: Context): Boolean =
        TransferPrivacyPolicyStore(context).mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER

    fun cancel(context: Context) {
        WatchedFolderNotice.clear(context)
        try { context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
        catch (_: RuntimeException) { /* Saved and in-process consent still gate the job. */ }
    }

    fun sync(context: Context, folder: LocalWatchedFolder, scheduleIfMissing: Boolean = false): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        return folder.withBackgroundSelection { selected ->
            if (selected == null || !AndroidTreeReadGrants.hasRead(context, selected)) {
                scheduler.cancel(JOB_ID)
                return@withBackgroundSelection selected == null
            }
            if (scheduler.getPendingJob(JOB_ID) != null) return@withBackgroundSelection true
            if (!scheduleIfMissing) return@withBackgroundSelection false
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, LocalWatchedFolderJobService::class.java))
                .setPeriodic(INTERVAL_MILLIS)
                .setPersisted(true)
                .build()
            scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        }
    }
}

/** A locally authorized folder is checked only when Android runs this job. */
class LocalWatchedFolderJobService : JobService() {
    private val job = ScheduledReadJob(this)

    override fun onStartJob(params: JobParameters): Boolean = job.start(params) { active, _ ->
        val privacyRevision = TransferPrivacyPolicyStore.revision
        LocalWatchedFolder(applicationContext).checkInBackground {
            active() && LocalWatchedFolderBackground.allowed(applicationContext) &&
                TransferPrivacyPolicyStore.revision == privacyRevision
        }
    }

    override fun onStopJob(params: JobParameters): Boolean = job.stop(params)

    override fun onDestroy() {
        job.close()
        super.onDestroy()
    }
}

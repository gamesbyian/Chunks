package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One BiglyBT job for the shared rename and folder workflows. For a job with several files BiglyBT reports the folder
 * that holds them, and paths inside it. Other clients report the folder above and paths that start with the job's own
 * folder, so this view does too. Its other jobs keep BiglyBT's layout, which names the same absolute paths.
 */
internal class BiglyBtFolderView(
    private val client: BiglyBtLifecycleClient,
    private val reports: BiglyBtRpc.Reports,
    private val target: BiglyBtRpc.Job
) : TorrentClient by client {
    private val hash = requireNotNull(target.catalogIdentity?.v1)

    /** The folder of the whole job, or null for a job of one file: BiglyBT does not say whether that one has a folder. */
    private fun own(job: BiglyBtRpc.Job, files: List<ClientFile>): String? =
        job.reportedDirectory?.trimEnd('/')?.takeIf { files.size > 1 && it.lastIndexOf('/') > 0 }?.substringAfterLast('/')

    fun laidOut(files: List<ClientFile>): List<ClientFile> = laidOut(target, files)

    private fun laidOut(job: BiglyBtRpc.Job, files: List<ClientFile>): List<ClientFile> {
        val folder = own(job, files) ?: return files
        return files.map { it.copy(path = "$folder/${it.path}") }
    }

    private fun row(job: BiglyBtRpc.Job, directory: String?) = ClientTorrent(job.catalogIdentity?.v1 ?: job.reportedHash,
        job.name, job.lifecycleState, job.totalBytes, null, null, null, directory)

    private suspend fun row(now: BiglyBtRpc.Reports, job: BiglyBtRpc.Job): ClientTorrent {
        val folder = job.reportedDirectory
        return row(job, if (own(job, now.reportedFiles(job)) == null) folder else folder?.trimEnd('/')?.substringBeforeLast('/'))
    }

    private fun mine(hash: String) { if (hash != this.hash) throw ClientRefusedException(tr("common.unavailable_for_this_biglybt_registration",
        "Unavailable for this BiglyBT registration")) }

    override suspend fun torrent(hash: String): ClientTorrent? {
        mine(hash)
        return reports.current(target)?.let { (now, job) -> row(now, job) }
    }

    override suspend fun torrents(): List<ClientTorrent> {
        val (now, job) = requireNotNull(reports.current(target))
        return now.snapshot.jobs.map { if (it === job) row(now, it) else row(it, it.reportedDirectory) }
    }

    override suspend fun files(hash: String): List<ClientFile> {
        val (now, job) = requireNotNull(reports.current(target))
        if (hash == this.hash) return laidOut(job, now.reportedFiles(job))
        return now.paths(now.snapshot.jobs.single { it.catalogIdentity?.v1 == hash })
    }

    override val renamesFiles get() = true
    override val renamesInnerFolders get() = false
    override suspend fun renameProblem(): String? =
        if (target.bothRateLimitsOff) null else tr("rpc.bigly_bt_folder_view.biglybt_would_clear_this_transfers_own_speed",
            "BiglyBT would clear this transfer's own speed limits. Turn them off first")

    /** The plugin cannot list a folder. Both rename requests below leave a file that already has the new name alone. */
    override suspend fun showsOnlyFirst(existing: String, absent: String): Boolean {
        val (now, job) = requireNotNull(reports.current(target))
        val root = job.reportedDirectory?.trimEnd('/') ?: return false
        val existingPrefix = "$existing/"
        val absentPrefix = "$absent/"
        var found = false
        for (file in now.reportedFiles(job)) {
            val path = "$root/${file.path}"
            if (path == absent || path.startsWith(absentPrefix)) return false
            if (path == existing || path.startsWith(existingPrefix)) found = true
        }
        return found
    }

    override suspend fun rename(hash: String, change: ClientRename) {
        mine(hash)
        if (change.index != null) {
            reports.renameFile(target, change.index, change.name)
            if (files(hash).singleOrNull { it.index == change.index }?.path == change.from) kept()
            return
        }
        val folder = own(target, client.reportedFiles(hash))
        if (folder == null || folder != change.from) throw ClientRefusedException(tr("rpc.bigly_bt_folder_view.biglybt_can_rename_only_the_folder_of",
            "BiglyBT can rename only the folder of the whole transfer"))
        val lost = try { reports.renameFolder(target, change.name); return }
            catch (cancel: CancellationException) { throw cancel }
            catch (refused: ClientRefusedException) { throw refused }
            catch (failed: Exception) { failed }
        val (now, job) = reports.current(target) ?: throw lost
        if (job.reportedDirectory != target.reportedDirectory) return
        // BiglyBT changes the title before it tries the folder. Asking for the old name again puts the title back.
        if (job.name != target.name && target.name == folder) try { now.renameFolder(job, folder) }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { }
        kept()
    }

    private fun kept(): Nothing =
        throw ClientRefusedException(tr("rpc.bigly_bt_folder_view.biglybt_kept_the_old_name_something_may",
            "BiglyBT kept the old name. Something may already have the new one"))

    override suspend fun moveFilesProblem(hash: String): String? = if (own(target, client.reportedFiles(hash)) != null) null
        else SINGLE_FILE_MOVE_REFUSAL

    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) {
        mine(hash)
        if (!moveData && !target.notRunning) throw ClientRefusedException(tr("rpc.bigly_bt_folder_view.stop_the_transfer_before_you_choose_its",
            "Stop the transfer before you choose its folder"))
        val folder = own(target, client.reportedFiles(hash))
        if (moveData && folder == null) throw ClientRefusedException(SINGLE_FILE_MOVE_REFUSAL)
        reports.setFolder(target, if (folder == null) directory else directory.trimEnd('/') + "/" + folder, moveData)
    }
    private companion object {
        val SINGLE_FILE_MOVE_REFUSAL: String get() =
            tr("rpc.bigly_bt_folder_view.for_a_transfer_of_one_file_biglybt",
                "For a transfer of one file, BiglyBT can lose the file when the new folder already has one with that name, so Chunks " +
                "does not ask it to move one.")
    }
}

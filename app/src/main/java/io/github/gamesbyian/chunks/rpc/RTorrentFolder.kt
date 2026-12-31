package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F03: where one rTorrent registration looks for its files. The person moved them on the server, by any means; Chunks
 * moves nothing. The load time, name and size bind the answer to this exact registration.
 */
internal data class RTorrentFolder(
    /** rTorrent's own value: the torrent's folder, or for one file the folder that holds it. */
    val directory: String, val stopped: Boolean, val multiFile: Boolean, private val name: String, private val size: Long,
    private val loaded: Long
) {
    /**
     * What [directory] becomes when the files are kept in [chosen]. rTorrent adds the torrent's name for several files,
     * so choosing the torrent's own folder means the folder around it. Null for a path that cannot be used.
     */
    fun within(chosen: String): String? {
        val parent = parent(chosen) ?: return null
        return if (multiFile) parent.trimEnd('/') + "/" + name else parent
    }

    /** The value to send for [chosen]. */
    fun parent(chosen: String): String? {
        val folder = if (chosen.length > 1) chosen.trimEnd('/') else chosen
        if (!RuTorrentDeleteData.safeDirectory(folder) || !plain(name)) return null
        return if (multiFile && folder.endsWith("/$name")) folder.removeSuffix("/$name").takeIf(RuTorrentDeleteData::safeDirectory)
            else folder
    }

    /** The path on disk this registration owns under [directory]; two transfers must not share one. */
    fun owns(directory: String) = if (multiFile) directory else directory.trimEnd('/') + "/" + name

    override fun toString() = "rTorrent folder (redacted)"

    companion object {
        fun plain(name: String) = name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 }
    }
}

/** Points a stopped transfer at another folder, then asks rTorrent to check the pieces that are there. */
internal class RTorrentFolderEditor(private val remote: RTorrentRemote, private val job: RemoteTransfer) {
    private val family = object : ClientSettingFamily<RTorrentFolder, Unit, String> {
        override suspend fun read() = remote.transferFolder(job)
        override fun representable(reviewed: RTorrentFolder, field: Unit, target: String) = when {
            !reviewed.stopped -> tr("rpc.r_torrent_folder.stop_the_transfer_first", "Stop the transfer first.")
            reviewed.within(target) == null -> tr("common.this_folder_cannot_be_used", "This folder cannot be used.")
            else -> null
        }
        override suspend fun write(reviewed: RTorrentFolder, field: Unit, target: String) {
            remote.call("d.directory.set", listOf(job.hash, requireNotNull(reviewed.parent(target))))
        }
        override fun satisfies(observed: RTorrentFolder, field: Unit, target: String) = observed.directory == observed.within(target)
        override fun unchangedExcept(reviewed: RTorrentFolder, observed: RTorrentFolder, field: Unit) =
            reviewed.copy(directory = observed.directory) == observed
    }
    private val edit = ClientSettingEdit(family,
        record = ClientSettingRecord(TransferActionKind.LOCATION, job.hash) { remote.actionEnvironment })

    /** Null unless this is still the reviewed registration in its reviewed folder. */
    suspend fun read() = try { family.read()?.takeIf { it.directory == job.directory } }
        catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }

    /** One write. A path another transfer already owns is refused, because both would write to the same files. */
    suspend fun set(reviewed: RTorrentFolder, chosen: String, recovery: Boolean = false,
                    authorized: () -> Boolean = { true }): SettingEditOutcome<RTorrentFolder> =
        edit.apply(reviewed, Unit, chosen) {
            val path = reviewed.within(chosen)?.let(reviewed::owns)
            val taken = if (path == null) true else if (recovery) recoveryPathTaken(path) else
                remote.listTransfers("main").any { other ->
                    !other.hash.equals(job.hash, ignoreCase = true) &&
                        (other.directory == path || other.directory.trimEnd('/') + "/" + other.name == path)
                }
            when {
                !authorized() -> tr("rpc.r_torrent_folder.the_current_recovery_review_ended", "The current recovery review ended.")
                taken -> tr("rpc.r_torrent_folder.another_transfer_already_uses", "Another transfer already uses {path}.", path)
                else -> null
            }
        }

    private suspend fun recoveryPathTaken(path: String): Boolean {
        for (other in remote.listCompleteSessionTransfers()) {
            if (other.hash.equals(job.hash, ignoreCase = true)) continue
            if (!RuTorrentDeleteData.safeDirectory(other.directory, allowRoot = true)) return true
            val directory = other.directory.trimEnd('/')
            if (directory == path || directory.startsWith("$path/")) return true
            if (path.startsWith("$directory/")) {
                val effective = remote.transferFolder(other) ?: return true
                if (effective.directory != other.directory) return true
                val backing = effective.owns(directory)
                if (path == backing || path.startsWith("$backing/")) return true
            }
        }
        return false
    }

    /** After a confirmed [set]: rTorrent forgets its earlier check, so the pieces are read again before anything starts. */
    suspend fun check(moved: RTorrentFolder): Boolean = try {
        remote.requestHashRecheck(job.hash, job.name, moved.directory) !is RemoteHashRecheckOutcome.Uncertain
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        false
    }
}

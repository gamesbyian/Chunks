package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Client-wide download defaults. Each value is null where the client has none. The default and
 * incomplete folders are shown only: a folder change needs a reviewed Place check before it can be
 * written. Chunks sends an explicit start choice with each Add, so [addPaused] never changes those.
 */
internal data class NativeDownloads(
    val defaultDirectory: String?,
    val incompleteDirectory: Directory?,
    val addPaused: Boolean?,
    val preallocate: Boolean?,
    val partialSuffix: Boolean?,
    val queueNewFirst: Boolean? = null
) {
    /** A secondary folder the client uses while enabled (incomplete or move-on-completion). */
    data class Directory(val enabled: Boolean, val path: String)
}

internal enum class DownloadsField { ADD_PAUSED, PREALLOCATE, PARTIAL_SUFFIX, QUEUE_NEW_FIRST }

/** Client-wide download-default switches through the shared [ClientSettingEdit] workflow. */
internal class ClientDownloadsEditor(
    private val client: TorrentClient,
    readbackAttempts: Int = 6,
    readbackDelayMillis: Long = 500
) {
    private val edit = ClientSettingEdit(object : ClientSettingFamily<NativeDownloads, DownloadsField, Boolean> {
        override suspend fun read() = client.nativeDownloads()
        override suspend fun write(reviewed: NativeDownloads, field: DownloadsField, target: Boolean) =
            client.setNativeDownloads(reviewed, field, target)
        override fun representable(reviewed: NativeDownloads, field: DownloadsField, target: Boolean) =
            if (valueOf(reviewed, field) == null) tr("rpc.client_downloads_edit.this_client_has_no_such_download_setting",
                "This client has no such download setting") else null
        override fun satisfies(observed: NativeDownloads, field: DownloadsField, target: Boolean) =
            valueOf(observed, field) == target
        override fun unchangedExcept(reviewed: NativeDownloads, observed: NativeDownloads, field: DownloadsField) =
            observed.defaultDirectory == reviewed.defaultDirectory &&
                observed.incompleteDirectory == reviewed.incompleteDirectory &&
                DownloadsField.entries.filter { it != field }.all { valueOf(observed, it) == valueOf(reviewed, it) } &&
                ((valueOf(observed, field) == null) == (valueOf(reviewed, field) == null))
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_FILES) { client.actionEnvironment })

    suspend fun apply(reviewed: NativeDownloads, field: DownloadsField, on: Boolean): SettingEditOutcome<NativeDownloads> =
        edit.apply(reviewed, field, on)

    companion object {
        fun valueOf(downloads: NativeDownloads, field: DownloadsField): Boolean? = when (field) {
            DownloadsField.ADD_PAUSED -> downloads.addPaused
            DownloadsField.PREALLOCATE -> downloads.preallocate
            DownloadsField.PARTIAL_SUFFIX -> downloads.partialSuffix
            DownloadsField.QUEUE_NEW_FIRST -> downloads.queueNewFirst
        }
    }
}

/**
 * The client's default download folder, through the same reviewed [ClientSettingEdit] workflow:
 * one write, then a fresh read must report that folder with every other download default unchanged.
 */
internal class ClientDefaultFolderEditor(
    private val client: TorrentClient,
    readbackAttempts: Int = 6,
    readbackDelayMillis: Long = 500
) {
    private val edit = ClientSettingEdit(object : ClientSettingFamily<NativeDownloads, Unit, String> {
        override suspend fun read() = client.nativeDownloads()
        override suspend fun write(reviewed: NativeDownloads, field: Unit, target: String) =
            client.setNativeDefaultDirectory(reviewed, target)
        override fun representable(reviewed: NativeDownloads, field: Unit, target: String) = when {
            reviewed.defaultDirectory == null -> tr("rpc.client_downloads_edit.this_client_does_not_report_its_default",
                "This client does not report its default folder")
            !validDefaultFolder(target) -> tr("common.enter_an_absolute_folder_such_as_data",
                "Enter an absolute folder such as /data/downloads")
            else -> null
        }
        override fun satisfies(observed: NativeDownloads, field: Unit, target: String) =
            ClientHashes.sameDirectory(observed.defaultDirectory, target)
        override fun unchangedExcept(reviewed: NativeDownloads, observed: NativeDownloads, field: Unit) =
            observed.copy(defaultDirectory = reviewed.defaultDirectory) == reviewed
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_FILES) { client.actionEnvironment })

    private val second = ClientSettingEdit(object : ClientSettingFamily<NativeDownloads, Unit, NativeDownloads.Directory> {
        override suspend fun read() = client.nativeDownloads()
        override suspend fun write(reviewed: NativeDownloads, field: Unit, target: NativeDownloads.Directory) =
            client.setNativeSecondDirectory(reviewed, target)
        override fun representable(reviewed: NativeDownloads, field: Unit, target: NativeDownloads.Directory) = when {
            reviewed.incompleteDirectory == null -> tr("rpc.client_downloads_edit.this_client_does_not_report_that_folder",
                "This client does not report that folder")
            !validDefaultFolder(target.path) -> tr("rpc.client_downloads_edit.enter_an_absolute_folder_such_as_data",
                "Enter an absolute folder such as /data/unfinished")
            else -> null
        }
        override fun satisfies(observed: NativeDownloads, field: Unit, target: NativeDownloads.Directory) =
            observed.incompleteDirectory?.let {
                it.enabled == target.enabled && ClientHashes.sameDirectory(it.path, target.path)
            } == true
        override fun unchangedExcept(reviewed: NativeDownloads, observed: NativeDownloads, field: Unit) =
            observed.copy(incompleteDirectory = reviewed.incompleteDirectory) == reviewed
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_FILES) { client.actionEnvironment })

    suspend fun apply(reviewed: NativeDownloads, directory: String): SettingEditOutcome<NativeDownloads> =
        edit.apply(reviewed, Unit, directory)

    suspend fun applySecond(reviewed: NativeDownloads, target: NativeDownloads.Directory): SettingEditOutcome<NativeDownloads> =
        second.apply(reviewed, Unit, target)

    companion object {
        fun validDefaultFolder(path: String): Boolean = path.length > 1 && path == path.trim() &&
            path.none { Character.getType(it) == Character.FORMAT.toInt() } &&
            runCatching { ClientHashes.requireDirectory(path) }.isSuccess
    }
}

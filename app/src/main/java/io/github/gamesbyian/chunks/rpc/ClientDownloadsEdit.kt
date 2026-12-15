package io.github.gamesbyian.chunks.rpc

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
            if (valueOf(reviewed, field) == null) "This client has no such download setting" else null
        override fun satisfies(observed: NativeDownloads, field: DownloadsField, target: Boolean) =
            valueOf(observed, field) == target
        override fun unchangedExcept(reviewed: NativeDownloads, observed: NativeDownloads, field: DownloadsField) =
            observed.defaultDirectory == reviewed.defaultDirectory &&
                observed.incompleteDirectory == reviewed.incompleteDirectory &&
                DownloadsField.entries.filter { it != field }.all { valueOf(observed, it) == valueOf(reviewed, it) } &&
                ((valueOf(observed, field) == null) == (valueOf(reviewed, field) == null))
    }, readbackAttempts, readbackDelayMillis)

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

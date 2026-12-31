package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F04.21 / O070 client-wide disk, cache and file settings that the client itself reports. Only
 * fields present in the client's own read exist here; nothing is inferred from a version list.
 * Sizes use KiB except rTorrent piece memory, whose native default can include fractional KiB.
 */
internal data class NativeDiskCache(
    val values: Map<DiskCacheField, Long>,
    /** The native unit of the size fields in KiB (1024 for MiB, 16 for Deluge's 16 KiB blocks, 1 for KiB). */
    val sizeStepKiB: Long,
    /** qBittorrent's -1: libtorrent sizes the cache itself. */
    val autoCacheExpressible: Boolean = false,
    /** Why the engine does not apply the cache fields (Deluge on libtorrent 2); they are then shown only. */
    val cacheIgnoredReason: String? = null,
    /** Fields this client reports but does not apply when written; they are shown only, with the reason. */
    val readOnlyReasons: Map<DiskCacheField, String> = emptyMap()
) {
    companion object { const val AUTO = -1L }
}

internal enum class DiskCacheField(val size: Boolean) {
    CACHE_SIZE(true), CACHE_EXPIRY(false), MEMORY_LIMIT(true), ASYNC_IO_THREADS(false),
    HASHING_THREADS(false), FILE_POOL(false), CHECKING_MEMORY(true), DISK_QUEUE(true),
    PIECE_MEMORY_BYTES(false)
}

internal sealed interface DiskCacheTarget {
    data object Auto : DiskCacheTarget
    /** Bytes for PIECE_MEMORY_BYTES, KiB for size fields, seconds for expiry, a count otherwise. */
    data class Value(val value: Long) : DiskCacheTarget
}

/** Client-wide disk and cache edits through the shared [ClientSettingEdit] workflow. */
internal class ClientDiskCacheEditor(
    private val client: TorrentClient,
    readbackAttempts: Int = 6,
    readbackDelayMillis: Long = 500
) {
    private val edit = ClientSettingEdit(object : ClientSettingFamily<NativeDiskCache, DiskCacheField, DiskCacheTarget> {
        override suspend fun read() = client.nativeDiskCache()
        override suspend fun write(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) =
            client.setNativeDiskCache(reviewed, field, target)
        override fun representable(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) =
            Companion.representable(reviewed, field, target)
        override fun satisfies(observed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) =
            observed.values[field] == wire(target)
        override fun unchangedExcept(reviewed: NativeDiskCache, observed: NativeDiskCache, field: DiskCacheField) =
            reviewed.copy(values = reviewed.values - field) == observed.copy(values = observed.values - field) &&
                (field in observed.values)
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_FILES) { client.actionEnvironment })

    suspend fun apply(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget): SettingEditOutcome<NativeDiskCache> =
        edit.apply(reviewed, field, target)

    companion object {
        /** Inclusive bounds Chunks sends; wider native ranges stay readable but are not offered. */
        fun bounds(field: DiskCacheField): LongRange = when (field) {
            DiskCacheField.CACHE_SIZE -> 0L..64L * 1024 * 1024 // 0 (off) to 64 GiB
            DiskCacheField.MEMORY_LIMIT -> 1024L..64L * 1024 * 1024
            DiskCacheField.PIECE_MEMORY_BYTES -> 1_048_576L..64L * 1024 * 1_048_576
            DiskCacheField.CACHE_EXPIRY -> 1L..86_400L
            DiskCacheField.ASYNC_IO_THREADS, DiskCacheField.HASHING_THREADS -> 1L..1024L
            DiskCacheField.CHECKING_MEMORY -> 1024L..1024L * 1024
            DiskCacheField.DISK_QUEUE -> 1L..1024L * 1024
            DiskCacheField.FILE_POOL -> 1L..1_000_000L
        }

        fun wire(target: DiskCacheTarget) = when (target) {
            DiskCacheTarget.Auto -> NativeDiskCache.AUTO
            is DiskCacheTarget.Value -> target.value
        }

        fun cacheField(field: DiskCacheField) = field == DiskCacheField.CACHE_SIZE || field == DiskCacheField.CACHE_EXPIRY

        fun editable(reviewed: NativeDiskCache, field: DiskCacheField) =
            field in reviewed.values && !(cacheField(field) && reviewed.cacheIgnoredReason != null) &&
                field !in reviewed.readOnlyReasons

        fun representable(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget): String? {
            if (field !in reviewed.values) return tr("rpc.client_disk_cache_edit.this_client_has_no_such_disk_setting",
                "This client has no such disk setting")
            if (cacheField(field)) reviewed.cacheIgnoredReason?.let { return it }
            reviewed.readOnlyReasons[field]?.let { return it }
            return when (target) {
                DiskCacheTarget.Auto ->
                    if (field == DiskCacheField.CACHE_SIZE && reviewed.autoCacheExpressible) null
                    else tr("rpc.client_disk_cache_edit.this_client_needs_a_number_for_this", "This client needs a number for this setting")
                is DiskCacheTarget.Value -> when {
                    target.value !in bounds(field) -> tr("rpc.client_disk_cache_edit.choose_a_value_from_to",
                        "Choose a value from {boundsFirst} to {boundsLast}",
                        bounds(field).first, bounds(field).last)
                    field.size && field != DiskCacheField.DISK_QUEUE && target.value % reviewed.sizeStepKiB != 0L ->
                        tr("rpc.client_disk_cache_edit.this_client_stores_sizes_in_steps_of",
                            "This client stores sizes in steps of {sizeStepKiB} KiB",
                            reviewed.sizeStepKiB)
                    else -> null
                }
            }
        }
    }
}

package io.github.gamesbyian.chunks.rpc

/** One client-wide queue limit a person can change. */
internal enum class QueueField { DOWNLOADS, SEEDS, TOTAL }

/** The requested state of ONE queue limit. */
internal sealed interface QueueTarget {
    data object Unlimited : QueueTarget
    data class Slots(val count: Long) : QueueTarget
}

/** Client-wide queue edits through the shared [ClientSettingEdit] workflow. */
internal class ClientQueueEditor(
    private val client: TorrentClient,
    readbackAttempts: Int = 6,
    readbackDelayMillis: Long = 500
) {
    private val edit = ClientSettingEdit(object : ClientSettingFamily<NativeQueue, QueueField, QueueTarget> {
        override suspend fun read() = client.nativeQueue()
        override suspend fun write(reviewed: NativeQueue, field: QueueField, target: QueueTarget) =
            client.setNativeQueue(reviewed, field, target)
        override fun representable(reviewed: NativeQueue, field: QueueField, target: QueueTarget) =
            Companion.representable(reviewed, field, target)
        override fun satisfies(observed: NativeQueue, field: QueueField, target: QueueTarget) =
            Companion.satisfies(observed, field, target)
        override fun unchangedExcept(reviewed: NativeQueue, observed: NativeQueue, field: QueueField) =
            Companion.unchangedExcept(reviewed, observed, field)
    }, readbackAttempts, readbackDelayMillis)

    suspend fun apply(reviewed: NativeQueue, field: QueueField, target: QueueTarget): SettingEditOutcome<NativeQueue> =
        edit.apply(reviewed, field, target)

    companion object {
        /** The largest slot count offered; native clients accept far more than any phone should manage. */
        const val MAX_SLOTS = 10_000L

        fun limitOf(queue: NativeQueue, field: QueueField): NativeQueue.Limit? = when (field) {
            QueueField.DOWNLOADS -> queue.downloads
            QueueField.SEEDS -> queue.seeds
            QueueField.TOTAL -> queue.total
        }

        fun representable(reviewed: NativeQueue, field: QueueField, target: QueueTarget): String? {
            if (limitOf(reviewed, field) == null) return "This client has no overall active-transfer limit"
            val count = (target as? QueueTarget.Slots)?.count ?: return null
            // A client with a per-queue switch (Transmission) turns a queue off instead of using 0.
            val minimum = if (reviewed.queueing == null && reviewed.total == null) 1L else 0L
            if (count !in minimum..MAX_SLOTS) return "Choose between $minimum and $MAX_SLOTS active transfers"
            return null
        }

        fun satisfies(observed: NativeQueue, field: QueueField, target: QueueTarget): Boolean {
            val limit = limitOf(observed, field) ?: return false
            return when (target) {
                QueueTarget.Unlimited -> !limit.limited
                is QueueTarget.Slots -> limit.limited && limit.slots == target.count
            }
        }

        fun unchangedExcept(reviewed: NativeQueue, observed: NativeQueue, field: QueueField): Boolean =
            observed.queueing == reviewed.queueing &&
                (field == QueueField.DOWNLOADS || observed.downloads == reviewed.downloads) &&
                (field == QueueField.SEEDS || observed.seeds == reviewed.seeds) &&
                ((observed.total == null) == (reviewed.total == null)) &&
                (field == QueueField.TOTAL || observed.total == reviewed.total)
    }
}

package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.l10n.tr

/** One client-wide queue limit a person can change. */
internal enum class QueueField(val thresholdKey: String? = null) {
    DOWNLOADS, SEEDS, TOTAL, QUEUEING, CHECKING, EXEMPT_SLOW, STALLED_MINUTES,
    SLOW_DOWNLOAD("slow_torrent_dl_rate_threshold"),
    SLOW_UPLOAD("slow_torrent_ul_rate_threshold"),
    SLOW_SECONDS("slow_torrent_inactive_timer");

    val thresholdUnit get() = if (this == SLOW_SECONDS) tr("common.seconds_2", "seconds") else "KiB/s"
    // qBittorrent multiplies rates by 1024 into a signed libtorrent setting.
    val thresholdRange get() = if (this == SLOW_SECONDS) 0L..86400L else 0L..(Int.MAX_VALUE / 1024L)
    val isSwitch get() = this == QUEUEING || this == EXEMPT_SLOW
}

/** The requested state of ONE queue limit. */
internal sealed interface QueueTarget {
    data object Unlimited : QueueTarget
    /** Change only the native count behind an already disabled Transmission queue. */
    data class StoredSlots(val count: Long) : QueueTarget
    data class Threshold(val count: Long) : QueueTarget
    data class Minutes(val count: Long) : QueueTarget
    data class Slots(val count: Long) : QueueTarget
    /** Master queueing or the separate slow-transfer exemption. */
    data class Switch(val on: Boolean) : QueueTarget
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
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_QUEUE) { client.actionEnvironment })

    suspend fun apply(
        reviewed: NativeQueue, field: QueueField, target: QueueTarget,
        checkBeforeWrite: (suspend () -> String?)? = null
    ): SettingEditOutcome<NativeQueue> = edit.apply(reviewed, field, target, checkBeforeWrite)

    companion object {
        /** The largest slot count offered; native clients accept far more than any phone should manage. */
        const val MAX_SLOTS = 10_000L

        fun limitOf(queue: NativeQueue, field: QueueField): NativeQueue.Limit? = when (field) {
            QueueField.DOWNLOADS -> queue.downloads
            QueueField.SEEDS -> queue.seeds
            QueueField.TOTAL -> queue.total
            QueueField.SLOW_DOWNLOAD, QueueField.SLOW_UPLOAD, QueueField.SLOW_SECONDS,
            QueueField.QUEUEING, QueueField.EXEMPT_SLOW, QueueField.STALLED_MINUTES -> null
            QueueField.CHECKING -> queue.checking
        }

        fun switchOf(queue: NativeQueue, field: QueueField) = when (field) {
            QueueField.QUEUEING -> queue.queueing
            QueueField.EXEMPT_SLOW -> queue.exemptSlow
            else -> null
        }

        fun present(queue: NativeQueue, field: QueueField): Boolean =
            when {
                field.thresholdKey != null -> queue.queueing != null && queue.exemptSlow != null && field in queue.thresholds
                field == QueueField.STALLED_MINUTES -> queue.stalledMinutes != null && queue.exemptSlow != null
                field.isSwitch -> switchOf(queue, field) != null
                else -> limitOf(queue, field) != null
            }

        fun storedSlots(queue: NativeQueue, field: QueueField): Long? {
            if (queue.total != null || queue.queueing != null || queue.localActivity != null ||
                (field != QueueField.DOWNLOADS && field != QueueField.SEEDS)) return null
            return limitOf(queue, field)?.takeIf { !it.limited && it.slots in 1..Int.MAX_VALUE.toLong() }?.slots
        }

        fun representable(reviewed: NativeQueue, field: QueueField, target: QueueTarget): String? {
            if (field.thresholdKey != null) return when {
                !present(reviewed, field) -> tr("rpc.client_queue_edit.no_verified_slow_transfer_thresholds",
                    "No verified slow transfer thresholds")
                target !is QueueTarget.Threshold || target.count !in field.thresholdRange ->
                    tr("rpc.client_queue_edit.choose_0_to",
                        "Choose 0 to {thresholdRangeLast} {thresholdUnit}",
                        field.thresholdRange.last, field.thresholdUnit)
                else -> null
            }
            if (target is QueueTarget.Threshold) return tr("rpc.client_queue_edit.choose_a_slow_transfer_threshold_first",
                "Choose a slow transfer threshold first")
            if (target is QueueTarget.StoredSlots) return when {
                storedSlots(reviewed, field) == null -> tr("rpc.client_queue_edit.review_an_unlimited_queue_with_a_saved",
                    "Review an unlimited queue with a saved count")
                target.count !in 1L..MAX_SLOTS -> tr("rpc.client_queue_edit.choose_between_1_and_slots",
                    "Choose between 1 and {maxSLOTS} slots",
                    MAX_SLOTS)
                else -> null
            }
            if (field == QueueField.STALLED_MINUTES) return when {
                !present(reviewed, field) -> tr("rpc.client_queue_edit.no_reported_stalled_interval_and_exemption_switch",
                    "No reported stalled interval and exemption switch")
                target !is QueueTarget.Minutes || target.count !in 1L..Int.MAX_VALUE.toLong() -> tr("rpc.client_queue_edit.enter_positive_whole_minutes",
                    "Enter positive whole minutes")
                else -> null
            }
            if (target is QueueTarget.Minutes) return tr("rpc.client_queue_edit.choose_the_stalled_interval_first",
                "Choose the stalled interval first")
            if (field.isSwitch) return when {
                !present(reviewed, field) -> tr("rpc.client_queue_edit.this_client_did_not_report_that_queue",
                    "This client did not report that queue switch")
                target !is QueueTarget.Switch -> tr("common.choose_on_or_off", "Choose on or off")
                else -> null
            }
            if (target is QueueTarget.Switch) return tr("common.choose_a_number_of_transfers", "Choose a number of transfers")
            if (field == QueueField.CHECKING) {
                if (reviewed.checking == null) return tr("rpc.client_queue_edit.this_client_has_no_checking_limit",
                    "This client has no checking limit")
                if (reviewed.localActivity != null && target == QueueTarget.Unlimited) return null
                // qBittorrent documents no unlimited or zero value for this key; offer only counts it accepts.
                val count = (target as? QueueTarget.Slots)?.count ?: return tr("common.choose_a_number_of_checking_transfers",
                    "Choose a number of checking transfers")
                if (count !in 1L..MAX_SLOTS) return tr("rpc.client_queue_edit.choose_between_1_and_checking_transfers",
                    "Choose between 1 and {maxSLOTS} checking transfers",
                    MAX_SLOTS)
                return null
            }
            if (limitOf(reviewed, field) == null) return tr("rpc.client_queue_edit.this_client_has_no_overall_active_transfer",
                "This client has no overall active-transfer limit")
            val count = (target as? QueueTarget.Slots)?.count ?: return null
            // A client with a per-queue switch (Transmission) turns a queue off instead of using 0.
            val minimum = if (reviewed.queueing == null && reviewed.total == null) 1L else 0L
            if (count !in minimum..MAX_SLOTS) return tr("rpc.client_queue_edit.choose_between_and_active_transfers",
                "Choose between {minimum} and {maxSLOTS} active transfers",
                minimum, MAX_SLOTS)
            return null
        }

        fun satisfies(observed: NativeQueue, field: QueueField, target: QueueTarget): Boolean {
            if (field.thresholdKey != null)
                return target is QueueTarget.Threshold && observed.thresholds[field] == target.count
            if (field == QueueField.STALLED_MINUTES)
                return target is QueueTarget.Minutes && observed.stalledMinutes == target.count
            if (field.isSwitch) return target is QueueTarget.Switch && target.on == switchOf(observed, field)
            val limit = limitOf(observed, field) ?: return false
            return when (target) {
                is QueueTarget.StoredSlots -> storedSlots(observed, field) == target.count
                QueueTarget.Unlimited -> !limit.limited
                is QueueTarget.Slots -> limit.limited && limit.slots == target.count
                is QueueTarget.Threshold, is QueueTarget.Minutes, is QueueTarget.Switch -> false
            }
        }

        fun unchangedExcept(reviewed: NativeQueue, observed: NativeQueue, field: QueueField): Boolean =
            observed.localActivity?.session === reviewed.localActivity?.session &&
                (observed.thresholds - field) == (reviewed.thresholds - field) &&
                (field == QueueField.STALLED_MINUTES || observed.stalledMinutes == reviewed.stalledMinutes) &&
                (field == QueueField.EXEMPT_SLOW || observed.exemptSlow == reviewed.exemptSlow) &&
                ((observed.exemptSlow == null) == (reviewed.exemptSlow == null)) &&
                (field == QueueField.QUEUEING || observed.queueing == reviewed.queueing) &&
                ((observed.queueing == null) == (reviewed.queueing == null)) &&
                (field == QueueField.DOWNLOADS || observed.downloads == reviewed.downloads) &&
                (field == QueueField.SEEDS || observed.seeds == reviewed.seeds) &&
                ((observed.total == null) == (reviewed.total == null)) &&
                (field == QueueField.TOTAL || observed.total == reviewed.total) &&
                ((observed.checking == null) == (reviewed.checking == null)) &&
                (field == QueueField.CHECKING || observed.checking == reviewed.checking)
    }
}

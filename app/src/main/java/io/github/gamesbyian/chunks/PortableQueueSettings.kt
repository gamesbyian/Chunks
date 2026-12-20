package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.QueueTarget

/** Only configured limits cross clients. Never serialize the roster or a session witness. */
internal object PortableQueueSettings {
    fun client(kind: String) = when (kind) {
        "Transmission" -> PortableNativeSettings.Client.TRANSMISSION_QUEUE
        "qBittorrent" -> PortableNativeSettings.Client.QBITTORRENT_QUEUE
        "Deluge" -> PortableNativeSettings.Client.DELUGE_QUEUE
        "This device" -> PortableNativeSettings.Client.LOCAL_QUEUE
        else -> null
    }

    fun fields(client: PortableNativeSettings.Client) = when (client) {
        PortableNativeSettings.Client.TRANSMISSION_QUEUE -> listOf(QueueField.DOWNLOADS, QueueField.SEEDS, QueueField.EXEMPT_SLOW, QueueField.STALLED_MINUTES)
        PortableNativeSettings.Client.QBITTORRENT_QUEUE -> QueueField.entries - QueueField.STALLED_MINUTES
        PortableNativeSettings.Client.DELUGE_QUEUE -> listOf(QueueField.DOWNLOADS, QueueField.SEEDS, QueueField.TOTAL, QueueField.EXEMPT_SLOW)
        PortableNativeSettings.Client.LOCAL_QUEUE -> QueueField.entries.filterNot { it.thresholdKey != null || it.isSwitch || it == QueueField.STALLED_MINUTES }
        else -> emptyList()
    }

    fun capture(queue: NativeQueue): Map<String, Long> = buildMap {
        if (queue.exemptSlow != null) queue.stalledMinutes?.let { put("stalled_minutes", it) }
        for (field in QueueField.entries) {
            queue.thresholds[field]?.let { put(field.name.lowercase(), it) }
            ClientQueueEditor.switchOf(queue, field)?.let { put(field.name.lowercase(), if (it) 1L else 0L) }
            val limit = ClientQueueEditor.limitOf(queue, field) ?: continue
            ClientQueueEditor.storedSlots(queue, field)?.let { put("saved_" + field.name.lowercase(), it) }
            put(field.name.lowercase(), if (limit.limited) limit.slots else -1L)
        }
    }

    fun review(queue: NativeQueue, key: String, value: Long): Pair<QueueField, QueueTarget>? {
        val saved = key.startsWith("saved_")
        val field = QueueField.entries.singleOrNull { it.name.lowercase() == key.removePrefix("saved_") } ?: return null
        if (!ClientQueueEditor.present(queue, field)) return null
        val target = when {
            field.thresholdKey != null && !saved -> QueueTarget.Threshold(value)
            saved -> QueueTarget.StoredSlots(value)
            field == QueueField.STALLED_MINUTES -> QueueTarget.Minutes(value)
            field.isSwitch -> if (value in 0L..1L) QueueTarget.Switch(value == 1L) else return null
            value == -1L -> QueueTarget.Unlimited
            else -> QueueTarget.Slots(value)
        }
        if (ClientQueueEditor.representable(queue, field, target) != null ||
            ClientQueueEditor.satisfies(queue, field, target)) return null
        return field to target
    }
}

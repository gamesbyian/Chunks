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
        PortableNativeSettings.Client.TRANSMISSION_QUEUE -> listOf(QueueField.DOWNLOADS, QueueField.SEEDS, QueueField.EXEMPT_SLOW)
        PortableNativeSettings.Client.QBITTORRENT_QUEUE -> QueueField.entries.toList()
        PortableNativeSettings.Client.DELUGE_QUEUE -> listOf(QueueField.DOWNLOADS, QueueField.SEEDS, QueueField.TOTAL, QueueField.EXEMPT_SLOW)
        PortableNativeSettings.Client.LOCAL_QUEUE -> QueueField.entries.filterNot { it.isSwitch }
        else -> emptyList()
    }

    fun capture(queue: NativeQueue): Map<String, Long> = buildMap {
        for (field in QueueField.entries) {
            ClientQueueEditor.switchOf(queue, field)?.let { put(field.name.lowercase(), if (it) 1L else 0L) }
            val limit = ClientQueueEditor.limitOf(queue, field) ?: continue
            // Transmission retains a dormant count when its queue is disabled.
            put(field.name.lowercase(), if (limit.limited) limit.slots else -1L)
        }
    }

    fun review(queue: NativeQueue, key: String, value: Long): Pair<QueueField, QueueTarget>? {
        val field = QueueField.entries.singleOrNull { it.name.lowercase() == key } ?: return null
        if (!ClientQueueEditor.present(queue, field)) return null
        val target = when {
            field.isSwitch -> if (value in 0L..1L) QueueTarget.Switch(value == 1L) else return null
            value == -1L -> QueueTarget.Unlimited
            else -> QueueTarget.Slots(value)
        }
        if (ClientQueueEditor.representable(queue, field, target) != null ||
            ClientQueueEditor.satisfies(queue, field, target)) return null
        return field to target
    }
}

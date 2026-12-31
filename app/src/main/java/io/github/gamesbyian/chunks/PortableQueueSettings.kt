package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.QueueTarget

/** Only configured limits cross clients. Never serialize the roster or a session witness. */
internal object PortableQueueSettings {
    private val fieldsByClient = Client.entries.associateWith { client ->
        (when (client) {
            Client.TRANSMISSION_QUEUE -> listOf(QueueField.DOWNLOADS, QueueField.SEEDS, QueueField.EXEMPT_SLOW, QueueField.STALLED_MINUTES)
            Client.QBITTORRENT_QUEUE -> QueueField.entries - QueueField.STALLED_MINUTES
            Client.DELUGE_QUEUE -> listOf(QueueField.DOWNLOADS, QueueField.SEEDS, QueueField.TOTAL, QueueField.EXEMPT_SLOW)
            Client.LOCAL_QUEUE -> QueueField.entries.filterNot { it.thresholdKey != null || it.isSwitch || it == QueueField.STALLED_MINUTES }
            else -> emptyList()
        }).associateBy { it.name.lowercase() }
    }

    fun fields(client: Client) = fieldsByClient.getValue(client)

    fun storedFields(client: Client): Map<String, QueueField> = if (client == Client.TRANSMISSION_QUEUE) storedSlots else emptyMap()

    private val storedSlots = mapOf("saved_downloads" to QueueField.DOWNLOADS, "saved_seeds" to QueueField.SEEDS)

    fun capture(client: Client, queue: NativeQueue): Map<String, Long> = buildMap {
        for ((key, field) in fields(client)) {
            if (field == QueueField.STALLED_MINUTES && queue.exemptSlow != null)
                queue.stalledMinutes?.let { put(key, it) }
            queue.thresholds[field]?.let { put(key, it) }
            ClientQueueEditor.switchOf(queue, field)?.let { put(key, if (it) 1L else 0L) }
            ClientQueueEditor.limitOf(queue, field)?.let { put(key, if (it.limited) it.slots else -1L) }
        }
        for ((key, field) in storedFields(client))
            ClientQueueEditor.storedSlots(queue, field)?.let { put(key, it) }
    }

    fun review(client: Client, queue: NativeQueue, key: String, value: Long): Pair<QueueField, QueueTarget>? {
        val stored = storedFields(client)[key]
        val field = stored ?: fields(client)[key] ?: return null
        if (!ClientQueueEditor.present(queue, field)) return null
        val target = when {
            field.thresholdKey != null -> QueueTarget.Threshold(value)
            stored != null -> QueueTarget.StoredSlots(value)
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

package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.QueueTarget
import org.junit.Assert.*
import org.junit.Test

class PortableQueueSettingsTest {
    private val two = NativeQueue.Limit(true, 2)
    private val off = NativeQueue.Limit(false, 15)

    @Test fun slowThresholdsTravelOnlyWithTheQbittorrentQueue() {
        val queue = NativeQueue(true, two, two, two, exemptSlow = false,
            thresholds = mapOf(QueueField.SLOW_DOWNLOAD to 2, QueueField.SLOW_UPLOAD to 2, QueueField.SLOW_SECONDS to 60))
        val client = PortableNativeSettings.Client.QBITTORRENT_QUEUE
        val captured = PortableQueueSettings.capture(client, queue)
        val report = PortableNativeSettings.export(client, captured)
        assertEquals(captured, PortableNativeSettings.parse(client, report))
        assertNull(PortableQueueSettings.review(PortableNativeSettings.Client.TRANSMISSION_QUEUE, queue, "slow_seconds", 0))
        assertEquals(QueueField.SLOW_SECONDS to QueueTarget.Threshold(0),
            PortableQueueSettings.review(client, queue, "slow_seconds", 0))
        assertNull(PortableQueueSettings.review(client, queue, "slow_download", -1))
        assertNull(PortableQueueSettings.review(client, queue, "slow_upload", 2))
        assertNull(PortableQueueSettings.review(client, queue.copy(queueing = null), "slow_upload", 10))
    }

    @Test fun disabledCountsStaySeparateAndRequireAnUnlimitedDestination() {
        val client = PortableNativeSettings.Client.TRANSMISSION_QUEUE
        val queue = NativeQueue(null, off, two, null)
        val captured = PortableQueueSettings.capture(client, queue)
        assertEquals(mapOf("downloads" to -1L, "saved_downloads" to 15L, "seeds" to 2L), captured)
        val text = PortableNativeSettings.export(client, captured)
        assertEquals(captured, PortableNativeSettings.parse(client, text))
        assertNull(PortableNativeSettings.parse(client, text.replace("downloads=-1", "downloads=7")))
        assertNull(PortableQueueSettings.review(client, queue, "saved_seeds", 9))
        assertNull(PortableQueueSettings.review(client, queue, "saved_downloads", 15))
        assertNull(PortableQueueSettings.review(client, queue, "saved_downloads", 0))
        assertEquals(QueueField.DOWNLOADS to QueueTarget.StoredSlots(7),
            PortableQueueSettings.review(client, queue, "saved_downloads", 7))
        assertNull(PortableNativeSettings.parse(PortableNativeSettings.Client.DELUGE_QUEUE, text))
        assertNull(PortableNativeSettings.parse(client, text.substringBefore("downloads=") + "total=1"))
        assertNull(PortableQueueSettings.review(client, queue, "downloads", 0))
        assertNull(PortableQueueSettings.review(client, queue, "downloads", -1))
        assertEquals(QueueField.SEEDS to QueueTarget.Unlimited, PortableQueueSettings.review(client, queue, "seeds", -1))
    }

    @Test fun stalledIntervalTravelsSeparatelyAndRequiresTheDestinationSwitch() {
        val client = PortableNativeSettings.Client.TRANSMISSION_QUEUE
        val queue = NativeQueue(null, two, off, null, exemptSlow = true, stalledMinutes = 15)
        val values = PortableQueueSettings.capture(client, queue)
        assertEquals(mapOf("downloads" to 2L, "seeds" to -1L, "saved_seeds" to 15L, "exempt_slow" to 1L, "stalled_minutes" to 15L), values)
        val text = PortableNativeSettings.export(client, values)
        assertEquals(values, PortableNativeSettings.parse(client, text))
        assertNull(PortableNativeSettings.parse(client, text.replace("exempt_slow=1", "exempt_slow=2")))
        assertNull(PortableNativeSettings.parse(client, text.replace("stalled_minutes=15", "stalled_minutes=0")))
        assertNull(PortableQueueSettings.review(client, queue.copy(exemptSlow = null), "stalled_minutes", 30))
        assertNull(PortableQueueSettings.review(client, queue, "stalled_minutes", -1))
        assertEquals(QueueField.STALLED_MINUTES to QueueTarget.Minutes(30),
            PortableQueueSettings.review(client, queue, "stalled_minutes", 30))
        assertEquals(QueueField.EXEMPT_SLOW to QueueTarget.Switch(false), PortableQueueSettings.review(client, queue, "exempt_slow", 0))
    }

    @Test fun onlyChangedSupportedCountsCanOpenAReview() {
        val client = PortableNativeSettings.Client.QBITTORRENT_QUEUE
        val queue = NativeQueue(true, two, two, two, two)
        assertEquals(QueueField.DOWNLOADS to QueueTarget.Slots(0), PortableQueueSettings.review(client, queue, "downloads", 0))
        assertEquals(QueueField.QUEUEING to QueueTarget.Switch(false), PortableQueueSettings.review(client, queue, "queueing", 0))
        assertNull(PortableQueueSettings.review(client, queue, "queueing", 1))
        assertNull(PortableQueueSettings.review(client, queue, "queueing", -1))
        assertNull(PortableQueueSettings.review(client, queue.copy(queueing = null), "queueing", 0))
        assertNull(PortableQueueSettings.review(client, queue, "total", 2))
        assertNull(PortableQueueSettings.review(client, queue, "total", 10001))
        assertNull(PortableQueueSettings.review(client, queue, "checking", -1))
        assertNull(PortableQueueSettings.review(client, queue.copy(checking = null), "checking", 1))
        assertEquals(QueueField.CHECKING to QueueTarget.Slots(1), PortableQueueSettings.review(client, queue, "checking", 1))
    }
}

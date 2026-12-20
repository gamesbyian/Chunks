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
        val captured = PortableQueueSettings.capture(queue)
        val kind = PortableNativeSettings.Client.QBITTORRENT_QUEUE
        val report = PortableNativeSettings.export(kind, captured)
        assertEquals(captured, PortableNativeSettings.parse(kind, report))
        assertEquals(QueueField.SLOW_SECONDS to QueueTarget.Threshold(0),
            PortableQueueSettings.review(queue, "slow_seconds", 0))
        assertNull(PortableQueueSettings.review(queue, "slow_download", -1))
        assertNull(PortableQueueSettings.review(queue, "slow_upload", 2))
        assertNull(PortableQueueSettings.review(queue.copy(queueing = null), "slow_upload", 10))
    }

    @Test fun disabledCountsStaySeparateAndRequireAnUnlimitedDestination() {
        val transmission = PortableNativeSettings.Client.TRANSMISSION_QUEUE
        val queue = NativeQueue(null, off, two, null)
        val captured = PortableQueueSettings.capture(queue)
        assertEquals(mapOf("downloads" to -1L, "saved_downloads" to 15L, "seeds" to 2L), captured)
        val text = PortableNativeSettings.export(transmission, captured)
        assertEquals(captured, PortableNativeSettings.parse(transmission, text))
        assertNull(PortableNativeSettings.parse(transmission, text.replace("downloads=-1", "downloads=7")))
        assertNull(PortableQueueSettings.review(queue, "saved_seeds", 9))
        assertNull(PortableQueueSettings.review(queue, "saved_downloads", 15))
        assertNull(PortableQueueSettings.review(queue, "saved_downloads", 0))
        assertEquals(QueueField.DOWNLOADS to QueueTarget.StoredSlots(7),
            PortableQueueSettings.review(queue, "saved_downloads", 7))
        assertNull(PortableNativeSettings.parse(PortableNativeSettings.Client.DELUGE_QUEUE, text))
        assertNull(PortableNativeSettings.parse(transmission, text.substringBefore("downloads=") + "total=1"))
        assertNull(PortableQueueSettings.review(queue, "downloads", 0))
        assertNull(PortableQueueSettings.review(queue, "downloads", -1))
        assertEquals(QueueField.SEEDS to QueueTarget.Unlimited, PortableQueueSettings.review(queue, "seeds", -1))
    }

    @Test fun stalledIntervalTravelsSeparatelyAndRequiresTheDestinationSwitch() {
        val client = PortableNativeSettings.Client.TRANSMISSION_QUEUE
        val queue = NativeQueue(null, two, off, null, exemptSlow = true, stalledMinutes = 15)
        val values = PortableQueueSettings.capture(queue)
        assertEquals(mapOf("downloads" to 2L, "seeds" to -1L, "saved_seeds" to 15L, "exempt_slow" to 1L, "stalled_minutes" to 15L), values)
        val text = PortableNativeSettings.export(client, values)
        assertEquals(values, PortableNativeSettings.parse(client, text))
        assertNull(PortableNativeSettings.parse(client, text.replace("exempt_slow=1", "exempt_slow=2")))
        assertNull(PortableNativeSettings.parse(client, text.replace("stalled_minutes=15", "stalled_minutes=0")))
        assertNull(PortableQueueSettings.review(queue.copy(exemptSlow = null), "stalled_minutes", 30))
        assertNull(PortableQueueSettings.review(queue, "stalled_minutes", -1))
        assertEquals(QueueField.STALLED_MINUTES to QueueTarget.Minutes(30),
            PortableQueueSettings.review(queue, "stalled_minutes", 30))
        assertEquals(QueueField.EXEMPT_SLOW to QueueTarget.Switch(false), PortableQueueSettings.review(queue, "exempt_slow", 0))
    }

    @Test fun onlyChangedSupportedCountsCanOpenAReview() {
        val queue = NativeQueue(true, two, two, two, two)
        assertEquals(QueueField.DOWNLOADS to QueueTarget.Slots(0), PortableQueueSettings.review(queue, "downloads", 0))
        assertEquals(QueueField.QUEUEING to QueueTarget.Switch(false), PortableQueueSettings.review(queue, "queueing", 0))
        assertNull(PortableQueueSettings.review(queue, "queueing", 1))
        assertNull(PortableQueueSettings.review(queue, "queueing", -1))
        assertNull(PortableQueueSettings.review(queue.copy(queueing = null), "queueing", 0))
        assertNull(PortableQueueSettings.review(queue, "total", 2))
        assertNull(PortableQueueSettings.review(queue, "total", 10001))
        assertNull(PortableQueueSettings.review(queue, "checking", -1))
        assertNull(PortableQueueSettings.review(queue.copy(checking = null), "checking", 1))
        assertEquals(QueueField.CHECKING to QueueTarget.Slots(1), PortableQueueSettings.review(queue, "checking", 1))
    }
}

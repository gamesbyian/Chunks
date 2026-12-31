package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DelugeQueueActivityTest {
    private val limit = NativeQueue.Limit(true, 3)
    private val queue = NativeQueue(null, limit, limit, limit)
    private fun key(index: Int) = index.toString(16).padStart(40, '0')
    private fun row(index: Int) = JSONObject().put("name", "Job $index").put("time_added", 1000)
        .put("state", "Queued").put("is_finished", false).put("queue", index)
        .put("is_auto_managed", true)
    private fun roster(count: Int) = JSONObject().also { json ->
        for (i in 1..count) json.put(key(i), row(i))
    }

    @Test fun staleHiddenRowsAndChangesInManagementInvalidateReview() {
        val json = roster(14)
        json.getJSONObject(key(2)).put("is_finished", true)
        json.getJSONObject(key(3)).put("state", "Downloading").put("is_auto_managed", false)
        val observed = DelugeQueueActivity.read(json)
        val lines = requireNotNull(observed.preview(QueueField.TOTAL, QueueTarget.Slots(0), queue))
        assertTrue("Queued, reported finished · automatic · Job 2" in lines)
        assertTrue("Downloading · manual · Job 3" in lines)
        assertTrue("Queued · 13" in lines)
        assertTrue(lines.none { "Job 14" in it })
        assertFalse("Job 3" in observed.toString())
        assertNull(observed.preview(QueueField.CHECKING, QueueTarget.Slots(1), queue))
        assertEquals(observed, DelugeQueueActivity.read(JSONObject(json.toString())))
        for ((field, value) in listOf("queue" to 72, "time_added" to 2000, "is_finished" to true,
                "is_auto_managed" to false, "state" to "Paused", "name" to "Replacement")) {
            val other = JSONObject(json.toString())
            other.getJSONObject(key(14)).put(field, value)
            assertNotEquals(observed, DelugeQueueActivity.read(other))
        }
    }

    @Test fun boundedPreviewKeepsClientOrderAndStableTies() {
        val json = roster(15)
        for (i in 1..15) json.getJSONObject(key(i)).put("queue", 15 - i)
        json.getJSONObject(key(15)).put("state", "Paused")
        json.getJSONObject(key(13)).put("queue", 1)
        val activity = DelugeQueueActivity.read(json)
        val preview = requireNotNull(activity.preview(QueueField.TOTAL, QueueTarget.Slots(0), queue))
        val names = preview.filter { " · Job " in it }.map { it.substringAfterLast("Job ").toInt() }
        assertEquals(listOf(13, 14) + (12 downTo 3).toList(), names)
        assertTrue("Showing 12 of 15 transfers. All are checked again before Apply." in preview)
    }

    @Test fun malformedOrAmbiguousReportsCannotAuthorizeSettings() {
        for ((key, value) in listOf("queue" to 0.5, "time_added" to 0, "name" to "hide\nrow",
                "is_finished" to "false", "is_auto_managed" to 1, "state" to "Unknown")) {
            val bad = JSONObject().put(this.key(1), row(1).put(key, value))
            assertThrows(IllegalArgumentException::class.java) { DelugeQueueActivity.read(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { DelugeQueueActivity.read(roster(513)) }
        val duplicate = JSONObject().put("a".repeat(40), row(1)).put("A".repeat(40), row(2))
        assertThrows(IllegalArgumentException::class.java) { DelugeQueueActivity.read(duplicate) }
    }
}

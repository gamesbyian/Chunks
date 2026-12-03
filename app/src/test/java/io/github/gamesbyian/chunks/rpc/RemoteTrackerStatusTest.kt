package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteTrackerStatus
import io.github.gamesbyian.chunks.model.TrackerFacts
import io.github.gamesbyian.chunks.model.remoteTrackerLines
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** F08.12: remote tracker outcomes are counted from each client's own status fields; no address survives the parse. */
class RemoteTrackerStatusTest {
    private val passkey = "a1b2c3d4e5f60718293a4b5c6d7e8f90"

    @Test fun qBittorrentCountsRealTrackersAndSkipsTheDhtPexAndLsdRows() {
        val body = """[
            {"url":"** [DHT] **","status":2,"tier":-1},{"url":"** [PeX] **","status":2,"tier":-1},
            {"url":"** [LSD] **","status":0,"tier":-1},
            {"url":"https://tracker.example.org/$passkey/announce","status":2,"tier":0,"msg":""},
            {"url":"udp://b.example.net:6969/announce?passkey=$passkey","status":4,"tier":1,"msg":"timed out"},
            {"url":"http://c.example.net/announce","status":3,"tier":2},
            {"url":"http://d.example.net/announce","status":1,"tier":3},
            {"url":"http://e.example.net/announce","status":0,"tier":4}]"""
        val facts = qBittorrentTrackerStatus(body)
        assertEquals(TrackerFacts(5, 1, 1, 1), facts)
        assertEquals(2, facts.notContacted)
        val all = remoteTrackerLines(facts, "Seedbox qB").joinToString("\n")
        assertFalse("no passkey or address in any line", all.contains(passkey) || all.contains("example") || all.contains("announce?"))
        assertTrue(all.contains("Trackers on Seedbox qB: 5. 1 answered their latest announce, 1 announcing now, 1 failed, 2 not contacted yet."))
        assertTrue(all.contains("Tested: at least one tracker is answering Seedbox qB for this transfer."))
    }

    @Test fun qBittorrentMalformedOrUnknownStatusIsAnErrorNeverZero() {
        assertThrows(IOException::class.java) { qBittorrentTrackerStatus("""{"url":"x"}""") }
        assertThrows(IOException::class.java) { qBittorrentTrackerStatus("""[{"url":"http://a/announce","status":7}]""") }
        assertThrows(IOException::class.java) { qBittorrentTrackerStatus("""[{"url":"http://a/announce"}]""") }
        assertThrows(IOException::class.java) { qBittorrentTrackerStatus("""[{"status":2}]""") }
        assertEquals("only pseudo rows: no trackers", TrackerFacts(0, 0, 0, 0),
            qBittorrentTrackerStatus("""[{"url":"** [DHT] **","status":2}]"""))
    }

    private fun stat(state: Int, announced: Boolean, succeeded: Boolean) = JSONObject()
        .put("announce", "https://tracker.example.org/$passkey/announce").put("scrape", "https://tracker.example.org/$passkey/scrape")
        .put("host", "https://tracker.example.org:443").put("announceState", state)
        .put("hasAnnounced", announced).put("lastAnnounceSucceeded", succeeded)

    @Test fun transmissionCountsEachTrackerFromItsAnnounceFlags() {
        val row = JSONObject().put("hashString", "ab".repeat(20)).put("trackerStats", org.json.JSONArray()
            .put(stat(1, true, true)).put(stat(3, true, true)).put(stat(1, true, false)).put(stat(0, false, false)))
        val facts = transmissionTrackerStatus(row)
        assertEquals("announcing now wins over an earlier success", TrackerFacts(4, 1, 1, 1), facts)
        val failing = transmissionTrackerStatus(JSONObject().put("trackerStats", org.json.JSONArray()
            .put(stat(1, true, false)).put(stat(2, true, false))))
        val lines = remoteTrackerLines(failing, "Home Transmission")
        assertTrue(lines[1].startsWith("Tested: every tracker failed its latest announce"))
        assertFalse(lines.any { it.contains(passkey) || it.contains("example") })
    }

    @Test fun transmissionMissingFieldsAreAnErrorNeverZero() {
        assertThrows(IOException::class.java) { transmissionTrackerStatus(JSONObject()) }
        assertThrows(IOException::class.java) { transmissionTrackerStatus(JSONObject().put("trackerStats",
            org.json.JSONArray().put(JSONObject().put("announceState", 1).put("hasAnnounced", true)))) }
        assertThrows(IOException::class.java) { transmissionTrackerStatus(JSONObject().put("trackerStats",
            org.json.JSONArray().put(stat(9, true, true)))) }
    }

    @Test fun noTrackersAndNotYetAnsweredAreWordedApart() {
        assertTrue(remoteTrackerLines(TrackerFacts(0, 0, 0, 0), "X").first().startsWith("This transfer has no trackers on X"))
        assertEquals("Unknown: no tracker has answered yet. The first announce can take a minute.",
            remoteTrackerLines(TrackerFacts(2, 0, 1, 0), "X")[1])
        val builder = RemoteTrackerStatus.Builder()
        repeat(RemoteTrackerStatus.MAX_TRACKERS) { builder.tracker(RemoteTrackerStatus.Outcome.WORKING) }
        assertThrows(IllegalArgumentException::class.java) { builder.tracker(RemoteTrackerStatus.Outcome.WORKING) }
    }
}

package io.github.gamesbyian.chunks.rpc

import org.junit.Assert.*
import org.junit.Test

class BitCometInventoryTest {
    private val hash = "a".repeat(40)
    private val zero = "0".repeat(64)
    private val task = """<task><type>BT</type><name>Café &amp; one</name><id>1000</id>
        <size>16384</size><state>running</state><infohash>$hash</infohash><infohash_v2>$zero</infohash_v2>
        <comment>private</comment><trackers><URL>https://private.invalid/announce</URL></trackers></task>"""
    private fun xml(body: String = task, count: Int = 1) =
        "<task_list><total_task_num>$count</total_task_num><running_task_num>1</running_task_num>$body</task_list>"
    private fun parse(value: String) = BitCometInventory.parse(value.toByteArray())

    @Test fun optionalTrafficAndProgressAreIndependentAndNeverDefaultToZero() {
        fun withCounters(bytes: String, progress: String) = parse(xml(task.replace("</task>",
            "<bytes_downloaded>$bytes</bytes_downloaded><progress_permillage>$progress</progress_permillage></task>")))
            .tasks.single()
        assertNull(parse(xml()).tasks.single().progressPermille)
        assertNull(parse(xml()).tasks.single().downloadedBytes)
        assertEquals(0, withCounters("0", "0").progressPermille)
        assertEquals(345, withCounters("9223372036854775808", "345").progressPermille)
        assertEquals(32768L, withCounters("32768", "1001").downloadedBytes)
        assertNull(withCounters("12", "1001").progressPermille)
        assertNull(withCounters("-1", "1000").downloadedBytes)
    }

    @Test fun exactReportedTaskAndNoOtherDetails() {
        val result = parse(xml(task + "<task><type>HTTP</type><id>1001</id></task>", 2))
        assertEquals(1, result.others)
        val row = result.tasks.single()
        assertEquals("Café & one", row.name)
        assertEquals(16384L, row.size)
        assertEquals(hash, row.hash)
        assertTrue(row.running)
        assertFalse(row.toString().contains(hash))
        assertFalse(parse(xml(task.replace("running", "other"))).tasks.single().running)
    }

    @Test fun rejectIncompleteAndAmbiguousLists() {
        for (bad in listOf(xml(task, 2), xml(task + task, 2), xml(task + task.replace("1000", "999"), 2),
            xml(task.replace(zero, "f".repeat(64))), xml(task.replace(hash, "0".repeat(40))),
            xml(task.replace("16384", "-9")), xml(task.replace("</name>", "</name><name>second</name>")),
            xml(task.replace("Café", "&#x202E;")), xml(task.replace("BT", "unknown")),
            xml(task.replace("<id>", "<id><id>1</id>")), xml(task.replace("Café", "a".repeat(2049))),
            xml(task.repeat(257), 257), xml().dropLast(2), "<!DOCTYPE task_list>" + xml())) {
            val failure = assertThrows(Exception::class.java) { parse(bad) }
            assertFalse(failure.message.orEmpty().contains("private"))
        }
        assertThrows(Exception::class.java) { BitCometInventory.parse(byteArrayOf(0xff.toByte())) }
        assertThrows(Exception::class.java) { BitCometInventory.parse(ByteArray(524289)) }
    }

    @Test fun requireAnOriginWithoutUserDataOrPath() {
        for (bad in listOf("http://host.invalid/", "https://host.invalid/panel", "https://user@host.invalid",
            "https://host.invalid/?x", "https://host.invalid/#x", "https://host.invalid:65536"))
            assertThrows(Exception::class.java) { BitCometInventory.endpoint(bad) }
        assertEquals("https://host.invalid:8080/panel/task_list_xml",
            BitCometInventory.endpoint("https://host.invalid:8080/").toString())
    }
}

package io.github.gamesbyian.chunks

import java.net.InetAddress
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class MonitStatusTest {
    private fun sample(status: String, running: Boolean, name: String = "aria2-main"): String = buildString {
        fun field(label: String, value: String) {
            appendLine("  " + label.padEnd(29) + value)
        }
        appendLine("Monit 5.34.3 uptime: 0m\n")
        appendLine("\u001b[1;36mProcess '$name'\u001b[0m")
        field("status", "\u001b[0;92m$status\u001b[0m")
        field("monitoring status", "Monitored")
        field("monitoring mode", "passive")
        field("on reboot", "start")
        if (running) {
            field("pid", "5727")
            field("cpu", "0.0%")
            field("memory", "0.1% [12.6 MB]")
            field("security attribute", "private-synthetic")
        }
        field("data collected", "Sun, 20 Dec 2026 09:12:23")
    }

    @Test fun requiresOneExactMonitoredProcessAndSeparatesUnknownFromMissing() {
        val ok = sample("OK", true)
        val parsed = MonitStatus.parse("aria2-main", ok)
        assertTrue(parsed.contains("Running") && parsed.contains("0.1%") && parsed.contains("09:12:23"))
        assertFalse(parsed.contains("private-synthetic"))
        assertTrue(MonitStatus.parse("aria2-main", sample("Does not exist", false)).contains("Process not found"))
        for (body in listOf(sample("OK", false), ok.replace("Monitored", "Not monitored"), sample("Failed", true)))
            assertTrue(MonitStatus.parse("aria2-main", body).contains("Unknown"))
        for (body in listOf(ok + ok, ok.replace("5.34.3", "6.0"), ok.replace("aria2-main", "aria2-other"),
            ok.replace("Process", "System"), ok.substringBefore("data collected")))
            assertThrows(IllegalArgumentException::class.java) { MonitStatus.parse("aria2-main", body) }
    }

    @Test fun namedHostChecksOnlyPresentMatchingNumericFields() {
        fun report(kind: MonitStatus.Check, vararg fields: Pair<String, String>): String {
            val body = sample("OK", false).replace("Process", kind.name)
            val rows = fields.joinToString("") { (key, value) -> "  " + key.padEnd(29) + value + "\n" }
            return MonitStatus.parse("aria2-main", body.replace("  data collected", rows + "  data collected"), kind)
        }
        val host = report(MonitStatus.Check.System, "load average" to "[0.03] [0.03] [0.00]",
            "memory usage" to "684.9 MB [3.8%]", "swap usage" to "private-synthetic")
        assertTrue(host.contains("684.9 MB") && host.contains("[0.03]") && host.contains("Swap used · unknown"))
        assertFalse(host.contains("private-synthetic"))
        val volume = report(MonitStatus.Check.Filesystem, "space total" to "31.5 GB (reserved for root)",
            "space free for non superuser" to "29.7 GB [94.5%]", "filesystem flags" to "private-synthetic")
        assertTrue(volume.contains("31.5 GB") && volume.contains("29.7 GB") && volume.contains("quota unknown"))
        assertFalse(volume.contains("private-synthetic"))
        val link = report(MonitStatus.Check.Network, "download bytes" to "0 B/s", "upload bytes" to "3.4 kB/s")
        assertTrue(link.contains("0 B/s") && link.contains("3.4 kB/s") && link.contains("Link · unknown"))
        assertThrows(IllegalArgumentException::class.java) {
            MonitStatus.parse("aria2-main", sample("OK", true), MonitStatus.Check.Network)
        }
    }

    @Test fun oneChallengeOnExactPinnedServiceWithNoForwardingOrRevokedCredentialUse() {
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        for (case in listOf("ok", "redirect", "withdraw", "realm", "denied", "wrong", "injection", "http")) {
            val calls = mutableListOf<Boolean>()
            var active = true
            val transport = object : TorrentLinkTransport {
                override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Unexpected GET")
                override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                       headers: Map<String, String>, current: () -> Boolean): TorrentLinkHop {
                    assertEquals("https://example.org/monitor/_status?service=aria2-main", uri.toString())
                    assertEquals(listOf(ip), addresses)
                    val signed = "Authorization" in headers
                    if (signed) assertEquals("Basic dTpw", headers["Authorization"])
                    calls += signed
                    if (case == "withdraw") active = false
                    return object : TorrentLinkHop {
                        override val status = when {
                            case == "redirect" -> 302
                            !signed || case == "denied" -> 401
                            else -> 200
                        }
                        override val contentLength = -1L
                        override fun header(name: String) = if (name == "Content-Type") "text/plain"
                            else if (case == "realm") "Basic realm=\"other\"" else "Basic realm=\"monit\""
                        override fun body() = sample("OK", true, if (case == "wrong") "other" else "aria2-main").byteInputStream()
                        override fun close() = Unit
                    }
                }
            }
            val result = runCatching {
                MonitStatus({ listOf(ip) }, transport).read(
                    if (case == "http") "http://example.org" else "https://example.org/monitor/",
                    if (case == "injection") "aria2-main&action=stop" else "aria2-main", "u", "p") { active }
            }
            assertEquals(case, case == "ok", result.isSuccess)
            assertEquals(case, when (case) {
                "injection", "http" -> emptyList()
                "redirect", "withdraw", "realm" -> listOf(false)
                else -> listOf(false, true)
            }, calls)
        }
    }
}

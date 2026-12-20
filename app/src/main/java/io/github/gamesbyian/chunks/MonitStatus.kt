package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.HttpRpcAuthorization
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.readAtMost
import java.net.InetAddress
import java.net.URI

/** Monit 5.34.3 text status filters to one service. Its XML output ignores that filter. */
internal class MonitStatus(
    private val resolve: (String) -> List<InetAddress> = defaultTorrentLinkResolver(WebTraffic.MONIT),
    private val transport: TorrentLinkTransport = defaultTorrentLinkTransport(WebTraffic.MONIT)
) {
    enum class Check { Process, System, Filesystem, Network }

    fun read(address: String, service: String, user: String, password: String, kind: Check = Check.Process, current: () -> Boolean): String {
        val root = URI(address.trim())
        require(root.scheme == "https" && root.host != null && root.rawUserInfo == null &&
            root.port != 0 && root.port <= 65535 && root.rawQuery == null && root.rawFragment == null &&
            root.rawPath.matches(Regex("(/[a-zA-Z0-9_-]+)*/?")))
        require(service.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")))
        require(user.isNotBlank() && password.isNotEmpty() && password.none(Char::isISOControl))
        val uri = URI(root.toASCIIString().trimEnd('/') + "/_status?service=$service")
        check(current())
        val pins = resolve(uri.host)
        check(pins.isNotEmpty() && pins.all(TorrentLinkAddressPolicy::allowed) && current())
        val headers = mapOf("Accept" to "text/plain", "Cache-Control" to "no-cache")
        val auth = transport.getSigned(uri, pins, 8000, headers, current).use {
            val challenge = it.header("WWW-Authenticate")
            check(it.status == 401 && challenge == "Basic realm=\"monit\"" && current())
            HttpRpcAuthorization.fromChallenge(listOf(challenge), RemoteCredentials(address, user, password),
                "GET", uri.rawPath + "?" + uri.rawQuery)
        }
        check(current())
        return transport.getSigned(uri, pins, 8000, headers + ("Authorization" to auth), current).use {
            check(it.status == 200 && it.contentLength <= 32768 && current() &&
                it.header("Content-Type")?.substringBefore(';')?.trim() == "text/plain")
            val bytes = it.body().use { input -> input.readAtMost(32769) }
            check(bytes.size <= 32768 && current())
            val report = parse(service, bytes.decodeToString(throwOnInvalidSequence = true), kind)
            check(current())
            "$root · $service\n$report"
        }
    }

    companion object {
        private val color = Regex("\u001B\\[[0-9;]{1,12}m")
        private val percent = Regex("[0-9]{1,5}(?:[.][0-9]{1,3})?%")
        private val collected = Regex("[A-Za-z]{3}, [ 0-9][0-9] [A-Za-z]{3} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2}")

        // Keep only numeric readings. Mount flags and other host details can contain private paths.
        private fun hostMetrics(kind: Check, fields: Map<String, String>): String {
            val size = "[0-9]{1,15}(?:[.][0-9]{1,3})? [kKMGTPE]?B"
            val usage = "$size \\[[0-9]{1,3}(?:[.][0-9]{1,3})?%\\]"
            fun value(key: String, pattern: String) = fields[key]?.takeIf { it.matches(Regex(pattern)) } ?: "unknown"
            return when (kind) {
                Check.System -> {
                    val load = value("load average", """\[[0-9.]{1,12}] \[[0-9.]{1,12}] \[[0-9.]{1,12}]""")
                    "Load average · $load\nMemory used · ${value("memory usage", usage)}\n" +
                        "Swap used · ${value("swap usage", usage)}"
                }
                Check.Filesystem -> {
                    val total = fields["space total"]?.substringBefore(" (")?.takeIf { it.matches(Regex(size)) } ?: "unknown"
                    "Filesystem total · $total\nFree for ordinary users · ${value("space free for non superuser", usage)}\n" +
                        "Total free · ${value("space free total", usage)}\nAccount quota unknown."
                }
                Check.Network -> "Download · ${value("download bytes", "$size/s")}\n" +
                    "Upload · ${value("upload bytes", "$size/s")}\nLink · ${value("link", "[0-9]{1,19} errors?")}"
                Check.Process -> error("Process uses its own status fields")
            }
        }

        internal fun parse(service: String, body: String, kind: Check = Check.Process): String {
            val lines = body.replace(color, "").trimEnd().lines()
            require(lines.size >= 6 && lines.first().startsWith("Monit 5.34.3 uptime: ") &&
                lines[1].isEmpty() && lines[2] == "$kind '$service'")
            val fields = mutableMapOf<String, String>()
            for (line in lines.drop(3)) {
                require(line.startsWith("  ") && line.length > 31 && line.none(Char::isISOControl))
                val key = line.substring(2, 31).trim()
                require(fields.put(key, line.substring(31).trim()) == null)
            }
            val time = requireNotNull(fields["data collected"]?.takeIf(collected::matches))
            val monitored = fields["monitoring status"] == "Monitored"
            if (kind != Check.Process) {
                val state = when {
                    !monitored -> "Unknown"
                    fields["status"] == "OK" -> "OK"
                    fields["status"].isNullOrBlank() || fields["status"] == "Initializing" -> "Unknown"
                    else -> "Check monitor"
                }
                return "Monit 5.34.3 · $kind · $state\nCollected $time (monitor clock)\n" +
                    hostMetrics(kind, if (monitored) fields else emptyMap())
            }
            val running = monitored && fields["status"] == "OK" && (fields["pid"]?.toLongOrNull() ?: 0L) > 0
            val state = when {
                running -> "Running"
                monitored && fields["status"] == "Does not exist" && "pid" !in fields -> "Process not found"
                else -> "Unknown"
            }
            fun metric(name: String) = fields[name]?.substringBefore(' ')?.takeIf { running && percent.matches(it) } ?: "unknown"
            return "Monit 5.34.3 reported: $state\nCollected $time (monitor clock)\n" +
                "Process CPU: ${metric("cpu")} · Memory: ${metric("memory")}"
        }
    }
}

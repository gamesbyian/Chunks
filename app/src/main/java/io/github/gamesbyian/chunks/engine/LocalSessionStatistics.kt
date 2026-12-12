package io.github.gamesbyian.chunks.engine

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.libtorrent4j.LibTorrent
import org.libtorrent4j.StatsMetric

/** One request consumes the next periodic stats alert of this session. Never retain the native alert. */
internal class LocalSessionStatistics {
    private class Request(val indexes: Map<String, Int>) {
        val response = CompletableDeferred<List<String>?>()
    }

    @Volatile private var closed = false
    private val pending = AtomicReference<Request?>()

    suspend fun read(): List<String>? {
        if (closed) return null
        val metrics = LibTorrent.sessionStatsMetrics()
        if (metrics.isEmpty() || metrics.size > 4096 ||
            metrics.map { it.valueIndex }.toSet() != metrics.indices.toSet() ||
            metrics.map { it.name }.distinct().size != metrics.size) return null
        val indexes = metrics.filter {
            it.type == when (it.name) {
                in totals -> StatsMetric.TYPE_COUNTER
                in gauges -> StatsMetric.TYPE_GAUGE
                else -> return@filter false
            }
        }.associate { it.name to it.valueIndex }
        if (indexes.isEmpty()) return null
        val request = Request(indexes)
        if (!pending.compareAndSet(null, request)) return null
        return try {
            if (closed) null else withTimeoutOrNull(4_000) { request.response.await() }
        } finally {
            pending.compareAndSet(request, null)
        }
    }

    /** The alert thread must never acquire the engine monitor, even on close. */
    fun deliver(value: (Int) -> Long) {
        val request = pending.getAndSet(null) ?: return
        val rows = try {
            report(request.indexes.mapValues { value(it.value) })
        } catch (_: Exception) {
            null
        }
        request.response.complete(rows)
    }

    fun close() {
        closed = true
        pending.getAndSet(null)?.response?.complete(null)
    }

    companion object {
        private val totals = linkedMapOf(
            "net.recv_bytes" to "Received bytes including protocol",
            "net.recv_payload_bytes" to "Received payload bytes",
            "net.recv_ip_overhead_bytes" to "Estimated incoming IP overhead bytes",
            "net.sent_bytes" to "Sent bytes including protocol",
            "net.sent_payload_bytes" to "Sent payload bytes",
            "net.sent_ip_overhead_bytes" to "Estimated outgoing IP overhead bytes",
            "net.recv_failed_bytes" to "Failed hash check bytes",
            "net.recv_redundant_bytes" to "Redundant bytes received",
            "net.recv_tracker_bytes" to "Tracker bytes received",
            "net.sent_tracker_bytes" to "Tracker bytes sent",
            "dht.dht_bytes_in" to "DHT bytes received",
            "dht.dht_bytes_out" to "DHT bytes sent",
            "peer.disconnected_peers" to "Peer disconnections",
            "peer.connect_timeouts" to "Connection timeouts",
            "peer.connrefused_peers" to "Connections refused",
            "peer.connreset_peers" to "Connections reset",
            "peer.banned_for_hash_failure" to "Peer bans for hash failures",
            "disk.file_pool_hits" to "File pool hits",
            "disk.file_pool_misses" to "File pool misses"
        )
        private val gauges = linkedMapOf(
            "peer.num_peers_connected" to "Connected peers",
            "peer.num_tcp_peers" to "TCP peers",
            "peer.num_utp_peers" to "µTP peers",
            "peer.num_ssl_peers" to "SSL peers",
            "dht.dht_nodes" to "DHT nodes",
            "tracker.num_queued_tracker_announces" to "Queued tracker announces",
            "disk.queued_disk_jobs" to "Queued disk jobs",
            "disk.blocked_disk_jobs" to "Blocked disk jobs",
            "disk.queued_write_bytes" to "Queued write bytes",
            "disk.file_pool_size" to "File pool size"
        )

        fun report(sample: Map<String, Long>): List<String> = buildList {
            fun group(title: String, fields: Map<String, String>) {
                add(title)
                for ((name, label) in fields) {
                    val observed = sample[name]?.takeIf { it >= 0 }?.toString() ?: "unavailable"
                    add("$label · $observed")
                }
            }
            add("This device · One engine sample across all transfers")
            add("Values can overlap. All readings are counts or bytes.")
            group("Totals since engine start · reset on restart", totals)
            group("At sample time", gauges)
        }
    }
}

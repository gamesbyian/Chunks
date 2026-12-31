package io.github.gamesbyian.chunks.engine

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.libtorrent4j.LibTorrent
import org.libtorrent4j.StatsMetric

/** A request consumes one or two successive stats alerts of this session. Never retain the native alert. */
internal class LocalSessionStatistics {
    private class Request(val indexes: Map<String, Int>, val compare: Boolean) {
        var first: Frame? = null
        val response = CompletableDeferred<Frame?>()
    }

    @Volatile private var closed = false
    private val pending = AtomicReference<Request?>()

    internal class Frame(val timestamp: Long, val observed: Long, val values: Map<String, Long>)

    suspend fun read(): Report? = read(false)
    suspend fun measure(): Report? = read(true)

    private suspend fun read(compare: Boolean): Report? {
        if (closed) return null
        val observed = metricIndexes ?: return null
        val indexes = if (compare) observed.interval else observed.snapshot
        if (indexes.isEmpty()) return null
        val request = Request(indexes, compare)
        if (!pending.compareAndSet(null, request)) return null
        return try {
            if (closed) return null
            val frame = withTimeoutOrNull(4_000) { request.response.await() } ?: return null
            if (closed) return null
            if (compare) request.first?.let { interval(it, frame) } else report(frame.values)
        } finally {
            pending.compareAndSet(request, null)
        }
    }

    /** The alert thread must never acquire the engine monitor, even on close. */
    fun deliver(timestamp: Long = 0L, value: (Int) -> Long) {
        val request = pending.get() ?: return
        val frame = try {
            Frame(timestamp, System.nanoTime(), request.indexes.mapValues { value(it.value) })
        } catch (_: Exception) {
            null
        }
        if (frame != null && request.compare && request.first == null) {
            request.first = frame
            return
        }
        if (pending.compareAndSet(request, null)) request.response.complete(if (closed) null else frame)
    }

    fun close() {
        closed = true
        pending.getAndSet(null)?.response?.complete(null)
    }

    enum class Section { TOTALS, GAUGES, RATES, CONNECTIONS, BLOCKS }
    class Group(val section: Section, val lines: List<String>)
    class Report(val groups: List<Group>) {
        fun lines(): Sequence<String> = groups.asSequence().flatMap { it.lines.asSequence() }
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
        private val rates = totals.filterKeys { it.endsWith("_bytes") || it.startsWith("dht.") }
        const val TRANSPORT_HEADING = "Connections and µTP packets during the same interval · Counts can overlap."
        private val transport = linkedMapOf(
            "peer.incoming_connections" to "Incoming connections",
            "peer.connection_attempts" to "Peer connection attempts",
            "peer.error_peers" to "Peer errors",
            "peer.connaborted_peers" to "Connections aborted",
            "peer.addrinuse_peers" to "Address already in use",
            "peer.invalid_arg_peers" to "Invalid argument errors",
            "peer.timeout_peers" to "Peer timeouts",
            "peer.transport_timeout_peers" to "Transport timeouts",
            "peer.notconnected_peers" to "Socket not connected errors",
            "peer.perm_peers" to "Operation not permitted errors",
            "peer.buffer_peers" to "Socket buffer errors",
            "peer.no_access_peers" to "Access denied errors",
            "peer.aborted_peers" to "Aborted operations",
            "peer.uninteresting_peers" to "Uninteresting peer disconnects",
            "peer.error_rc4_peers" to "RC4 peer errors",
            "peer.missed_connection_attempts" to "Missed connection attempts",
            "peer.error_encrypted_peers" to "Encrypted peer errors",
            "utp.utp_packets_in" to "µTP packets received",
            "utp.utp_packets_out" to "µTP packets sent",
            "utp.utp_payload_pkts_in" to "µTP payload packets received",
            "utp.utp_payload_pkts_out" to "µTP payload packets sent",
            "utp.utp_invalid_pkts_in" to "Invalid incoming µTP packets",
            "utp.utp_redundant_pkts_in" to "Redundant incoming µTP packets",
            "utp.utp_timeout" to "µTP timeouts",
        )
        const val SNAPSHOT_HEADING = "At sample time"
        const val REQUEST_HEADING = "Block traffic during the same interval · Message counts and redundant bytes can overlap."
        private val requests = linkedMapOf(
            "ses.num_outgoing_request" to "Block requests sent",
            "ses.num_incoming_piece" to "Block messages received",
            "ses.num_outgoing_cancel" to "Cancellations sent",
            "ses.num_incoming_reject" to "Rejections received",
            "ses.num_incoming_request" to "Block requests received",
            "ses.num_outgoing_piece" to "Block messages sent",
            "ses.num_incoming_cancel" to "Cancellations received",
            "ses.num_outgoing_reject" to "Rejections sent",
            "peer.max_piece_requests" to "Incoming requests over the queue limit",
            "peer.invalid_piece_requests" to "Invalid incoming requests",
            "peer.choked_piece_requests" to "Incoming requests rejected while choked",
            "ses.num_outgoing_hash_request" to "Hash requests sent",
            "ses.num_outgoing_hashes" to "Hash replies sent",
            "ses.num_outgoing_hash_reject" to "Hash rejections sent",
            "ses.waste_piece_timed_out" to "Redundant bytes after timeout",
            "ses.waste_piece_cancelled" to "Redundant bytes after cancellation",
            "ses.waste_piece_unknown" to "Unrecognized redundant bytes",
            "ses.waste_piece_seed" to "Redundant bytes while seeding",
            "ses.waste_piece_end_game" to "Redundant bytes in endgame",
            "ses.waste_piece_closing" to "Redundant bytes while closing"
        )
        private val events = linkedMapOf(
            "peer.disconnected_peers" to "Peer disconnections",
            "peer.error_incoming_peers" to "Incoming connection errors",
            "peer.error_outgoing_peers" to "Outgoing connection errors",
            "peer.error_tcp_peers" to "TCP errors",
            "peer.error_utp_peers" to "µTP errors",
            "peer.connect_timeouts" to "Connection timeouts",
            "peer.connrefused_peers" to "Connections refused",
            "peer.connreset_peers" to "Connections reset",
            "peer.unreachable_peers" to "Unreachable peers",
            "peer.broken_pipe_peers" to "Broken pipes",
            "peer.eof_peers" to "Peer stream ended",
            "peer.too_many_peers" to "Peer limit reached",
            "peer.no_memory_peers" to "Peer memory errors",
            "peer.banned_for_hash_failure" to "Peer bans for hash failures",
            "utp.utp_packet_loss" to "µTP packet losses",
            "utp.utp_packet_resend" to "µTP packets resent",
            "disk.num_read_ops" to "Disk read operations",
            "disk.num_write_ops" to "Disk write operations"
        )

        internal fun interval(first: Frame, last: Frame): Report? {
            if (first.timestamp <= 0 || last.timestamp <= first.timestamp) return null
            val ms = last.timestamp - first.timestamp
            // Discard stale bursts, clock changes and late deliveries, even within the caller timeout.
            val elapsed = (last.observed - first.observed) / 1_000_000L
            if (ms !in 250L..4_000L || elapsed !in (ms - 200)..(ms + 200)) return null
            fun delta(key: String): Long? {
                val a = first.values[key] ?: return null
                val b = last.values[key] ?: return null
                return if (a < 0 || b < a) null else b - a
            }
            fun counts(section: Section, title: String, fields: Map<String, String>) = Group(section, buildList {
                add(title)
                for ((key, label) in fields) add("$label · " + (delta(key)?.toString() ?: "unavailable"))
            })
            val measured = Group(Section.RATES, buildList {
                add("This device · Engine averages over $ms ms across all transfers, rounded down. Counters can overlap and exclude some wire traffic.")
                for ((key, label) in rates) {
                    val bytes = delta(key)
                    val rate = bytes?.takeIf { it <= Long.MAX_VALUE / 1000 }?.let { it * 1000 / ms }
                    add("$label · " + (rate?.let { "$it B/s" } ?: "unavailable"))
                }
                add("Events during the same interval · Counts can overlap. Zero means none observed.")
                for ((key, label) in events) add("$label · " + (delta(key)?.toString() ?: "unavailable"))
            })
            return Report(listOf(measured, counts(Section.CONNECTIONS, TRANSPORT_HEADING, transport),
                counts(Section.BLOCKS, REQUEST_HEADING, requests)))
        }

        private val gauges = linkedMapOf(
            "peer.num_peers_connected" to "Connected peers",
            "ses.num_unchoke_slots" to "Current upload slots",
            "peer.num_peers_up_unchoked" to "Peers using counted slots",
            "peer.num_peers_up_unchoked_all" to "All unchoked peers including exempt peers",
            "peer.num_peers_up_unchoked_optimistic" to "Optimistically unchoked peers",
            "peer.num_tcp_peers" to "TCP peers",
            "peer.num_utp_peers" to "µTP peers",
            "peer.num_peers_half_open" to "Half-open peer connections",
            "peer.num_peers_end_game" to "Peers in endgame",
            "peer.num_peers_up_disk" to "Peers waiting on disk for upload",
            "peer.num_peers_down_disk" to "Peers waiting on disk for download",
            "peer.num_socks5_peers" to "SOCKS5 peers",
            "peer.num_http_proxy_peers" to "HTTP proxy peers",
            "peer.num_i2p_peers" to "I2P peers",
            "peer.num_ssl_socks5_peers" to "SSL over SOCKS5 peers",
            "peer.num_ssl_http_proxy_peers" to "SSL over HTTP proxy peers",
            "peer.num_ssl_utp_peers" to "SSL over µTP peers",
            "peer.num_ssl_peers" to "SSL peers",
            "dht.dht_nodes" to "DHT nodes",
            "tracker.num_queued_tracker_announces" to "Queued tracker announces",
            "disk.queued_disk_jobs" to "Queued disk jobs",
            "disk.blocked_disk_jobs" to "Blocked disk jobs",
            "disk.queued_write_bytes" to "Queued write bytes",
            "disk.file_pool_size" to "File pool size"
        )

        // The packaged binding exposes one library-wide descriptor table, independent of engine sessions.
        // Materialize just the requested indexes once and carry no native references into an alert or report.
        private data class MetricIndexes(val snapshot: Map<String, Int>, val interval: Map<String, Int>)

        private val metricIndexes: MetricIndexes? by lazy {
            val metrics = LibTorrent.sessionStatsMetrics()
            if (metrics.size !in 1..4096) return@lazy null
            val seenIndex = BooleanArray(metrics.size)
            val seenName = HashSet<String>(metrics.size)
            val intervalCounters = rates.keys + events.keys + transport.keys + requests.keys
            val snapshot = mutableMapOf<String, Int>()
            val interval = mutableMapOf<String, Int>()
            for (metric in metrics) {
                val name = metric.name
                val index = metric.valueIndex
                if (index !in seenIndex.indices || seenIndex[index] || !seenName.add(name)) return@lazy null
                seenIndex[index] = true
                val total = name in totals
                val rate = name in intervalCounters
                val gauge = name in gauges
                if (total || rate || gauge) when (metric.type) {
                    StatsMetric.TYPE_COUNTER -> {
                        if (total) snapshot[name] = index
                        if (rate) interval[name] = index
                    }
                    StatsMetric.TYPE_GAUGE -> if (gauge) snapshot[name] = index
                }
            }
            MetricIndexes(snapshot, interval)
        }

        fun report(sample: Map<String, Long>): Report {
            fun fields(labels: Map<String, String>): List<String> = labels.map { (name, label) ->
                val observed = sample[name]?.takeIf { it >= 0 }?.toString() ?: "unavailable"
                "$label · $observed"
            }
            return Report(listOf(
                Group(Section.TOTALS, listOf("This device · One sample across all transfers. Counts and byte totals can overlap.",
                    "Totals since engine start · reset on restart") + fields(totals)),
                Group(Section.GAUGES, listOf(SNAPSHOT_HEADING) + fields(gauges))
            ))
        }
    }
}

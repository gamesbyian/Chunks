package io.github.gamesbyian.chunks.engine

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.libtorrent4j.LibTorrent
import org.libtorrent4j.StatsMetric
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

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
        private val totals by localized { linkedMapOf(
            "net.recv_bytes" to tr("engine.local_session_statistics.received_bytes_including_protocol", "Received bytes including protocol"),
            "net.recv_payload_bytes" to tr("engine.local_session_statistics.received_payload_bytes", "Received payload bytes"),
            "net.recv_ip_overhead_bytes" to tr("engine.local_session_statistics.estimated_incoming_ip_overhead_bytes",
                "Estimated incoming IP overhead bytes"),
            "net.sent_bytes" to tr("engine.local_session_statistics.sent_bytes_including_protocol", "Sent bytes including protocol"),
            "net.sent_payload_bytes" to tr("engine.local_session_statistics.sent_payload_bytes", "Sent payload bytes"),
            "net.sent_ip_overhead_bytes" to tr("engine.local_session_statistics.estimated_outgoing_ip_overhead_bytes",
                "Estimated outgoing IP overhead bytes"),
            "net.recv_failed_bytes" to tr("engine.local_session_statistics.failed_hash_check_bytes", "Failed hash check bytes"),
            "net.recv_redundant_bytes" to tr("engine.local_session_statistics.redundant_bytes_received", "Redundant bytes received"),
            "net.recv_tracker_bytes" to tr("engine.local_session_statistics.tracker_bytes_received", "Tracker bytes received"),
            "net.sent_tracker_bytes" to tr("engine.local_session_statistics.tracker_bytes_sent", "Tracker bytes sent"),
            "dht.dht_bytes_in" to tr("engine.local_session_statistics.dht_bytes_received", "DHT bytes received"),
            "dht.dht_bytes_out" to tr("engine.local_session_statistics.dht_bytes_sent", "DHT bytes sent"),
            "peer.disconnected_peers" to tr("engine.local_session_statistics.peer_disconnections", "Peer disconnections"),
            "peer.connect_timeouts" to tr("engine.local_session_statistics.connection_timeouts", "Connection timeouts"),
            "peer.connrefused_peers" to tr("engine.local_session_statistics.connections_refused", "Connections refused"),
            "peer.connreset_peers" to tr("engine.local_session_statistics.connections_reset", "Connections reset"),
            "peer.banned_for_hash_failure" to tr("engine.local_session_statistics.peer_bans_for_hash_failures",
                "Peer bans for hash failures"),
            "disk.file_pool_hits" to tr("engine.local_session_statistics.file_pool_hits", "File pool hits"),
            "disk.file_pool_misses" to tr("engine.local_session_statistics.file_pool_misses", "File pool misses")
        ) }
        private val rates = totals.filterKeys { it.endsWith("_bytes") || it.startsWith("dht.") }
        val TRANSPORT_HEADING: String get() = tr("engine.local_session_statistics.connections_and_tp_packets_during_the_same",
            "Connections and µTP packets during the same interval · Counts can overlap.")
        private val transport by localized { linkedMapOf(
            "peer.incoming_connections" to tr("common.incoming_connections", "Incoming connections"),
            "peer.connection_attempts" to tr("engine.local_session_statistics.peer_connection_attempts", "Peer connection attempts"),
            "peer.error_peers" to tr("engine.local_session_statistics.peer_errors", "Peer errors"),
            "peer.connaborted_peers" to tr("engine.local_session_statistics.connections_aborted", "Connections aborted"),
            "peer.addrinuse_peers" to tr("engine.local_session_statistics.address_already_in_use", "Address already in use"),
            "peer.invalid_arg_peers" to tr("engine.local_session_statistics.invalid_argument_errors", "Invalid argument errors"),
            "peer.timeout_peers" to tr("engine.local_session_statistics.peer_timeouts", "Peer timeouts"),
            "peer.transport_timeout_peers" to tr("engine.local_session_statistics.transport_timeouts", "Transport timeouts"),
            "peer.notconnected_peers" to tr("engine.local_session_statistics.socket_not_connected_errors", "Socket not connected errors"),
            "peer.perm_peers" to tr("engine.local_session_statistics.operation_not_permitted_errors", "Operation not permitted errors"),
            "peer.buffer_peers" to tr("engine.local_session_statistics.socket_buffer_errors", "Socket buffer errors"),
            "peer.no_access_peers" to tr("engine.local_session_statistics.access_denied_errors", "Access denied errors"),
            "peer.aborted_peers" to tr("engine.local_session_statistics.aborted_operations", "Aborted operations"),
            "peer.uninteresting_peers" to tr("engine.local_session_statistics.uninteresting_peer_disconnects",
                "Uninteresting peer disconnects"),
            "peer.error_rc4_peers" to tr("engine.local_session_statistics.rc4_peer_errors", "RC4 peer errors"),
            "peer.missed_connection_attempts" to tr("engine.local_session_statistics.missed_connection_attempts",
                "Missed connection attempts"),
            "peer.error_encrypted_peers" to tr("engine.local_session_statistics.encrypted_peer_errors", "Encrypted peer errors"),
            "utp.utp_packets_in" to tr("engine.local_session_statistics.tp_packets_received", "µTP packets received"),
            "utp.utp_packets_out" to tr("engine.local_session_statistics.tp_packets_sent", "µTP packets sent"),
            "utp.utp_payload_pkts_in" to tr("engine.local_session_statistics.tp_payload_packets_received", "µTP payload packets received"),
            "utp.utp_payload_pkts_out" to tr("engine.local_session_statistics.tp_payload_packets_sent", "µTP payload packets sent"),
            "utp.utp_invalid_pkts_in" to tr("engine.local_session_statistics.invalid_incoming_tp_packets", "Invalid incoming µTP packets"),
            "utp.utp_redundant_pkts_in" to tr("engine.local_session_statistics.redundant_incoming_tp_packets",
                "Redundant incoming µTP packets"),
            "utp.utp_timeout" to tr("engine.local_session_statistics.tp_timeouts", "µTP timeouts"),
        ) }
        val SNAPSHOT_HEADING: String get() = tr("engine.local_session_statistics.at_sample_time", "At sample time")
        val REQUEST_HEADING: String get() = tr("engine.local_session_statistics.block_traffic_during_the_same_interval_message",
            "Block traffic during the same interval · Message counts and redundant bytes can overlap.")
        private val requests by localized { linkedMapOf(
            "ses.num_outgoing_request" to tr("engine.local_session_statistics.block_requests_sent", "Block requests sent"),
            "ses.num_incoming_piece" to tr("engine.local_session_statistics.block_messages_received", "Block messages received"),
            "ses.num_outgoing_cancel" to tr("engine.local_session_statistics.cancellations_sent", "Cancellations sent"),
            "ses.num_incoming_reject" to tr("engine.local_session_statistics.rejections_received", "Rejections received"),
            "ses.num_incoming_request" to tr("engine.local_session_statistics.block_requests_received", "Block requests received"),
            "ses.num_outgoing_piece" to tr("engine.local_session_statistics.block_messages_sent", "Block messages sent"),
            "ses.num_incoming_cancel" to tr("engine.local_session_statistics.cancellations_received", "Cancellations received"),
            "ses.num_outgoing_reject" to tr("engine.local_session_statistics.rejections_sent", "Rejections sent"),
            "peer.max_piece_requests" to tr("engine.local_session_statistics.incoming_requests_over_the_queue_limit",
                "Incoming requests over the queue limit"),
            "peer.invalid_piece_requests" to tr("engine.local_session_statistics.invalid_incoming_requests", "Invalid incoming requests"),
            "peer.choked_piece_requests" to tr("engine.local_session_statistics.incoming_requests_rejected_while_choked",
                "Incoming requests rejected while choked"),
            "ses.num_outgoing_hash_request" to tr("engine.local_session_statistics.hash_requests_sent", "Hash requests sent"),
            "ses.num_outgoing_hashes" to tr("engine.local_session_statistics.hash_replies_sent", "Hash replies sent"),
            "ses.num_outgoing_hash_reject" to tr("engine.local_session_statistics.hash_rejections_sent", "Hash rejections sent"),
            "ses.waste_piece_timed_out" to tr("engine.local_session_statistics.redundant_bytes_after_timeout",
                "Redundant bytes after timeout"),
            "ses.waste_piece_cancelled" to tr("engine.local_session_statistics.redundant_bytes_after_cancellation",
                "Redundant bytes after cancellation"),
            "ses.waste_piece_unknown" to tr("engine.local_session_statistics.unrecognized_redundant_bytes", "Unrecognized redundant bytes"),
            "ses.waste_piece_seed" to tr("engine.local_session_statistics.redundant_bytes_while_seeding", "Redundant bytes while seeding"),
            "ses.waste_piece_end_game" to tr("engine.local_session_statistics.redundant_bytes_in_endgame", "Redundant bytes in endgame"),
            "ses.waste_piece_closing" to tr("engine.local_session_statistics.redundant_bytes_while_closing",
                "Redundant bytes while closing")
        ) }
        private val events by localized { linkedMapOf(
            "peer.disconnected_peers" to tr("engine.local_session_statistics.peer_disconnections", "Peer disconnections"),
            "peer.error_incoming_peers" to tr("engine.local_session_statistics.incoming_connection_errors", "Incoming connection errors"),
            "peer.error_outgoing_peers" to tr("engine.local_session_statistics.outgoing_connection_errors", "Outgoing connection errors"),
            "peer.error_tcp_peers" to tr("engine.local_session_statistics.tcp_errors", "TCP errors"),
            "peer.error_utp_peers" to tr("engine.local_session_statistics.tp_errors", "µTP errors"),
            "peer.connect_timeouts" to tr("engine.local_session_statistics.connection_timeouts", "Connection timeouts"),
            "peer.connrefused_peers" to tr("engine.local_session_statistics.connections_refused", "Connections refused"),
            "peer.connreset_peers" to tr("engine.local_session_statistics.connections_reset", "Connections reset"),
            "peer.unreachable_peers" to tr("engine.local_session_statistics.unreachable_peers", "Unreachable peers"),
            "peer.broken_pipe_peers" to tr("engine.local_session_statistics.broken_pipes", "Broken pipes"),
            "peer.eof_peers" to tr("engine.local_session_statistics.peer_stream_ended", "Peer stream ended"),
            "peer.too_many_peers" to tr("engine.local_session_statistics.peer_limit_reached", "Peer limit reached"),
            "peer.no_memory_peers" to tr("engine.local_session_statistics.peer_memory_errors", "Peer memory errors"),
            "peer.banned_for_hash_failure" to tr("engine.local_session_statistics.peer_bans_for_hash_failures",
                "Peer bans for hash failures"),
            "utp.utp_packet_loss" to tr("engine.local_session_statistics.tp_packet_losses", "µTP packet losses"),
            "utp.utp_packet_resend" to tr("engine.local_session_statistics.tp_packets_resent", "µTP packets resent"),
            "disk.num_read_ops" to tr("engine.local_session_statistics.disk_read_operations", "Disk read operations"),
            "disk.num_write_ops" to tr("engine.local_session_statistics.disk_write_operations", "Disk write operations")
        ) }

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
                add(tr("engine.local_session_statistics.this_device_engine_averages_over_ms_across",
                    "This device · Engine averages over {ms} ms across all transfers, rounded down. Counters can overlap and exclude " +
                    "some wire traffic.",
                    ms))
                for ((key, label) in rates) {
                    val bytes = delta(key)
                    val rate = bytes?.takeIf { it <= Long.MAX_VALUE / 1000 }?.let { it * 1000 / ms }
                    add("$label · " + (rate?.let { "$it B/s" } ?: "unavailable"))
                }
                add(tr("engine.local_session_statistics.events_during_the_same_interval_counts_can",
                    "Events during the same interval · Counts can overlap. Zero means none observed."))
                for ((key, label) in events) add("$label · " + (delta(key)?.toString() ?: "unavailable"))
            })
            return Report(listOf(measured, counts(Section.CONNECTIONS, TRANSPORT_HEADING, transport),
                counts(Section.BLOCKS, REQUEST_HEADING, requests)))
        }

        private val gauges by localized { linkedMapOf(
            "peer.num_peers_connected" to tr("common.connected_peers", "Connected peers"),
            "ses.num_unchoke_slots" to tr("engine.local_session_statistics.current_upload_slots", "Current upload slots"),
            "peer.num_peers_up_unchoked" to tr("engine.local_session_statistics.peers_using_counted_slots", "Peers using counted slots"),
            "peer.num_peers_up_unchoked_all" to tr("engine.local_session_statistics.all_unchoked_peers_including_exempt_peers",
                "All unchoked peers including exempt peers"),
            "peer.num_peers_up_unchoked_optimistic" to tr("engine.local_session_statistics.optimistically_unchoked_peers",
                "Optimistically unchoked peers"),
            "peer.num_tcp_peers" to tr("engine.local_session_statistics.tcp_peers", "TCP peers"),
            "peer.num_utp_peers" to tr("engine.local_session_statistics.tp_peers", "µTP peers"),
            "peer.num_peers_half_open" to tr("engine.local_session_statistics.half_open_peer_connections", "Half-open peer connections"),
            "peer.num_peers_end_game" to tr("engine.local_session_statistics.peers_in_endgame", "Peers in endgame"),
            "peer.num_peers_up_disk" to tr("engine.local_session_statistics.peers_waiting_on_disk_for_upload",
                "Peers waiting on disk for upload"),
            "peer.num_peers_down_disk" to tr("engine.local_session_statistics.peers_waiting_on_disk_for_download",
                "Peers waiting on disk for download"),
            "peer.num_socks5_peers" to "SOCKS5 peers",
            "peer.num_http_proxy_peers" to tr("engine.local_session_statistics.http_proxy_peers", "HTTP proxy peers"),
            "peer.num_i2p_peers" to "I2P peers",
            "peer.num_ssl_socks5_peers" to tr("engine.local_session_statistics.ssl_over_socks5_peers", "SSL over SOCKS5 peers"),
            "peer.num_ssl_http_proxy_peers" to tr("engine.local_session_statistics.ssl_over_http_proxy_peers", "SSL over HTTP proxy peers"),
            "peer.num_ssl_utp_peers" to tr("engine.local_session_statistics.ssl_over_tp_peers", "SSL over µTP peers"),
            "peer.num_ssl_peers" to tr("engine.local_session_statistics.ssl_peers", "SSL peers"),
            "dht.dht_nodes" to tr("engine.local_session_statistics.dht_nodes", "DHT nodes"),
            "tracker.num_queued_tracker_announces" to tr("engine.local_session_statistics.queued_tracker_announces",
                "Queued tracker announces"),
            "disk.queued_disk_jobs" to tr("engine.local_session_statistics.queued_disk_jobs", "Queued disk jobs"),
            "disk.blocked_disk_jobs" to tr("engine.local_session_statistics.blocked_disk_jobs", "Blocked disk jobs"),
            "disk.queued_write_bytes" to tr("engine.local_session_statistics.queued_write_bytes", "Queued write bytes"),
            "disk.file_pool_size" to tr("engine.local_session_statistics.file_pool_size", "File pool size")
        ) }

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
                Group(Section.TOTALS, listOf(tr("engine.local_session_statistics.this_device_one_sample_across_all_transfers",
                    "This device · One sample across all transfers. Counts and byte totals can overlap."),
                    tr("engine.local_session_statistics.totals_since_engine_start_reset_on_restart",
                        "Totals since engine start · reset on restart")) + fields(totals)),
                Group(Section.GAUGES, listOf(SNAPSHOT_HEADING) + fields(gauges))
            ))
        }
    }
}

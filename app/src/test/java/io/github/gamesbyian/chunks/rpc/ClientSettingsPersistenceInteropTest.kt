package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.File
import java.math.BigDecimal
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Whether each client-wide setting family survives a REAL daemon restart. Before the restart one
 * distinctive verified change per family is made through the production editors; after it, each
 * family is read back and reported as persisted or live-only, then the original observation is
 * restored exactly. This measures persistence; it asserts only that every change and restore is
 * verified, so a live-only family is evidence, not a failure.
 *
 * Manual rig only: set CHUNKS_SETTINGS_RESTART_SIGNAL_DIR and run
 * `tools/interop/restart_daemons_on_signal.sh <dir>` beside it. Disposable loopback daemons only.
 */
class ClientSettingsPersistenceInteropTest {
    private sealed interface Family {
        val name: String
        suspend fun change(): Boolean
        suspend fun survived(): Boolean?
        suspend fun restore()
    }

    @Test fun reportWhichSettingFamiliesSurviveADaemonRestart(): Unit = runBlocking {
        val signals = System.getenv("CHUNKS_SETTINGS_RESTART_SIGNAL_DIR").orEmpty()
        assumeTrue(signals.isNotBlank())
        val kinds = RemoteBackendKind.entries.filter { env(it, "URL").isNotBlank() && env(it, "PASS").isNotBlank() }
        assumeTrue(kinds.isNotEmpty())
        kinds.forEach { require(java.net.URI(env(it, "URL")).host == "127.0.0.1") { "Disposable loopback daemons only" } }
        // The SAME client instance is not reused across the restart: Deluge's Web UI drops its daemon
        // connection, and exact routing correctly refuses until a fresh client connects the slot again.
        val holders = kinds.associateWith { Holder(client(it)) }
        val families = kinds.associateWith { families(requireNotNull(holders[it])) }
        for ((kind, list) in families) for (family in list)
            assertTrue("${kind.name} ${family.name} change verified", family.change())
        File(signals, "ready").writeText(kinds.joinToString(","))
        val deadline = System.currentTimeMillis() + 300_000
        while (!File(signals, "restarted").exists()) {
            check(System.currentTimeMillis() < deadline) { "No restart signal" }
            delay(500)
        }
        for (kind in kinds) requireNotNull(holders[kind]).client = client(kind)
        for ((kind, list) in families) for (family in list) {
            var survived: Boolean? = null
            for (attempt in 0 until 60) { // The daemon may still be coming back: reads only, bounded.
                survived = runCatching { family.survived() }.getOrNull()
                if (survived != null) break
                delay(1_000)
            }
            println("CHUNKS_SETTINGS_PERSISTENCE: ${kind.name} family=${family.name} " +
                "after_restart=${when (survived) { true -> "persisted"; false -> "live_only"; null -> "unreadable" }}")
            family.restore()
        }
    }

    private fun env(kind: RemoteBackendKind, name: String) =
        System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()

    private fun client(kind: RemoteBackendKind): TorrentClient {
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        return when (kind) {
            RemoteBackendKind.RTORRENT -> RTorrentClientAdapter(RTorrentRemote(credentials))
            RemoteBackendKind.DELUGE -> RemoteTorrentClients.create(kind, credentials, "c0ffee00c0ffee00c0ffee00c0ffee00")
            else -> RemoteTorrentClients.create(kind, credentials, null)
        }
    }

    /** One family: [read], one [target] change of [field], and the exact restore sequence. */
    private class Edited<S : Any, F : Any, T : Any>(
        override val name: String,
        private val read: suspend () -> S?,
        private val apply: suspend (S, F, T) -> SettingEditOutcome<S>,
        private val field: F,
        private val target: (S) -> T,
        private val satisfied: (S, F, T) -> Boolean,
        private val restoreTargets: (S) -> List<T>
    ) : Family {
        private var original: S? = null
        private var requested: T? = null

        override suspend fun change(): Boolean {
            val before = read() ?: return false
            original = before
            val wanted = target(before)
            requested = wanted
            return apply(before, field, wanted) is SettingEditOutcome.Verified
        }

        override suspend fun survived(): Boolean? = read()?.let { satisfied(it, field, requireNotNull(requested)) }

        override suspend fun restore() {
            val before = requireNotNull(original)
            for (step in restoreTargets(before)) {
                val current = requireNotNull(read())
                val outcome = apply(current, field, step)
                assertTrue("$name restore $step: $outcome",
                    outcome is SettingEditOutcome.Verified || outcome is SettingEditOutcome.Unchanged)
            }
            assertEquals("$name restored exactly", before, read())
        }
    }

    private class Holder(var client: TorrentClient)

    private suspend fun families(holder: Holder): List<Family> = buildList {
        val client = holder.client
        client.nativeBandwidth()?.let { reviewed ->
            val step = reviewed.nativeStepBytes ?: 1024L
            add(Edited("bandwidth", { holder.client.nativeBandwidth() }, { s, f, t ->
                when (val outcome = ClientBandwidthEditor(holder.client).apply(s, f, t)) {
                    is BandwidthEditOutcome.Verified -> SettingEditOutcome.Verified(outcome.observed)
                    is BandwidthEditOutcome.Unchanged -> SettingEditOutcome.Unchanged(outcome.observed)
                    else -> SettingEditOutcome.Refused(outcome.toString())
                }
            }, BandwidthField.UPLOAD, { s -> BandwidthTarget.Limit((s.upload.bytesPerSecond / step + 53) * step) },
                ClientBandwidthEditor::satisfies) { s ->
                buildList<BandwidthTarget> {
                    if (s.upload.bytesPerSecond > 0) add(BandwidthTarget.Limit(s.upload.bytesPerSecond))
                    if (!s.upload.enabled) add(BandwidthTarget.Unlimited)
                }
            })
        }
        client.nativeQueue()?.let {
            add(Edited("queue", { holder.client.nativeQueue() },
                { s, f, t -> ClientQueueEditor(holder.client).apply(s, f, t) }, QueueField.DOWNLOADS,
                { s -> QueueTarget.Slots(s.downloads.slots.coerceAtLeast(1) + 3) }, ClientQueueEditor::satisfies) { s ->
                buildList<QueueTarget> {
                    if (s.downloads.slots >= 1 || (s.downloads.slots == 0L && s.downloads.limited))
                        add(QueueTarget.Slots(s.downloads.slots))
                    if (!s.downloads.limited) add(QueueTarget.Unlimited)
                }
            })
        }
        client.nativeSeedingLimits()?.takeIf { !it.action.removes && it.ratio != null }?.let {
            add(Edited("seeding_ratio", { holder.client.nativeSeedingLimits() },
                { s, f, t -> ClientSeedingLimitEditor(holder.client).apply(s, f, t) }, SeedingLimitField.RATIO,
                { SeedingLimitTarget.Ratio(BigDecimal("3.25")) }, ClientSeedingLimitEditor::satisfies) { s ->
                val ratio = requireNotNull(s.ratio)
                buildList<SeedingLimitTarget> {
                    if (ratio.value.signum() > 0) add(SeedingLimitTarget.Ratio(ratio.value))
                    if (!ratio.enabled) add(SeedingLimitTarget.Off)
                }
            })
        }
        client.nativeNetwork()?.takeIf { it.peersPerTorrent != null }?.let {
            add(Edited("network_peers", { holder.client.nativeNetwork() },
                { s, f, t -> ClientNetworkEditor(holder.client).apply(s, f, t) }, NetworkField.PEERS_PER_TORRENT,
                { s -> NetworkTarget.Count(requireNotNull(s.peersPerTorrent).count.coerceAtLeast(1) + 7) },
                ClientNetworkEditor::satisfies) { s ->
                val limit = requireNotNull(s.peersPerTorrent)
                listOf(if (limit.limited) NetworkTarget.Count(limit.count) else NetworkTarget.Unlimited)
            })
        }
        client.nativeDownloads()?.let { reviewed ->
            val field = DownloadsField.entries.firstOrNull {
                it != DownloadsField.ADD_PAUSED && ClientDownloadsEditor.valueOf(reviewed, it) != null
            } ?: return@let
            add(Edited("downloads_${field.name.lowercase()}", { holder.client.nativeDownloads() },
                { s, f, t -> ClientDownloadsEditor(holder.client).apply(s, f, t) }, field,
                { s -> !requireNotNull(ClientDownloadsEditor.valueOf(s, field)) },
                { s, f, t -> ClientDownloadsEditor.valueOf(s, f) == t }) { s ->
                listOf(requireNotNull(ClientDownloadsEditor.valueOf(s, field)))
            })
        }
    }
}

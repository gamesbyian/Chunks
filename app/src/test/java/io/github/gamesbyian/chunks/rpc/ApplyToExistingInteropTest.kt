package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.InteropAssignmentStore
import io.github.gamesbyian.chunks.LiveSeedingDryRunSource
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.seeding.ProtocolSeedingPort
import io.github.gamesbyian.chunks.seeding.RateLimit
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingRule
import io.github.gamesbyian.chunks.seeding.SeedingRuleApply
import java.security.SecureRandom
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * MF31 "Apply to existing" on REAL Transmission, qBittorrent and Deluge daemons. A transfer frozen
 * with the default (no cap) is found by the read-only dry run, re-frozen to a saved rule only by an
 * explicit apply, and the ordinary Smart Seeding tick then writes the rule's per-transfer cap once
 * with independent readback. A bystander with another tracker keeps its frozen policy and its cap.
 * Skipped unless CHUNKS_INTEROP_<BACKEND>_URL/_PASS are set. Never prints endpoints or names.
 */
class ApplyToExistingInteropTest {
    private val domain = "apply.chunks-interop.invalid"

    private fun env(kind: RemoteBackendKind, name: String) =
        System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()

    private fun fixture(tracker: String) = SecureRandom().let { random ->
        val bytes = ByteArray(40 * 1024 + 5).also(random::nextBytes)
        TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("chunks-apply-" + System.nanoTime().toString(36),
            listOf(TorrentMetainfoBuilder.Entry(listOf("a.bin"), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf("http://$tracker:1/announce")), pieceLength = 16 * 1024))
    }

    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)

    private fun journey(kind: RemoteBackendKind) = runBlocking {
        assumeTrue("Only with an explicitly configured real client",
            env(kind, "URL").isNotBlank() && env(kind, "PASS").isNotBlank())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val client: TorrentClient = when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            RemoteBackendKind.DELUGE -> DelugeClient(credentials, env(kind, "DAEMON_ID").ifBlank {
                DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() })
            RemoteBackendKind.BIGLYBT, RemoteBackendKind.ARIA2 -> error("Inventory-only client")
            RemoteBackendKind.RTORRENT -> error("rTorrent has no per-transfer upload cap")
        }
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 500)
        val environment = RemoteSeeding.protocolEnvironment("apply-interop-" + kind.name.lowercase())
        val store = InteropAssignmentStore()
        val default = SeedingPolicy()
        val cap = 128_000L
        val rule = SeedingRule("apply", "Apply", true, setOf(domain),
            policy = SeedingPolicy(uploadLimit = RateLimit(cap, RateLimit.Unit.KB)),
            environments = setOf(environment), knownEnvironments = setOf(environment))
        suspend fun tick(rules: List<SeedingRule>) {
            val port = ProtocolSeedingPort(ops, store.epoch() == null)
            SeedingController(port, store).tick(environment, rules, default, System.currentTimeMillis())
        }
        tick(emptyList()) // activation: everything already present stays unmanaged
        val target = fixture(domain)
        val bystander = fixture("other.chunks-interop.invalid")
        try {
            for (fx in listOf(target, bystander))
                assertTrue(ops.add(ClientAddRequest(ClientAddSource.TorrentFile(fx.torrent), null, startNow = false))
                    is ClientOperationOutcome.Verified)
            tick(emptyList()) // both are frozen with the default: no cap
            assertEquals(default, store.get(target.infoHashV1)?.policy)
            assertEquals(0L, client.uploadCapBytesPerSecond(target.infoHashV1))
            val bystanderBefore = store.get(bystander.infoHashV1)

            // The rule is saved now; existing transfers keep the default until explicitly applied.
            tick(listOf(rule))
            assertEquals("a saved rule changes no existing transfer", 0L, client.uploadCapBytesPerSecond(target.infoHashV1))

            val snapshot = requireNotNull(LiveSeedingDryRunSource.collect(
                ProtocolSeedingPort(ops, activationBaseline = false), { true }) { null })
            val plan = SeedingRuleApply.plan(rule, listOf(rule), environment, default, snapshot.transfers, store::get)
            assertEquals("only the matching managed transfer", listOf(target.infoHashV1), plan.changes.map { it.infoHash })
            assertEquals(SeedingRuleApply.Receipt(1, 0, 0), SeedingRuleApply.apply(plan, rule, store))

            tick(listOf(rule))
            assertEquals("the ordinary tick wrote the cap with readback", cap, client.uploadCapBytesPerSecond(target.infoHashV1))
            assertEquals(null, store.get(target.infoHashV1)?.note)
            assertEquals("bystander keeps its frozen policy", bystanderBefore, store.get(bystander.infoHashV1))
            assertEquals("bystander cap untouched", 0L, client.uploadCapBytesPerSecond(bystander.infoHashV1))
            println("CHUNKS_APPLY_INTEROP: ${kind.name} planned=1 applied=1 cap=written_by_tick_and_read_back " +
                "bystander=untouched")
        } finally {
            for (fx in listOf(target, bystander)) ops.remove(fx.infoHashV1, deleteData = false)
        }
    }
}

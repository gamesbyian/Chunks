package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentClient.CapDirection
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.ownSpeedLimit
import io.github.gamesbyian.chunks.seeding.LocalSeeding
import io.github.gamesbyian.chunks.seeding.PreferencesAssignmentStore
import io.github.gamesbyian.chunks.seeding.RateLimit
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import io.github.gamesbyian.chunks.seeding.SeedingAddChoice
import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingResolution
import java.math.BigDecimal
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O153: a job's own limits and seeding rule go with its copy only when asked, exactly or not at all. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class CarryJobRulesTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val hash = UUID.randomUUID().toString().replace("-", "") + "00000000"
    private val policy = SeedingPolicy(BigDecimal("2.5"), maxSeedSeconds = 86_400)
    private val there = CarryJobRules.environment("client")

    private fun saved(environment: String, assignment: SeedingController.Assignment) = assertTrue(
        PreferencesAssignmentStore(context, environment.takeUnless { it == LocalSeeding.ENVIRONMENT }).put(hash, assignment))

    @Test fun aSeedingRuleIsFrozenForTheCopyButNeverReplacesOneChosenOrActedOnThere() {
        assertNull(SeedingAddChoice.current(context, there, hash))
        val note = requireNotNull(SeedingAddChoice.carry(context, there, hash, policy, "Box"))
        assertTrue("in place, and says when it applies", note.carried && "Smart Seeding is on" in note.text)
        assertEquals(policy, SeedingAddChoice.current(context, there, hash))
        assertTrue(RemoteSeeding.EnforcementSwitch(context).set(there, true))
        assertNull("the same rule again needs nothing", SeedingAddChoice.carry(context, there, hash, policy, "Box"))
        val other = SeedingPolicy(BigDecimal("9"))
        assertFalse(requireNotNull(SeedingAddChoice.carry(context, there, hash, other, "Box")).carried)
        assertEquals(policy, SeedingAddChoice.current(context, there, hash))
        // An automatic match there is not a choice, unless something was already done under it.
        val automatic = SeedingController.Assignment(other, SeedingResolution.Source.DEFAULT, null)
        saved(there, automatic.copy(stopAttemptedReason = "ratio"))
        assertFalse(requireNotNull(SeedingAddChoice.carry(context, there, hash, policy, "Box")).carried)
        saved(there, automatic)
        assertNull(SeedingAddChoice.carry(context, there, hash, policy, "Box"))
        assertEquals(policy, SeedingAddChoice.current(context, there, hash))
    }

    @Test fun offUntilChosenAndTheReviewNamesEveryRule() {
        assertFalse(CarryJobRules.chosen(context))
        CarryJobRules.choose(context, true)
        assertTrue(CarryJobRules.chosen(context))
        val text = CarryJobRules.Rules(0, 512_000, policy.copy(uploadLimit = RateLimit(1024, RateLimit.Unit.KIB)), "Box").describe().joinToString()
        assertTrue(text, "Upload limit" in text && "Download" !in text && "2.50" in text && "set in Box itself is not read" in text)
        assertTrue("does not tell" in CarryJobRules.Rules(null, null, null, "Box").describe().joinToString())
    }

    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()
    private fun client(kind: RemoteBackendKind): TorrentClient {
        val login = RemoteCredentials(env("${kind}_URL"), env("${kind}_USER"), env("${kind}_PASS"))
        return when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(login)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(login)
            else -> DelugeClient(login, runBlocking { DelugeReadOnlyRpc(login, "unselected").registeredDaemonIds().single() })
        }
    }

    @Test fun realClientsTakeWhatTheyCanHoldExactlyAndNothingElse() = runBlocking {
        val kinds = listOf(RemoteBackendKind.TRANSMISSION, RemoteBackendKind.QBITTORRENT, RemoteBackendKind.DELUGE)
        assumeTrue("Needs local Transmission, qBittorrent and Deluge", kinds.all { env("${it}_URL").isNotBlank() })
        val ops = kinds.associateWith { ClientOperations(client(it), 40, 250) }
        val bytes = UUID.randomUUID().toString().toByteArray()
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("carry-${UUID.randomUUID()}.bin",
            listOf(TorrentMetainfoBuilder.Entry(listOf("carry.bin"), bytes.size.toLong()) { bytes.inputStream() }), trackerTiers = emptyList()))
        val hash = built.infoHashV1
        val identity = TorrentIdentity(hash, null)
        suspend fun limit(kind: RemoteBackendKind, direction: CapDirection) = withContext(RemoteWriteOwnerFence { true }) {
            client(kind).ownSpeedLimit(hash, null, direction)?.current }
        try {
            for (op in ops.values) assertTrue(op.add(ClientAddRequest(ClientAddSource.TorrentFile(built.torrent), null,
                startNow = false)) is ClientOperationOutcome.Verified)
            fun target(kind: RemoteBackendKind) = ProtocolMoveTarget("$kind-$hash", "$kind") { ops.getValue(kind) }
            val from = RemoteBackendKind.TRANSMISSION
            // 1,000 bytes is Transmission's unit and 1,024 Deluge's: 128,000 is both, 5,000 is not.
            val rules = CarryJobRules.Rules(128_000, 5_000, null, "Original")
            for (kind in kinds) {
                val notes = CarryJobRules.apply(context, rules, target(kind), identity) { true }
                println("CHUNKS_CARRY_RULES: $kind $notes down=${limit(kind, CapDirection.DOWNLOAD)} up=${limit(kind, CapDirection.UPLOAD)}")
                assertEquals("$kind", 128_000L, limit(kind, CapDirection.DOWNLOAD))
                assertEquals("$kind", if (kind == RemoteBackendKind.DELUGE) 0L else 5_000L, limit(kind, CapDirection.UPLOAD))
                assertEquals("$kind", kind == RemoteBackendKind.DELUGE, notes.any { "exactly 5000" in it.text })
            }
            // Read back from the real original, over a copy that has its own limit: that one stays.
            val again = CarryJobRules.apply(context, rules.copy(download = 256_000), target(RemoteBackendKind.QBITTORRENT), identity) { true }
            assertTrue("$again", again.single().text.contains("already has another"))
            val read = CarryJobRules.read(context, ops.getValue(from).client, "$from-$hash", "Original", identity)
            assertEquals(128_000L to 5_000L, read.download to read.upload)
            val stale = CarryJobRules.carry(context, ops.getValue(from).client, "$from-$hash", "Original", target(RemoteBackendKind.DELUGE), identity) { false }
            assertTrue("a changed connection sends nothing", stale.isNotEmpty())
            assertEquals(0L, limit(RemoteBackendKind.DELUGE, CapDirection.UPLOAD))
        } finally { for (op in ops.values) op.remove(hash, deleteData = false) }
    }
}

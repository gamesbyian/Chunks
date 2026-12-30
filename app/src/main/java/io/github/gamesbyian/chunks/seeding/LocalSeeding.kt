package io.github.gamesbyian.chunks.seeding

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.engine.seedingFacts
import io.github.gamesbyian.chunks.engine.seedingFactsBestEffort
import io.github.gamesbyian.chunks.model.EnvironmentId

/** The local engine as a [SeedingController.EnginePort]. */
class LocalSeedingPort(
    private val engine: LocalTorrentEngine,
    private val rows: () -> List<LocalTransferStatus> = engine::baseInventory,
    private val current: () -> Boolean = { true }
) : SeedingController.EnginePort {
    private val registrations = mutableMapOf<String, LocalTransferStatus>()

    override fun mayMutate() = current()

    override suspend fun transfers(): List<SeedingController.Facts> {
        registrations.clear()
        return seedingFactsBestEffort(rows()) { row ->
            val owner = row.seedingIdentity() ?: return@seedingFactsBestEffort null
            if (!current() || !engine.registrationCurrent(row)) return@seedingFactsBestEffort null
            registrations[owner] = row
            row.seedingFacts(owner)
        }
    }

    override suspend fun details(facts: SeedingController.Facts): SeedingController.Facts =
        registrations[facts.infoHash]?.takeIf { current() }?.let(engine::seedingDetails) ?: facts

    override suspend fun observe(infoHash: String) =
        registrations[infoHash]?.let { engine.withSeedingRegistration(it, engine::seedingObservation) }
    override suspend fun uploadLimit(infoHash: String) =
        registrations[infoHash]?.let { engine.withSeedingRegistration(it, engine::uploadLimit) }
    override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?) =
        registrations[infoHash]?.let { row ->
            engine.withSeedingRegistration(row) { current() && engine.setUploadLimit(it, bytesPerSecond) }
        } == true

    override suspend fun pause(infoHash: String): Boolean {
        val row = registrations[infoHash] ?: return false
        if (!current() || !engine.registrationCurrent(row)) return false
        val result = engine.pauseIfMatching(row) { observed ->
            current() && observed.seedingIdentity() == infoHash && observed.savePath == row.savePath &&
                engine.registrationCurrent(row)
        }
        return result.outcome == LocalCommandOutcome.VERIFIED && result.status?.seedingIdentity() == infoHash &&
            engine.registrationCurrent(row)
    }
}

/** One controller step for the local device, from the foreground service poll. Unreadable rules mean no change. */
object LocalSeeding {
    const val ENVIRONMENT = EnvironmentId.LOCAL_VALUE

    suspend fun tick(context: Context, engine: LocalTorrentEngine, rows: List<LocalTransferStatus>, current: () -> Boolean,
                     nowMs: Long = System.currentTimeMillis()) {
        val snapshot = SeedingRuleStore(context).load()
        if (snapshot.unreadable) return
        SeedingController(LocalSeedingPort(engine, { rows }, current), PreferencesAssignmentStore(context))
            .tick(ENVIRONMENT, snapshot.rules, snapshot.defaults[ENVIRONMENT] ?: SeedingPolicy(), nowMs)
    }
}

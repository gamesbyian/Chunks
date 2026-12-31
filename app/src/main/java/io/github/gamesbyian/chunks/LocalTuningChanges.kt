package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalPeerTuning
import io.github.gamesbyian.chunks.engine.LocalQueuePolicy
import io.github.gamesbyian.chunks.l10n.tr

/** Presentation only. Always compare the typed policy to the exact reviewed next-start values. */
internal class LocalTuningChanges<T>(private val saved: T, private val proposed: T) {
    private val lines = mutableListOf<String>()

    fun field(setting: SettingDescriptor, value: T.() -> Any) {
        val from = saved.value()
        val to = proposed.value()
        fun display(item: Any) = when (item) {
            true -> tr("common.on", "On")
            false -> tr("common.off", "Off")
            else -> item.toString()
        }
        if (from != to) lines += "${setting.label} · ${display(from)} → ${display(to)}"
    }

    fun report(): List<String> = lines.toList()
}

internal fun LocalQueuePolicy.changesTo(proposed: LocalQueuePolicy) = LocalTuningChanges(this, proposed).apply {
    field(SettingsRegistry.preferSeeds) { if (preferSeeds) tr("common.seeds_first", "Seeds first") else tr("common.downloads_first", "Downloads first") }
    field(SettingsRegistry.downloadThreshold) { downloadBytes }
    field(SettingsRegistry.uploadThreshold) { uploadBytes }
    field(SettingsRegistry.startupDelay) { delaySeconds }
    field(SettingsRegistry.queueInterval) { intervalSeconds }
    field(SettingsRegistry.checkingTarget) { "$checkingBlocks (${checkingBlocks * 16} KiB)" }
}.report()

internal fun LocalPeerTuning.changesTo(proposed: LocalPeerTuning) = LocalTuningChanges(this, proposed).apply {
    field(SettingsRegistry.outgoingAttempts) { attempts }
    field(SettingsRegistry.connectTimeout) { connectSeconds }
    field(SettingsRegistry.idleTimeout) { idleSeconds }
    field(SettingsRegistry.trafficBalance) { if (balance) tr("common.balanced", "Balanced") else tr("common.prefer_tcp", "Prefer TCP") }
    field(SettingsRegistry.partialPieces) { partialFirst }
    field(SettingsRegistry.uploadSlots) { if (rateBased) tr("common.rate_based", "Rate-based") else tr("common.fixed", "Fixed") }
    field(SettingsRegistry.seedRotation) { rotation.label }
    field(SettingsRegistry.strictEndGame) { strictEndGame }
    field(SettingsRegistry.groupPieces) { groupPieces }
    field(SettingsRegistry.requestWindow) { queueSeconds }
    field(SettingsRegistry.wholePiece) { wholeSeconds }
    field(SettingsRegistry.runningPeers) { knownPeers }
    field(SettingsRegistry.pausedPeers) { pausedPeers }
    field(SettingsRegistry.incomingRequests) { incomingRequests }
    field(SettingsRegistry.outgoingRequests) { outgoingRequests }
    field(SettingsRegistry.pieceSeconds) { pieceSeconds }
    field(SettingsRegistry.requestSeconds) { requestSeconds }
    field(SettingsRegistry.handshakeSeconds) { handshakeSeconds }
    field(SettingsRegistry.inactiveSeconds) { inactiveSeconds }
    field(SettingsRegistry.unchokeSeconds) { unchokeSeconds }
    field(SettingsRegistry.optimisticSeconds) { optimisticSeconds }
    field(SettingsRegistry.minimumKiB) { minimumKiB }
    field(SettingsRegistry.maximumKiB) { maximumKiB }
    field(SettingsRegistry.bufferFactor) { bufferFactor }
    field(SettingsRegistry.reconnectSeconds) { reconnectSeconds }
    field(SettingsRegistry.failureLimit) { failureLimit }
    field(SettingsRegistry.portFirst) { portFirst }
    field(SettingsRegistry.portLast) { portLast }
    field(SettingsRegistry.dscp) { dscp }
    field(SettingsRegistry.dhtBytes) { dhtBytes }
    field(SettingsRegistry.countOverhead) { countOverhead }
    field(SettingsRegistry.limitLan) { limitLan }
}.report()

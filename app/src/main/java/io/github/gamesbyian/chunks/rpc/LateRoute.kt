package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import java.util.concurrent.atomic.AtomicBoolean

/** One foreground grant. No automatic source removal and no persisted dispatch authority. */
internal class LateRoute(
    val hash: String, val registration: LocalJobRegistration, val target: String, val directory: String,
    val policy: SmartRoutingPolicyStore.Read.Ready, val current: () -> Boolean
) {
    private val claimed = AtomicBoolean()
    val rule = requireNotNull(singleRule(policy, target))

    init {
        require(registration.token.isNotBlank() && registration.place.isNotBlank())
        ClientHashes.requireDirectory(directory)
        require(ClientHashes.requireHash(hash) == hash)
    }

    fun prepare(source: ClientTorrent, exported: ClientAddSource, destination: String,
                session: ClientSessionInfo): ClientAddSource.TorrentFile? {
        if (!claimed.compareAndSet(false, true) || !current() || destination != target ||
            session.defaultDownloadDirectory != directory || ClientCapability.ADD_TO_DIRECTORY !in session.capabilities ||
            ClientCapability.ADD_STOPPED !in session.capabilities || ClientCapability.ADD_TORRENT_FILE !in session.capabilities ||
            source.hash != hash || source.localRegistration != registration || source.runState != ClientRunState.STOPPED ||
            exported !is ClientAddSource.TorrentFile || exported.infoHash != hash) return null
        return runCatching {
            // No passkeys, web seeds, client state, private flag, hybrid or unreviewed extensions.
            val bytes = TorrentMetainfoReader.infoOnlyCopy(exported.bytes).bytes
            val plan = TorrentMetainfoReader.browserDefinition(bytes)
            require(plan.infoHashV1 == hash && plan.name.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9 ._-]{0,179}")))
            val candidate = SmartRoutingAddSuggestion.candidateFor(target, target, session, false, false)
            val suggestion = SmartRoutingAddSuggestion.moveSuggestion(policy.policy, plan.name, false, "local",
                listOf(candidate), listOf(plan.name), plan.sizeBytes)
            require(suggestion?.ruleId == rule.id && suggestion.environmentId == target && suggestion.confidence >= 90)
            ClientAddSource.TorrentFile(bytes).takeIf { current() }
        }.getOrNull()
    }

    companion object {
        fun singleRule(snapshot: SmartRoutingPolicyStore.Read.Ready, target: String): SmartRoutingPreview.Rule? {
            val policy = snapshot.policy
            if (!policy.enabled || policy.leaveInPlace) return null
            return policy.rules.singleOrNull()?.takeIf {
                it.targetEnvironmentId == target && it.conditions.isEmpty() && it.kind != null
            }
        }
    }
}

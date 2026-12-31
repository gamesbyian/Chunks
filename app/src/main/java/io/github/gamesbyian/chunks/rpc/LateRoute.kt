package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.routing.RoutingCondition
import java.util.concurrent.atomic.AtomicBoolean

/** One foreground grant. No automatic source removal and no persisted dispatch authority. */
internal class LateRoute(
    val hash: String, val registration: LocalJobRegistration, val target: String, val directory: String,
    val policy: SmartRoutingPolicyStore.Read.Ready, ruleId: String? = null,
    val prepareLookup: suspend () -> Boolean, val current: () -> Boolean
) {
    private val claimed = AtomicBoolean()
    val rule = requireNotNull(eligible(policy, target).singleOrNull { ruleId == null || it.id == ruleId })

    init {
        require(registration.token.isNotBlank() && registration.place.isNotBlank())
        ClientHashes.requireDirectory(directory)
        require(ClientHashes.requireHash(hash) == hash)
    }

    data class Evidence(val revision: Long, val kind: SmartRoutingPreview.Kind, val confidence: Int,
                        val ruleDigest: String, val placeDigest: String) {
        init {
            require(revision >= 0 && confidence in 90..100)
            require(listOf(ruleDigest, placeDigest).all { it.matches(Regex("[0-9a-f]{64}")) })
        }
    }

    /** [files] is the complete layout the source must still have, all wanted, when the one Add is sent. */
    class Prepared(val source: ClientAddSource.TorrentFile, val evidence: Evidence, val files: List<TorrentMetainfoFile>)

    /** The same for a v2 or hybrid job, whose [definition] holds nothing but the torrent itself. */
    class PreparedFull(val definition: ByteArray, val evidence: Evidence, val files: List<TorrentMetainfoFile>)

    private fun admits(destination: String, session: ClientSessionInfo) =
        claimed.compareAndSet(false, true) && current() && destination == target &&
            session.defaultDownloadDirectory == directory && ClientCapability.ADD_TO_DIRECTORY in session.capabilities &&
            ClientCapability.ADD_STOPPED in session.capabilities && ClientCapability.ADD_TORRENT_FILE in session.capabilities

    fun prepare(source: ClientTorrent, exported: ClientAddSource, destination: String,
                session: ClientSessionInfo): Prepared? {
        if (!admits(destination, session) ||
            source.hash != hash || source.localRegistration != registration || source.runState != ClientRunState.STOPPED ||
            exported !is ClientAddSource.TorrentFile || exported.infoHash != hash) return null
        return runCatching {
            // No passkeys, web seeds, client state, private flag, hybrid or unreviewed extensions.
            val bytes = TorrentMetainfoReader.infoOnlyCopy(exported.bytes).bytes
            val plan = TorrentMetainfoReader.routedDefinition(bytes)
            require(plan.infoHashV1 == hash && source.totalBytes == plan.sizeBytes)
            Prepared(ClientAddSource.TorrentFile(bytes), match(hash, plan.name, plan.files, plan.sizeBytes, session), plan.files)
                .takeIf { current() }
        }.getOrNull()
    }

    /** [source] and [exported] were read together. Its short locator is never enough: [hash] only names the Local row. */
    fun prepareFull(source: FullJob, exported: ByteArray, destination: String, session: ClientSessionInfo): PreparedFull? {
        if (!admits(destination, session) || source.identity.v2 == null || source.identity.legacyLocator() != hash ||
            source.registration != registration || source.runState != ClientRunState.STOPPED) return null
        return runCatching {
            val plan = TorrentMetainfoReader.routedV2Definition(exported, source.identity)
            PreparedFull(plan.bytes, match(source.identity.storedIdentity(), plan.name, plan.files,
                plan.files.sumOf { it.sizeBytes }, session), plan.files).takeIf { current() }
        }.getOrNull()
    }

    /** Throws unless this rule, and no earlier one, matches every file. [key] is the torrent's own complete identity. */
    private fun match(key: String, name: String, files: List<TorrentMetainfoFile>, size: Long, session: ClientSessionInfo): Evidence {
        val paths = files.map { file ->
            val member = SmartRoutingPreview.classify(SmartRoutingPreview.Evidence(name, listOf(file.path)))
            // Subtitles and release notes travel with their film. Any other unknown file refuses the whole job.
            require(if (member.kind == null) file.path.substringAfterLast('.', "").lowercase() in COMPANIONS
                else member.kind == rule.kind && member.confidence >= maxOf(90, rule.minimumConfidence))
            file.path
        }
        val candidate = SmartRoutingAddSuggestion.candidateFor(target, target, session, false, false)
        val suggestion = SmartRoutingAddSuggestion.moveSuggestion(policy.policy, name, false, "local", listOf(candidate), paths, size,
            privateTorrent = false) // Both definition readers above refuse a private torrent.
        require(suggestion?.ruleId == rule.id && suggestion.environmentId == target && suggestion.confidence >= 90)
        fun digest(value: String) = io.github.gamesbyian.chunks.storage.sha256("$key:$value".encodeToByteArray())
        return Evidence(policy.revision, requireNotNull(rule.kind), suggestion.confidence, digest(rule.id), digest(directory))
    }

    companion object {
        /** Long enough for a slow magnet. Every part of the grant is still checked again when metadata arrives. */
        const val GRANT_MILLIS = 30 * 60_000L
        private val COMPANIONS = setOf("srt", "ass", "ssa", "sub", "idx", "sup", "vtt", "nfo", "sfv", "md5", "cue", "log", "m3u", "m3u8")

        private fun knownLater(condition: RoutingCondition): Boolean = when (condition) {
            is RoutingCondition.Extension, is RoutingCondition.NameContains, is RoutingCondition.NameExcludes,
            is RoutingCondition.EveryExtension, is RoutingCondition.FileCount, is RoutingCondition.MinimumFiles,
            is RoutingCondition.MaximumFiles, is RoutingCondition.MinimumBytes, is RoutingCondition.MaximumBytes,
            // The verified definition holds every path, and a private one is refused before any rule is read.
            is RoutingCondition.Folder, is RoutingCondition.Kind, is RoutingCondition.PrivateTorrent -> true
            is RoutingCondition.AnyOf -> condition.options.all(::knownLater)
            // A name given here can change while the magnet waits. Trackers are not part of what the magnet's hash proves,
            // and the copy carries none.
            is RoutingCondition.DisplayName, is RoutingCondition.TrackerHost -> false
        }

        /** A rule that needs unavailable evidence can never be silently bypassed. */
        fun eligible(snapshot: SmartRoutingPolicyStore.Read.Ready, target: String): List<SmartRoutingPreview.Rule> {
            val policy = snapshot.policy
            if (!policy.enabled || policy.leaveInPlace || policy.rules.distinctBy { it.id }.size != policy.rules.size)
                return emptyList()
            return policy.ruleOrder.entries.asSequence().map { it.value }.takeWhile { rule ->
                rule.conditions.all(::knownLater)
            }.filter { rule ->
                // A kind that no file name can prove at 90% would wait for nothing.
                rule.targetEnvironmentId == target && rule.kind?.let { SmartRoutingPreview.highestConfidence(it) >= 90 } == true
            }.toList()
        }
    }
}

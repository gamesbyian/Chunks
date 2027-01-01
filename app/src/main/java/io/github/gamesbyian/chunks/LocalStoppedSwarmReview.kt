package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalPendingDefinition

import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.PieceBytes
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.io.File
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/** Read-only review. No locks or writer guarantees survive the sample. */
internal object LocalStoppedSwarmReview {
    data class Job(val key: UnifiedTransferKey, val token: String, val place: String, val name: String, val size: Long,
                   val member: LocalTransferFile? = null, val complete: Boolean = false, val seeding: Boolean = false) {
        val readSize: Long get() = member?.sizeBytes ?: size
        fun matches(row: LocalTransferStatus) = readSize in 1L..StoppedPieceComparison.SEARCH_LIMIT &&
            copy(member = null) == candidate(row, complete, StoppedPieceComparison.SEARCH_LIMIT, seeding)
        override fun toString() = "Stopped Local job"
    }

    fun job(row: LocalTransferStatus): Job? = candidate(row, allowComplete = false)

    private fun candidate(row: LocalTransferStatus, allowComplete: Boolean, limit: Long = StoppedPieceComparison.SEARCH_LIMIT, allowSeed: Boolean = false): Job? {
        val complete = allowComplete && row.doneBytes == row.wantedBytes && row.progressPpm == 1_000_000 &&
            row.state in setOf(LocalTransferState.FINISHED, LocalTransferState.SEEDING)
        if (!row.stopped && (!allowSeed || !complete || row.state != LocalTransferState.SEEDING ||
                row.wantedBytes > StoppedPieceComparison.SEARCH_LIMIT)) return null
        if (row.identityUnresolved || row.automaticallyManaged || row.waitingForSlot || row.stopsAfterCheck || !row.metadataKnown || row.error != null ||
            (!complete && row.state != LocalTransferState.DOWNLOADING) || row.nativeReviewToken.isBlank() ||
            row.wantedBytes !in 1L..limit || !File(row.savePath).isAbsolute ||
            (!complete && row.doneBytes !in 0 until row.wantedBytes))
            return null
        return Job(UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row), row.nativeReviewToken,
            row.savePath, row.name, row.wantedBytes, complete = complete, seeding = !row.stopped)
    }

    const val MAX_BYTE_CHECKS = 4

    /** One registration may contribute several independently pinned, piece-aligned files. */
    fun distinctFiles(jobs: Collection<Job>): Boolean {
        // Running seeds are eligible only via an explicit search for one exact registration.
        val owners = jobs.groupBy { it.key }
        if (owners.size > 1 && jobs.any { it.seeding }) return false
        return owners.values.all { group ->
            val owner = group.first().copy(member = null)
            group.size == 1 || group.all { it.member != null && it.copy(member = null) == owner } &&
                group.distinctBy { it.member?.index }.size == group.size
        }
    }

    /** A Stop proposal holds no payload or copy authority. A new native sample must still
     * contain every earlier verified piece and leave some checked donor work outstanding. */
    class StopEvidence(
        internal val source: Sample, private val destination: UnifiedTransferKey, private val registration: String,
        private val before: List<Boolean>, pieces: java.util.BitSet,
        val member: LocalTransferFile? = null, private val offset: Int = 0
    ) {
        private val checked = pieces.clone() as java.util.BitSet

        // A group must share one reviewed destination snapshot even when its piece values happen to match another read.
        private fun sameDestination(other: StopEvidence) =
            member == other.member && offset == other.offset && before === other.before &&
                destination == other.destination && registration == other.registration

        fun covers(plan: StoppedPieceComparison, proofs: List<StopEvidence>): Boolean {
            if (!proofs.all(::sameDestination)) return false
            val coverage = plan.coverage(before, proofs.map { it.checked }, null) ?: return false
            return coverage.matched == coverage.missing && coverage.missing > 0
        }

        fun current(engine: LocalTorrentEngine, row: LocalTransferStatus, job: Job): Boolean =
            current(engine, row, listOf(job), listOf(this))

        private fun donorCurrent(engine: LocalTorrentEngine, job: Job): Boolean =
            source.job == job &&
                source.unchanged(try { sample(engine, job) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null })

        companion object {
            /** Confirm each donor independently, then take one fresh destination piece observation for the Stop. */
            fun current(engine: LocalTorrentEngine, row: LocalTransferStatus,
                        jobs: List<Job>, proofs: List<StopEvidence>): Boolean {
                val first = proofs.firstOrNull() ?: return false
                if (proofs.size != jobs.size || row.nativeReviewToken != first.registration ||
                    UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row) != first.destination ||
                    !proofs.all(first::sameDestination)) return false
                if (!proofs.indices.all { proofs[it].donorCurrent(engine, jobs[it]) }) return false
                val all = engine.swarmSearchPieces(first.destination.identity, first.registration, row.savePath) ?: return false
                val count = first.before.size
                if (first.offset !in 0..(all.size - count) || first.member == null && all.size != count) return false
                val after = all.subList(first.offset, first.offset + count)
                val matches = jobs.mapIndexed { index, job -> job to proofs[index].checked }
                return remainingMatches(first.before, after, matches, keepEmpty = false)?.size == proofs.size
            }
        }
    }

    class Suggestion(val source: Job, val bytes: Long, val additional: Long, val coverage: StoppedPieceComparison.Coverage,
                     val related: Boolean = false,
                     val inProgressPieces: Int? = null, val suggestedGain: Long = 0, val stopEvidence: StopEvidence? = null,
                     /** False when the destination has too many pieces for a journaled copy. Matching still works. */
                     val rebuildable: Boolean = true) {
        fun summary() = if (bytes == 0L) tr("local_stopped_swarm_review.no_match_from_metadata_alone", "No match from metadata alone")
            else (if (related) tr("local_stopped_swarm_review.bep_38_link", "BEP 38 link · ") else "") + tr("local_stopped_swarm_review.possible_bytes",
                "{bytes} possible bytes · ",
                bytes) + when (additional) {
            0L -> tr("local_stopped_swarm_review.all_also_listed_above", "all also listed above")
            bytes -> tr("local_stopped_swarm_review.no_overlap_with_earlier_matches", "no overlap with earlier matches")
            else -> tr("local_stopped_swarm_review.bytes_beyond_earlier_matches", "{additional} bytes beyond earlier matches", additional)
        } + (inProgressPieces?.let { tr("local_stopped_swarm_review.matching_pieces_with_block_activity",
            " · Matching pieces with block activity · {value}",
            it) } ?: "")
    }

    /** User-requested metadata search. No payload, network or writer access. */
    fun suggestions(engine: LocalTorrentEngine, target: Job, current: () -> Boolean): List<Suggestion>? =
        search(engine, target.key, target.token, target.size, target::matches, current, metadataOnly = false)

    /** Empty for a single file. Never use a file name alone to select a native range. */
    fun metadataChoices(engine: LocalTorrentEngine, expected: io.github.gamesbyian.chunks.model.UnifiedTransferObservation,
                        current: () -> Boolean): List<LocalTransferFile>? {
        val key = expected.key
        val token = expected.localRegistration ?: return null
        if (key.environment != EnvironmentSnapshots.LOCAL || token.isBlank() ||
            expected.localIdentityUnresolved || !current()) return null
        val hash = key.identity.legacyLocator()
        val inventory = engine.readVerifiedFileInventory(hash, StoppedPieceComparison.MAX_MEMBERS) ?: return null
        val row = inventory.status
        if (row.identityUnresolved || row.nativeReviewToken != token || row.savePath != expected.reportedSaveFolder ||
            UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row) != key || !current()) return null
        if (inventory.files.size == 1) return emptyList()
        if (inventory.files.any { !it.wanted } || inventory.files.sumOf { it.sizeBytes } != row.wantedBytes) return null
        val bytes = engine.comparisonMetainfo(hash) ?: return null
        val members = destinationPlans(engine, bytes, key.identity, inventory.files) ?: return null
        return members.keys.toList().takeIf { it.isNotEmpty() && current() && engine.registrationCurrent(row) }
    }

    fun memberTarget(engine: LocalTorrentEngine, expected: io.github.gamesbyian.chunks.model.UnifiedTransferObservation,
                     file: LocalTransferFile): Job? {
        val row = engine.status(expected.key.identity.legacyLocator()) ?: return null
        if (!row.stopped || !file.belongsTo(expected) || !expected.matchesLocalLifecycle(row) ||
            engine.fileRenamePlaceProblem(row.savePath) != null) return null
        return candidate(row, false, StoppedPieceComparison.SEARCH_LIMIT)?.copy(member = file)
    }

    /** Metadata search never creates a destination Job or reconstruction approval. */
    fun metadataSuggestions(engine: LocalTorrentEngine, expected: io.github.gamesbyian.chunks.model.UnifiedTransferObservation,
                          member: LocalTransferFile? = null, sourceHash: String? = null, verify: List<Job>? = null, includeUnmatched: Boolean = false,
                          fence: LocalScreenObservationRevision = LocalMutationFence.revision,
                          current: () -> Boolean): List<Suggestion>? {
        val key = expected.key
        val token = expected.localRegistration ?: return null
        if (key.environment != EnvironmentSnapshots.LOCAL || expected.started == null || token.isBlank() ||
            expected.localIdentityUnresolved || !current()) return null
        val row = engine.status(key.identity.legacyLocator()) ?: return null
        fun matches(now: LocalTransferStatus) = now.stopped == !expected.started &&
            (!now.stopped || !now.automaticallyManaged) && !now.waitingForSlot && !now.identityUnresolved &&
            now.error == null && now.metadataKnown && !now.stopsAfterCheck && now.state == LocalTransferState.DOWNLOADING &&
            now.nativeReviewToken == token && now.savePath == expected.reportedSaveFolder &&
            now.wantedBytes == row.wantedBytes && now.wantedBytes in 1L..StoppedPieceComparison.SEARCH_LIMIT &&
            now.doneBytes in 0 until now.wantedBytes && UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, now) == key
        if (!matches(row)) return null
        return search(engine, key, token, row.wantedBytes, ::matches, current, metadataOnly = true, member = member, sourceHash = sourceHash, verify = verify,
            includeUnmatched = includeUnmatched, running = expected.started == true, fence = fence)
    }

    /** Only narrow earlier read-only evidence. A lost piece would require a new scan.
     * A separate native sample after ranking must still agree with the new map. */
    internal fun <T> remainingMatches(before: List<Boolean>, after: List<Boolean>,
        matches: List<Pair<T, java.util.BitSet>>, keepEmpty: Boolean): List<Pair<T, java.util.BitSet>>? {
        if (before.size != after.size || after.all { it }) return null
        val arrived = java.util.BitSet(before.size)
        for (index in before.indices) {
            if (before[index] && !after[index]) return null
            if (after[index]) arrived.set(index)
        }
        return matches.mapNotNull { (job, original) ->
            if (original.length() > before.size) return null
            val remaining = original.clone() as java.util.BitSet
            remaining.andNot(arrived)
            if (keepEmpty || !remaining.isEmpty) job to remaining else null
        }
    }

    private fun search(engine: LocalTorrentEngine, key: UnifiedTransferKey, token: String, size: Long,
                       matches: (LocalTransferStatus) -> Boolean, current: () -> Boolean,
                       metadataOnly: Boolean, member: LocalTransferFile? = null, sourceHash: String? = null, verify: List<Job>? = null,
                       includeUnmatched: Boolean = false, running: Boolean = false,
                       fence: LocalScreenObservationRevision = LocalMutationFence.revision): List<Suggestion>? {
        val limit = StoppedPieceComparison.SEARCH_LIMIT
        fun sameSource(job: Job, now: LocalTransferStatus) =
            job == candidate(now, job.complete, limit, allowSeed = job.seeding)
        val revision = fence.snapshot()
        fun valid() = current() && fence.isCurrent(revision) && !fence.blocksMutations()
        fun definition(ownerKey: UnifiedTransferKey, registration: String): ByteArray? {
            if (!valid()) return null
            val hash = ownerKey.identity.legacyLocator()
            val owner = engine.readVerifiedInfohashes(hash) ?: return null
            if (owner.identity != ownerKey.identity || owner.nativeRegistration != registration) return null
            return engine.comparisonMetainfo(hash)
        }
        val locator = key.identity.legacyLocator()
        val targetBytes = definition(key, token) ?: return null
        val links = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.publicLinks(targetBytes, key.identity)
        val preferred = links?.similar.orEmpty()
        val related = mutableSetOf<UnifiedTransferKey>()
        val destination = if (member == null) {
            StoppedPieceComparison.searchMetadata(targetBytes, key.identity)?.takeIf { it.size == size }
        } else {
            if (!metadataOnly) return null
            val roster = engine.readVerifiedFileInventory(locator, StoppedPieceComparison.MAX_MEMBERS) ?: return null
            if (!matches(roster.status) || roster.files.any { !it.wanted } ||
                roster.files.sumOf { it.sizeBytes } != size) return null
            val fresh = roster.files.singleOrNull { it.copy(doneBytes = member.doneBytes) == member } ?: return null
            destinationPlans(engine, targetBytes, key.identity, roster.files)?.get(fresh)
        } ?: return null
        fun targetMap(finalRead: Boolean): LocalTorrentEngine.SearchSample? {
            if (!valid()) return null
            val row = engine.status(locator)?.takeIf(matches) ?: return null
            val sample = engine.swarmSearchSample(key.identity, token, row.savePath, finalRead && !row.stopped) ?: return null
            val all = sample.have
            val first = destination.firstNativePiece
            if (first !in 0..(all.size - destination.count) || member == null && all.size != destination.count ||
                !valid() || engine.status(locator)?.let(matches) != true) return null
            return LocalTorrentEngine.SearchSample(all.subList(first, first + destination.count),
                sample.inProgress?.get(first, first + destination.count))
        }
        val targetHave = targetMap(false)?.have ?: return null
        fun members(job: Job): List<Pair<Job, java.util.BitSet>>? {
            val bytes = definition(job.key, job.token) ?: return null
            val inventory = engine.readVerifiedFileInventory(job.key.identity.legacyLocator(),
                StoppedPieceComparison.MAX_MEMBERS) ?: return null
            if (!sameSource(job, inventory.status) || inventory.files.any { !it.wanted } ||
                inventory.files.sumOf { it.sizeBytes } != job.size) return null
            val single = inventory.files.size == 1
            if (job.seeding && !engine.independentSeedingSource(inventory.status)) return null
            val plans = if (single) mapOf(inventory.files.single() to
                (StoppedPieceComparison.searchMetadata(bytes, job.key.identity) ?: return null))
                else memberPlans(engine, bytes, job, inventory.files, metadataOnly) ?: return null
            val pieces = engine.swarmSearchPieces(job.key.identity, job.token, job.place) ?: return null
            val matches = mutableListOf<Pair<Job, java.util.BitSet>>()
            for (file in inventory.files) {
                if (!valid()) return null
                if (file.doneBytes <= 0) continue
                val candidate = if (single) job else job.copy(member = file)
                val plan = plans[file]
                if (plan == null || single && !singleSourceMatches(engine, job, file, plan)) continue
                val first = plan.firstNativePiece
                if (plan.size.toLong() != candidate.readSize || first !in 0..(pieces.size - plan.count)) return null
                val have = pieces.subList(first, first + plan.count)
                val possible = destination.suggestedPieces(plan, have, targetHave)
                // Different piece widths or hash families can leave nothing comparable.
                // Only an explicit full topic can offer a manual read without a hash match.
                val manual = includeUnmatched && sourceHash != null && candidate.readSize <= StoppedPieceComparison.SEARCH_LIMIT &&
                    have.any { it }
                if (!possible.isEmpty || manual) matches += candidate to possible
            }
            if (matches.isNotEmpty()) {
                val hints = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.publicLinks(bytes, job.key.identity)
                if (job.key.identity.v1?.let { it in preferred } == true ||
                    key.identity.v1?.let { it in hints?.similar.orEmpty() } == true ||
                    hints?.collections?.any { it in links?.collections.orEmpty() } == true) related += job.key
            }
            return matches.takeIf { valid() && engine.status(job.key.identity.legacyLocator())?.let { sameSource(job, it) } == true }
        }
        fun summarize(results: List<Pair<Job, java.util.BitSet>>, samples: List<Sample> = emptyList()): List<Suggestion>? {
            val have = if (running) targetMap(false)?.have ?: return null else targetHave
            val available = if (have == targetHave) results else remainingMatches(targetHave, have, results,
                keepEmpty = verify != null || includeUnmatched && sourceHash != null) ?: return null
            val ranked = destination.rank(available)
            val latest = targetMap(true) ?: return null
            if (latest.have != have || !valid() || engine.status(locator)?.let(matches) != true) return null
            val active = latest.inProgress
            val byJob = available.toMap()
            if (byJob.size != available.size) return null
            // Re-rank only selectable files: a large search-only hit must not mask a
            // smaller readable alternative. Prefer less I/O for an equal match.
            val gains = if (verify != null || !metadataOnly) emptyMap() else destination.rank(
                ranked.map { it.first }.filter { it.readSize in 1L..StoppedPieceComparison.SEARCH_LIMIT }
                    .sortedBy { it.readSize }.map { it to byJob.getValue(it) }
            ).take(MAX_BYTE_CHECKS).associate { it.first to it.third }
            val coverage = destination.coverage(have, ranked.map { byJob.getValue(it.first) }, active)
                ?: return null
            return ranked.map { (job, bytes, additional) ->
                val busy = active?.let {
                    val bits = byJob.getValue(job).clone() as java.util.BitSet
                    bits.and(it)
                    bits.cardinality()
                }
                val evidence = if (running && bytes > 0) {
                    samples.singleOrNull { it.job == job }?.let { StopEvidence(it, key, token, have, byJob.getValue(job), member, destination.firstNativePiece) }
                } else null
                Suggestion(job, bytes, additional, coverage, job.key in related, busy, gains[job] ?: 0L, evidence, destination.reconstructible)
            }
        }
        if (verify != null) {
            if (!metadataOnly || sourceHash != null || verify.size !in 1..MAX_BYTE_CHECKS ||
                !distinctFiles(verify) || verify.any {
                    it.key == key || it.readSize !in 1L..StoppedPieceComparison.SEARCH_LIMIT
                }) return null
            val samples = verify.map {
                if (!valid() || it.seeding && (!flushSeed(engine, it) || !valid())) return null
                sample(engine, it) ?: return null
            }
            if (samples.distinctBy { it.physical.dev to it.physical.inode }.size != samples.size) return null
            fun cancelled() = !valid()
            // Only one payload buffer at a time. No partial ranking if any reviewed owner changes.
            val checked = samples.map { before ->
                if (!valid()) return null
                val bits = before.withOriginal(::cancelled, {}) { payload, _ ->
                    destination.donorMatches(before.plan, payload, before.have, targetHave, ::cancelled)
                } ?: return null
                before.job to bits
            }
            for (before in samples) {
                if (!valid() || !before.unchanged(sample(engine, before.job))) return null
            }
            return summarize(checked, samples)
        }
        val rows = if (sourceHash == null) {
            engine.baseInventory().filter { it.doneBytes > 0 }.mapNotNull { candidate(it, true, limit) }
                .filter { it.key != key }
                .let { eligible ->
                    if (preferred.isEmpty() || eligible.size <= 32) eligible else {
                        val (linked, rest) = eligible.partition { row -> row.key.identity.v1?.let { it in preferred } == true }
                        linked + rest
                    }
                }
        } else {
            // Resolve across the full roster before bounding work. Never fall back to scanning other jobs.
            val only = sourceAtLimit(engine, sourceHash, limit, allowSeed = true) ?: return null
            if (only.key == key) return null
            listOf(only)
        }
        val results = mutableListOf<Pair<Job, java.util.BitSet>>()
        for (job in rows.take(32)) {
            if (!valid()) return null
            try { members(job)?.let(results::addAll) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* A malformed source does not qualify. */ }
        }
        return summarize(results)
    }

    /** Reduce a pasted magnet to supported topics immediately. Never retain trackers, names or peer hints. */
    fun sourceInput(raw: String): String? {
        if (raw.length > 8192) return null
        val text = raw.trim()
        if (!text.startsWith("magnet:", ignoreCase = true))
            return text.takeIf { it.length <= 107 && it.all { c -> c in "0123456789abcdefABCDEF:" } }
        val topics = try { TorrentMagnetTopics.parse(text) } catch (_: IllegalArgumentException) { return null }
        val id = TorrentIdentity(topics.btih, topics.btmh)
        return if (id.v1 != null && id.v2 != null) id.encode() else id.v2 ?: id.v1
    }

    fun sourceTopics(text: String): TorrentIdentity? {
        val digest = text.lowercase(java.util.Locale.ROOT)
        return when {
            digest.matches(Regex("[0-9a-f]{40}")) -> TorrentIdentity(digest, null)
            digest.matches(Regex("[0-9a-f]{64}")) -> TorrentIdentity(null, digest)
            else -> TorrentIdentity.decode(digest)
        }
    }

    /** Every supplied topic must match the same verified job. Never match a truncated v2 locator. */
    fun source(engine: LocalTorrentEngine, digest: String): Job? =
        sourceAtLimit(engine, digest, StoppedPieceComparison.SEARCH_LIMIT)

    private fun sourceAtLimit(engine: LocalTorrentEngine, digest: String, limit: Long, allowSeed: Boolean = false): Job? {
        val expected = sourceTopics(digest) ?: return null
        val rows = engine.baseInventory().filter { row ->
            if (row.identityUnresolved || !row.metadataKnown) return@filter false
            val id = row.verifiedV2Identity ?: TorrentIdentity(row.infoHash, null)
            (expected.v1 == null || id.v1 == expected.v1) && (expected.v2 == null || id.v2 == expected.v2)
        }
        return rows.singleOrNull()?.let { candidate(it, allowComplete = true, limit = limit, allowSeed = allowSeed) }
    }

    /** A byte check grants no copy authority. Resolve both registrations again before
     * showing the pair, preserving the exact suggested member across the handoff. */
    fun comparisonPair(engine: LocalTorrentEngine,
                       observation: io.github.gamesbyian.chunks.model.UnifiedTransferObservation,
                       digest: String, expected: Job?): Pair<List<Job>, Job>? {
        if (observation.started != false || observation.localIdentityUnresolved ||
            observation.key.environment != EnvironmentSnapshots.LOCAL) return null
        // Only the explicit full-topic comparison may select a running seed.
        val donor = sourceAtLimit(engine, digest, StoppedPieceComparison.SEARCH_LIMIT,
            allowSeed = expected == null || expected.seeding) ?: return null
        if (expected != null && donor != expected.copy(member = null)) return null
        val target = engine.status(observation.key.identity.legacyLocator())?.let(::job) ?: return null
        if (target.key == donor.key || target.key != observation.key ||
            target.token != observation.localRegistration || target.place != observation.reportedSaveFolder) return null
        val options = choices(engine, donor)
        if (options.isEmpty() || expected != null && expected !in options) return null
        val inventory = engine.readVerifiedFileInventory(target.key.identity.legacyLocator(), 1) ?: return null
        if (!target.matches(inventory.status) || inventory.files.singleOrNull()?.sizeBytes != target.size) return null
        return options to target
    }

    /** Hash the declared range, but select and open only its current, confirmed physical member. */
    internal fun memberPlans(engine: LocalTorrentEngine, bytes: ByteArray, job: Job,
                            files: List<LocalTransferFile>, metadataOnly: Boolean = false):
        Map<LocalTransferFile, StoppedPieceComparison>? {
        val owner = files.firstOrNull()?.registration ?: return null
        if (owner.identity != job.key.identity || owner.place != job.place || owner.token != job.token) return null
        val declared = engine.declaredRelinkRoster(owner, files) ?: return null
        val plans = StoppedPieceComparison.donors(bytes, owner.identity, declared, metadataOnly) ?: return null
        val result = linkedMapOf<LocalTransferFile, StoppedPieceComparison>()
        for ((i, row) in declared.withIndex()) {
            val plan = plans[row] ?: continue
            if (plan.name != row.path) return null
            result[files[i]] = plan
        }
        return result
    }

    /** Recheck each source roster once even when several selected members belong to that source. */
    fun choicesStillCurrent(engine: LocalTorrentEngine, selected: List<Job>): Boolean =
        selected.groupBy { it.copy(member = null) }.all { (source, wanted) ->
            choices(engine, source).containsAll(wanted)
        }

    /** Only list bounded members of a public source. No path is accepted from text input. */
    fun choices(engine: LocalTorrentEngine, source: Job): List<Job> {
        val hash = source.key.identity.legacyLocator()
        val inventory = engine.readVerifiedFileInventory(hash, StoppedPieceComparison.MAX_MEMBERS)
            ?: return emptyList()
        if (source.member != null ||
            source != candidate(inventory.status, source.complete, StoppedPieceComparison.SEARCH_LIMIT, source.seeding)) return emptyList()
        if (source.seeding && !engine.independentSeedingSource(inventory.status)) return emptyList()
        if (inventory.files.any { !it.wanted } ||
            inventory.files.sumOf { it.sizeBytes } != source.size) return emptyList()
        val bytes = engine.comparisonMetainfo(hash) ?: return emptyList()
        val info = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(bytes)
        if (info.isPrivate || info.v2InfoHash != source.key.identity.v2 || info.infoHashV1 != source.key.identity.v1)
            return emptyList()
        if (inventory.files.size == 1) return listOfNotNull(source.takeIf { it.size <= StoppedPieceComparison.SEARCH_LIMIT })
        val plans = memberPlans(engine, bytes, source, inventory.files) ?: return emptyList()
        return plans.keys.map { source.copy(member = it) }
    }

    internal class Sample(val job: Job, val plan: StoppedPieceComparison, val file: LocalTransferFile,
                         val have: List<Boolean>, val physical: LocalPinnedReadIdentity,
                         val absent: Boolean) {
        val root = File(job.place)
        val backing = File(root, file.path)
        val v1MemberKey by lazy { plan.v1MemberKey() }
        fun unchanged(other: Sample?) = other != null && job == other.job && file == other.file &&
            have == other.have && absent == other.absent && physical == other.physical

        /** The same registration and untouched file, without reading its piece map or definition again. */
        fun sameFile(engine: LocalTorrentEngine): Boolean = !absent &&
            engine.status(job.key.identity.legacyLocator())?.let(job::matches) == true &&
            try { physical.matches(Os.lstat(backing.absolutePath)) } catch (_: android.system.ErrnoException) { false }

        /** For a never-started destination the pin belongs to its immediate parent.
         * No file is opened or created there, even if one appears after review. */
        fun absentCurrent(): Boolean {
            if (!absent || file.doneBytes != 0L || have.any { it }) return false
            val parent = LocalExclusiveRename.exactFolder(root.toPath(), file.path.substringBeforeLast('/', ""))
                ?: return false
            return parent == backing.toPath().parent && LocalPinnedReadIdentity.from(Os.lstat(parent.toString())) == physical &&
                LocalExclusiveRename.absent(backing.toPath()) &&
                LocalPinnedReadIdentity.from(Os.lstat(parent.toString())) == physical
        }

        /** The pinned original a piece at a time, with its whole-file SHA-256. */
        fun <T> withOriginal(cancelled: () -> Boolean, progress: (Long) -> Unit,
                             use: (PieceBytes, sha256: String) -> T): T {
            if (!absent) return LocalPinnedPayloadRead.withPinnedBytes(root, backing, physical, cancelled, progress, use)
            check(!cancelled() && absentCurrent())
            return use(PieceBytes.EMPTY, PieceBytes.EMPTY.sha256(cancelled))
        }

        fun readOriginal(cancelled: () -> Boolean, progress: (Long) -> Unit): ByteArray {
            if (!absent) return LocalPinnedPayloadRead.captureForReview(root, backing, physical, cancelled, progress)
            check(!cancelled() && absentCurrent())
            return byteArrayOf()
        }
    }

    private fun singleSourceMatches(engine: LocalTorrentEngine, job: Job, file: LocalTransferFile,
                                    plan: StoppedPieceComparison): Boolean {
        if (file.path == plan.name) return true
        val owner = file.registration ?: return false
        if (owner.identity != job.key.identity || owner.place != job.place || owner.token != job.token) return false
        return engine.declaredRelinkRoster(owner, listOf(file))?.singleOrNull()?.path == plan.name
    }

    /** Incomplete files that can be rebuilt alone. A sibling may already use a verified copy under another name. */
    internal fun destinationPlans(engine: LocalTorrentEngine, definition: ByteArray,
                                 identity: io.github.gamesbyian.chunks.model.TorrentIdentity,
                                 files: List<LocalTransferFile>): Map<LocalTransferFile, StoppedPieceComparison>? {
        val declared = files.firstOrNull()?.registration?.let { engine.declaredRelinkRoster(it, files) } ?: files
        return StoppedPieceComparison.donors(definition, identity, declared, metadataOnly = true, destination = true)
            ?.filterKeys { it in files }
    }

    private fun flushSeed(engine: LocalTorrentEngine, source: Job): Boolean {
        val locator = source.key.identity.legacyLocator()
        return engine.status(locator)?.let(source::matches) == true && engine.flushCompletedForLibraryRead(locator)
    }

    private fun sample(engine: LocalTorrentEngine, expected: Job, destination: Boolean = false,
                       pending: LocalPendingDefinition.Target? = null): Sample? {
        val key = expected.key
        val hash = key.identity.legacyLocator()
        val registration = engine.readVerifiedInfohashes(hash) ?: return null
        if (registration.identity != key.identity || registration.nativeRegistration != expected.token) return null
        val member = expected.member
        val inventory = engine.readVerifiedFileInventory(hash, if (member == null) 1 else StoppedPieceComparison.MAX_MEMBERS)
            ?: return null
        if (!expected.matches(inventory.status)) return null
        if (pending != null) {
            if (expected.seeding || destination || !engine.independentLayerSource(inventory.status, pending)) return null
        } else if (expected.seeding) {
            if (destination || !engine.independentSeedingSource(inventory.status)) return null
        } else if (!engine.independentStoppedBacking(inventory.status, donor = member != null)) return null
        val file = member ?: inventory.files.singleOrNull() ?: return null
        val definition = engine.comparisonMetainfo(hash) ?: return null
        val plan = if (member == null) {
            if (file.index != 0) return null
            if (destination) StoppedPieceComparison.recovery(definition, key.identity)
            else StoppedPieceComparison.searchMetadata(definition, key.identity)
        } else {
            if (inventory.files.any { !it.wanted } || inventory.files.sumOf { it.sizeBytes } != expected.size)
                return null
            if (destination) {
                // Only an independently bounded, incomplete member under its declared name may enter the
                // separate layout commit. Its siblings keep whatever they have, checked piece by piece after it.
                engine.declaredRelinkRoster(member.registration ?: return null, inventory.files) ?: return null
                destinationPlans(engine, definition, key.identity, inventory.files)?.get(member)?.takeIf { it.reconstructible }
            } else memberPlans(engine, definition, expected, inventory.files)?.get(member)
        } ?: return null
        // Only the donor may use a confirmed mapping. Staged destinations retain their declared path.
        if (member == null && file.path != plan.name &&
            (destination || !singleSourceMatches(engine, expected, file, plan))) return null
        if (!file.wanted || file.priority <= 0 ||
            file.sizeBytes != expected.readSize || file.sizeBytes != plan.size.toLong()) return null
        val root = File(expected.place)
        val disk = LocalFileDiskCheck.check(root, file)
        val absent = destination && disk.status == LocalFileDiskCheck.Status.NOT_STARTED
        val backing = File(root, file.path)
        val physical = if (absent) {
            val folder = LocalExclusiveRename.exactFolder(root.toPath(), file.path.substringBeforeLast('/', ""))
                ?: return null
            val parent = Os.lstat(folder.toString())
            if (file.doneBytes != 0L || backing.toPath().parent != folder || !OsConstants.S_ISDIR(parent.st_mode) ||
                !LocalExclusiveRename.absent(backing.toPath())) return null
            LocalPinnedReadIdentity.from(parent)
        } else {
            if (disk.status != LocalFileDiskCheck.Status.PRESENT && disk.status != LocalFileDiskCheck.Status.PARTIAL) return null
            val stat = Os.lstat(backing.absolutePath)
            val pin = LocalPinnedReadIdentity.from(stat)
            if (stat.st_nlink != 1L || !pin.matches(stat) || pin.size != disk.observedBytes ||
                pin.size !in 0L..expected.readSize || pin.size < file.doneBytes || !destination && pin.size == 0L) return null
            pin
        }
        // One native query where the whole map is small enough to list.
        val have = engine.swarmSearchPieces(key.identity, expected.token, expected.place)?.let { all ->
            if (plan.firstNativePiece + plan.count > all.size) return null
            all.subList(plan.firstNativePiece, plan.firstNativePiece + plan.count)
        } ?: List(plan.count) { engine.hasVerifiedPiece(hash, plan.firstNativePiece + it) ?: return null }
        if (plan.missingBytes(have)?.toLong() != file.sizeBytes - file.doneBytes) return null
        // A stopped complete donor must have every native piece. Conversely, a
        // complete member must not be reported as partial by the file inventory.
        val completeMap = have.all { it }
        if (completeMap != (file.doneBytes == file.sizeBytes) || expected.complete && !completeMap ||
            member == null && expected.complete != completeMap) return null
        if (engine.status(hash)?.let(expected::matches) != true) return null
        return Sample(expected, plan, file, have, physical, absent)
    }

    /** Metadata and stat only. Retain the exact physical file for the separate read consent. */
    fun layerSources(engine: LocalTorrentEngine, target: LocalTransferStatus?, digest: String,
                     pending: LocalPendingDefinition.Target? = null, current: () -> Boolean): List<Sample> {
        if (!current()) return emptyList()
        val source = source(engine, digest) ?: return emptyList()
        if (target?.infoHash == source.key.identity.legacyLocator()) return emptyList()
        return choices(engine, source).mapNotNull { job ->
            if (!current()) return emptyList()
            if (target != null && engine.stoppedLayerInput(target, listOf(job.readSize)) == null) return@mapNotNull null
            sample(engine, job, pending = pending)?.takeIf { it.have.any { present -> present } }
        }
    }

    fun rebuildLayers(engine: LocalTorrentEngine, target: LocalTransferStatus, selected: List<Sample>,
                      documents: List<ByteArray> = emptyList(), current: () -> Boolean): io.github.gamesbyian.chunks.engine.LocalDefinitionBinding? {
        return withLayerCopies(engine, target, selected, documents, current) { copies, _ ->
            io.github.gamesbyian.chunks.engine.LocalDefinitionBinding.fromPayload(engine, target, copies)
        }
    }

    /** Explicit Add review only. No selected source identifiers or network endpoints cross into the lookup. */
    fun draftLayers(engine: LocalTorrentEngine, request: io.github.gamesbyian.chunks.engine.LocalPeerDefinition,
                    cache: File, selected: List<Sample>, documents: List<ByteArray> = emptyList(), current: () -> Boolean): ByteArray? =
        withLayerCopies(engine, null, selected, documents, current) { copies, cancelled ->
            engine.reviewPeerDefinition(request, cache, layerSource = copies) { !cancelled() }
        }

    /** No scratch handle or discovery. Only the magnet may supply tracker tiers. */
    fun documentLayers(engine: LocalTorrentEngine, request: io.github.gamesbyian.chunks.engine.LocalPeerDefinition,
                       document: ByteArray, selected: List<Sample>, documents: List<ByteArray>,
                       current: () -> Boolean): ByteArray? =
        withLayerCopies(engine, null, selected, documents, current) { copies, _ ->
            request.matchDocument(document, copies)
        }

    /** The saved request remains the only source of registration authority. Donors
     * provide detached layer bytes after the document and stopped request agree. */
    fun pendingLayers(engine: LocalTorrentEngine, key: String, token: String, place: String,
                      document: ByteArray, selected: List<Sample>, documents: List<ByteArray>,
                      current: () -> Boolean): io.github.gamesbyian.chunks.engine.LocalPendingDefinition? {
        if (!current() || selected.any { it.job.key.identity.legacyLocator() == key }) return null
        val witness = engine.stoppedRequestDigest(key, token, place) ?: return null
        val request = engine.pendingRequest(key, token, place) ?: return null
        val identity = try { io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.layerInput(document).identity }
            catch (_: IllegalArgumentException) { return null }
            catch (_: ClassCastException) { return null }
        if (identity.v1 != key || request.proposedV2 != null && identity.v2 != request.proposedV2) return null
        return withLayerCopies(engine, null, selected, documents, current, LocalPendingDefinition.Target(key, token, place)) { copies, cancelled ->
            if (cancelled()) null else io.github.gamesbyian.chunks.engine.LocalPendingDefinition.review(
                engine, key, token, place, document, copies)?.takeIf { it.matches(witness) }
        }
    }

    /** A hybrid can link an unpadded v1 piece sequence to exactly one file root.
     * Grouping only routes candidates. Every assembled file must still pass all definitions. */
    fun partialGroups(partial: List<Sample>): List<List<Sample>>? {
        val groups = partial.groupBy { it.plan.size }.values.flatMap { sameLength ->
            val roots = sameLength.mapNotNull { it.plan.memberRoot }.distinct()
            val sequences = sameLength.mapNotNull { it.v1MemberKey }.distinct()
            // Retain mixed-grid recovery when the definitions do not distinguish multiple files.
            if (roots.size <= 1 && sequences.distinctBy { it.first }.size == sequences.size) {
                listOf(sameLength)
            } else {
                val byRoot = sameLength.filter { it.plan.memberRoot != null }
                    .groupBy { it.plan.memberRoot }.mapValues { it.value.toMutableList() }
                val separate = mutableListOf<List<Sample>>()
                for ((key, members) in sameLength.filter { it.plan.memberRoot == null }.groupBy { it.v1MemberKey }) {
                    if (key == null) return null
                    val matches = byRoot.values.filter { files -> files.any { it.v1MemberKey == key } }
                    when (matches.size) {
                        0 -> separate.add(members)
                        1 -> matches.single().addAll(members)
                        else -> return null
                    }
                }
                byRoot.values + separate
            }
        }
        return groups.takeIf { all -> all.all { group ->
            group.size >= 2 && group.distinctBy { it.job.key }.size == group.size
        } }
    }

    private fun <T : Any> withLayerCopies(engine: LocalTorrentEngine, target: LocalTransferStatus?,
        selected: List<Sample>, documents: List<ByteArray>, current: () -> Boolean,
        pending: LocalPendingDefinition.Target? = null, verify: (List<PieceBytes>, () -> Boolean) -> T?): T? {
        val fence = LocalMutationFence.revision
        val revision = fence.snapshot()
        fun cancelled() = !current() || !fence.isCurrent(revision) || fence.blocksMutations()
        if (cancelled() || selected.size !in 1..StoppedPieceComparison.MAX_MEMBERS ||
            documents.size > StoppedPieceComparison.MAX_MEMBERS - selected.size) return null
        val sizes = selected.map { it.job.readSize } + documents.map { it.size.toLong() }
        if (selected.any { it.job.key.identity.legacyLocator() == target?.infoHash || it.job.seeding || it.have.none { bit -> bit } } ||
            selected.distinctBy { it.physical.dev to it.physical.inode }.size != selected.size ||
            !io.github.gamesbyian.chunks.engine.LocalPeerLayers.validSizes(sizes)) return null
        val (whole, partial) = selected.partition { sample -> sample.have.all { it } }
        val groups = partialGroups(partial) ?: return null
        val lengths = whole.map { it.plan.size } + groups.map { it.first().plan.size } + documents.map { it.size.toLong() }
        if (target != null && engine.stoppedLayerInput(target, lengths) == null) return null
        fun reviewed(opened: Map<Sample, PieceBytes>): T? {
            val copies = whole.map { source ->
                opened.getValue(source).also { if (!source.plan.verifiesWholeFile(it, ::cancelled)) return null }
            } + groups.map { sources ->
                val combined = StoppedPieceComparison.Combined(sources.first().plan.size)
                for (source in sources)
                    if (!source.plan.contributeToLayer(opened.getValue(source), source.have, combined, ::cancelled)) return null
                if (!combined.complete || sources.any { !it.plan.verifiesWholeFile(combined, ::cancelled) }) return null
                combined
            }
            return if (cancelled()) null else verify(copies + documents.map { PieceBytes.Memory(it) }, ::cancelled)
        }
        // Every source stays pinned until the definition built from all of them has been checked.
        var review: T? = null
        fun pinned(index: Int, opened: Map<Sample, PieceBytes>) {
            if (index == selected.size) { review = reviewed(opened); return }
            val source = selected[index]
            if (cancelled() || !source.unchanged(sample(engine, source.job, pending = pending))) return
            LocalPinnedPayloadRead.withPinnedBytes(source.root, source.backing, source.physical, ::cancelled, {}) { bytes, _ ->
                pinned(index + 1, opened + (source to object : PieceBytes(bytes.size) {
                    // Later checks have no cancellation of their own.
                    override fun read(offset: Long, into: ByteArray, at: Int, length: Int) {
                        if (cancelled()) throw Stopped()
                        bytes.read(offset, into, at, length)
                    }
                }))
            }
        }
        try { pinned(0, emptyMap()) } catch (_: Stopped) { return null } catch (failure: java.io.IOException) {
            // A stop while a source is first being read arrives as a read failure.
            if (cancelled()) return null
            throw failure
        }
        if (review == null) return null
        for (source in selected) if (cancelled() || !source.unchanged(sample(engine, source.job, pending = pending))) return null
        return review.takeUnless { cancelled() }
    }

    private class Stopped : CancellationException(tr("local_stopped_swarm_review.the_source_check_was_stopped",
        "The source check was stopped"))

    class Contribution(val sample: Sample, val digest: String, val evidence: StoppedPieceComparison.Evidence) {
        fun same(other: Contribution) = sample.unchanged(other.sample) && digest == other.digest && evidence == other.evidence
    }

    class Review internal constructor(
        val evidence: StoppedPieceComparison.Evidence, val donors: List<Contribution>,
        internal val b: Sample, internal val targetDigest: String
    ) {
        val a get() = donors.first().sample
        fun originalsIntact(): Boolean {
            fun matches(sample: Sample, expected: String) =
                sample.withOriginal({ false }, {}) { _, digest -> digest == expected }
            return donors.all { matches(it.sample, it.digest) } && matches(b, targetDigest)
        }

        val recoverable get() = evidence.recoverable
        val expected = b.have.mapIndexed { index, present -> present || index in evidence.pieces }
        val remaining get() = evidence.missing - evidence.compatible
        val completeTarget: Boolean get() = recoverable && remaining == 0L
        fun same(other: Review) = b.unchanged(other.b) && evidence == other.evidence && targetDigest == other.targetDigest &&
            donors.size == other.donors.size && donors.indices.all { donors[it].same(other.donors[it]) }
    }

    /** Use the first reviewed match for each piece, including its own shifted offset.
     * Every file must contribute. A target without verified pieces needs full coverage. */
    private fun combine(donors: List<Contribution>, target: Sample): StoppedPieceComparison.Evidence? {
        val first = donors.first().evidence
        if (donors.size == 1) return first
        val pieces = linkedSetOf<Int>()
        val shifted = mutableMapOf<Int, Long>()
        for (entry in donors) {
            val before = pieces.size
            for (piece in entry.evidence.pieces) {
                if (pieces.add(piece)) entry.evidence.shiftedOffsets[piece]?.let { shifted[piece] = it }
            }
            if (pieces.size == before) return null
        }
        if (pieces.any { it !in target.have.indices || target.have[it] }) return null
        val after = target.have.mapIndexed { index, present -> present || index in pieces }
        val remaining = target.plan.missingBytes(after) ?: return null
        return first.copy(compatible = first.missing - remaining, pieces = pieces.toList(), shiftedOffsets = shifted)
            .takeIf { it.recoverable }
    }

    fun check(engine: LocalTorrentEngine, source: Job, target: Job, current: () -> Boolean,
              fence: LocalScreenObservationRevision, progress: (Long) -> Unit): StoppedPieceComparison.Evidence? =
        review(engine, source, target, current, fence, progress)?.evidence

    fun review(engine: LocalTorrentEngine, source: Job, target: Job, current: () -> Boolean,
               fence: LocalScreenObservationRevision = LocalMutationFence.revision,
               progress: (Long) -> Unit): Review? {
        return reviewSources(engine, listOf(source), target, current, fence, progress)
    }

    fun reviewSources(engine: LocalTorrentEngine, sources: List<Job>, target: Job, current: () -> Boolean,
                      fence: LocalScreenObservationRevision = LocalMutationFence.revision,
                      progress: (Long) -> Unit): Review? {
        val revision = fence.snapshot()
        return observe(engine, sources, target, { !current() || !fence.isCurrent(revision) || fence.blocksMutations() },
            progress) { result, _, _ -> result }
    }

    /**
     * Caller owns the process mutation fence. Reads the reviewed originals again and hands [use] the file they
     * assemble, valid only inside it: every original stays pinned and nothing is held in memory. Null when they
     * no longer match the review, and then [use] never ran.
     */
    fun <T : Any> prepare(engine: LocalTorrentEngine, approved: Review, cancelled: () -> Boolean,
                          progress: (Long) -> Unit, use: (PieceBytes) -> T): T? {
        if (!approved.recoverable) return null
        var outcome: T? = null
        var failure: Throwable? = null
        observe(engine, approved.donors.map { it.sample.job }, approved.b.job, cancelled, progress) { result, sources, target ->
            if (!approved.same(result)) return@observe null
            val image = result.b.plan.assembled({ piece ->
                sources.getOrNull(result.donors.indexOfFirst { piece in it.evidence.pieces })
            }, target, result.b.have, result.evidence, cancelled) ?: return@observe null
            // The caller reports its own failures, including what it had already changed.
            try { outcome = use(image) } catch (thrown: Throwable) { failure = thrown }
            Unit
        }
        failure?.let { throw it }
        return outcome
    }

    internal fun originalTarget(engine: LocalTorrentEngine, row: LocalTransferStatus): Sample? =
        job(row)?.let { sample(engine, it, destination = true) }

    fun unchanged(engine: LocalTorrentEngine, approved: Review): Boolean =
        approved.donors.all { it.sample.unchanged(sample(engine, it.sample.job)) } &&
            approved.b.unchanged(sample(engine, approved.b.job, destination = true))

    private fun <T> observe(
        engine: LocalTorrentEngine, sources: List<Job>, target: Job, cancelled: () -> Boolean,
        progress: (Long) -> Unit, accept: (Review, List<PieceBytes>, PieceBytes) -> T?
    ): T? {
        if (target.complete || target.readSize !in 1L..StoppedPieceComparison.SEARCH_LIMIT ||
            sources.size !in 1..MAX_BYTE_CHECKS || !distinctFiles(sources) || sources.any { it.key == target.key } ||
            sources.sumOf { it.readSize } > 2L * StoppedPieceComparison.SEARCH_LIMIT || cancelled()) return null
        return try {
            val samples = sources.map { source ->
                if (cancelled() || source.seeding && !flushSeed(engine, source)) return null
                sample(engine, source) ?: return null
            }
            val b = sample(engine, target, destination = true) ?: return null
            if ((samples + b).distinctBy { it.physical.dev to it.physical.inode }.size != samples.size + 1) return null
            var base = 0L
            val inputs = samples + b
            val copies = mutableListOf<PieceBytes>()
            val digests = mutableListOf<String>()
            // Each original stays pinned until the result built from all of them has been used.
            fun pinned(index: Int): T? {
                if (index < inputs.size) return inputs[index].withOriginal(cancelled, { progress(base + it) }) { bytes, digest ->
                    base += bytes.size * 2L
                    copies += bytes
                    digests += digest
                    pinned(index + 1)
                }
                val targetBytes = copies.last()
                val donors = samples.mapIndexed { i, a ->
                    val evidence = b.plan.compare(a.plan, copies[i], a.have, targetBytes, b.have, cancelled) ?: return null
                    Contribution(a, digests[i], evidence)
                }
                val review = Review(combine(donors, b) ?: return null, donors, b, digests.last())
                return if (cancelled() || !unchanged(engine, review) || cancelled()) null
                    else accept(review, copies.dropLast(1), targetBytes)
            }
            pinned(0)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }
}

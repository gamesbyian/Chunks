package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Job-only Copy / Move of one exact torrent JOB between two remote clients
 * (CROSS-ENGINE-TRANSFER-JOBS): payload bytes are never copied, moved or
 * deleted. The target downloads (or rechecks) independently.
 *
 * Copy = exact source read → faithful re-creation source (exported metainfo,
 * else the job's own magnet) → ONE verified target Add (shared workflow).
 * Move = a verified Copy followed by a SEPARATE, caller-confirmed source
 * retirement that is session-only (files kept). Retirement requires the
 * original one-use successful Copy receipt for this exact client pair.
 *
 * IDs must be authenticated canonical *client* identities, not display names,
 * currently selected UI filters or mutable connection slots.
 */
internal class ClientJobTransfer(
    private val source: ClientOperations,
    private val sourceClient: TorrentClient,
    private val target: ClientOperations,
    private val targetClient: TorrentClient,
    sourceClientId: String,
    private val targetClientId: String
) {
    init {
        require(source.client === sourceClient && target.client === targetClient) {
            "Operation owners must match their exact client adapters"
        }
        require(source !== target && sourceClient !== targetClient) { "Choose two different clients" }
        require(sourceClientId.isNotBlank() && targetClientId.isNotBlank() &&
            sourceClientId != targetClientId) { "Choose two distinct authenticated clients" }
    }

    sealed interface CopyResult {
        val hash: String
        /** [queued]: registered and asked to start, but still waiting in the destination's own queue. */
        data class Copied(override val hash: String, val viaMetainfo: Boolean, val queued: Boolean = false,
            /** What the destination could not take over, in plain words, or null. */
            val note: String? = null) : CopyResult
        data class NotCopied(override val hash: String, val outcome: ClientOperationOutcome) : CopyResult
        data class Refused(override val hash: String, val reason: String) : CopyResult
    }

    private val attemptLock = Mutex()
    /** The exact *object* returned by the last verified Copy; not a forgeable data-class value. */
    private class Retirement(val receipt: CopyResult.Copied,
        val job: ClientTorrent, val target: LocalJobRegistration?) {
        val source get() = job.localRegistration
    }
    private var pendingRetirement: Retirement? = null

    suspend fun localOrigin(receipt: CopyResult.Copied): LocalJobRegistration? = attemptLock.withLock {
        pendingRetirement?.takeIf { it.receipt === receipt }?.source
    }

    /** The source job a verified Copy read, for a durable Move journal. Grants no authority itself. */
    suspend fun sourceOf(receipt: CopyResult.Copied): ClientTorrent? = attemptLock.withLock {
        pendingRetirement?.takeIf { it.receipt === receipt }?.job
    }

    suspend fun copy(
        hash: String,
        targetDirectory: String?,
        startOnTarget: Boolean,
        late: LateRoute? = null,
        prepareManualLookup: suspend (String) -> Boolean = { true },
        recordMatch: suspend (LateRoute.Evidence) -> Boolean = { false },
        stillAuthorized: () -> Boolean = { true }
    ): CopyResult = attemptLock.withLock {
        // A newer attempt supersedes any earlier authority, even if refused or uncertain.
        pendingRetirement = null
        val exact = ClientHashes.requireHash(hash)
        val changed = "The selected connection changed"
        if (!stillAuthorized()) return@withLock CopyResult.Refused(exact, changed)
        val caps = try { source.session().capabilities }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { return@withLock CopyResult.Refused(exact, "Source client unavailable") }
        if (ClientCapability.EXPORT_JOB !in caps)
            return@withLock CopyResult.Refused(exact, "Source cannot export this job")
        val present = try { sourceClient.torrent(exact) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { return@withLock CopyResult.Refused(exact, "Could not read the source first") }
            ?: return@withLock CopyResult.Refused(exact, "Transfer is not in the source client")
        if (!present.hash.equals(exact, ignoreCase = true))
            return@withLock CopyResult.Refused(exact, "Source returned a different transfer")
        if (!stillAuthorized()) return@withLock CopyResult.Refused(exact, changed)
        val recreate = try { sourceClient.transferSource(exact) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            ?: return@withLock CopyResult.Refused(exact,
                "This job cannot be re-created faithfully (private or no metainfo)")
        if (recreate.infoHash != exact)
            return@withLock CopyResult.Refused(exact, "Source exported a different identity")
        var layout: List<TorrentMetainfoFile>? = null
        val approved = if (late == null) recreate else {
            if (startOnTarget || targetDirectory != late.directory || !stillAuthorized() || !late.current())
                return@withLock CopyResult.Refused(exact, changed)
            val match = late.prepare(present, recreate, targetClientId, target.session(refresh = true))
                ?: return@withLock CopyResult.Refused(exact, "No eligible stopped public job matched the approved rule")
            if (!stillAuthorized() || !late.current() || !recordMatch(match.evidence) ||
                !stillAuthorized() || !late.current())
                return@withLock CopyResult.Refused(exact, "The routing decision could not be recorded or changed")
            layout = match.files
            match.source
        }
        val choices = if (late == null) choicesFor(exact, approved, present) else JobFileChoices.Plan()
        if (approved is ClientAddSource.Magnet && ClientCapability.ADD_MAGNET !in choices.capabilities.orEmpty() && choices.capabilities != null)
            return@withLock CopyResult.Refused(exact,
                "The destination needs the .torrent file, and this client shares only a link")
        // aria2 takes a magnet only stopped. A job never starts there with files the person had skipped.
        val stoppedOnly = targetClient.kind == TorrentClientKind.ARIA2 && !targetClient.startsAfterStoppedAdd(approved)
        val start = startOnTarget && !stoppedOnly && !choices.skipsLost
        val directory = targetDirectory ?: choices.directory.takeIf { targetClient.kind == TorrentClientKind.BIGLYBT }
        val note = listOfNotNull(choices.note, "It was added stopped. Start it there".takeIf { startOnTarget && !start })
            .joinToString(". ").ifEmpty { null }
        val outcome = target.add(ClientAddRequest(approved, directory, start, choices.skipped, choices.levels),
            beforeAdd = {
                val owner = present.localRegistration
                when {
                    !stillAuthorized() -> changed
                    late != null && (!late.current() ||
                        (sourceClient as? io.github.gamesbyian.chunks.LocalTorrentClient)
                            ?.stoppedRouteOwner(exact, late.registration, layout) != true) -> changed
                    late == null && !prepareManualLookup(exact) -> "Could not preserve the automatic lookup exclusion"
                    late != null && !late.prepareLookup() -> "Could not preserve the automatic lookup exclusion"
                    late != null && (sourceClient as? io.github.gamesbyian.chunks.LocalTorrentClient)
                        ?.stoppedRouteOwner(exact, late.registration, layout) != true -> changed
                    late == null && owner != null && !sameSource(exact, owner) -> "Local source changed before Copy"
                    !stillAuthorized() || late?.current?.invoke() == false -> changed
                    else -> null
                }
            })
        // A queued job is registered exactly as requested. Only when it runs is up to the client.
        val queued = start && outcome is ClientOperationOutcome.Pending &&
            outcome.observed?.runState == ClientRunState.QUEUED
        val observed = when {
            outcome is ClientOperationOutcome.Verified -> outcome.observed
            queued -> (outcome as ClientOperationOutcome.Pending).observed
            else -> return@withLock CopyResult.NotCopied(exact, outcome)
        }
        if (!stillAuthorized())
            return@withLock CopyResult.NotCopied(exact, ClientOperationOutcome.Pending(exact, null,
                "Connection changed after registration. Check the original destination. The source job was kept"))

        CopyResult.Copied(exact, recreate is ClientAddSource.TorrentFile, queued, note).also {
            pendingRetirement = Retirement(it, present, observed?.localRegistration)
        }
    }

    /** The source's own file choices, in the form this destination can store. Unreadable ones are said, never guessed. */
    private suspend fun choicesFor(hash: String, form: ClientAddSource, present: ClientTorrent): JobFileChoices.Plan {
        val session = try { target.session(refresh = true) }
            catch (e: CancellationException) { throw e }
            // The Add reads the same session again and refuses in its own words.
            catch (_: Exception) { return JobFileChoices.Plan() }
        val files = try { sourceClient.reportedFiles(hash) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        return JobFileChoices.plan(form, files, (present.totalBytes ?: 0) > 0, session)
    }

    private suspend fun sameSource(hash: String, owner: LocalJobRegistration): Boolean = try {
        sourceClient.torrent(hash)?.localRegistration == owner
    } catch (e: CancellationException) { throw e }
      catch (_: Exception) { false }

    /**
     * Second, separately user-confirmed step of Move. Must present the *same*
     * successful Copy result object returned by this transfer instance.
     * A duplicate target, stale receipt, forged equal value or failed Copy
     * never authorizes source removal. Consume before any source write so
     * Pending/Uncertain outcomes cannot be replayed blindly.
     */
    suspend fun retireSource(
        hash: String,
        confirmedCopy: CopyResult.Copied,
        /** Durable before the one removal request; asked once. */
        journal: () -> Boolean = { true },
        stillAuthorized: () -> Boolean = { true }
    ): ClientOperationOutcome = attemptLock.withLock {
        val exact = ClientHashes.requireHash(hash)
        val receipt = pendingRetirement
        if (receipt == null || receipt.receipt !== confirmedCopy || confirmedCopy.hash != exact)
            return@withLock ClientOperationOutcome.Refused(exact,
                "No verified Copy for this exact client and transfer; source kept")
        pendingRetirement = null
        retire(exact, receipt.source, { true }, { it.localRegistration == receipt.target }, journal, stillAuthorized)
    }

    /**
     * The same second step for a Move journaled by an earlier verified Copy, after
     * navigation, reconnection or process death. [reviewed] is the source job as it
     * was just read and shown for this consent. Both sides are read again: the
     * destination must hold the exact job and the source must still be [reviewed].
     */
    suspend fun retireReviewed(
        hash: String,
        reviewed: ClientTorrent,
        journal: () -> Boolean,
        stillAuthorized: () -> Boolean
    ): ClientOperationOutcome = attemptLock.withLock {
        val exact = ClientHashes.requireHash(hash)
        pendingRetirement = null
        // A reported BEP 52 job never grants a v1 operation.
        if (!reviewed.hash.equals(exact, ignoreCase = true) || reviewed.reportedBep52 != null)
            return@withLock ClientOperationOutcome.Refused(exact, "This job cannot be identified exactly; source kept")
        retire(exact, reviewed.localRegistration, { row ->
            row.reportedBep52 == null && row.name == reviewed.name &&
                row.downloadDirectory == reviewed.downloadDirectory && row.localRegistration == reviewed.localRegistration
        }, { it.reportedBep52 == null }, journal, stillAuthorized)
    }

    private suspend fun retire(
        exact: String, sourceOwner: LocalJobRegistration?, sourceReviewed: (ClientTorrent) -> Boolean,
        targetReviewed: (ClientTorrent) -> Boolean, journal: () -> Boolean, stillAuthorized: () -> Boolean
    ): ClientOperationOutcome {
        val connectionChanged = "The selected connection changed; source job kept"
        if (!stillAuthorized()) return ClientOperationOutcome.Refused(exact, connectionChanged)
        val stillOnTarget = try { targetClient.torrent(exact) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        if (stillOnTarget?.hash?.equals(exact, ignoreCase = true) != true || !targetReviewed(stillOnTarget))
            return ClientOperationOutcome.Refused(exact,
                "The target no longer shows this job; source kept")
        var journaled = false
        return source.removeJob(exact, sourceOwner, sourceReviewed) {
            if (!stillAuthorized()) throw ClientRefusedException(connectionChanged)
            // A protocol challenge can dispatch twice; the durable record is written once.
            if (!journaled && !journal().also { journaled = it }) throw ClientRefusedException("The move could not be saved on this device; source job kept")
        }
    }
}

package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.github.gamesbyian.chunks.l10n.tr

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
    private val target: ClientOperations,
    sourceClientId: String,
    private val targetClientId: String
) {
    private val sourceClient get() = source.client
    private val targetClient get() = target.client

    init {
        require(sourceClient !== targetClient) { tr("common.choose_two_different_clients", "Choose two different clients") }
        require(sourceClientId.isNotBlank() && targetClientId.isNotBlank() &&
            sourceClientId != targetClientId) { tr("rpc.client_job_transfer.choose_two_distinct_authenticated_clients",
                "Choose two distinct authenticated clients") }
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
        val job: ClientTorrent, val target: LocalJobRegistration?)
    private var pendingRetirement: Retirement? = null

    suspend fun localOrigin(receipt: CopyResult.Copied): LocalJobRegistration? = sourceOf(receipt)?.localRegistration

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
        val changed = tr("common.the_selected_connection_changed", "The selected connection changed")
        if (!stillAuthorized()) return@withLock CopyResult.Refused(exact, changed)
        val caps = try { source.session().capabilities }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { return@withLock CopyResult.Refused(exact, tr("rpc.client_job_transfer.source_client_unavailable",
                "Source client unavailable")) }
        if (ClientCapability.EXPORT_JOB !in caps)
            return@withLock CopyResult.Refused(exact, tr("rpc.client_job_transfer.source_cannot_export_this_job",
                "Source cannot export this job"))
        val present = try { sourceClient.torrent(exact) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { return@withLock CopyResult.Refused(exact, tr("common.could_not_read_the_source_first",
                "Could not read the source first")) }
            ?: return@withLock CopyResult.Refused(exact, tr("common.transfer_is_not_in_the_source_client",
                "Transfer is not in the source client"))
        if (!present.hash.equals(exact, ignoreCase = true))
            return@withLock CopyResult.Refused(exact, tr("rpc.client_job_transfer.source_returned_a_different_transfer",
                "Source returned a different transfer"))
        if (!stillAuthorized()) return@withLock CopyResult.Refused(exact, changed)
        val recreate = try { sourceClient.transferSource(exact) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            ?: return@withLock CopyResult.Refused(exact,
                tr("rpc.client_job_transfer.this_job_cannot_be_re_created_faithfully",
                    "This job cannot be re-created faithfully (private or no metainfo)"))
        if (recreate.infoHash != exact)
            return@withLock CopyResult.Refused(exact, tr("rpc.client_job_transfer.source_exported_a_different_identity",
                "Source exported a different identity"))
        var layout: List<TorrentMetainfoFile>? = null
        val approved = if (late == null) recreate else {
            if (startOnTarget || targetDirectory != late.directory || !stillAuthorized() || !late.current())
                return@withLock CopyResult.Refused(exact, changed)
            val match = late.prepare(present, recreate, targetClientId, target.session(refresh = true))
                ?: return@withLock CopyResult.Refused(exact, tr("rpc.client_job_transfer.no_eligible_stopped_public_job_matched_the",
                    "No eligible stopped public job matched the approved rule"))
            if (!stillAuthorized() || !late.current() || !recordMatch(match.evidence) ||
                !stillAuthorized() || !late.current())
                return@withLock CopyResult.Refused(exact, tr("rpc.client_job_transfer.the_routing_decision_could_not_be_recorded",
                    "The routing decision could not be recorded or changed"))
            layout = match.files
            match.source
        }
        val choices = if (late == null) choicesFor(exact, approved, present) else JobFileChoices.Plan()
        if (approved is ClientAddSource.Magnet && ClientCapability.ADD_MAGNET !in choices.capabilities.orEmpty() && choices.capabilities != null)
            return@withLock CopyResult.Refused(exact,
                tr("rpc.client_job_transfer.the_destination_needs_the_torrent_file_and",
                    "The destination needs the .torrent file, and this client shares only a link"))
        // A job never starts there with files the person had skipped.
        val start = startOnTarget && !choices.skipsLost
        val directory = targetDirectory ?: choices.directory.takeIf { targetClient.kind == TorrentClientKind.BIGLYBT }
        val note = listOfNotNull(choices.note, tr("rpc.client_job_transfer.it_was_added_stopped_start_it_there",
            "It was added stopped. Start it there").takeIf { startOnTarget && !start })
            .joinToString(". ").ifEmpty { null }
        val outcome = target.add(ClientAddRequest(approved, directory, start, choices.skipped, choices.levels),
            beforeAdd = {
                val owner = present.localRegistration
                when {
                    !stillAuthorized() -> changed
                    late != null && (!late.current() ||
                        (sourceClient as? io.github.gamesbyian.chunks.LocalTorrentClient)
                            ?.stoppedRouteOwner(exact, late.registration, layout) != true) -> changed
                    late == null && !prepareManualLookup(exact) -> tr("rpc.client_job_transfer.could_not_preserve_the_automatic_lookup_exclusion",
                        "Could not preserve the automatic lookup exclusion")
                    late != null && !late.prepareLookup() -> tr("rpc.client_job_transfer.could_not_preserve_the_automatic_lookup_exclusion",
                        "Could not preserve the automatic lookup exclusion")
                    late != null && (sourceClient as? io.github.gamesbyian.chunks.LocalTorrentClient)
                        ?.stoppedRouteOwner(exact, late.registration, layout) != true -> changed
                    late == null && owner != null && !sameSource(exact, owner) -> tr("rpc.client_job_transfer.local_source_changed_before_copy",
                        "Local source changed before Copy")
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
                tr("common.connection_changed_after_registration_check_the_original",
                    "Connection changed after registration. Check the original destination. The source job was kept")))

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
                tr("rpc.client_job_transfer.no_verified_copy_for_this_exact_client",
                    "No verified Copy for this exact client and transfer; source kept"))
        pendingRetirement = null
        retire(exact, receipt.job, { it.localRegistration == receipt.target }, journal, stillAuthorized)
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
        retire(exact, reviewed, { true }, journal, stillAuthorized)
    }

    private suspend fun retire(
        exact: String, reviewed: ClientTorrent, targetReviewed: (ClientTorrent) -> Boolean,
        journal: () -> Boolean, stillAuthorized: () -> Boolean
    ): ClientOperationOutcome {
        if (!reviewed.hash.equals(exact, ignoreCase = true) || reviewed.reportedBep52 != null)
            return ClientOperationOutcome.Refused(exact, tr("rpc.client_job_transfer.this_job_cannot_be_identified_exactly_source",
                "This job cannot be identified exactly; source kept"))
        val connectionChanged = tr("common.the_selected_connection_changed_source_job_kept",
            "The selected connection changed; source job kept")
        if (!stillAuthorized()) return ClientOperationOutcome.Refused(exact, connectionChanged)
        val stillOnTarget = try { targetClient.torrent(exact) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        if (stillOnTarget?.hash?.equals(exact, ignoreCase = true) != true ||
            stillOnTarget.reportedBep52 != null || !targetReviewed(stillOnTarget))
            return ClientOperationOutcome.Refused(exact,
                tr("common.the_target_no_longer_shows_this_job", "The target no longer shows this job; source kept"))
        var journaled = false
        return source.removeJob(exact, reviewed.localRegistration, reviewed = { row ->
            row.reportedBep52 == null && row.name == reviewed.name &&
                row.downloadDirectory == reviewed.downloadDirectory && row.localRegistration == reviewed.localRegistration
        }) {
            if (!stillAuthorized()) throw ClientRefusedException(connectionChanged)
            // A protocol challenge can dispatch twice; the durable record is written once.
            if (!journaled && !journal().also { journaled = it }) throw ClientRefusedException(tr("common.the_move_could_not_be_saved_on",
                "The move could not be saved on this device; source job kept"))
        }
    }
}

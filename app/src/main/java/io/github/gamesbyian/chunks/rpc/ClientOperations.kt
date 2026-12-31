package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Result of one user-authorized operation on one exact client + hash.
 * Requested/acknowledged is never success: only [Verified] means a fresh
 * exact-hash readback observed the requested postcondition.
 */
internal sealed interface ClientOperationOutcome {
    val hash: String

    data class Verified(override val hash: String, val observed: ClientTorrent?) : ClientOperationOutcome
    /** Write acknowledged; readback has not (yet) shown the postcondition. */
    data class Pending(override val hash: String, val observed: ClientTorrent?, val reason: String,
        /** Independently observed job absence; consequential payload deletion remains unverified. */
        val registrationAbsent: Boolean = false) :
        ClientOperationOutcome
    /** Delivery unknown. Refresh read-only; never automatically repeat. */
    data class Uncertain(override val hash: String, val reason: String) : ClientOperationOutcome
    /** Nothing was written (precondition, capability or definite refusal). */
    data class Refused(override val hash: String, val reason: String, val why: Why = Why.OTHER) : ClientOperationOutcome

    /** What a caller may act on. [Refused.reason] is only shown, because it may be in any language. */
    enum class Why { OTHER, ALREADY_PRESENT, /** Nothing was wrong with the request; a later try may work. */ UNAVAILABLE }

    /** The same outcome, answered under the key its receipt uses. */
    fun under(key: String): ClientOperationOutcome = when (this) {
        is Verified -> copy(hash = key)
        is Pending -> copy(hash = key)
        is Uncertain -> copy(hash = key)
        is Refused -> copy(hash = key)
    }
}

/**
 * Optional caller-owned mutation lease. Called only after shared preflight,
 * immediately before entering an adapter write. Adapter-specific additional
 * checks may still refuse; crossing this boundary means a write is possible,
 * not that the remote daemon received it.
 */
internal class ClientOperationWriteBoundary(private val check: () -> Unit) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ClientOperationWriteBoundary>
    fun beforeWrite() = check()
}

/**
 * The single application-level workflow shared by every client, Local included.
 * Protocol differences live only behind [TorrentClient] and its
 * [ClientCapability] set; this object never branches on backend kind.
 */
internal class ClientOperations(
    /** The exact client this workflow drives (shared with Move). */
    val client: TorrentClient,
    private val readbackAttempts: Int = 12,
    private val readbackDelayMillis: Long = 750,
    /**
     * Extra exact reads a stopped Add must STAY stopped for. Some clients
     * (qBittorrent with a magnet) first report paused, then start fetching
     * metadata: a fleeting paused observation cannot prove a stopped Add.
     */
    private val stoppedSettleReads: Int = 4
) {
    private var cachedSession: ClientSessionInfo? = null

    suspend fun session(refresh: Boolean = false): ClientSessionInfo =
        cachedSession?.takeUnless { refresh } ?: client.session().also { cachedSession = it }

    /** Explicit read of one exact transfer's files (no mutation). */
    suspend fun files(hash: String): List<ClientFile> = client.files(ClientHashes.requireHash(hash))

    suspend fun add(
        request: ClientAddRequest,
        reviewedDefaultDirectory: String? = null,
        /** A policy set up on the verified stopped job before the requested Start. Not combined with file choices. */
        beforeStart: (suspend (hash: String) -> Unit)? = null,
        beforeAdd: suspend () -> String? = { null }
    ): ClientOperationOutcome {
        val expectedDirectory = request.directory ?: reviewedDefaultDirectory
        return when {
            request.seeding != null && client !is Aria2Rpc.AddClient -> ClientOperationOutcome.Refused(request.source.infoHash,
                tr("rpc.client_operations.this_client_does_not_take_seeding_limits",
                    "This client does not take seeding limits with an Add; nothing was added"))
            beforeStart != null && request.hasFileChoices -> ClientOperationOutcome.Refused(request.source.infoHash,
                tr("rpc.client_operations.file_choices_and_a_pre_start_setup",
                    "File choices and a pre-Start setup cannot be combined; nothing was added"))
            request.startNow && client.startsAfterStoppedAdd(request.source) ->
                addThenStart(request, reviewedDefaultDirectory, expectedDirectory, beforeStart, beforeAdd)
            beforeStart != null -> addThenPrepare(request, expectedDirectory, beforeAdd, beforeStart)
            request.hasFileChoices -> addWithFileChoices(request, expectedDirectory, beforeAdd)
            else -> addOnce(request, expectedDirectory, beforeAdd)
        }
    }

    /** For a client whose own Add cannot start: the whole stopped Add, verified, and only then the requested Start. */
    private suspend fun addThenStart(request: ClientAddRequest, reviewedDefault: String?, expectedDirectory: String?,
                                     beforeStart: (suspend (hash: String) -> Unit)?, beforeAdd: suspend () -> String?): ClientOperationOutcome {
        val added = add(request.copy(startNow = false), reviewedDefault, beforeStart, beforeAdd)
        if (added !is ClientOperationOutcome.Verified) return added
        return when (val started = setStarted(added.hash, true, expectedDirectory)) {
            is ClientOperationOutcome.Refused ->
                ClientOperationOutcome.Pending(added.hash, added.observed, tr("common.added_stopped_start_was_refused",
                    "Added stopped; Start was refused"))
            else -> started
        }
    }

    /** Stopped Add (verified) → the setup → the requested Start. The setup never replays the Add. */
    private suspend fun addThenPrepare(
        request: ClientAddRequest,
        expectedDirectory: String?,
        beforeAdd: suspend () -> String?,
        beforeStart: suspend (hash: String) -> Unit
    ): ClientOperationOutcome {
        val hash = request.source.infoHash
        val added = addOnce(request.copy(startNow = false), expectedDirectory, beforeAdd)
        if (added !is ClientOperationOutcome.Verified) return added
        beforeStart(added.hash)
        if (!request.startNow) return added
        return when (val started = setStarted(hash, true, expectedDirectory)) {
            is ClientOperationOutcome.Refused ->
                ClientOperationOutcome.Pending(hash, added.observed, tr("common.added_stopped_start_was_refused",
                    "Added stopped; Start was refused"))
            else -> started
        }
    }

    /**
     * Reviewed file choices (skips and Low/High) for every engine, one gated
     * step at a time: stopped Add (verified) → the registered job's own layout
     * must match the reviewed index AND path → ONE priorities write (verified)
     * → the requested Start. A level the client cannot store is refused before
     * any write, never silently mapped. A failure after registration leaves the
     * job stopped and is reported, never replayed; Start is never sent unless
     * the choices were verified.
     */
    private suspend fun addWithFileChoices(
        request: ClientAddRequest,
        expectedDirectory: String?,
        beforeAdd: suspend () -> String?
    ): ClientOperationOutcome {
        val hash = request.source.infoHash
        val source = request.source as? ClientAddSource.TorrentFile
            ?: return ClientOperationOutcome.Refused(hash, tr("common.file_choices_need_reviewed_metainfo",
                "File choices need reviewed metainfo"))
        val reviewed = request.reviewedChoices
        val paths = reviewed.mapValues { (_, choice) -> choice.path }
        if (!ClientFileLayout.reviewMatches(source.preview, paths))
            return ClientOperationOutcome.Refused(hash, tr("common.file_choices_no_longer_match_the_reviewed",
                "File choices no longer match the reviewed metainfo; nothing was added"))
        val session = try { session() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { return ClientOperationOutcome.Refused(hash, tr("common.client_session_unavailable",
                "Client session unavailable"), ClientOperationOutcome.Why.UNAVAILABLE) }
        val caps = session.capabilities
        if (!session.canSelectFilesAtAdd) {
            val missing = if (ClientCapability.ADD_STOPPED !in caps) ClientCapability.ADD_STOPPED
                else ClientCapability.FILE_PRIORITIES
            return ClientOperationOutcome.Refused(hash, tr("rpc.client_operations.client_does_not_support_needed_for_file",
                "Client does not support {missingName} (needed for file choices)",
                missing.name))
        }
        request.filePriorities.values.map { it.priority }.firstOrNull { it !in session.filePriorities }?.let {
            return ClientOperationOutcome.Refused(hash,
                tr("rpc.client_operations.this_client_cannot_store_file_priority_nothing",
                    "This client cannot store {name} file priority; nothing was added",
                    it.name.lowercase()))
        }
        if (ClientCapability.ADD_WITH_FILE_CHOICES in caps) {
            // The client applies the choices inside its own Add; verify them here.
            val added = addOnce(request, expectedDirectory, beforeAdd)
            if (added is ClientOperationOutcome.Refused || added is ClientOperationOutcome.Uncertain) return added
            return if (choicesObserved(hash, source.preview, reviewed)) added
            else ClientOperationOutcome.Pending(hash, (added as? ClientOperationOutcome.Verified)?.observed,
                tr("rpc.client_operations.added_the_file_choices_were_not_confirmed", "Added; the file choices were not confirmed"))
        }
        val added = addOnce(request.copy(startNow = false, skippedFiles = emptyMap(), filePriorities = emptyMap()),
            expectedDirectory, beforeAdd)
        if (added !is ClientOperationOutcome.Verified) return added
        val files = try { client.files(hash) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        files?.let { ClientFileLayout.match(it, source.preview, paths) }
            ?: return ClientOperationOutcome.Pending(hash, added.observed,
                tr("rpc.client_operations.added_stopped_its_file_list_did_not",
                    "Added stopped; its file list did not match the review, so no file choices were applied and it was not started"))
        val applied = setFilePrioritiesChecked(hash, reviewed.mapValues { (_, choice) -> choice.priority },
            layoutValid = { ClientFileLayout.match(it, source.preview, paths) != null })
        if (applied !is ClientOperationOutcome.Verified) return when (applied) {
            is ClientOperationOutcome.Uncertain -> applied
            else -> ClientOperationOutcome.Pending(hash, added.observed,
                tr("rpc.client_operations.added_stopped_the_file_choices_were_not",
                    "Added stopped; the file choices were not confirmed, so it was not started"))
        }
        if (!request.startNow) return ClientOperationOutcome.Verified(hash, added.observed)
        return when (val started = setStarted(hash, true, expectedDirectory)) {
            is ClientOperationOutcome.Refused ->
                ClientOperationOutcome.Pending(hash, added.observed, tr("rpc.client_operations.added_stopped_with_file_choices_start_was",
                    "Added stopped with file choices; Start was refused"))
            else -> started
        }
    }

    private suspend fun choicesObserved(hash: String, preview: TorrentMetainfoPreview,
        reviewed: Map<Int, ReviewedFilePriority>): Boolean {
        repeat(readbackAttempts) { attempt ->
            if (attempt > 0) delay(readbackDelayMillis)
            val files = try { client.files(hash) } catch (e: CancellationException) { throw e }
                catch (_: Exception) { null } ?: return@repeat
            ClientFileLayout.match(files, preview, reviewed.mapValues { (_, choice) -> choice.path }) ?: return false
            val byIndex = files.associateBy { it.index }
            if (reviewed.all { (index, choice) -> byIndex[index]?.priority == choice.priority }) return true
        }
        return false
    }

    private suspend fun addOnce(
        request: ClientAddRequest,
        expectedDirectory: String?,
        beforeAdd: suspend () -> String?
    ): ClientOperationOutcome {
        val hash = request.source.infoHash
        val caps = try { session().capabilities } catch (e: CancellationException) { throw e }
            catch (_: Exception) { return ClientOperationOutcome.Refused(hash, tr("common.client_session_unavailable",
                "Client session unavailable"), ClientOperationOutcome.Why.UNAVAILABLE) }
        val needed = buildList {
            add(if (request.source is ClientAddSource.Magnet) ClientCapability.ADD_MAGNET
                else ClientCapability.ADD_TORRENT_FILE)
            if (!request.startNow) add(ClientCapability.ADD_STOPPED)
            if (request.directory != null) add(ClientCapability.ADD_TO_DIRECTORY)
        }
        needed.firstOrNull { it !in caps }?.let {
            return ClientOperationOutcome.Refused(hash, tr("rpc.client_operations.client_does_not_support",
                "Client does not support {name}",
                it.name))
        }
        when (val pre = exactRead(hash)) {
            is Read.Failed -> return ClientOperationOutcome.Refused(hash, tr("common.could_not_verify_the_client_first",
                "Could not verify the client first"), ClientOperationOutcome.Why.UNAVAILABLE)
            is Read.Present -> return ClientOperationOutcome.Refused(hash, tr("common.already_in_this_client", "Already in this client"),
                ClientOperationOutcome.Why.ALREADY_PRESENT)
            Read.Absent -> Unit
        }
        beforeAdd()?.let { return ClientOperationOutcome.Refused(hash, it, ClientOperationOutcome.Why.UNAVAILABLE) }
        write(hash) { client.add(request) }?.let { return it }
        val outcome = readback(hash) { observed ->
            when {
                observed == null -> tr("rpc.client_operations.not_yet_registered", "Not yet registered")
                expectedDirectory != null && !ClientHashes.sameDirectory(observed.downloadDirectory, expectedDirectory) ->
                    tr("rpc.client_operations.registered_in_a_different_directory", "Registered in a different directory")
                !request.startNow && observed.runState.started == true -> tr("rpc.client_operations.registered_but_running",
                    "Registered but running")
                // Clients may hash-check existing payload first; only the
                // settled stopped state satisfies a stopped Add.
                !request.startNow && observed.runState != ClientRunState.STOPPED -> tr("common.checking_existing_data",
                    "Checking existing data")
                // Add acknowledgement proves registration, not that an
                // explicitly requested Start has taken effect. QUEUED and
                // CHECKING may never advance without another authorization.
                request.startNow && observed.runState.started != true ->
                    tr("rpc.client_operations.registered_but_start_not_yet_observed", "Registered but Start not yet observed")
                else -> null
            }
        }
        if (request.startNow || outcome !is ClientOperationOutcome.Verified) return outcome
        repeat(stoppedSettleReads) {
            delay(readbackDelayMillis)
            when (val read = exactRead(hash)) {
                is Read.Present -> {
                    val observed = read.torrent
                    if (expectedDirectory != null && !ClientHashes.sameDirectory(observed.downloadDirectory, expectedDirectory))
                        return ClientOperationOutcome.Pending(hash, observed, tr("rpc.client_operations.registered_in_a_different_directory",
                            "Registered in a different directory"))
                    if (observed.runState != ClientRunState.STOPPED)
                        return ClientOperationOutcome.Pending(hash, observed,
                            tr("rpc.client_operations.registered_stopped_then_the_client_changed_it",
                                "Registered stopped, then the client changed it to {runStateName}",
                                observed.runState.name.lowercase()))
                }
                Read.Absent -> return ClientOperationOutcome.Pending(hash, null, tr("rpc.client_operations.registered_then_no_longer_listed",
                    "Registered, then no longer listed"))
                is Read.Failed -> return ClientOperationOutcome.Pending(hash, null,
                    tr("rpc.client_operations.registered_but_the_client_could_not_confirm",
                        "Registered, but the client could not confirm it stayed stopped"))
            }
        }
        return outcome
    }

    suspend fun queueAria2(hash: String, approval: Aria2Admission): ClientOperationOutcome {
        val registration = client as? Aria2LifecycleClient
            ?: return ClientOperationOutcome.Refused(hash, tr("rpc.client_operations.select_an_aria2_transfer", "Select an aria2 transfer"))
        return mutateExisting(hash, ClientCapability.START_STOP, { registration.queue(hash, approval) },
            dispatchInAdapter = true, expectedState = ClientRunState.STOPPED) {
            when {
                approval.startsNow && it?.runState !in setOf(ClientRunState.DOWNLOADING, ClientRunState.SEEDING) ->
                    tr("rpc.client_operations.active_state_not_confirmed", "Active state not confirmed")
                !approval.startsNow && it?.runState != ClientRunState.QUEUED -> tr("rpc.client_operations.waiting_state_not_confirmed",
                    "Waiting state not confirmed")
                else -> null
            }
        }
    }

    private suspend fun setReviewedState(hash: String, started: Boolean, reviewed: ClientTorrent) {
        if (client is ReviewedLocalLifecycle) client.setStartedReviewed(hash, started, reviewed.localRegistration)
        else client.setStarted(hash, started)
    }

    suspend fun stopWaiting(hash: String): ClientOperationOutcome =
        mutateExisting(hash, ClientCapability.START_STOP, { setReviewedState(hash, false, it) },
            expectedState = ClientRunState.QUEUED) { row ->
            if (row?.runState == ClientRunState.STOPPED) null else tr("rpc.client_operations.stopped_state_not_confirmed",
                "Stopped state not confirmed")
        }

    suspend fun setStarted(hash: String, started: Boolean, expectedDirectory: String? = null): ClientOperationOutcome =
        mutateExisting(hash, ClientCapability.START_STOP, { setReviewedState(hash, started, it) }, expectedDirectory) { observed ->
            when {
                observed == null -> tr("rpc.client_operations.transfer_disappeared", "Transfer disappeared")
                expectedDirectory != null && !ClientHashes.sameDirectory(observed.downloadDirectory, expectedDirectory) ->
                    tr("rpc.client_operations.registered_in_a_different_directory", "Registered in a different directory")
                started && observed.runState == ClientRunState.QUEUED -> tr("common.waiting_in_the_clients_queue",
                    "Waiting in the client's queue")
                started && observed.runState.started != true -> tr("rpc.client_operations.start_not_yet_observed", "Start not yet observed")
                !started && observed.runState != ClientRunState.STOPPED -> tr("rpc.client_operations.still_running", "Still running")
                else -> null
            }
        }

    suspend fun remove(hash: String, deleteData: Boolean): ClientOperationOutcome =
        removeRegistration(hash, deleteData)

    private suspend fun removeReviewed(hash: String, deleteData: Boolean, reviewed: ClientTorrent) {
        if (client is ReviewedLocalLifecycle) client.removeReviewed(hash, deleteData, reviewed.localRegistration)
        else client.remove(hash, deleteData)
    }

    /** Delete payload only while the exact job still points at the person's reviewed folder. */
    suspend fun removeReviewedPayload(hash: String, reviewedDirectory: String): ClientOperationOutcome =
        removeRegistration(hash, deleteData = true, reviewedDirectory = reviewedDirectory)

    /** A listed job may be removed only if the exact preflight still describes that registration. */
    suspend fun removeListedJob(
        hash: String, name: String, localToken: String?, reviewedDirectory: String?
    ): ClientOperationOutcome = removeRegistration(hash, reviewedDirectory != null, reviewedDirectory) { observed ->
        if (observed.name != name || localToken != null && observed.localRegistration?.token != localToken)
            tr("rpc.client_operations.it_changed_since_it_was_listed", "It changed since it was listed") else null
    }

    private suspend fun removeRegistration(
        hash: String, deleteData: Boolean, reviewedDirectory: String? = null,
        reviewRefusal: (ClientTorrent) -> String? = { null }
    ): ClientOperationOutcome = removeChecked(hash, deleteData,
        expectedDirectory = reviewedDirectory?.let(ClientHashes::requireDirectory),
        sharedPayloadGuard = reviewedDirectory != null && !client.provesNoSharedPayloadBeforeDelete,
        reviewRefusal = reviewRefusal) { removeReviewed(hash, deleteData, it) }

    /** [reviewed] judges the same exact pre-read that authorizes the write. */
    suspend fun removeJob(hash: String, original: LocalJobRegistration?, reviewed: (ClientTorrent) -> Boolean = { true },
        beforeWrite: () -> Unit): ClientOperationOutcome {
        val context = currentCoroutineContext()
        var dispatched = false
        val outcome = removeChecked(hash, deleteData = false, dispatchInAdapter = true) { row ->
            if (!reviewed(row)) throw ClientRefusedException(tr("common.the_source_job_changed_since_you_reviewed",
                "The source job changed since you reviewed it; source kept"))
            client.removeCopiedJob(hash, original) {
                context.ensureActive()
                context[RemoteWriteOwnerFence]?.ensureCurrent()
                beforeWrite()
                // A protocol challenge can require a second checked dispatch
                // after the first request was explicitly rejected.
                if (!dispatched) {
                    context[ClientOperationWriteBoundary]?.beforeWrite()
                    dispatched = true
                }
            }
        }
        return if (!dispatched && outcome is ClientOperationOutcome.Uncertain)
            ClientOperationOutcome.Refused(outcome.hash, tr("common.could_not_verify_the_source_before_removing",
                "Could not verify the source before removing its job"))
        else outcome
    }

    private suspend fun removeChecked(
        hash: String, deleteData: Boolean, dispatchInAdapter: Boolean = false,
        expectedDirectory: String? = null, sharedPayloadGuard: Boolean = false,
        reviewRefusal: (ClientTorrent) -> String? = { null }, send: suspend (ClientTorrent) -> Unit
    ): ClientOperationOutcome {
        val result = mutateExisting(hash, if (deleteData) ClientCapability.REMOVE_WITH_DATA else ClientCapability.REMOVE,
            send, expectedDirectory = expectedDirectory, dispatchInAdapter = dispatchInAdapter,
            sharedPayloadGuard = sharedPayloadGuard, reviewRefusal = reviewRefusal
        ) { observed ->
            if (observed == null) null else tr("common.still_registered", "Still registered")
        }
        // Registration absence proves job removal, not filesystem cleanup.
        // Local's adapter independently verifies the exact payload before a
        // normal return. An ordinary remote ACK has no such authority.
        return if (deleteData && result is ClientOperationOutcome.Verified &&
            !client.verifiesPayloadDeletionOnReturn)
            ClientOperationOutcome.Pending(result.hash, null,
                tr("common.downloaded_file_deletion_is_not_independently_verified",
                    "Downloaded-file deletion is not independently verified"), registrationAbsent = true)
        else result
    }

    suspend fun setLocation(hash: String, directory: String, moveData: Boolean): ClientOperationOutcome {
        ClientHashes.requireDirectory(directory)
        val result = mutateExisting(hash, ClientCapability.SET_LOCATION,
            { client.setLocation(hash, directory, moveData) }) { observed ->
            when {
                observed == null -> tr("rpc.client_operations.transfer_disappeared", "Transfer disappeared")
                !ClientHashes.sameDirectory(observed.downloadDirectory, directory) -> tr("rpc.client_operations.directory_not_yet_changed",
                    "Directory not yet changed")
                else -> null
            }
        }
        // The reported folder verifies the location setting. It cannot prove
        // where the payload bytes are or whether the daemon still owns them.
        return if (moveData && result is ClientOperationOutcome.Verified)
            ClientOperationOutcome.Pending(result.hash, result.observed,
                tr("rpc.client_operations.client_reports_the_new_folder_but_file",
                    "Client reports the new folder, but file relocation could not be independently verified"))
        else result
    }

    suspend fun recheck(hash: String): ClientOperationOutcome {
        val result = mutateExisting(hash, ClientCapability.RECHECK, {
            if (client is ReviewedLocalLifecycle) client.recheckReviewed(hash, it.localRegistration)
            else client.recheck(hash)
        }) { observed ->
            if (observed == null) tr("rpc.client_operations.transfer_disappeared", "Transfer disappeared") else null
        }
        // The exact read confirms registration. Only a client that observes
        // the check's completion can report a verified recheck.
        return if (result is ClientOperationOutcome.Verified && !client.observesRecheckCompletionOnReturn)
            ClientOperationOutcome.Pending(result.hash, result.observed, tr("rpc.client_operations.piece_verification_was_not_reported",
                "Piece verification was not reported"))
        else result
    }

    /**
     * Priorities are verified against a fresh file list, after mapping each
     * request to the level this client actually stores (qBittorrent has no
     * LOW, for example), so readback compares like with like.
     */
    suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>): ClientOperationOutcome =
        if (client.kind == TorrentClientKind.ARIA2) ClientOperationOutcome.Refused(hash, tr("rpc.client_operations.review_the_complete_aria2_selection",
            "Review the complete aria2 selection"))
        else if (client.kind == TorrentClientKind.BIGLYBT) ClientOperationOutcome.Refused(hash, tr("rpc.client_operations.review_the_biglybt_files",
            "Review the BiglyBT files"))
        else setFilePrioritiesChecked(hash, priorities, layoutValid = { true })

    /** A Details edit remains bound to the roster and touched priorities shown in its review. */
    suspend fun setReviewedFilePriorities(
        hash: String, reviewed: List<ClientFile>, priorities: Map<Int, ClientFilePriority>
    ): ClientOperationOutcome {
        val expected = reviewed.associateBy { it.index }
        // aria2 replaces every wanted index in one operation, including untouched siblings.
        val changes = if (client.kind == TorrentClientKind.ARIA2) {
            if (priorities.isEmpty() || !expected.keys.containsAll(priorities.keys) ||
                priorities.values.any { it != ClientFilePriority.NORMAL && it != ClientFilePriority.SKIP })
                return ClientOperationOutcome.Refused(hash, tr("rpc.client_operations.review_wanted_and_skipped_files",
                    "Review wanted and skipped files"))
            expected.mapValues { (index, file) -> priorities[index] ?: file.priority }.also { selection ->
                if (selection.size < 2 || ClientFilePriority.NORMAL !in selection.values)
                    return ClientOperationOutcome.Refused(hash, tr("common.keep_at_least_one_file_selected",
                        "Keep at least one file selected"))
            }
        } else priorities
        return setFilePrioritiesChecked(hash, changes,
            layoutValid = { rows ->
                ClientFileLayout.sameRoster(reviewed, rows) && (client.kind != TorrentClientKind.BIGLYBT ||
                    rows.all { it.index in changes || it == expected[it.index] })
            },
            precondition = { rows ->
                rows.all { it.index !in changes || it.priority == expected.getValue(it.index).priority }
            })
    }

    internal suspend fun setFilePrioritiesChecked(
        hash: String,
        priorities: Map<Int, ClientFilePriority>,
        layoutValid: (List<ClientFile>) -> Boolean,
        precondition: (List<ClientFile>) -> Boolean = { true }
    ): ClientOperationOutcome {
        val exact = ClientHashes.requireHash(hash)
        if (priorities.isEmpty()) return ClientOperationOutcome.Refused(exact, tr("rpc.client_operations.no_file_priorities_requested",
            "No file priorities requested"))
        val info = try { session() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { return ClientOperationOutcome.Refused(exact, tr("common.client_session_unavailable",
                "Client session unavailable"), ClientOperationOutcome.Why.UNAVAILABLE) }
        if (ClientCapability.FILE_PRIORITIES !in info.capabilities)
            return ClientOperationOutcome.Refused(exact, tr("rpc.client_operations.client_does_not_support_file_priorities",
                "Client does not support file priorities"))
        val requested = priorities.mapValues { info.storable(it.value) }
        val before = try { client.files(exact) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { return ClientOperationOutcome.Refused(exact, tr("rpc.client_operations.could_not_read_the_file_list_first",
                "Could not read the file list first")) }
        val known = before.map { it.index }.toSet()
        if (!ClientFileLayout.validRoster(before) || !known.containsAll(requested.keys) ||
            !layoutValid(before) || !precondition(before))
            return ClientOperationOutcome.Refused(exact, tr("common.file_list_changed_refresh_first", "File list changed; refresh first"))
        write(exact) {
            client.setFilePriorities(exact, requested) { rows ->
                ClientFileLayout.sameRoster(before, rows) && layoutValid(rows) && precondition(rows)
            }
        }?.let { return it }
        repeat(readbackAttempts) { attempt ->
            if (attempt > 0) delay(readbackDelayMillis)
            val files = try { client.files(exact) } catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            if (files != null && ClientFileLayout.sameRoster(before, files) && layoutValid(files)) {
                val observed = files.associate { it.index to it.priority }
                val ok = requested.all { (index, wanted) -> observed[index] == wanted }
                if (ok) return ClientOperationOutcome.Verified(exact, null)
            }
        }
        return ClientOperationOutcome.Pending(exact, null, tr("rpc.client_operations.file_priorities_not_yet_observed",
            "File priorities not yet observed"))
    }

    /**
     * O103/O140: renames files or folders of one transfer on the client's own disk, one request after another.
     * [reviewed] is the file list the names were chosen from. Before each request the server must show the old name
     * and must not show the new one, because clients replace an unrelated file silently. Afterwards both the client's
     * file list and the server's folder must show the change. The first one that is not confirmed ends the sequence.
     */
    suspend fun rename(hash: String, reviewed: List<ClientFile>, changes: List<ClientRename>): ClientOperationOutcome {
        val exact = ClientHashes.requireHash(hash)
        fun refused(reason: String) = ClientOperationOutcome.Refused(exact, reason)
        ClientRename.problem(reviewed, changes)?.let { return refused(it) }
        if (!client.renamesFiles) return refused(tr("common.this_client_does_not_rename_files", "This client does not rename files"))
        val checked = try { client.renameProblem() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { tr("common.client_session_unavailable", "Client session unavailable") }
        if (checked != null) return refused(checked)
        val torrent = when (val read = exactRead(exact)) {
            is Read.Present -> read.torrent
            Read.Absent -> return refused(tr("common.transfer_is_not_in_this_client", "Transfer is not in this client"))
            is Read.Failed -> return refused(tr("rpc.client_operations.could_not_verify_the_transfer_first",
                "Could not verify the transfer first"))
        }
        val folder = torrent.downloadDirectory?.trimEnd('/')
        if (folder == null || !ClientHashes.usableDirectory("$folder/x"))
            return refused(tr("rpc.client_operations.the_client_did_not_report_this_transfers",
                "The client did not report this transfer's folder"))
        ClientPayloadOverlap.renameRefusal(client, torrent, ClientRename.touched(folder, changes))?.let { return refused(it) }
        var expected = reviewed
        changes.forEachIndexed { step, change ->
            fun stopped(reason: String) = if (step == 0) refused(reason) else ClientOperationOutcome.Pending(exact, null,
                tr("rpc.client_operations.of_new_names_are_confirmed_the_rest",
                    "{step} of {changesCount} new names are confirmed. The rest were not sent: {reason}",
                    step, changes.size, reason))
            val now = exactRead(exact)
            if (now !is Read.Present || !ClientHashes.sameDirectory(now.torrent.downloadDirectory, folder))
                return stopped(tr("common.the_transfer_changed", "The transfer changed"))
            val before = try { client.files(exact) } catch (e: CancellationException) { throw e }
                catch (_: Exception) { return stopped(tr("rpc.client_operations.could_not_read_the_file_list_first",
                    "Could not read the file list first")) }
            if (!ClientFileLayout.sameRoster(expected, before)) return stopped(tr("common.file_list_changed_refresh_first",
                "File list changed; refresh first"))
            ClientRename.unfinished(before, change)?.let { return stopped(it) }
            val free = try { client.showsOnlyFirst(folder + "/" + change.from, folder + "/" + change.to) }
                catch (e: CancellationException) { throw e }
                catch (e: ClientRefusedException) { return stopped(e.message ?: tr("rpc.client_operations.the_new_name_could_not_be_checked",
                    "The new name could not be checked")) }
                catch (_: Exception) { return stopped(tr("rpc.client_operations.the_new_name_could_not_be_checked",
                    "The new name could not be checked")) }
            if (!free) return stopped(tr("rpc.client_operations.the_client_does_not_show_the_old",
                "The client does not show the old name, or already has something with the new name"))
            // One receipt covers the sequence, so only its first request crosses the write boundary.
            when (val failed = write(exact, dispatchInAdapter = step > 0) { client.rename(exact, change) }) {
                null -> Unit
                is ClientOperationOutcome.Refused -> return stopped(failed.reason)
                else -> return failed
            }
            expected = change.applied(before)
            if (!renamed(exact, folder, before, expected)) return ClientOperationOutcome.Pending(exact, null,
                if (step == 0) tr("rpc.client_operations.the_new_name_was_not_observed_on", "The new name was not observed on the client")
                else tr("rpc.client_operations.of_new_names_are_confirmed_and_the",
                    "{step} of {changesCount} new names are confirmed, and the next one was not observed on the client",
                    step, changes.size))
        }
        return ClientOperationOutcome.Verified(exact, null)
    }

    /** A client can list a new name that its disk does not have, so one moved file is looked up there too. */
    private suspend fun renamed(hash: String, folder: String, before: List<ClientFile>, after: List<ClientFile>): Boolean {
        val old = before.associateBy { it.index }
        val moved = after.first { it.path != old.getValue(it.index).path && it.sizeBytes > 0 }
        repeat(readbackAttempts) { attempt ->
            if (attempt > 0) delay(readbackDelayMillis)
            val shown = try {
                ClientFileLayout.sameRoster(after, client.files(hash)) &&
                    client.showsOnlyFirst(folder + "/" + moved.path, folder + "/" + old.getValue(moved.index).path)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            if (shown) return true
        }
        return false
    }

    private suspend fun mutateExisting(
        hash: String,
        capability: ClientCapability,
        send: suspend (ClientTorrent) -> Unit,
        expectedDirectory: String? = null,
        dispatchInAdapter: Boolean = false,
        /** Prove read-only, after the exact pre-read and before any write, that no sibling job shares this payload. */
        sharedPayloadGuard: Boolean = false,
        expectedState: ClientRunState? = null,
        reviewRefusal: (ClientTorrent) -> String? = { null },
        unmet: (ClientTorrent?) -> String?
    ): ClientOperationOutcome {
        val exact = ClientHashes.requireHash(hash)
        val caps = try { session().capabilities } catch (e: CancellationException) { throw e }
            catch (_: Exception) { return ClientOperationOutcome.Refused(exact, tr("common.client_session_unavailable",
                "Client session unavailable"), ClientOperationOutcome.Why.UNAVAILABLE) }
        if (capability !in caps)
            return ClientOperationOutcome.Refused(exact, tr("rpc.client_operations.client_does_not_support_2",
                "Client does not support {capabilityName}",
                capability.name))
        val reviewed = when (val pre = exactRead(exact)) {
            is Read.Failed -> return ClientOperationOutcome.Refused(exact, tr("rpc.client_operations.could_not_verify_the_transfer_first",
                "Could not verify the transfer first"))
            Read.Absent -> return ClientOperationOutcome.Refused(exact, tr("common.transfer_is_not_in_this_client",
                "Transfer is not in this client"))
            is Read.Present -> {
                reviewRefusal(pre.torrent)?.let { return ClientOperationOutcome.Refused(exact, it) }
                if (expectedDirectory != null &&
                    !ClientHashes.sameDirectory(pre.torrent.downloadDirectory, expectedDirectory))
                    return ClientOperationOutcome.Refused(exact, tr("rpc.client_operations.transfer_is_no_longer_in_the_reviewed",
                        "Transfer is no longer in the reviewed folder"))
                if (expectedState != null && pre.torrent.runState != expectedState)
                    return ClientOperationOutcome.Refused(exact, if (expectedState == ClientRunState.QUEUED) tr("rpc.client_operations.the_transfer_is_no_longer_waiting",
                        "The transfer is no longer waiting") else tr("rpc.client_operations.the_transfer_is_no_longer_paused",
                        "The transfer is no longer paused"))
                if (sharedPayloadGuard)
                    ClientPayloadOverlap.refusal(client.payloadInventory, pre.torrent)?.let { return ClientOperationOutcome.Refused(exact, it) }
                pre.torrent
            }
        }
        write(exact, dispatchInAdapter) { send(reviewed) }?.let { return it }
        return readback(exact) { observed ->
            if (reviewed.localRegistration != null && observed != null &&
                observed.localRegistration != reviewed.localRegistration) tr("rpc.client_operations.the_local_registration_changed",
                    "The Local registration changed")
            else unmet(observed)
        }
    }

    /** One write; returns a terminal outcome on failure, null when acknowledged. */
    private suspend fun write(
        hash: String, dispatchInAdapter: Boolean = false, send: suspend () -> Unit
    ): ClientOperationOutcome? = try {
        val context = currentCoroutineContext()
        context.ensureActive()
        RemoteWriteOwnerFence.check()
        if (!dispatchInAdapter) context[ClientOperationWriteBoundary]?.beforeWrite()
        send()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: ClientPostWritePendingException) {
        // The client acknowledged a consequential write. A successful session
        // read cannot prove asynchronous filesystem cleanup; never replay it.
        ClientOperationOutcome.Pending(hash, null, e.message ?: tr("rpc.client_operations.effect_still_pending", "Effect still pending"))
    } catch (e: ClientRefusedException) {
        ClientOperationOutcome.Refused(hash, e.message ?: tr("common.refused_by_the_client", "Refused by the client"),
            if (e is ClientAlreadyHasException) ClientOperationOutcome.Why.ALREADY_PRESENT else ClientOperationOutcome.Why.OTHER)
    } catch (e: Exception) {
        ClientOperationOutcome.Uncertain(hash, tr("common.the_clients_reply_was_lost_refresh_before",
            "The client's reply was lost; refresh before trying again"))
    }

    private suspend fun readback(hash: String, unmet: (ClientTorrent?) -> String?): ClientOperationOutcome {
        var lastReason = tr("rpc.client_operations.not_yet_observed", "Not yet observed")
        var lastObserved: ClientTorrent? = null
        var anyRead = false
        repeat(readbackAttempts) { attempt ->
            if (attempt > 0) delay(readbackDelayMillis)
            when (val read = exactRead(hash)) {
                is Read.Failed -> Unit
                Read.Absent -> {
                    anyRead = true
                    lastObserved = null
                    val reason = unmet(null) ?: return ClientOperationOutcome.Verified(hash, null)
                    lastReason = reason
                }
                is Read.Present -> {
                    anyRead = true
                    lastObserved = read.torrent
                    val reason = unmet(read.torrent) ?: return ClientOperationOutcome.Verified(hash, read.torrent)
                    lastReason = reason
                }
            }
        }
        return if (anyRead) ClientOperationOutcome.Pending(hash, lastObserved, lastReason)
        else ClientOperationOutcome.Uncertain(hash, tr("rpc.client_operations.could_not_read_the_client_after_the",
            "Could not read the client after the request"))
    }

    private sealed interface Read {
        data class Present(val torrent: ClientTorrent) : Read
        data object Absent : Read
        data class Failed(val error: Exception) : Read
    }

    private suspend fun exactRead(hash: String): Read = try {
        val observed = client.torrent(hash)
        if (observed == null) Read.Absent
        else if (!observed.hash.equals(hash, ignoreCase = true)) Read.Failed(IllegalStateException(tr("rpc.client_operations.wrong_identity",
            "Wrong identity")))
        else Read.Present(observed)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Read.Failed(e)
    }
}

/**
 * Exact v1 file layout, anchored to immutable reviewed metainfo. Clients may
 * omit the ONE declared torrent root, but never arbitrary suffix components,
 * and may omit BEP 47 padding (Local does). No duplicate, unexpected or
 * missing payload indices; all observed byte lengths must match.
 */
internal object ClientFileLayout {
    fun validRoster(rows: List<ClientFile>): Boolean {
        val indices = HashSet<Int>()
        return rows.all { it.validLayoutRow() && indices.add(it.index) }
    }

    fun sameRoster(expected: List<ClientFile>, observed: List<ClientFile>): Boolean {
        if (expected.size != observed.size) return false
        val byIndex = HashMap<Int, ClientFile>()
        for (row in expected) {
            if (!row.validLayoutRow() || byIndex.putIfAbsent(row.index, row) != null) return false
        }
        return observed.all { row ->
            val reviewed = byIndex.remove(row.index)
            reviewed != null && reviewed.path == row.path && reviewed.sizeBytes == row.sizeBytes &&
                reviewed.localRegistration == row.localRegistration
        }
    }

    private fun ClientFile.validLayoutRow() = index >= 0 && path.isNotBlank() && sizeBytes >= 0

    private fun declared(preview: TorrentMetainfoPreview): List<TorrentMetainfoFile> =
        preview.files.ifEmpty { listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, false)) }

    private fun pathFor(preview: TorrentMetainfoPreview, file: TorrentMetainfoFile, rooted: Boolean): String =
        if (rooted || preview.files.isEmpty()) file.path else file.path.removePrefix(preview.name + "/")

    fun reviewMatches(preview: TorrentMetainfoPreview, reviewed: Map<Int, String>): Boolean {
        val expected = declared(preview)
        return reviewed.all { (index, path) ->
            val file = expected.getOrNull(index) ?: return@all false
            !file.padding && (path == file.path || path == pathFor(preview, file, rooted = false))
        }
    }

    fun match(clientFiles: List<ClientFile>, preview: TorrentMetainfoPreview,
        reviewed: Map<Int, String>): List<Int>? {
        if (!reviewMatches(preview, reviewed)) return null
        val expected = declared(preview)
        val byIndex = clientFiles.associateBy { it.index }
        if (byIndex.size != clientFiles.size || expected.indices.any { !expected[it].padding && it !in byIndex })
            return null
        // One coherent root convention for the whole observed list. Do not
        // accept a mixture of rooted and relative rows or a renamed path.
        val matches = listOf(true, false).any { rooted ->
            clientFiles.all { row ->
                val file = expected.getOrNull(row.index) ?: return@all false
                row.path == pathFor(preview, file, rooted) && row.sizeBytes == file.sizeBytes
            }
        }
        return if (matches) reviewed.keys.toList() else null
    }
}

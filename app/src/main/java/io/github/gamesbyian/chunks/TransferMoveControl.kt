package io.github.gamesbyian.chunks

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.TransferMove.Direction
import io.github.gamesbyian.chunks.model.TransferMove.Observation
import io.github.gamesbyian.chunks.model.TransferMove.Stage
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Device-private Move journals, exact endpoint+account+job identity.
 *
 * Older entries were indexed only by direction+hash. Preserve those bytes and
 * look them up only when their decoded exact server scope matches; a second
 * account with the same hash receives an independent new key. No migration
 * clears an uncertain Move or invents a successful source removal.
 */
internal class TransferMoveStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "chunks_transfer_moves_v1", Context.MODE_PRIVATE)

    private fun legacyKey(direction: Direction, infoHash: String) =
        direction.name + "_" + infoHash.lowercase(Locale.ROOT)

    private fun scopedKey(direction: Direction, infoHash: String, serverDigest: String) =
        direction.name + "_" + serverDigest + "_" + infoHash.lowercase(Locale.ROOT)

    private fun scopedKey(record: TransferMove.Record) =
        if (record.targetScopeDigest == null)
            scopedKey(record.direction, record.infoHash, record.serverScopeDigest)
        else record.direction.name + "_" + record.serverScopeDigest + "_" + record.targetScopeDigest +
            "_" + record.infoHash

    /** The stored journal for this record's exact clients and job, whatever its stage. */
    private fun stored(record: TransferMove.Record): TransferMove.Record? =
        if (record.targetScopeDigest == null)
            get(record.direction, record.infoHash, record.serverScopeDigest)
        else try {
            prefs.getString(scopedKey(record), null)?.let(TransferMove::decode)
                ?.takeIf { scopedKey(it) == scopedKey(record) }
        } catch (_: RuntimeException) { null }

    /** Client-to-client Moves whose original job is [infoHash] on this exact client. */
    fun fromClient(clientId: String, infoHash: String): List<TransferMove.Record> =
        all(Direction.CLIENT_TO_CLIENT, scopeDigest(clientId), infoHash.lowercase(Locale.ROOT))

    /**
     * Records a destination that a new Copy just verified. The Copy also read the source
     * job as present, which settles any earlier removal attempt for this pair. An
     * unreadable journal is still never replaced.
     */
    fun saveVerifiedCopy(record: TransferMove.Record): Boolean = synchronized(JOURNAL_LOCK) {
        if (record.targetScopeDigest == null || record.stage != Stage.TARGET_VERIFIED) return@synchronized false
        try {
            (!prefs.contains(scopedKey(record)) || stored(record) != null) &&
                prefs.edit().putString(scopedKey(record), record.encode()).commit().also {
                    if (it) mayHaveClientMoves.value = true
                }
        } catch (_: RuntimeException) { false }
    }.also { if (it) clientRevision.update { revision -> revision + 1 } }

    /** Inventories are only compared while a client-to-client Move exists. */
    fun noteClientMoves() = synchronized(JOURNAL_LOCK) {
        mayHaveClientMoves.value = all(Direction.CLIENT_TO_CLIENT).isNotEmpty()
    }

    /**
     * Complete current inventories, by client, settle Moves whose original job was removed
     * some other way. A later job with the same identity must not inherit the old Move.
     */
    fun forgetAbsentSources(listed: Map<String, Set<String>>) {
        val records = all(Direction.CLIENT_TO_CLIENT)
        val byScope = listed.mapKeys { scopeDigest(it.key) }
        records.filter { record -> byScope[record.serverScopeDigest]?.let { !record.listedIn(it) } == true }
            .forEach(::remove)
        noteClientMoves()
    }

    /** The original job was just confirmed gone, so no Move from it can still be finished. */
    fun forgetAbsentSource(clientId: String, infoHash: String): Boolean =
        fromClient(clientId, infoHash).map(::remove).all { it }

    private fun exactlyMatches(record: TransferMove.Record?, direction: Direction,
                               hash: String, serverDigest: String): Boolean =
        record != null && record.direction == direction &&
            record.infoHash.equals(hash, ignoreCase = true) &&
            record.serverScopeDigest == serverDigest

    /** An exact account finds only its own Move. Disconnected UI may show a
     * single unambiguous journal for read-only reconnect guidance. */
    fun get(direction: Direction, infoHash: String,
            serverScopeDigest: String? = null): TransferMove.Record? {
        if (!HASH.matches(infoHash) || (serverScopeDigest != null && !SCOPE.matches(serverScopeDigest)))
            return null
        if (serverScopeDigest == null)
            return all(direction, null, infoHash.lowercase(Locale.ROOT)).singleOrNull()
        return try {
            val scoped = scopedKey(direction, infoHash, serverScopeDigest)
            val exact = prefs.getString(scoped, null)
            if (exact != null) {
                TransferMove.decode(exact).takeIf { exactlyMatches(it, direction, infoHash, serverScopeDigest) }
            } else {
                val old = prefs.getString(legacyKey(direction, infoHash), null)?.let(TransferMove::decode)
                // A scoped value that appeared during the read takes precedence, even if malformed.
                old.takeIf { exactlyMatches(it, direction, infoHash, serverScopeDigest) && !prefs.contains(scoped) }
            }
        } catch (_: RuntimeException) { null }
    }

    /** A new batch can confirm a waiting destination, never clear an earlier removal attempt. */
    fun saveBatchTarget(record: TransferMove.Record, requireWaiting: Boolean = false): Boolean = synchronized(JOURNAL_LOCK) {
        if (record.stage != Stage.AWAITING_TARGET && record.stage != Stage.TARGET_VERIFIED)
            return@synchronized false
        val previous = get(record.direction, record.infoHash, record.serverScopeDigest)
        val waiting = record.copy(stage = Stage.AWAITING_TARGET)
        if (requireWaiting && previous != waiting) return@synchronized false
        if (previous != null && previous != waiting) return@synchronized previous == record
        save(record)
    }

    fun save(record: TransferMove.Record): Boolean = synchronized(JOURNAL_LOCK) {
        try {
            val scopedPresent = prefs.contains(scopedKey(record))
            val previous = stored(record)
            // Never replace a corrupt existing scoped journal: its attempted
            // write and recovery state are unknown until explicitly repaired.
            // A replacement source generation/name/directory cannot silently
            // take over an unresolved journal for the same account and hash.
            // Fresh source re-observation must precede another removal attempt.
            val clobbers = previous != null && (
                previous.name != record.name ||
                previous.sourceReviewToken != record.sourceReviewToken ||
                previous.sourceDirectory != record.sourceDirectory ||
                (previous.stage == Stage.SOURCE_REMOVAL_UNCERTAIN &&
                    record.stage in setOf(Stage.AWAITING_TARGET, Stage.SOURCE_REMOVAL_REQUESTED))
            )
            if (clobbers || (scopedPresent && previous == null)) false else {
                val old = prefs.getString(legacyKey(record.direction, record.infoHash), null)
                    ?.let(TransferMove::decode)
                val edit = prefs.edit().putString(scopedKey(record), record.encode())
                // Matching legacy record is retired atomically with its new key.
                // Another account's legacy journal remains entirely untouched.
                if (exactlyMatches(old, record.direction, record.infoHash, record.serverScopeDigest))
                    edit.remove(legacyKey(record.direction, record.infoHash))
                edit.commit()
            }
        } catch (_: RuntimeException) { false }
    }.also { if (it && record.targetScopeDigest != null) clientRevision.update { revision -> revision + 1 } }

    /** Forget one exact journal only, never another account's same-hash job. */
    fun remove(record: TransferMove.Record): Boolean =
        removeMatching(record) { it == TransferMove.recovered(record) }

    fun removeAfterSourceAbsence(record: TransferMove.Record, source: Observation, currentScope: () -> String?): Boolean =
        removeMatching(record) { saved -> TransferMove.mayClearUncertainReminder(record, saved, currentScope(), source) }

    private fun removeMatching(record: TransferMove.Record, confirmed: (TransferMove.Record?) -> Boolean): Boolean =
        synchronized(JOURNAL_LOCK) {
            try {
                // A stale callback cannot discard a newer stage or replacement source review.
                if (!confirmed(stored(record))) return@synchronized false
                val old = prefs.getString(legacyKey(record.direction, record.infoHash), null)
                    ?.let(TransferMove::decode)
                val edit = prefs.edit().remove(scopedKey(record))
                if (exactlyMatches(old, record.direction, record.infoHash, record.serverScopeDigest))
                    edit.remove(legacyKey(record.direction, record.infoHash))
                edit.commit()
            } catch (_: RuntimeException) { false }
        }.also { if (it && record.targetScopeDigest != null) clientRevision.update { revision -> revision + 1 } }

    /** The view reads after each change, without depending on its inventory refresh cadence. */
    fun changes() = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    /** Enumerate every account's valid journal with exact-key precedence over
     * a duplicated legacy key. Neither list order nor a hash alone grants a
     * deletion or changes a remote profile. */
    fun all(direction: Direction, scope: String? = null): List<TransferMove.Record> = all(direction, scope, null)

    private fun all(direction: Direction, scope: String?, hash: String?): List<TransferMove.Record> = try {
        val snapshot = prefs.all
        val prefix = direction.name + "_"
        val scopedPrefix = scope?.let { prefix + it + "_" }
        val suffix = hash?.let { "_$it" }
        snapshot.entries.mapNotNull { (key, raw) ->
            if (!key.startsWith(prefix) || scopedPrefix != null && !key.startsWith(scopedPrefix) &&
                key.indexOf('_', startIndex = prefix.length) >= 0 ||
                suffix != null && !key.endsWith(suffix)) return@mapNotNull null
            val record = (raw as? String)?.let(TransferMove::decode)
                ?: return@mapNotNull null
            val legacy = key == legacyKey(direction, record.infoHash)
            if (record.direction != direction || (scope != null && record.serverScopeDigest != scope) ||
                (key != scopedKey(record) && !legacy) ||
                // A broken or newer exact scoped entry must not let an older
                // legacy value be resurrected for batch source retirement.
                (legacy && snapshot.containsKey(scopedKey(record))))
                null else key to record
        }.sortedBy { (key, record) -> if (key == scopedKey(record)) 0 else 1 }
            .map { it.second }
            .distinctBy { scopedKey(it) }
    } catch (_: RuntimeException) { emptyList() }

    companion object {
        // MainActivity and local/Combined cards instantiate independent Store
        // wrappers. Serialize read-modify-commit across those instances.
        private val JOURNAL_LOCK = Any()
        private val HASH = Regex("[0-9a-fA-F]{40}")
        private val SCOPE = Regex("[0-9a-f]{64}")

        /** Changes whenever a client-to-client journal does. */
        val clientRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)

        /** False only while no client-to-client journal is known to exist. */
        val mayHaveClientMoves = kotlinx.coroutines.flow.MutableStateFlow(false)

        /** Opaque identity of one rTorrent endpoint + account; the URL is not stored. */
        fun scopeDigest(aliasScope: String): String =
            MessageDigest.getInstance("SHA-256").digest(aliasScope.toByteArray(Charsets.UTF_8)).toHexString()

        fun hostLabel(aliasScope: String): String = try {
            URI(aliasScope.substringBefore('\u0000').trim()).host ?: tr("common.your_remote_client", "your remote client")
        } catch (_: Exception) { tr("common.your_remote_client", "your remote client") }
    }
}

/** Why the source client would not take the removal, only when nothing was sent. Null: it may have been. */
internal fun unsentRemovalReason(failure: Exception): String? =
    (failure as? io.github.gamesbyian.chunks.rpc.ClientRefusedException)?.message?.takeIf(String::isNotBlank)

/** What one side of a Move can do; each call is a fresh observation or one request. */
internal class TransferMovePorts(
    /** Present/Absent/Unknown for the job on the destination. Read-only. */
    val observeTarget: (suspend () -> Observation)?,
    /** Present/Absent/Unknown for the job on the source. Read-only. */
    val observeSource: suspend () -> Observation,
    /** One source-job-only removal request; the caller then observes. */
    val removeSource: suspend () -> Unit,
    /** Guidance when [observeTarget] is unavailable (e.g. not connected). */
    val targetUnavailableReason: String
)

/**
 * A matching transfer name/hash is insufficient when the currently selected
 * server profile changed. Recheck the exact account scope at the final source
 * retirement boundary, even after a confirmation dialog is already open.
 */
internal fun moveRetirementScopeConfirmed(
    record: TransferMove.Record,
    activeServerScope: String?,
    currentName: String,
    currentSourceToken: String?,
    currentSourceDirectory: String?
): Boolean = activeServerScope != null &&
    TransferMoveStore.scopeDigest(activeServerScope) == record.serverScopeDigest &&
    TransferMove.sourceIdentityMatches(
        record, currentName, currentSourceToken, currentSourceDirectory
    )

/**
 * Move Transfer control for one source transfer card. [onStartMove] opens the
 * existing reviewed destination Add (the same handoff as Copy); this control
 * owns only the journal and the separately confirmed source-job removal.
 */
@Composable
internal fun TransferMoveControl(
    direction: Direction,
    infoHash: String,
    name: String,
    /** Null when the rTorrent account identity is unknown: Move is not offered. */
    serverAliasScope: String?,
    /** Exact ephemeral native Add generation for a local-origin Move. */
    sourceReviewToken: String? = null,
    /** Exact original rTorrent directory at server-origin Move review. */
    sourceDirectory: String? = null,
    busy: Boolean,
    ports: TransferMovePorts,
    onStartMove: () -> Unit,
    /** Gate for the source removal mutation; false means another change is in flight. */
    onMutationStarted: () -> Boolean = { true },
    onMutationSettled: () -> Unit = {},
    /** Bumped by batch Move actions so this card re-reads its journal entry. */
    revision: Int = 0
) {
    if (!Regex("[0-9a-fA-F]{40}").matches(infoHash)) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { TransferMoveStore(context) }
    val aliasStore = remember(context) { TransferAliasStore(context) }
    val serverDigest = serverAliasScope?.let(TransferMoveStore::scopeDigest)
    var record by remember(direction, infoHash, revision, serverDigest) {
        mutableStateOf(store.get(direction, infoHash, serverDigest))
    }
    var confirmingStart by remember(infoHash, serverDigest) { mutableStateOf(false) }
    var confirmingRemoval by remember(infoHash, sourceReviewToken, sourceDirectory, serverDigest) {
        mutableStateOf(false)
    }
    var working by remember(infoHash) { mutableStateOf(false) }
    var message by remember(infoHash) { mutableStateOf<String?>(null) }
    val destination = if (direction == Direction.LOCAL_TO_SERVER) tr("common.remote_client_2", "remote client") else tr("common.local_device", "local device")
    val addTarget = if (direction == Direction.LOCAL_TO_SERVER) tr("common.remote_2", "remote") else tr("common.local_2", "local")
    val destinationDisplay = if (direction == Direction.LOCAL_TO_SERVER) tr("common.remote_client_2", "remote client") else tr("transfer_move_control.the_local_device",
        "the local device")
    val source = if (direction == Direction.LOCAL_TO_SERVER) tr("common.local_device", "local device") else tr("common.remote_client_2", "remote client")

    fun apply(next: TransferMove.Next): Boolean = when (next) {
        is TransferMove.Next.Save -> {
            val firstConfirmedTarget = record?.stage == Stage.AWAITING_TARGET &&
                next.record.stage == Stage.TARGET_VERIFIED &&
                moveRetirementScopeConfirmed(next.record, serverAliasScope,
                    name, sourceReviewToken, sourceDirectory)
            if (store.save(next.record)) {
                // The destination is already independently observed by the
                // Move model before this stage. Only local Chunks presentation
                // follows; target user labels always win, source job/files stay.
                val carried = if (firstConfirmedTarget && serverAliasScope != null) {
                    val source = if (direction == Direction.LOCAL_TO_SERVER)
                        TransferCollectionStore.LOCAL_ENGINE_SCOPE else serverAliasScope
                    val target = if (direction == Direction.LOCAL_TO_SERVER)
                        serverAliasScope else TransferCollectionStore.LOCAL_ENGINE_SCOPE
                    aliasStore.carryVerifiedMoveAlias(source, target, infoHash)
                } else null
                record = next.record
                message = next.message + if (carried == TransferAliasStore.MoveAliasCarry.FAILED)
                    tr("transfer_move_control.the_job_was_verified_but_chunks_could",
                        " The job was verified, but Chunks could not carry its display alias. You can edit the destination alias.")
                    else ""
                true
            } else {
                message = tr("transfer_move_control.chunks_could_not_save_the_move_journal",
                    "Chunks could not save the Move journal. Nothing was removed.")
                false
            }
        }
        is TransferMove.Next.Done -> {
            if (record?.let { store.remove(it) } == true) {
                record = null; message = next.message; true
            } else {
                message = tr("transfer_move_control.the_original_job_was_checked_but_the",
                    "The original job was checked, but the Move journal could not be cleared. Recheck it; no mutation will be " +
                    "repeated.")
                false
            }
        }
        is TransferMove.Next.Keep -> { message = next.message.ifEmpty { null }; false }
    }

    fun run(admit: () -> Boolean = { true }, settle: () -> Unit = {}, block: suspend () -> Unit) {
        scope.launchMutation(admit, settle = { working = false; settle() }) {
            working = true
            try { block() } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { message = tr("transfer_move_control.the_move_step_could_not_be_confirmed",
                "The Move step could not be confirmed. Nothing will be retried automatically.") }
        }
    }

    val current = record
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (current == null) {
            if (serverAliasScope == null) return@Column
            ActionTile(tr("transfer_move_control.move_transfer_to", "Move Transfer to {destinationDisplay}…", destinationDisplay), ChunksColors.Pink,
                onClick = { confirmingStart = !confirmingStart }, enabled = !busy && !working,
                modifier = Modifier.fillMaxWidth(), icon = R.drawable.chunks_glyph_move, stacked = false)
            if (confirmingStart) {
                Text(tr("transfer_move_control.moves_the_torrent_job_not_its_files",
                    "Moves the torrent job, not its files. Chunks first opens the {destination}'s Add review for this torrent. After " +
                    "you add it there and Chunks confirms the new job, you will be asked separately whether to remove the original " +
                    "job from the {source}. Downloaded files are not transferred: they stay on the {source} and keep using its " +
                    "storage, and the {destination} may download everything again.",
                    destination, source),
                    style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        confirmingStart = false
                        val started = TransferMove.start(direction, infoHash, name,
                            TransferMoveStore.scopeDigest(serverAliasScope),
                            TransferMoveStore.hostLabel(serverAliasScope),
                            sourceReviewToken, sourceDirectory)
                        if (store.save(started)) { record = started; onStartMove() }
                        else message = tr("transfer_move_control.chunks_could_not_save_the_move_nothing",
                            "Chunks could not save the Move. Nothing changed.")
                    }, enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text(tr("transfer_move_control.review_add", "Review {addTarget} Add", addTarget))
                    }
                    OutlinedButton(onClick = { confirmingStart = false },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                }
            }
        } else {
            val sameServer = serverAliasScope != null &&
                TransferMoveStore.scopeDigest(serverAliasScope) == current.serverScopeDigest
            val sameSource = TransferMove.sourceIdentityMatches(
                current, name, sourceReviewToken, sourceDirectory)
            val canRetire = moveRetirementScopeConfirmed(
                current, serverAliasScope, name, sourceReviewToken, sourceDirectory)
            Text(when (current.stage) {
                Stage.AWAITING_TARGET -> tr("transfer_move_control.move_to_started_add_it_there_then",
                    "Move to {destination} started. Add it there, then check.",
                    destination)
                Stage.TARGET_VERIFIED -> tr("transfer_move_control.move_to_the_new_job_is_confirmed",
                    "Move to {destination}: the new job is confirmed there. The original job on the {source} is still here.",
                    destination, source)
                Stage.SOURCE_REMOVAL_REQUESTED, Stage.SOURCE_REMOVAL_UNCERTAIN ->
                    tr("transfer_move_control.move_to_removal_of_the_original_job",
                        "Move to {destination}: removal of the original job is unconfirmed.",
                        destination)
            }, style = MaterialTheme.typography.bodyMedium)
            if (!sameServer) Text(tr("transfer_move_control.this_move_belongs_to_connect_to_that",
                "This Move belongs to {serverLabel}. Connect to that account to continue it.",
                current.serverLabel), style = MaterialTheme.typography.bodySmall)
            if (!sameSource) Text(tr("transfer_move_control.the_original_transfer_has_changed_or_this",
                "The original transfer has changed or this older Move cannot identify its original source. Nothing will be removed. " +
                "Cancel this Move and start a new one from the current transfer."),
                style = MaterialTheme.typography.bodySmall)
            val observeTarget = ports.observeTarget
            when (current.stage) {
                Stage.AWAITING_TARGET -> OutlinedButton(onClick = {
                    run { apply(TransferMove.onTargetObserved(current, observeTarget!!())) }
                }, enabled = !busy && !working && sameServer && observeTarget != null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("transfer_move_control.check_the", "Check the {destination}", destination))
                }
                Stage.TARGET_VERIFIED -> {
                    if (!confirmingRemoval) {
                        Button(onClick = { confirmingRemoval = true },
                            enabled = !busy && !working && canRetire && observeTarget != null,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(tr("transfer_move_control.remove_original_job_from_the", "Remove original job from the {source}…", source))
                        }
                    } else {
                        Text(tr("transfer_move_control.remove_the_original_torrent_job_from_the",
                            "Remove the original torrent job from the {source}? Downloaded files stay on the {source} and still use " +
                            "its storage; the {source} stops sharing this torrent. The new job on the {destination} is checked again " +
                            "first.",
                            source, destination), style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                confirmingRemoval = false
                                if (!moveRetirementScopeConfirmed(
                                        current, serverAliasScope, name, sourceReviewToken, sourceDirectory) ||
                                        observeTarget == null) {
                                    message = tr("transfer_move_control.the_remote_account_original_transfer_or_destination",
                                        "The remote account, original transfer or destination changed. No Remove was sent.")
                                    return@Button
                                }
                                run(admit = {
                                    onMutationStarted().also {
                                        if (!it) message = tr("transfer_move_control.another_change_is_still_settling_try_again",
                                            "Another change is still settling. Try again after it finishes.")
                                    }
                                }, settle = onMutationSettled) {
                                    val target = observeTarget!!()
                                    if (apply(TransferMove.beginRemoval(current, target)) &&
                                        record?.stage == Stage.SOURCE_REMOVAL_REQUESTED) {
                                        val requested = record!!
                                        val refusal = try { ports.removeSource(); null }
                                            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                                            catch (failure: Exception) { unsentRemovalReason(failure) }
                                        if (refusal != null) apply(TransferMove.onRemovalRefused(requested, refusal))
                                        else {
                                            val after = try { ports.observeSource() } catch (_: Exception) { Observation.Unknown }
                                            apply(TransferMove.onRemovalResult(requested, after))
                                        }
                                    }
                                }
                            }, enabled = !busy && !working && canRetire && observeTarget != null,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                Text(tr("transfer_move_control.remove_original_job", "Remove original job"))
                            }
                            OutlinedButton(onClick = { confirmingRemoval = false },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.keep_it", "Keep it")) }
                        }
                    }
                }
                Stage.SOURCE_REMOVAL_REQUESTED, Stage.SOURCE_REMOVAL_UNCERTAIN -> OutlinedButton(onClick = {
                    if (!sameServer) {
                        message = tr("transfer_move_control.reconnect_to_the_moves_original_remote_account",
                            "Reconnect to the Move's original remote account before checking its job.")
                        return@OutlinedButton
                    }
                    run {
                        val seen = try { ports.observeSource() } catch (_: Exception) { Observation.Unknown }
                        apply(TransferMove.onSourceObserved(TransferMove.recovered(current), seen))
                    }
                }, enabled = !working && sameServer, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("transfer_move_control.check_the_original_job", "Check the original job"))
                }
            }
            if (observeTarget == null && current.stage != Stage.SOURCE_REMOVAL_UNCERTAIN &&
                current.stage != Stage.SOURCE_REMOVAL_REQUESTED)
                Text(ports.targetUnavailableReason, style = MaterialTheme.typography.bodySmall)
            if (current.stage == Stage.AWAITING_TARGET || current.stage == Stage.TARGET_VERIFIED) {
                OutlinedButton(onClick = {
                    if (!sameServer) {
                        message = tr("transfer_move_control.reconnect_to_the_moves_original_remote_account_2",
                            "Reconnect to the Move's original remote account before cancelling its journal.")
                        return@OutlinedButton
                    }
                    if (store.remove(current)) {
                        record = null
                        message = tr("transfer_move_control.move_cancelled_both_jobs_if_any_were",
                            "Move cancelled. Both jobs, if any, were left as they are.")
                    }
                }, enabled = !working && sameServer, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("transfer_move_control.cancel_move_keep_both_jobs", "Cancel Move (keep both jobs)"))
                }
            }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Helpers for the two concrete directions. */
internal object TransferMoveObservations {
    suspend fun local(infoHash: String): Observation = withContext(Dispatchers.IO) {
        val engine = LocalEngineHolder.current() ?: return@withContext Observation.Unknown
        try {
            synchronized(engine) {
                val inventory = engine.completeIdentityInventory() ?: return@withContext Observation.Unknown
                val locator = inventory.singleOrNull { it.equals(infoHash, ignoreCase = true) }
                    ?: return@withContext if (engine === LocalEngineHolder.current()) Observation.Absent else Observation.Unknown
                // A pure-v2 prefix or metadata-pending handle cannot retire a v1 source.
                val proof = engine.readVerifiedInfohashes(locator)
                if (proof?.identity?.v1 == locator && engine === LocalEngineHolder.current()) Observation.Present
                else Observation.Unknown
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { Observation.Unknown }
    }

    /** Exact session membership, independent of a potentially filtered `main` view.
     * rTorrent d.name is keyed by infohash; only its specific unknown-hash
     * fault establishes absence. Any other RPC failure remains Unknown. */
    suspend fun server(remote: io.github.gamesbyian.chunks.rpc.RTorrentRemote, infoHash: String): Observation =
        try {
            if (remote.lookupName(infoHash) == null) Observation.Absent else Observation.Present
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { Observation.Unknown }
}

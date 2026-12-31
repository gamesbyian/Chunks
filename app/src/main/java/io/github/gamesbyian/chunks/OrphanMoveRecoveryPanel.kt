package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.TransferMove.Direction
import io.github.gamesbyian.chunks.model.TransferMove.Observation
import io.github.gamesbyian.chunks.model.TransferMove.Stage
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Display-only selection; never infers source job absence from a filtered list.
 *
 * A removed job no longer has a transfer card with Move controls. Its
 * attempted/uncertain durable journal still belongs to one exact rTorrent
 * endpoint+account. Other accounts may have the same hash.
 */
internal object OrphanMoveRecovery {
    private val scopeKey = Regex("[0-9a-f]{64}")

    fun candidates(
        records: List<TransferMove.Record>,
        direction: Direction,
        serverScopeDigest: String
    ): List<TransferMove.Record> {
        if (!scopeKey.matches(serverScopeDigest)) return emptyList()
        return records.filter {
            it.direction == direction &&
                it.serverScopeDigest == serverScopeDigest &&
                it.stage == Stage.SOURCE_REMOVAL_UNCERTAIN
        }.sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.infoHash }))
    }

    fun missingFrom(records: List<TransferMove.Record>, visibleSourceHashes: Collection<String>): List<TransferMove.Record> {
        if (records.isEmpty() || visibleSourceHashes.isEmpty()) return records
        val visible = visibleSourceHashes.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        return records.filter { it.infoHash !in visible }
    }
}

/**
 * Recovery for a missing original transfer card. No Add, Stop, Start,
 * Remove, file operation or automatic retry is reachable from this panel.
 * Clearing a locally stored reminder never claims the destination job exists.
 */
@Composable
internal fun OrphanMoveRecoveryPanel(
    store: TransferMoveStore,
    direction: Direction,
    scopeDigest: String,
    records: List<TransferMove.Record>,
    visibleSourceHashes: Collection<String>,
    enabled: Boolean,
    observeSource: suspend (String) -> Observation,
    onChanged: () -> Unit
) {
    val currentScope by rememberUpdatedState(scopeDigest)
    val currentlyEnabled by rememberUpdatedState(enabled)
    val entries = remember(records, visibleSourceHashes, direction, scopeDigest) {
        OrphanMoveRecovery.missingFrom(OrphanMoveRecovery.candidates(records, direction, scopeDigest), visibleSourceHashes)
    }
    if (entries.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("orphan_move_recovery_panel.unresolved_move_records", "Unresolved Move records"), style = MaterialTheme.typography.titleMedium)
        Text(
            tr("orphan_move_recovery_panel.an_original_torrent_job_may_have_disappeared",
                "An original torrent job may have disappeared while Chunks was checking its removal. Recheck the original account " +
                "without sending a torrent command. Downloaded files stay where they are."),
            style = MaterialTheme.typography.bodySmall
        )
        entries.forEach { record ->
            key(record) {
                OrphanMoveRecoveryEntry(record, enabled, store,
                    authorized = { currentlyEnabled && currentScope == record.serverScopeDigest },
                    observeSource = { observeSource(record.infoHash) }, onChanged = onChanged)
            }
        }
    }
}

@Composable
private fun OrphanMoveRecoveryEntry(
    record: TransferMove.Record,
    enabled: Boolean,
    store: TransferMoveStore,
    authorized: () -> Boolean,
    observeSource: suspend () -> Observation,
    onChanged: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var absentConfirmed by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    fun stillRecorded(): Boolean = store.get(record.direction, record.infoHash, record.serverScopeDigest) == record

    Text(record.name.take(80), style = MaterialTheme.typography.bodyMedium)
    Text(
        tr("orphan_move_recovery_panel.original_job_on_earlier_removal_outcome_is",
            "Original job: {infoHash}… on {serverLabel}. Earlier removal outcome is uncertain.",
            record.infoHash.take(12), record.serverLabel),
        style = MaterialTheme.typography.bodySmall
    )
    OutlinedButton(
        onClick = {
            if (checking || !authorized()) return@OutlinedButton
            checking = true
            absentConfirmed = false
            scope.launch {
                try {
                    val observed = withContext(Dispatchers.IO) {
                        if (!authorized() || !stillRecorded()) return@withContext null
                        observeSource().takeIf { stillRecorded() }
                    } ?: return@launch
                    if (!authorized()) return@launch
                    message = when (observed) {
                        Observation.Absent -> {
                            absentConfirmed = true
                            tr("orphan_move_recovery_panel.the_original_job_was_independently_observed_absent",
                                "The original job was independently observed absent. A separate confirmation can now clear only this " +
                                "local Move reminder.")
                        }
                        Observation.Present ->
                            tr("orphan_move_recovery_panel.the_original_job_still_exists_no_command",
                                "The original job still exists. No command was sent. Open its transfer card to review the Move.")
                        Observation.Unknown ->
                            tr("orphan_move_recovery_panel.the_original_account_could_not_confirm_this",
                                "The original account could not confirm this job's status. The Move reminder was kept; reconnect and " +
                                "check again.")
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (authorized())
                        message = tr("orphan_move_recovery_panel.the_original_job_could_not_be_checked",
                            "The original job could not be checked. The reminder was kept.")
                } finally {
                    checking = false
                }
            }
        },
        enabled = enabled && !checking,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) { Text(tr("orphan_move_recovery_panel.check_original_job_read_only", "Check original job (read-only)")) }
    if (absentConfirmed) {
        Text(
            tr("orphan_move_recovery_panel.clear_the_local_reminder_for_this_exact",
                "Clear the local reminder for this exact account and torrent? This will not remove any job, change downloaded files, " +
                "or prove the destination is still present."),
            style = MaterialTheme.typography.bodySmall
        )
        Button(
            onClick = {
                if (checking || !absentConfirmed || !authorized()) return@Button
                checking = true
                absentConfirmed = false
                scope.launch {
                    try {
                        // The earlier absence can go stale after a
                        // same-hash re-add. Re-read immediately before
                        // any local journal mutation.
                        val cleared = withContext(Dispatchers.IO) {
                            if (!authorized() || !stillRecorded()) return@withContext false
                            val sourceNow = observeSource()
                            val operation = currentCoroutineContext()
                            val removed = store.removeAfterSourceAbsence(record, sourceNow) {
                                record.serverScopeDigest.takeIf { operation.isActive && authorized() }
                            }
                            // The committed change can remove its own row before this coroutine resumes.
                            if (removed) withContext(Dispatchers.Main.immediate + NonCancellable) {
                                if (authorized()) onChanged()
                            }
                            removed
                        }
                        if (!cleared) {
                            message = tr("orphan_move_recovery_panel.the_source_job_is_present_or_unverified",
                                "The source job is present or unverified, or the journal changed. The Move reminder was kept. No " +
                                "torrent command was sent.")
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (authorized())
                            message = tr("orphan_move_recovery_panel.the_journal_could_not_be_cleared_nothing",
                                "The journal could not be cleared. Nothing will be retried.")
                    } finally {
                        checking = false
                    }
                }
            },
            enabled = enabled && !checking,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) { Text(tr("orphan_move_recovery_panel.clear_only_this_move_reminder", "Clear only this Move reminder")) }
    }
    message?.let {
        Text(it, style = MaterialTheme.typography.bodySmall)
    }
}

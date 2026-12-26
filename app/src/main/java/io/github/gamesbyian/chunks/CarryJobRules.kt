package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.OwnSpeedLimit
import io.github.gamesbyian.chunks.rpc.QBittorrentClient.CapDirection
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.rpc.ownSpeedLimit
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.rpc.recordedRule
import io.github.gamesbyian.chunks.seeding.LocalSeeding
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import io.github.gamesbyian.chunks.seeding.SeedingAddChoice
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * O153: a job's own speed limits and seeding rule, carried to a verified copy of the job only when the person asks for it.
 * The original keeps its own settings. A limit the destination cannot hold exactly is reported and never rounded or replaced.
 */
internal object CarryJobRules {
    /** What the source has now. A null limit could not be read; 0 is no limit. */
    data class Rules(val download: Long?, val upload: Long?, val seeding: SeedingPolicy?, val clientLabel: String) {
        val none get() = download == 0L && upload == 0L && seeding == null

        /** Every rule in words, with the ones that cannot be read. */
        fun describe() = listOfNotNull(
            download?.takeIf { it > 0 }?.let { "Download limit ${Units.bytes(it)}/s" },
            upload?.takeIf { it > 0 }?.let { "Upload limit ${Units.bytes(it)}/s" },
            seeding?.describe(),
            "This job has no speed limit or seeding rule of its own".takeIf { none },
            "$clientLabel does not tell Chunks this job's own speed limits".takeIf { download == null && upload == null },
            "Its own download limit could not be read".takeIf { download == null && upload != null },
            "Its own upload limit could not be read".takeIf { upload == null && download != null },
            "A ratio or time limit set in $clientLabel itself is not read or carried"
                .takeIf { clientLabel != "This device" })
    }

    /** One rule to mention. [carried]: it is in place, and only applies under the stated condition. */
    data class Note(val text: String, val carried: Boolean = false)

    fun environment(clientId: String) =
        if (clientId == EnvironmentSnapshots.LOCAL.value) LocalSeeding.ENVIRONMENT else RemoteSeeding.protocolEnvironment(clientId)

    suspend fun read(context: Context, client: TorrentClient, clientId: String, clientLabel: String, identity: TorrentIdentity): Rules {
        val registration = registration(client, identity)
        suspend fun limit(direction: CapDirection) = own(client, identity, registration, direction)?.current
        val key = registration?.receiptHash ?: identity.storedIdentity()
        return Rules(limit(CapDirection.DOWNLOAD), limit(CapDirection.UPLOAD),
            withContext(Dispatchers.IO) { SeedingAddChoice.current(context, environment(clientId), key) }, clientLabel)
    }

    /** Applies [rules] to the exact copy on [target], each once. Returns what a person should know; empty when everything carried over. */
    suspend fun apply(context: Context, rules: Rules, target: ProtocolMoveTarget, identity: TorrentIdentity,
                      ownerCurrent: () -> Boolean): List<Note> {
        val notes = mutableListOf<Note>()
        fun left(text: String) { notes += Note(text) }
        if (rules.none) return notes
        val client = try { withContext(Dispatchers.IO) { target.createOperations().client } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { return listOf(Note("Its speed limits and seeding rule were not carried: ${target.label} could not be opened")) }
        val registration = registration(client, identity)
        val key = registration?.receiptHash ?: identity.storedIdentity()
        if (rules.download == null && rules.upload == null) left("Its own speed limits could not be read on ${rules.clientLabel}, so none were carried")
        else for ((direction, wanted) in listOf(CapDirection.DOWNLOAD to rules.download, CapDirection.UPLOAD to rules.upload)) {
            if (wanted == null) { left("Its ${direction.label} limit could not be read, so it was not carried"); continue }
            if (wanted == 0L) continue
            val own = own(client, identity, registration, direction)
            when {
                own == null -> left("${target.label} did not take its ${direction.label} limit of ${Units.bytes(wanted)}/s: it has none per transfer, or it could not be read")
                own.current == wanted -> Unit
                own.current != 0L -> left("Its ${direction.label} limit was not carried: the copy already has another one")
                own.storable(wanted) != wanted -> left("${target.label} cannot hold its ${direction.label} limit of exactly $wanted bytes/s")
                else -> when (write(target.id, key, own, wanted, ownerCurrent)) {
                    is ClientOperationOutcome.Verified -> Unit
                    is ClientOperationOutcome.Refused -> left("${target.label} refused its ${direction.label} limit")
                    // The write may have arrived. It is never sent again.
                    else -> left("Its ${direction.label} limit is not confirmed on ${target.label}. Check it there")
                }
            }
        }
        val policy = rules.seeding ?: return notes
        when {
            client.kind == TorrentClientKind.ARIA2 || client.kind == TorrentClientKind.BIGLYBT ->
                left("${target.label} cannot take its seeding rule after the job was added")
            client.kind == TorrentClientKind.RTORRENT && policy.uploadLimit != null ->
                left("Its seeding rule was not carried: ${target.label} has no upload limit per transfer")
            !ownerCurrent() -> left("Its seeding rule was not carried: the connection changed")
            else -> withContext(Dispatchers.IO) {
                SeedingAddChoice.carry(context, environment(target.id), key, policy, rules.clientLabel)
            }?.let { notes += it }
        }
        return notes
    }

    /** Reads the original again and carries its rules to a copy that was just confirmed. The copy itself is never in question. */
    suspend fun carry(context: Context, source: TorrentClient, sourceId: String, sourceLabel: String, target: ProtocolMoveTarget,
                      identity: TorrentIdentity, ownerCurrent: () -> Boolean): List<Note> = try {
        apply(context, read(context, source, sourceId, sourceLabel, identity), target, identity, ownerCurrent)
    } catch (_: CancellationException) {
        // The write fence cancels when a connection changes. The caller itself is still running.
        currentCoroutineContext().ensureActive()
        listOf(Note("Its speed limits and seeding rule may not have been carried: the connection changed"))
    }

    private suspend fun registration(client: TorrentClient, identity: TorrentIdentity): QBittorrentReportedIdentity? =
        if (identity.v2 == null) null else quietly { (client as? FullIdentityJobPort)?.fullJob(identity)?.registration as? QBittorrentReportedIdentity }

    private suspend fun own(client: TorrentClient, identity: TorrentIdentity, registration: QBittorrentReportedIdentity?,
                            direction: CapDirection): OwnSpeedLimit? = quietly {
        when {
            client is LocalTorrentClient -> client.ownSpeedLimit(identity, direction == CapDirection.UPLOAD)
            // Without its complete registration a v2 or hybrid job is never addressed by a shortened hash.
            identity.v2 != null && registration == null -> null
            else -> withContext(RemoteWriteOwnerFence { true }) {
                client.ownSpeedLimit(identity.legacyLocator(), registration, direction)
            }
        }
    }

    private suspend fun write(environment: String, hash: String, own: OwnSpeedLimit, limit: Long, ownerCurrent: () -> Boolean) = try {
        withContext(RemoteWriteOwnerFence(ownerCurrent) + ClientOperationWriteBoundary {
            if (!ownerCurrent()) throw ClientRefusedException("The selected connection changed")
        }) { recordedRule(environment, hash, TransferActionKind.LIMIT, TransferActionOrigin.PERSON) { own.apply(limit) } }
    } catch (cancel: CancellationException) { throw cancel }
      catch (_: Exception) { ClientOperationOutcome.Uncertain(hash, "The limit was not confirmed") }

    private suspend fun <T> quietly(read: suspend () -> T?): T? = try { read() }
        catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }

    /** The person's last choice, off until they change it. */
    fun chosen(context: Context) = try { prefs(context).getBoolean(K_CARRY, false) } catch (_: RuntimeException) { false }
    fun choose(context: Context, on: Boolean) { prefs(context).edit().putBoolean(K_CARRY, on).apply() }
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("chunks_carry_rules", Context.MODE_PRIVATE)
    private const val K_CARRY = "carry"
}

/** The one choice every Copy or move form shares. */
@Composable
internal fun CarryRulesChoice(enabled: Boolean, preview: (suspend () -> CarryJobRules.Rules?)? = null) {
    val context = LocalContext.current.applicationContext
    var on by remember { mutableStateOf(CarryJobRules.chosen(context)) }
    // The same rocker row as the other "carry" choice, rather than an outlined chip beside filled actions.
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(CARRY_RULES_TAG)
        .toggleable(on, enabled = enabled, role = Role.Switch) { on = it; CarryJobRules.choose(context, it) },
        verticalAlignment = Alignment.CenterVertically) {
        Text("Carry speed and seeding rules", Modifier.weight(1f))
        ChunksSwitch(identity = "Carry speed and seeding rules", checked = on, onCheckedChange = null, enabled = enabled)
    }
    if (!on) return
    Text("After a copy is confirmed, it gets the speed limits and seeding rule of the original. A rule the other client cannot " +
        "hold exactly is named and left out. The original keeps its own.", style = MaterialTheme.typography.bodySmall)
    if (preview == null) return
    val rules by produceState<CarryJobRules.Rules?>(null, preview) { value = preview() }
    rules?.describe()?.forEach { Text("$it.".replace("..", "."), style = MaterialTheme.typography.bodySmall) }
}

internal const val CARRY_RULES_TAG = "carry_job_rules"

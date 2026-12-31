package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionRule
import io.github.gamesbyian.chunks.rpc.BandwidthEditOutcome
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O040/F05.07: phone-dependent limits. While this phone is on Wi-Fi, on a metered connection or charging, one saved client
 * keeps a lower download or upload limit. Only while Chunks is open and connected to it: the limit is a short lease of
 * [TimedLimits], so it goes back by the same single, read-first change when the phone's state ends or Chunks stops.
 */
internal object PhoneSpeedRules {
    /** Renewed at half time. After this long without Chunks the earlier limit is due back. */
    const val LEASE_MS = 30L * 60_000

    enum class While(private val labelMessage: Message) {
        WIFI(message("phone_speed_rules.on_wi_fi", "on Wi-Fi")), METERED(message("phone_speed_rules.on_a_metered_connection", "on a metered connection")), CHARGING(message("phone_speed_rules.charging", "charging"));
        val label: String get() = labelMessage.text

        /** Null when Android does not say. */
        fun holds(phone: DeviceTransferConditions): Boolean? = when (this) {
            WIFI -> phone.wifi
            METERED -> phone.unmetered?.not()
            CHARGING -> phone.charging
        }
    }

    /** WAITING leaves the client alone until the phone's state ends: the person or the client decided otherwise. */
    enum class State { IDLE, HOLDING, WAITING }

    data class Rule(val profileId: String, val binding: String, val field: BandwidthField, val during: While, val bytesPerSecond: Long,
                    val state: State = State.IDLE, val note: String? = null) {
        init {
            require(field == BandwidthField.DOWNLOAD || field == BandwidthField.UPLOAD)
            require(bytesPerSecond > 0)
        }
    }

    class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("chunks_phone_speed_rules_v1", Context.MODE_PRIVATE)

        /** Null when the saved rules cannot be read: none runs until they are reset. */
        fun rulesOrNull(): List<Rule>? = synchronized(LOCK) {
            try {
                val all = JSONArray(prefs.getString(K_RULES, "[]"))
                (0 until all.length()).map { i -> all.getJSONObject(i).let { o ->
                    Rule(o.getString("p"), o.getString("b"), BandwidthField.valueOf(o.getString("f")), While.valueOf(o.getString("w")),
                        o.getLong("r"), State.valueOf(o.getString("s")), if (o.has("n")) o.getString("n") else null)
                } }
            } catch (_: Exception) { null }
        }

        /** One rule per client and limit. */
        fun put(rule: Rule): Boolean = synchronized(LOCK) {
            val all = rulesOrNull() ?: return@synchronized false
            write(all.filterNot { it.profileId == rule.profileId && it.field == rule.field } + rule)
        }

        fun replace(expected: Rule, next: Rule): Boolean = synchronized(LOCK) {
            val all = rulesOrNull() ?: return@synchronized false
            expected == next || expected in all && write(all.map { if (it == expected) next else it })
        }

        fun remove(profileId: String, field: BandwidthField): Boolean = synchronized(LOCK) {
            val all = rulesOrNull() ?: return@synchronized false
            write(all.filterNot { it.profileId == profileId && it.field == field })
        }

        /** The person set this limit themselves: a rule that is holding it lets go until the phone's state ends. */
        fun overridden(profileId: String, field: BandwidthField) = synchronized(LOCK) {
            val rule = rulesOrNull()?.singleOrNull { it.profileId == profileId && it.field == field } ?: return@synchronized
            if (rule.state == State.HOLDING) replace(rule, rule.copy(state = State.WAITING, note = tr("phone_speed_rules.you_changed_this_limit_so_it_was",
                "You changed this limit, so it was left alone.")))
            Unit
        }

        fun reset(): Boolean = synchronized(LOCK) {
            try { prefs.edit().clear().commit() } catch (_: RuntimeException) { false }
        }

        private fun write(all: List<Rule>): Boolean = try {
            prefs.edit().putString(K_RULES, JSONArray().apply { all.forEach { r ->
                put(JSONObject().put("p", r.profileId).put("b", r.binding).put("f", r.field.name).put("w", r.during.name)
                    .put("r", r.bytesPerSecond).put("s", r.state.name).apply { r.note?.let { put("n", it) } })
            } }.toString()).commit()
        } catch (_: RuntimeException) { false }

        private companion object {
            val LOCK = Any()
            const val K_RULES = "rules"
        }
    }

    /** What one pass did: [changed] a lease, so its end must be scheduled again, and whether a request may have been [sent]. */
    data class Pass(val changed: Boolean = false, val sent: Boolean = false)

    private fun leaseOf(limits: List<TimedLimits.Timed>, rule: Rule) =
        limits.singleOrNull { it.profileId == rule.profileId && it.field == rule.field }?.takeIf { it.lease && !it.sent }

    private sealed interface Work {
        data class Release(val lease: TimedLimits.Timed?) : Work
        data class Renew(val lease: TimedLimits.Timed) : Work
        data object Apply : Work
    }

    private fun next(rule: Rule, limits: List<TimedLimits.Timed>, phone: DeviceTransferConditions, now: Long): Work? {
        val condition = rule.during.holds(phone) ?: return null
        val lease = if (rule.state == State.HOLDING) leaseOf(limits, rule) else null
        if (!condition) return if (rule.state == State.IDLE) null else Work.Release(lease)
        if (lease != null) return if (lease.endsAtMillis - now < LEASE_MS / 2) Work.Renew(lease) else null
        return if (rule.state != State.WAITING && limits.none { it.profileId == rule.profileId && it.field == rule.field })
            Work.Apply else null
    }

    private fun Store.boundRules(profileId: String, binding: String) =
        rulesOrNull().orEmpty().filter { it.profileId == profileId && it.binding == binding }

    /** Local admission only. A later pass reads the phone and current lease again before action. */
    fun due(context: Context, profileId: String, binding: String,
            phone: () -> DeviceTransferConditions = { DeviceTransferConditions.read(context) },
            now: Long = System.currentTimeMillis()): Boolean {
        val rules = Store(context).boundRules(profileId, binding)
        if (rules.isEmpty()) return false
        val limits = TimedLimits.Store(context).limitsOrNull() ?: return false
        val state = phone()
        return rules.any { next(it, limits, state, now) != null }
    }

    /** One pass for this exact connected client. */
    suspend fun tick(context: Context, profileId: String, binding: String, owner: () -> Boolean, client: () -> TorrentClient,
                     phone: () -> DeviceTransferConditions = { DeviceTransferConditions.read(context) },
                     now: () -> Long = System::currentTimeMillis): Pass {
        val store = Store(context)
        val rules = store.boundRules(profileId, binding)
        if (rules.isEmpty()) return Pass()
        val limits = TimedLimits.Store(context)
        val state = phone()
        var changed = false
        var sent = false
        for (rule in rules) {
            // A prior rule or a concurrent editor may have changed the lease store.
            val all = limits.limitsOrNull() ?: return Pass(changed, sent)
            val observedAt = now()
            when (val work = next(rule, all, state, observedAt)) {
                null -> Unit
                is Work.Release -> {
                    work.lease?.let { changed = endNow(limits, it, observedAt) || changed }
                    store.replace(rule, rule.copy(state = State.IDLE, note = null))
                }
                is Work.Renew -> {
                    val until = observedAt + LEASE_MS
                    changed = limits.replace(work.lease, work.lease.copy(endsAtMillis = until, nextTryMillis = until)) || changed
                }
                Work.Apply -> if (owner() && begin(context, store, limits, rule, owner, client(), observedAt)) {
                    changed = true
                    sent = true
                }
            }
        }
        return Pass(changed, sent)
    }

    private fun endNow(limits: TimedLimits.Store, lease: TimedLimits.Timed, now: Long) =
        limits.replace(lease, lease.copy(endsAtMillis = now, nextTryMillis = now))

    private suspend fun begin(context: Context, store: Store, limits: TimedLimits.Store, rule: Rule, owner: () -> Boolean, client: TorrentClient, now: Long): Boolean {
        fun wait(from: Rule, note: String) { store.replace(from, rule.copy(state = State.WAITING, note = note)) }
        val current = client.nativeBandwidth() ?: return false
        val before = TimedLimits.targetOf(TimedLimits.limitOf(current, rule.field))
        val step = current.nativeStepBytes ?: 1024L
        val rate = (rule.bytesPerSecond / step).coerceAtLeast(1) * step
        if (before is BandwidthTarget.Limit && before.bytesPerSecond <= rate) {
            wait(rule, tr("phone_speed_rules.the_clients_own_limit_is_already_as", "The client's own limit is already as low."))
            return false
        }
        if (ClientBandwidthEditor.representable(current, rule.field, before) != null) {
            wait(rule, tr("phone_speed_rules.the_clients_own_limit_cannot_be_set",
                "The client's own limit cannot be set again exactly, so it was left alone."))
            return false
        }
        val lease = TimedLimits.Timed(rule.profileId, rule.binding, rule.field, BandwidthTarget.Limit(rate), before, now + LEASE_MS, lease = true)
        val holding = rule.copy(state = State.HOLDING, note = null)
        // The way back is saved before the request leaves, so even a lost reply or a stop is put right later.
        var dispatched = false
        val boundary = ClientOperationWriteBoundary {
            if (!limits.put(lease)) throw CancellationException(tr("phone_speed_rules.the_lease_could_not_be_recorded",
                "The lease could not be recorded"))
            if (!store.replace(rule, holding)) {
                limits.forget(rule.profileId, rule.field)
                throw CancellationException(tr("phone_speed_rules.the_rule_changed_meanwhile", "The rule changed meanwhile"))
            }
            dispatched = true
        }
        val outcome = withContext(RemoteWriteOwnerFence(owner) + boundary + TransferActionRule(TransferActionOrigin.PHONE)) {
            ClientBandwidthEditor(client).apply(current, rule.field, BandwidthTarget.Limit(rate))
        }
        when (outcome) {
            is BandwidthEditOutcome.Verified -> TemporarySpeedMode.Store(context).adopt(rule.profileId, rule.binding, current, outcome.observed)
            is BandwidthEditOutcome.Refused -> {
                if (dispatched) limits.forget(rule.profileId, rule.field)
                wait(if (dispatched) holding else rule, tr("phone_speed_rules.the_client_refused_this_limit",
                    "The client refused this limit."))
            }
            // Not sent, or settled by the lease's own end.
            else -> Unit
        }
        return dispatched
    }

    /** Removes the rule. A limit it holds is due back now. */
    fun remove(context: Context, rule: Rule): Boolean {
        if (!Store(context).remove(rule.profileId, rule.field)) return false
        val limits = TimedLimits.Store(context)
        limits.limitsOrNull().orEmpty().singleOrNull { it.profileId == rule.profileId && it.field == rule.field && it.lease && !it.sent }
            ?.let { endNow(limits, it, System.currentTimeMillis()) }
        TemporarySpeedMode.sync(context)
        return true
    }
}

/** The phone rules of this saved client: what each does now, and one form to add or replace one. */
@Composable
internal fun PhoneSpeedRuleSection(target: TimedSwitchTarget, refresh: Int, rate: (Long) -> String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var local by remember { mutableIntStateOf(0) }
    var adding by remember(target) { mutableStateOf(false) }
    var problem by remember(target) { mutableStateOf<String?>(null) }
    var state by remember(target) { mutableStateOf<Pair<List<PhoneSpeedRules.Rule>?, DeviceTransferConditions>?>(null) }
    LaunchedEffect(target, refresh, local) {
        state = withContext(Dispatchers.IO) {
            PhoneSpeedRules.Store(context).rulesOrNull()?.filter { it.profileId == target.profileId && it.binding == target.binding } to
                DeviceTransferConditions.read(context)
        }
    }
    val (rules, phone) = state ?: return
    fun change(failure: String, action: () -> Boolean) {
        scope.launch {
            problem = if (withContext(Dispatchers.IO) { action() }) null else failure
            local++
        }
    }
    Text(tr("phone_speed_rules.device_rules", "Device rules"), style = MaterialTheme.typography.titleSmall)
    if (rules == null) {
        Text(tr("phone_speed_rules.saved_device_rules_could_not_be_read",
            "Saved device rules could not be read, so none runs. Clearing them changes no client."))
        OutlinedButton(onClick = { change(tr("phone_speed_rules.they_could_not_be_cleared", "They could not be cleared.")) { PhoneSpeedRules.Store(context).reset() } },
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("phone_speed_rules.clear_device_rules", "Clear device rules")) }
        return
    }
    for (rule in rules) {
        Text(ruleText(rule, phone, rate))
        OutlinedButton(onClick = { change(tr("common.the_rule_could_not_be_removed", "The rule could not be removed.")) { PhoneSpeedRules.remove(context, rule) } },
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("phone_speed_rules.remove_rule",
                "Remove {limitName} rule",
                limitName(rule.field))) }
    }
    problem?.let { Text(it) }
    if (!adding) OutlinedButton(onClick = { adding = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("phone_speed_rules.add_a_device_rule",
        "Add a device rule")) }
    else PhoneSpeedRuleForm(target, rules, onCancel = { adding = false }) { rule ->
        adding = false
        change(tr("common.the_rule_could_not_be_saved", "The rule could not be saved.")) {
            rules.singleOrNull { it.field == rule.field }?.let { PhoneSpeedRules.remove(context, it) }
            PhoneSpeedRules.Store(context).put(rule)
        }
    }
}

private fun limitName(field: BandwidthField) = if (field == BandwidthField.DOWNLOAD) tr("common.download_limit", "download limit") else tr("common.upload_limit",
    "upload limit")

private fun ruleText(rule: PhoneSpeedRules.Rule, phone: DeviceTransferConditions, rate: (Long) -> String): String {
    val now = when (rule.state) {
        PhoneSpeedRules.State.HOLDING -> tr("phone_speed_rules.holding_it_now", "Holding it now.")
        PhoneSpeedRules.State.WAITING -> tr("phone_speed_rules.it_can_apply_again_after_this_device",
            "{note} It can apply again after this device is no longer {duringLabel}.",
            rule.note.orEmpty(), rule.during.label)
        PhoneSpeedRules.State.IDLE -> when (rule.during.holds(phone)) {
            true -> tr("phone_speed_rules.it_applies_at_the_next_check", "It applies at the next check.")
            false -> tr("phone_speed_rules.not_active_this_device_is_not",
                "Not active: this device is not {duringLabel}.",
                rule.during.label)
            null -> tr("phone_speed_rules.not_active_android_does_not_say_whether",
                "Not active: Android does not say whether this device is {duringLabel}.",
                rule.during.label)
        }
    }
    return tr("phone_speed_rules.while_this_device_is",
        "While this device is {duringLabel}: {limitName} {bytesPerSecond}. {now}",
        rule.during.label, limitName(rule.field), rate(rule.bytesPerSecond), now)
}

@Composable
private fun PhoneSpeedRuleForm(target: TimedSwitchTarget, existing: List<PhoneSpeedRules.Rule>, onCancel: () -> Unit,
                               onSave: (PhoneSpeedRules.Rule) -> Unit) {
    var during by remember { mutableStateOf(PhoneSpeedRules.While.WIFI) }
    var field by remember { mutableStateOf(BandwidthField.DOWNLOAD) }
    var draft by remember { mutableStateOf("") }
    val rate = draft.toLongOrNull()?.takeIf { it in 1..Int.MAX_VALUE.toLong() }
    Text(tr("phone_speed_rules.while_this_device_is_2", "While this device is"))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PhoneSpeedRules.While.entries.forEach { one -> FilterChip(during == one, { during = one }, { Text(one.label) },
            modifier = Modifier.heightIn(min = 48.dp)) }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(BandwidthField.DOWNLOAD, BandwidthField.UPLOAD).forEach { one -> FilterChip(field == one, { field = one },
            { Text(limitName(one)) }, modifier = Modifier.heightIn(min = 48.dp)) }
    }
    OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter(Char::isDigit).take(10) },
        label = { Text(tr("phone_speed_rules.limit_for_the_device_rule_kib_s", "Limit for the device rule (KiB/s)")) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
    Text(tr("phone_speed_rules.this_changes_the_client_itself_for_every",
        "This changes the client itself, for every transfer on it. It works only while Chunks is open and connected to this client. " +
        "Afterwards the earlier limit goes back, unless something else changed it. If Chunks is closed first, {binding, select, yes " +
        "{that happens when it next connects, or in a background check if you turned those on.} other {that happens in the background " +
        "after about half an hour, when Android allows it and the client can be reached.}}{detail}",
        target.binding == target.profileId, if (existing.any { it.field == field }) tr("phone_speed_rules.it_replaces_the_rule",
            " It replaces the {limitName} rule.",
            limitName(field)) else ""),
        style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { onSave(PhoneSpeedRules.Rule(target.profileId, target.binding, field, during, requireNotNull(rate) * 1024)) },
            enabled = rate != null, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("phone_speed_rules.save_device_rule",
                "Save device rule")) }
        OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
    }
}

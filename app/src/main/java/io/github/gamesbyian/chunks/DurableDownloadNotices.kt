package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.storage.sha256
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.joinedWithAnd
import io.github.gamesbyian.chunks.l10n.joinedWithOr
import io.github.gamesbyian.chunks.l10n.tr

/** Separately approved, one-shot count-only notices. No external action or recipient is restorable. */
internal object DurableDownloadNotices {
    enum class State(private val labelMessage: Message) {
        WAITING(message("common.waiting", "Waiting")), PAUSED(message("durable_download_notices.paused_by_you", "Paused by you")), CLAIMED(message("durable_download_notices.posting_uncertain_will_not_repeat",
            "Posting uncertain · will not repeat")), POSTED(message("durable_download_notices.notification_submitted",
            "Notification submitted")),
        BLOCKED(message("durable_download_notices.notification_blocked", "Notification blocked")), CONDITIONS(message("durable_download_notices.conditions_unmet", "Conditions unmet")), CHANGED(message("durable_download_notices.selection_changed",
            "Selection changed")),
        FINISHED(message("durable_download_notices.completed_without_a_download_error", "Completed without a download error")), OUTSIDE(message("durable_download_notices.collection_membership_missing_or_unconfirmed",
            "Collection membership missing or unconfirmed"));
        val label: String get() = labelMessage.text
    }
    enum class Event(private val labelMessage: Message) {
        COMPLETE(message("durable_download_notices.selected_files_verified_complete", "Selected files verified complete")), FILES(message("durable_download_notices.file_threshold_verified",
            "File threshold verified")),
        FAILURE(message("durable_download_notices.local_engine_error_observed", "Local engine error observed"));
        val label: String get() = labelMessage.text
    }
    /** A historical observation, never a ticket to post. No raw registration, path, hash or title. */
    data class Trigger(val event: Event, val registration: String, val armedAt: Long,
                       val observedAt: Long, val selected: Int, val verified: Int) {
        init {
            require(registration.matches(Regex("[0-9a-f]{64}")) && selected > 0)
            require(when (event) {
                Event.FILES -> verified in 1..selected
                else -> verified == 0
            })
        }
        fun summary() = tr("durable_download_notices.local_active_rule_revision_observed_selection_files",
            "Local · {eventLabel} · {ofEpochMilli}\nActive rule revision · {ofEpochMilli2}\nObserved selection · {selected} " +
            "files{detail}\nRegistration reference for this rule · {registration}",
            event.label, java.time.Instant.ofEpochMilli(observedAt), java.time.Instant.ofEpochMilli(armedAt), selected, (if (event == Event.FILES) tr("durable_download_notices.nonempty_files_verified",
                " · {verified} nonempty files verified",
                verified) else ""), registration.take(16))
    }
    data class Entry(val id: UUID, val target: String, val selection: String,
                     val rule: LocalCompletionWatches.Rule, val state: State, val at: Long,
                     val collection: String? = null, val ratioPercent: Int? = null, val uploadedMiB: Int? = null,
                     val fileCount: Int? = null, val trigger: Trigger? = null,
                     val nickname: String? = null, val either: Boolean = false) {
        init { require(!either || (ratioPercent != null && uploadedMiB != null)) }
        fun uploadSummary(): String? {
            val goals = listOfNotNull(uploadedMiB?.let { tr("durable_download_notices.at_least_mib_uploaded",
                "at least {value} MiB uploaded",
                it) },
                ratioPercent?.let { tr("durable_download_notices.upload_ratio_of_at_least", "upload ratio of at least {value}%", it) })
            if (goals.isEmpty()) return null
            return tr("durable_download_notices.verified_completion_with",
                "Verified completion with {goals}",
                if (either) joinedWithOr(goals) else joinedWithAnd(goals))
        }
        val displayName get() = nickname ?: suggestion(rule.onError, fileCount)
        init { require(nickname == null || validLabel(nickname)) }
        init {
            if (trigger != null) {
                require(state != State.WAITING && state != State.PAUSED)
                require(trigger.event != Event.FAILURE || rule.onError)
                require((trigger.event == Event.FILES) == (fileCount != null))
            }
        }
        init { require(fileCount == null || (fileCount in 1..10000 && !rule.onError && !rule.offerHandoff &&
            ratioPercent == null && uploadedMiB == null)) }
        init { require(uploadedMiB == null || (!rule.onError && uploadedMiB > 0)) }
        init { require(ratioPercent == null || (!rule.onError && ratioPercent in 1..10000)) }
        fun reached(status: LocalTransferStatus, proof: LocalTransferStatus = status): Boolean {
            fun volume(row: LocalTransferStatus) = uploadedMiB == null || row.payloadUploadedBytes >= uploadedMiB * 1048576L
            fun ratio(row: LocalTransferStatus): Boolean {
                val minimum = ratioPercent ?: return true
                val down = row.payloadDownloadedBytes
                val up = row.payloadUploadedBytes
                return down > 0 && up >= 0 &&
                    up.toBigInteger() * 100.toBigInteger() >= down.toBigInteger() * minimum.toBigInteger()
            }
            val enoughBytes = volume(status) && volume(proof)
            val enoughRatio = ratio(status) && ratio(proof)
            return if (either) enoughBytes || enoughRatio else enoughBytes && enoughRatio
        }
        init { require(collection == null || CollectionMembershipRules.cleanName(collection) == collection) }
        override fun toString() = "Durable notice ($state)"
    }

    val revision = MutableStateFlow(0L)
    private const val LIMIT = 32
    private const val FORMAT = 9
    fun suggestion(error: Boolean, count: Int?) = when {
        error -> tr("durable_download_notices.local_download_error", "Local download error")
        count != null -> tr("durable_download_notices.local_file_milestone", "Local file milestone")
        else -> tr("durable_download_notices.local_completion", "Local completion")
    }
    fun validLabel(value: String) = LocalCompletionWatches.Rule.validName(value) &&
        value.trim() == value && value.none { Character.getType(it) in setOf(
            Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
            Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt()) }
    private val digest = Regex("[0-9a-f]{64}")
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "download-notices.bin"))
    private fun target(key: LocalCompletionWatches.Key, id: UUID) =
        sha256("$id:${key.topics?.encode() ?: key.hash}:${key.place}".toByteArray())

    @Synchronized fun read(context: Context): List<Entry>? = try {
        val storage = file(context)
        if (!storage.baseFile.exists() && !File(storage.baseFile.path + ".bak").exists()) emptyList()
        else DataInputStream(storage.openRead().buffered()).use { input ->
            val format = input.readInt().also { require(it in 1..FORMAT) }
            val count = input.readInt().also { require(it in 0..LIMIT) }
            List(count) {
                val id = UUID(input.readLong(), input.readLong())
                val target = input.readUTF().also { require(digest.matches(it)) }
                val selection = input.readUTF().also { require(digest.matches(it)) }
                val rule = requireNotNull(PortableCompletionTemplate.decode(input.readUTF()))
                require(format >= 2 || !rule.offerHandoff)
                Entry(id, target, selection, rule, State.valueOf(input.readUTF()), input.readLong(),
                    if (format < 3) null else when (input.readUnsignedByte()) {
                        0 -> null
                        1 -> input.readUTF()
                        else -> error(tr("durable_download_notices.unknown_collection_field", "Unknown collection field"))
                    }, if (format < 4) null else input.readInt().takeUnless { it == 0 },
                    if (format < 5) null else input.readInt().takeUnless { it == 0 },
                    if (format < 6) null else input.readInt().takeUnless { it == 0 },
                    if (format < 7) null else when (input.readUnsignedByte()) {
                        0 -> null
                        1 -> Trigger(Event.valueOf(input.readUTF()), input.readUTF(), input.readLong(),
                            input.readLong(), input.readInt(), input.readInt())
                        else -> error(tr("durable_download_notices.unknown_observation", "Unknown observation"))
                    }, if (format < 8) null else input.readUTF().ifEmpty { null },
                    format >= 9 && input.readUnsignedByte().also { require(it in 0..1) } == 1)
            }.also { require(input.read() == -1 && it.distinctBy { item -> item.id }.size == count) }
        }
    } catch (_: Exception) { null }

    private fun save(context: Context, rows: List<Entry>): Boolean {
        val storage = file(context)
        return try {
            storage.writeDurableRecord { out ->
                val grouped = rows.any { it.either }
                val named = grouped || rows.any { it.nickname != null }
                val evidence = named || rows.any { it.trigger != null }
                out.writeInt(if (grouped) FORMAT else if (named) 8 else if (evidence) 7 else 6)
                out.writeInt(rows.size)
                for (item in rows) {
                    out.writeLong(item.id.mostSignificantBits)
                    out.writeLong(item.id.leastSignificantBits)
                    out.writeUTF(item.target)
                    out.writeUTF(item.selection)
                    out.writeUTF(PortableCompletionTemplate.encode(item.rule))
                    out.writeUTF(item.state.name)
                    out.writeLong(item.at)
                    out.writeBoolean(item.collection != null)
                    item.collection?.let(out::writeUTF)
                    out.writeInt(item.ratioPercent ?: 0)
                    out.writeInt(item.uploadedMiB ?: 0)
                    out.writeInt(item.fileCount ?: 0)
                    if (evidence) {
                        out.writeBoolean(item.trigger != null)
                        item.trigger?.let {
                            out.writeUTF(it.event.name)
                            out.writeUTF(it.registration)
                            out.writeLong(it.armedAt)
                            out.writeLong(it.observedAt)
                            out.writeInt(it.selected)
                            out.writeInt(it.verified)
                        }
                    }
                    if (named) out.writeUTF(item.nickname.orEmpty())
                    if (grouped) out.writeBoolean(item.either)
                }
            }
            revision.value++
            read(context) == rows
        } catch (_: Exception) { false }
    }

    private fun member(context: Context, status: LocalTransferStatus, required: String?): Boolean {
        if (required == null) return true
        if (CollectionMembershipRules.cleanName(required) != required || !LocalCompletionNotices.activityVisible(context)) return false
        val identity = localTransferKey(status)?.storedIdentity() ?: return false
        return try {
            required in TransferCollectionStore(context).readForEdit(TransferCollectionStore.LOCAL_ENGINE_SCOPE, identity)
        } catch (_: RuntimeException) { false }
    }

    private fun pendingFiles(goal: Int?, observation: LocalCompletionObservation): Boolean {
        if (goal == null) return true
        val total = observation.nonemptyFiles ?: return false
        val complete = observation.verifiedNonempty ?: return false
        return total in 1..observation.selectedFiles.size && goal in 1..total && complete in 0 until goal
    }

    @Synchronized fun enable(context: Context, template: LocalCompletionTemplates.Template,
                             observation: LocalCompletionObservation, collection: String? = null, ratioPercent: Int? = null,
                             uploadedMiB: Int? = null, fileCount: Int? = null, nickname: String? = null, either: Boolean = false,
                             current: () -> Boolean): Boolean {
        val rows = read(context) ?: return false
        val draft = Draft(collection, ratioPercent, uploadedMiB, fileCount, nickname, either)
        val entry = candidate(context, rows, template, observation, draft, current) ?: return false
        return current() && save(context, rows + entry)
    }

    data class Draft(val collection: String? = null, val ratioPercent: Int? = null,
                     val uploadedMiB: Int? = null, val fileCount: Int? = null,
                     val nickname: String? = null, val either: Boolean = false) {
        override fun toString() = "Private notice draft"
    }

    private fun candidate(context: Context, rows: List<Entry>, template: LocalCompletionTemplates.Template,
                          observation: LocalCompletionObservation, draft: Draft, current: () -> Boolean): Entry? {
        val (collection, ratioPercent, uploadedMiB, fileCount, nickname, either) = draft
        if (!current() || observation.selectedFiles.isEmpty()) return null
        if (nickname != null && !validLabel(nickname)) return null
        val status = observation.status
        val key = LocalCompletionWatches.key(status)
        val selected = LocalCompletionTemplates.Selection(key, status.wantedBytes, observation.selectedFiles)
        if (either && (uploadedMiB == null || ratioPercent == null)) return null
        if (fileCount != null && (fileCount !in 1..10000 || ratioPercent != null || uploadedMiB != null ||
            template.rule.offerHandoff || template.rule.onError || !pendingFiles(fileCount, observation))) return null
        if (uploadedMiB != null && (uploadedMiB <= 0 || template.rule.onError)) return null
        if (ratioPercent != null && (ratioPercent !in 1..10000 || template.rule.onError)) return null
        if (rows.size >= LIMIT || template.selection == null ||
            !LocalCompletionWatches.canWatch(status) || observation.selectedFiles.isEmpty() ||
            !template.accepts(selected) || template !in LocalCompletionTemplates.read(context).orEmpty() ||
            rows.any { it.state in setOf(State.WAITING, State.PAUSED) && it.target == target(key, it.id) && it.rule.onError == template.rule.onError &&
                (it.fileCount == null) == (fileCount == null) } ||
            !current() || !member(context, status, collection) || !current()) return null
        val id = UUID.randomUUID()
        return Entry(id, target(key, id), selected.fingerprint(id), template.rule,
            State.WAITING, System.currentTimeMillis(), collection, ratioPercent, uploadedMiB, fileCount, nickname = nickname, either = either)
    }

    @Synchronized fun preview(context: Context, template: LocalCompletionTemplates.Template,
                              observation: LocalCompletionObservation, draft: Draft, current: () -> Boolean): String? {
        val rows = read(context) ?: return null
        val entry = candidate(context, rows, template, observation, draft, current) ?: return null
        val status = observation.status
        val checks = entry.rule.checks(DeviceTransferConditions.read(context), status.wantedBytes)
        val allowed = LocalCompletionNotices.allowed(context, entry.rule.onError)
        if (!current()) return null
        return buildString {
            appendLine(tr("durable_download_notices.local_selected_files_bytes",
                "Local · {infoHash} · {selectedFilesCount} selected files · {wantedBytes} bytes",
                status.infoHash, observation.selectedFiles.size, status.wantedBytes))
            appendLine(entry.rule.templateDescription(entry.fileCount))
            if (entry.collection != null) appendLine(tr("durable_download_notices.collection_membership_confirmed",
                "Collection membership confirmed"))
            if (entry.fileCount != null) appendLine(tr("durable_download_notices.of_nonempty_files_verified",
                "{verifiedNonempty} of {nonemptyFiles} nonempty files verified",
                observation.verifiedNonempty, observation.nonemptyFiles))
            entry.uploadSummary()?.let {
                appendLine(it)
                appendLine(if (entry.reached(status)) tr("durable_download_notices.upload_condition_met_on_this_reading",
                    "Upload condition met on this reading") else tr("durable_download_notices.upload_condition_pending",
                    "Upload condition pending"))
            }
            if (checks.isNotEmpty()) entry.rule.conditionReport(checks).forEach { appendLine(it) }
            appendLine(if (allowed) tr("durable_download_notices.notification_permission_available", "Notification permission available") else tr("durable_download_notices.notification_permission_unavailable",
                "Notification permission unavailable"))
            append(tr("durable_download_notices.sample_only_conditions_will_be_checked_at",
                "Sample only. Conditions will be checked at the event. No notice saved or sent."))
        }
    }

    @Synchronized fun revise(context: Context, expected: Entry, rule: LocalCompletionWatches.Rule,
                             nickname: String? = expected.nickname, current: () -> Boolean): Boolean {
        if (nickname != null && !validLabel(nickname)) return false
        if (expected.state !in setOf(State.WAITING, State.PAUSED) || expected.rule.onError != rule.onError ||
            (expected.fileCount != null && rule.offerHandoff) || (expected.rule == rule && nickname == expected.nickname) || !PortableCompletionTemplate.roundTrips(rule)) return false
        val rows = read(context)?.toMutableList() ?: return false
        val index = rows.indexOf(expected)
        if (index < 0 || !current()) return false
        // Invalidate in-flight observation even if a later edit restores the original conditions.
        rows[index] = expected.copy(rule = rule, nickname = nickname, at = maxOf(expected.at + 1, System.currentTimeMillis()))
        return save(context, rows)
    }

    @Synchronized fun pause(context: Context, expected: Entry): Boolean =
        expected.state == State.WAITING && transition(context, expected, State.PAUSED) != null

    fun matches(entry: Entry, observation: LocalCompletionObservation): Boolean {
        if (!pendingFiles(entry.fileCount, observation) || entry.state != State.PAUSED || observation.selectedFiles.isEmpty() ||
            !LocalCompletionWatches.canWatch(observation.status)) return false
        val key = LocalCompletionWatches.key(observation.status)
        return target(key, entry.id) == entry.target &&
            LocalCompletionTemplates.Selection(key, observation.status.wantedBytes, observation.selectedFiles)
                .fingerprint(entry.id) == entry.selection
    }

    /** Never infer missed events. Resumption explicitly requires an in-progress observation. */
    @Synchronized fun resume(context: Context, expected: Entry, observed: LocalCompletionObservation,
                            current: () -> Boolean): Boolean =
        matches(expected, observed) && current() && member(context, observed.status, expected.collection) && current() && transition(context, expected, State.WAITING) != null

    @Synchronized fun remove(context: Context, expected: Entry): Boolean {
        val rows = read(context) ?: return false
        return expected in rows && save(context, rows - expected)
    }

    @Synchronized private fun transition(context: Context, expected: Entry, next: State,
                                         trigger: Trigger? = expected.trigger): Entry? {
        val rows = read(context)?.toMutableList() ?: return null
        val index = rows.indexOf(expected)
        if (index < 0) return null
        // Keep each revision distinct even on a coarse clock or after a wall-clock rollback.
        val changed = expected.copy(state = next, trigger = trigger, at = maxOf(expected.at + 1, System.currentTimeMillis()))
        rows[index] = changed
        return changed.takeIf { save(context, rows) }
    }

    fun observe(context: Context, rows: List<LocalTransferStatus>, current: () -> Boolean,
                completion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?,
                failure: (LocalCompletionWatches.Key) -> LocalCompletionObservation?,
                offerReview: () -> Unit = {},
                samplePartial: Boolean = true,
                postFiles: () -> Boolean = { false },
                post: (Int, Boolean) -> Boolean) {
        for (entry in read(context).orEmpty()) {
            if (entry.state != State.WAITING || !current()) continue
            val goal = entry.fileCount
            val error = entry.rule.onError
            val row = rows.singleOrNull {
                (LocalCompletionWatches.completed(it) || (goal != null && samplePartial && LocalCompletionWatches.canWatch(it)) || (error && LocalCompletionWatches.nativeFailure(it))) &&
                    target(LocalCompletionWatches.key(it), entry.id) == entry.target
            } ?: continue
            val key = LocalCompletionWatches.key(row)
            if (key.generation.isBlank() || !entry.reached(row)) continue
            val failed = error && LocalCompletionWatches.nativeFailure(row)
            val observed = (if (failed) failure(key) else completion(key)) ?: continue
            val status = observed.status
            if (!current() || LocalCompletionWatches.key(status) != key || observed.selectedFiles.isEmpty()) continue
            if (failed && !LocalCompletionWatches.nativeFailure(status)) continue
            if (!entry.reached(row, status)) continue
            if (goal != null) {
                if (!LocalCompletionWatches.canWatch(status) && !LocalCompletionWatches.completed(status)) continue
                val total = observed.nonemptyFiles ?: continue
                val count = observed.verifiedNonempty ?: continue
                if (total !in 1..observed.selectedFiles.size || count !in goal..total) continue
            } else if (!failed && (!LocalCompletionWatches.completed(status) || !observed.verifiedFilesComplete)) continue
            val selection = LocalCompletionTemplates.Selection(key, status.wantedBytes, observed.selectedFiles)
            val next = when {
                selection.fingerprint(entry.id) != entry.selection -> State.CHANGED
                error && !failed -> State.FINISHED
                !member(context, status, entry.collection) -> State.OUTSIDE
                !entry.rule.permits(status.wantedBytes) { DeviceTransferConditions.read(context) } -> State.CONDITIONS
                else -> State.CLAIMED
            }
            if (!current()) return
            val event = when {
                failed -> Event.FAILURE
                goal != null -> Event.FILES
                else -> Event.COMPLETE
            }
            val trigger = Trigger(event, sha256("${entry.id}:${key.generation}".toByteArray()), entry.at,
                System.currentTimeMillis(), observed.selectedFiles.size,
                if (goal != null) requireNotNull(observed.verifiedNonempty) else 0)
            val claimed = transition(context, entry, next, trigger) ?: continue
            if (next == State.CLAIMED) {
                if (!member(context, status, claimed.collection)) {
                    transition(context, claimed, State.OUTSIDE)
                    continue
                }
                val posted = current() && (if (goal == null) post(1, error) else postFiles())
                val settled = transition(context, claimed, if (posted) State.POSTED else State.BLOCKED)
                // Only a freshly settled completion can create a live offer. Never rebuild it from POSTED.
                if (posted && !error && settled?.rule?.offerHandoff == true && current()) offerReview()
            }
        }
    }
}

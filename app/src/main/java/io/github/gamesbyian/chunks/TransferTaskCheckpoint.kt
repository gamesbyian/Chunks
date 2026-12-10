package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Review context only. A checkpoint cannot grant operation or file authority. */
internal data class TransferTaskCheckpoint(
    val id: UUID,
    val title: String,
    val nextStep: String,
    val createdAtMillis: Long,
    val savedAtMillis: Long,
    val members: List<Member>,
    val goalMarkedAtMillis: Long? = null
) {
    init {
        require(TransferOutcome.validGoal(title) && TransferOutcome.validGoal(nextStep) &&
            createdAtMillis >= 0 && savedAtMillis >= createdAtMillis && members.size in 2..MAX_MEMBERS &&
            members.distinctBy(Member::key).size == members.size &&
            (goalMarkedAtMillis == null || goalMarkedAtMillis in createdAtMillis..savedAtMillis) &&
            members.all { it.dataReceipt == null || it.dataReceipt.observedAtMillis in createdAtMillis..savedAtMillis })
    }

    val allDataVerified get() = members.all { it.dataReceipt != null }

    data class Member(val key: UnifiedTransferKey, val registeredAtMillis: Long?, val progressAtSave: Int?,
                      val dataReceipt: OutcomeReceipt? = null) {
        init {
            require(TransferListSortStore.validEnvironment(key.environment.value) &&
                (registeredAtMillis == null || registeredAtMillis > 0L) &&
                (progressAtSave == null || progressAtSave in 0..1_000_000) &&
                (dataReceipt == null || registeredAtMillis != null && dataReceipt.source == evidenceSource))
        }

        private val evidenceSource get() = if (key.environment == EnvironmentSnapshots.LOCAL)
            OutcomeEvidenceSource.LOCAL_ENGINE else OutcomeEvidenceSource.CLIENT_READ

        fun reconcile(row: UnifiedTransferObservation?): Current = when {
            row == null || row.key != key -> Current.Unavailable
            registeredAtMillis == null || row.addedAtEpochMillis == null -> Current.RegistrationUnknown
            registeredAtMillis != row.addedAtEpochMillis -> Current.RegistrationChanged
            else -> Current.Observed(row, observation(row).settledProgressPpm)
        }

        /** The visible current inventory must still corroborate this exact registration and settled data. */
        fun mayVerifyData(row: UnifiedTransferObservation?): Boolean {
            val current = reconcile(row) as? Current.Observed ?: return false
            return current.progress == 1_000_000 && current.row.metadataPending == false &&
                current.row.checkingExistingData == false
        }

        fun recordData(row: UnifiedTransferObservation?, time: Long): Member =
            if (dataReceipt != null || !mayVerifyData(row)) this
            else copy(progressAtSave = 1_000_000, dataReceipt = OutcomeReceipt(time, evidenceSource))

        companion object {
            fun capture(row: UnifiedTransferObservation): Member = Member(row.key,
                row.addedAtEpochMillis?.takeIf { it > 0L }, observation(row).settledProgressPpm)

            private fun observation(row: UnifiedTransferObservation) =
                OutcomeObservation.of(row, current = true, local = row.key.environment == EnvironmentSnapshots.LOCAL)
        }
    }

    sealed interface Current {
        data object Unavailable : Current
        data object RegistrationUnknown : Current
        data object RegistrationChanged : Current
        data class Observed(val row: UnifiedTransferObservation, val progress: Int?) : Current
    }

    override fun toString() = "TransferTaskCheckpoint(<private>)"

    companion object {
        const val MAX_MEMBERS = 12
        const val MAX_TASKS = 12
        private const val MAX_BYTES = 128 * 1024

        fun encode(tasks: List<TransferTaskCheckpoint>): String = JSONObject().put("version",
            if (tasks.any { it.goalMarkedAtMillis != null || it.members.any { member -> member.dataReceipt != null } }) 2 else 1)
            .put("tasks", JSONArray().apply {
                tasks.forEach { task -> put(JSONObject().put("id", task.id.toString())
                    .put("title", task.title).put("nextStep", task.nextStep).put("createdAt", task.createdAtMillis)
                    .put("savedAt", task.savedAtMillis).apply { task.goalMarkedAtMillis?.let { put("goalMarkedAt", it) } }
                    .put("members", JSONArray().apply {
                        task.members.forEach { member -> put(JSONObject()
                            .put("environment", member.key.environment.value).put("hash", member.key.infoHash)
                            .apply {
                                member.registeredAtMillis?.let { put("registeredAt", it) }
                                member.progressAtSave?.let { put("progress", it) }
                                member.dataReceipt?.let { put("dataReceipt", JSONObject()
                                    .put("time", it.observedAtMillis).put("source", it.source.name)) }
                            }) }
                    })) }
            }).toString().also { require(it.length <= MAX_BYTES) }

        fun decode(raw: String): List<TransferTaskCheckpoint> {
            require(raw.length in 1..MAX_BYTES)
            val root = JSONObject(raw)
            val version = root.get("version")
            require((version == 1 || version == 2) && root.length() == 2)
            val tasks = root.getJSONArray("tasks")
            require(tasks.length() <= MAX_TASKS)
            return List(tasks.length()) { index ->
                val saved = tasks.getJSONObject(index)
                require(saved.length() == 6 + (if (version == 2 && saved.has("goalMarkedAt")) 1 else 0))
                val members = saved.getJSONArray("members")
                require(members.length() in 2..MAX_MEMBERS)
                TransferTaskCheckpoint(UUID.fromString(saved.get("id") as String), saved.get("title") as String,
                    saved.get("nextStep") as String, requireNotNull(saved.integer("createdAt")),
                    requireNotNull(saved.integer("savedAt")), List(members.length()) { memberIndex ->
                        val member = members.getJSONObject(memberIndex)
                        val fields = setOf("environment", "hash", "progress", "registeredAt")
                        require(member.keys().asSequence().all { it in fields || (version == 2 && it == "dataReceipt") })
                        val hash = member.get("hash") as String
                        val key = UnifiedTransferKey.of(EnvironmentId(member.get("environment") as String), hash)
                        require(key.infoHash == hash)
                        val receipt = if (member.has("dataReceipt")) member.getJSONObject("dataReceipt").let {
                            require(it.length() == 2)
                            OutcomeReceipt(requireNotNull(it.integer("time")), OutcomeEvidenceSource.valueOf(it.get("source") as String))
                        } else null
                        Member(key, member.integer("registeredAt"), member.integer("progress")?.let(Math::toIntExact), receipt)
                    }, saved.integer("goalMarkedAt"))
            }.also { require(it.distinctBy(TransferTaskCheckpoint::id).size == it.size) }
        }

        private fun JSONObject.integer(name: String): Long? = if (!has(name)) null else when (val value = get(name)) {
            is Int -> value.toLong()
            is Long -> value
            else -> error("Invalid task integer")
        }
    }
}

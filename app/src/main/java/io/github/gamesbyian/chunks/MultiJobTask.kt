package io.github.gamesbyian.chunks

import android.util.AtomicFile
import io.github.gamesbyian.chunks.model.*
import java.io.*
import java.security.MessageDigest
import java.util.UUID

internal data class TaskJob(val key: UnifiedTransferKey, val owner: String, val verifiedAt: Long? = null) {
    init {
        require(owner.matches(Regex("[0-9a-f]{64}")) && (verifiedAt == null || verifiedAt >= 0))
    }

    fun live(sources: Map<EnvironmentId, EnvironmentTransferSnapshot>): UnifiedTransferObservation? =
        sources[key.environment]?.takeIf { it.canClaimCompleteLiveInventory }
            ?.transfers?.singleOrNull { it.privateRecordKey == key }

    fun refresh(sources: Map<EnvironmentId, EnvironmentTransferSnapshot>): TaskJob {
        if (verifiedAt != null) return this
        val row = live(sources) ?: return this
        if (!OutcomeObservation.of(row, true, key.environment == EnvironmentSnapshots.LOCAL).verifiesData) return this
        return copy(verifiedAt = sources.getValue(key.environment).observedAtEpochMillis?.takeIf { it >= 0 })
    }

    companion object {
        fun ownerOf(scope: String): String = MessageDigest.getInstance("SHA-256")
            .digest(scope.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

internal data class MultiJobTask(
    val title: String, val next: String, val jobs: List<TaskJob>,
    val id: UUID = UUID.randomUUID(), val marked: Boolean = false
) {
    init {
        require(TransferOutcome.validGoal(title) && TransferOutcome.validGoal(next))
        require(jobs.size in 1..500 && jobs.distinctBy { it.key }.size == jobs.size)
    }

    fun visible(owners: Map<EnvironmentId, String>) =
        jobs.all { owners[it.key.environment] == it.owner }
}

// Only human context and past observations. No commands, credentials, URLs or executable continuations.
internal class MultiJobStore(root: File) {
    private val file = AtomicFile(File(root, "multi-job-tasks"))
    private companion object { val lock = Any() }

    fun read(): List<MultiJobTask> = synchronized(lock) {
        val data = try { file.readFully() } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            return@synchronized emptyList()
        }
        require(data.size >= 32)
        val bytes = data.copyOf(data.size - 32)
        require(MessageDigest.getInstance("SHA-256").digest(bytes).contentEquals(data.copyOfRange(bytes.size, data.size)))
        DataInputStream(bytes.inputStream()).use { input ->
            require(input.readInt() == 1)
            List(input.readInt().also { require(it in 0..100) }) {
                val id = UUID.fromString(input.readUTF())
                val title = input.readUTF()
                val next = input.readUTF()
                val marked = input.readBoolean()
                val jobs = List(input.readInt().also { require(it in 1..500) }) {
                    val key = UnifiedTransferKey.restore(EnvironmentId(input.readUTF()), input.readUTF())
                    TaskJob(key, input.readUTF(), input.readLong().takeUnless { it == -1L })
                }
                MultiJobTask(title, next, jobs, id, marked)
            }.also { tasks ->
                require(input.read() == -1 && tasks.distinctBy { it.id }.size == tasks.size)
            }
        }
    }

    fun save(before: List<MultiJobTask>, after: List<MultiJobTask>) = synchronized(lock) {
        check(read() == before)
        require(after.size <= 100 && after.distinctBy { it.id }.size == after.size)
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            output.writeInt(1)
            output.writeInt(after.size)
            after.forEach { task ->
                output.writeUTF(task.id.toString())
                output.writeUTF(task.title)
                output.writeUTF(task.next)
                output.writeBoolean(task.marked)
                output.writeInt(task.jobs.size)
                task.jobs.forEach { job ->
                    output.writeUTF(job.key.environment.value)
                    output.writeUTF(job.key.storedIdentity())
                    output.writeUTF(job.owner)
                    output.writeLong(job.verifiedAt ?: -1L)
                }
            }
        }
        val bytes = buffer.toByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.write(MessageDigest.getInstance("SHA-256").digest(bytes))
            file.finishWrite(stream)
        } catch (failure: IOException) {
            file.failWrite(stream)
            throw failure
        }
        check(read() == after)
    }
}

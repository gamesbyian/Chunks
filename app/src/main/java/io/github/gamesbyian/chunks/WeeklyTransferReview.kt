package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.model.*
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID

/** An in-app offer for one UTC day. No background polling, job mutation or saved transfer list. */
internal data class WeeklyTransferReview(
    val id: UUID, val days: Set<DayOfWeek>, val filter: UnifiedTransferFilter, val minimum: Int, val handled: Long = -1,
    val paused: Boolean = false, val startMinute: Int = 0, val lastMinute: Int = 1439,
    val history: List<Decision> = emptyList()
) {
    data class Decision(val day: Long, val filter: UnifiedTransferFilter, val requested: Boolean)
    init {
        require(lastMinute in startMinute..1439 && history.size <= 14)
        require(history.all { it.day in 0..handled && it.filter != UnifiedTransferFilter.ALL })
        require(history.zipWithNext().all { (a, b) -> a.day > b.day })
    }
    fun decide(day: Long, requested: Boolean): WeeklyTransferReview {
        require(day > handled)
        return copy(handled = day, history = (listOf(Decision(day, filter, requested)) + history).take(14))
    }
    val until get() = java.time.LocalTime.ofSecondOfDay(lastMinute * 60L).toString()
    init { require(days.isNotEmpty() && minimum in 1..500 && handled in -1L..(Long.MAX_VALUE / DAY)) }
    init { require(filter != UnifiedTransferFilter.ALL && startMinute in 0..1439) }
    val time get() = java.time.LocalTime.ofSecondOfDay(startMinute * 60L).toString()

    fun matches(snapshot: EnvironmentTransferSnapshot, now: Long): Int? {
        val observed = freshLocalTime(snapshot, now) ?: return null
        if (!scheduled(observed, now)) return null
        return snapshot.transfers.count(filter::includes).takeIf { it >= minimum }
    }

    private fun scheduled(observed: Long, now: Long): Boolean {
        val date = now / DAY
        return !paused && date > handled && LocalDate.ofEpochDay(date).dayOfWeek in days &&
            observed % DAY >= startMinute * 60_000L && now % DAY < (lastMinute + 1) * 60_000L
    }

    data class Offer(val rule: WeeklyTransferReview, val index: Int, val day: Long, val count: Int, val expiresAt: Long)

    companion object {
        const val DAY = 86_400_000L
        val local = EnvironmentViewScope.Only(setOf(EnvironmentSnapshots.LOCAL))
        private fun storage(context: Context) = AtomicFile(File(context.noBackupFilesDir, "weekly-transfer-review"))
        const val LIMIT = 8

        private fun freshLocalTime(snapshot: EnvironmentTransferSnapshot, now: Long): Long? {
            val observed = snapshot.observedAtEpochMillis ?: return null
            return observed.takeIf {
                snapshot.environment == EnvironmentSnapshots.LOCAL && snapshot.canClaimCompleteLiveInventory &&
                    observed in (now - 15_000)..now && observed / DAY == now / DAY
            }
        }

        /** Saved order determines which offer appears first. Only due filters need a roster count. */
        fun firstOffer(
            rules: List<WeeklyTransferReview>, snapshot: EnvironmentTransferSnapshot, now: Long,
            checkActive: () -> Unit = {}
        ): Offer? {
            val observed = freshLocalTime(snapshot, now) ?: return null
            val counts = mutableMapOf<UnifiedTransferFilter, Int>()
            for ((index, rule) in rules.withIndex()) {
                if (!rule.scheduled(observed, now)) continue
                val count = counts.getOrPut(rule.filter) {
                    snapshot.transfers.count { row ->
                        checkActive()
                        rule.filter.includes(row)
                    }
                }
                if (count >= rule.minimum) {
                    val expiresAt = minOf(observed + 15_001, now - now % DAY + (rule.lastMinute + 1) * 60_000L)
                    return Offer(rule, index, now / DAY, count, expiresAt)
                }
            }
            return null
        }

        @Synchronized fun readAll(context: Context): List<WeeklyTransferReview> {
            val file = storage(context)
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
            return DataInputStream(file.openRead().buffered()).use { input ->
                val version = input.readInt()
                check(version in 1..5)
                val count = input.readUnsignedByte()
                check(count in 0..(if (version < 5) 1 else LIMIT))
                val result = List(count) {
                    val id = UUID(input.readLong(), input.readLong())
                    val value = input.readInt()
                    val days = if (version == 1) setOf(DayOfWeek.of(value)) else {
                        check(value in 1..127)
                        DayOfWeek.values().filter { value and (1 shl it.ordinal) != 0 }.toSet()
                    }
                    val filter = if (version >= 3) UnifiedTransferFilter.valueOf(input.readUTF())
                        else if (input.readBoolean()) UnifiedTransferFilter.ATTENTION else UnifiedTransferFilter.STOPPED
                    WeeklyTransferReview(id, days, filter, input.readInt(), input.readLong(),
                        paused = version >= 2 && input.readUnsignedByte().also { check(it in 0..1) } == 1,
                        startMinute = if (version >= 3) input.readInt() else 0,
                        lastMinute = if (version >= 4) input.readInt() else 1439,
                        history = if (version < 4) emptyList() else List(input.readUnsignedByte().also { check(it <= 14) }) {
                            Decision(input.readLong(), UnifiedTransferFilter.valueOf(input.readUTF()),
                                input.readUnsignedByte().also { check(it in 0..1) } == 1)
                        })
                }
                check(input.read() == -1 && result.distinctBy { it.id }.size == count)
                result
            }
        }

        @Synchronized fun replace(context: Context, expected: List<WeeklyTransferReview>,
                                  updated: List<WeeklyTransferReview>, current: () -> Boolean): Boolean {
            if (!current() || updated.size > LIMIT || updated.distinctBy { it.id }.size != updated.size ||
                readAll(context) != expected) return false
            val file = storage(context)
            file.writeDurableRecord(beforeCommit = { check(current()) }) { out ->
                out.writeInt(5)
                out.writeByte(updated.size)
                for (after in updated) {
                    out.writeLong(after.id.mostSignificantBits)
                    out.writeLong(after.id.leastSignificantBits)
                    out.writeInt(after.days.fold(0) { bits, day -> bits or (1 shl day.ordinal) })
                    out.writeUTF(after.filter.name)
                    out.writeInt(after.minimum)
                    out.writeLong(after.handled)
                    out.writeBoolean(after.paused)
                    out.writeInt(after.startMinute)
                    out.writeInt(after.lastMinute)
                    out.writeByte(after.history.size)
                    after.history.forEach {
                        out.writeLong(it.day)
                        out.writeUTF(it.filter.name)
                        out.writeBoolean(it.requested)
                    }
                }
            }
            return readAll(context) == updated
        }
    }
}

package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal.Pending
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Readback
import java.io.IOException

/** One explicit, read-only comparison of a page or the whole eligible folder. Multiple versions require choosing the copy in history. */
internal class DeliveryFolderCheck(private val journal: LocalWebDavReceiptJournal, private val place: String) {
    data class Member(val scope: String, val size: Long)
    data class Plan(val member: Member, val receipt: Pending?, val reason: String?)
    data class Result(val message: String, val matched: Boolean = false)

    fun plan(members: List<Member>): List<Plan> {
        require(members.size in 1..32 && members.distinctBy { it.scope }.size == members.size)
        return members.map { member ->
            require(member.size in 1L..8388608L)
            val saved = journal.verified(member.scope, place)
            val reason = when {
                journal.findPending(member.scope, place) != null -> "Pending delivery. Check this file separately."
                saved.isEmpty() -> "No verified receipt here"
                saved.size > 1 -> "Several copies. Choose one in this file’s history."
                saved.single().size != member.size -> "Size differs from the saved receipt"
                else -> null
            }
            Plan(member, saved.singleOrNull()?.takeIf { reason == null }, reason)
        }
    }

    fun compare(reviewed: List<Plan>, current: () -> Boolean, localDigest: (Member) -> String?,
                read: (Pending) -> Readback): List<Result>? {
        val members = reviewed.map { it.member }
        if (!current() || plan(members) != reviewed) return null
        var stopped = false
        val results = reviewed.map { row ->
            if (!current()) return null
            val saved = row.receipt ?: return@map Result(requireNotNull(row.reason))
            if (stopped) return@map Result(Readback.NOT_CHECKED.description)
            val digest = localDigest(row.member)
            if (digest == null) {
                stopped = true
                return@map Result("Could not verify Local bytes. WebDAV not checked.")
            }
            if (digest != saved.digest) return@map Result("Local bytes differ from receipt. WebDAV not checked.")
            if (!current() || plan(listOf(row.member)).single() != row || !current()) return null
            val remote = try { read(saved) } catch (_: IOException) { Readback.UNKNOWN }
            stopped = remote == Readback.DENIED || remote == Readback.UNKNOWN
            if (remote == Readback.MATCH) Result("Local and WebDAV match the receipt. No copy needed.", true)
            else Result("WebDAV · " + remote.description)
        }
        return results.takeIf { current() && plan(members) == reviewed && current() }
    }
}

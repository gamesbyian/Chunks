package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal.Pending
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Readback
import java.io.IOException

/** One explicit, read-only comparison of a page or the whole eligible folder. Multiple versions require choosing one exact receipt. */
internal class DeliveryFolderCheck(private val journal: LocalWebDavReceiptJournal, private val place: String) {
    data class Member(val scope: String, val size: Long)
    data class Plan(val member: Member, val receipt: Pending?, val reason: String?,
                    val choices: List<Pending> = emptyList(), val pending: Pending? = null) {
        fun choose(saved: Pending): Plan {
            require(saved in choices && saved.source == member.scope && saved.size == member.size)
            return copy(receipt = saved, reason = null)
        }
    }
    data class Result(val message: String, val matched: Boolean = false, val recovered: Pending? = null)

    fun plan(members: List<Member>): List<Plan> {
        require(members.size in 1..32 && members.distinctBy { it.scope }.size == members.size)
        return members.map { member ->
            require(member.size in 1L..8388608L)
            val saved = journal.verified(member.scope, place)
            val pending = journal.findPending(member.scope, place)
            val reason = when {
                pending != null && pending.size != member.size -> "Pending receipt size differs. Check separately."
                pending != null -> "Pending delivery · ${pending.name}"
                saved.isEmpty() -> "No verified receipt here"
                saved.size > 1 -> "Several copies. Choose one for this comparison."
                saved.single().size != member.size -> "Size differs from the saved receipt"
                else -> null
            }
            Plan(member, saved.singleOrNull()?.takeIf { reason == null }, reason,
                if (pending != null || saved.size < 2) emptyList() else saved.filter { it.size == member.size },
                pending?.takeIf { it.size == member.size })
        }
    }

    /** Reconstruct selections from the current journal before trusting any displayed receipt. */
    fun unchanged(review: List<Plan>): Boolean {
        val fresh = plan(review.map { it.member })
        return fresh.zip(review).all { (row, shown) ->
            row == shown || (shown.receipt != null && shown.receipt in row.choices && row.choose(shown.receipt) == shown)
        }
    }

    /** Confirm only the exact outstanding intents from this review. Prior successes survive a stop. */
    fun recover(reviewed: List<Plan>, current: () -> Boolean, localDigest: (Member) -> String?,
                read: (Pending) -> Readback): List<Result>? {
        if (!current() || !unchanged(reviewed)) return null
        var stopped = false
        return reviewed.map { row ->
            if (!current()) return null
            val prior = row.pending ?: return@map Result("No pending copy selected.")
            if (stopped) return@map Result(Readback.NOT_CHECKED.description)
            if (!unchanged(listOf(row)) || !current()) return null
            val digest = localDigest(row.member)
            if (digest != prior.digest) {
                stopped = digest == null
                return@map Result("Local bytes could not be matched. Delivery still pending.")
            }
            if (!current() || !unchanged(listOf(row)) || !current()) return null
            val remote = try { read(prior) } catch (_: IOException) { Readback.UNKNOWN }
            if (!current()) return null
            stopped = remote == Readback.DENIED || remote == Readback.UNKNOWN
            if (remote != Readback.MATCH) Result("Still pending · " + remote.description)
            else {
                if (!journal.confirm(prior)) return null
                Result("Confirmed saved delivery · ${prior.name}", recovered = prior)
            }
        }
    }

    fun compare(reviewed: List<Plan>, current: () -> Boolean, localDigest: (Member) -> String?,
                read: (Pending) -> Readback): List<Result>? {
        if (!current() || !unchanged(reviewed)) return null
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
            if (!current() || !unchanged(listOf(row)) || !current()) return null
            val remote = try { read(saved) } catch (_: IOException) { Readback.UNKNOWN }
            stopped = remote == Readback.DENIED || remote == Readback.UNKNOWN
            if (remote == Readback.MATCH) Result("Local and WebDAV match the receipt. No copy needed.", true)
            else Result("WebDAV · " + remote.description)
        }
        return results.takeIf { current() && unchanged(reviewed) && current() }
    }
}

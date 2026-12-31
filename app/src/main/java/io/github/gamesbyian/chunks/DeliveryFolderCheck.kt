package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal.Pending
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Readback
import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/** One explicit review of a page or the whole eligible folder. Multiple versions require choosing one exact receipt. */
internal class DeliveryFolderCheck(private val journal: LocalWebDavReceiptJournal, private val place: String) {
    data class Member(val scope: String, val size: Long)
    data class Plan(val member: Member, val receipt: Pending?, val reason: String?,
                    val choices: List<Pending> = emptyList(), val pending: Pending? = null,
                    val missing: Boolean = false) {
        fun choose(saved: Pending): Plan {
            require(saved in choices && saved.source == member.scope && saved.size == member.size)
            return copy(receipt = saved, reason = null)
        }
    }
    enum class Status { MATCH, CONFLICT, UNVERIFIED, SKIPPED }
    data class Result(val message: String, val status: Status = Status.SKIPPED, val recovered: Pending? = null) {
        val matched get() = status == Status.MATCH
    }

    private fun Readback.failure(prefix: String): Result {
        val status = when (this) {
            Readback.LENGTH, Readback.DIGEST -> Status.CONFLICT
            Readback.NOT_CHECKED -> Status.SKIPPED
            Readback.VERSION, Readback.NOT_FOUND, Readback.DENIED, Readback.UNKNOWN -> Status.UNVERIFIED
            Readback.MATCH -> error(tr("delivery_folder_check.successful_readback", "Successful readback"))
        }
        return Result(prefix + description, status)
    }

    fun plan(members: List<Member>): List<Plan> {
        require(members.size in 1..DeliveryFileFinder.MAX_TOGETHER && members.distinctBy { it.scope }.size == members.size)
        return members.map { member ->
            require(member.size in 1L..MAX_DAV_STREAM_BYTES)
            val (pending, saved) = journal.review(member.scope, place)
            val reason = when {
                pending != null && pending.size != member.size -> tr("delivery_folder_check.pending_receipt_size_differs_check_separately",
                    "Pending receipt size differs. Check separately.")
                pending != null -> tr("delivery_folder_check.pending_delivery", "Pending delivery · {pendingName}", pending.name)
                saved.isEmpty() -> tr("delivery_folder_check.no_verified_receipt_here", "No verified receipt here")
                saved.size > 1 -> tr("delivery_folder_check.several_copies_choose_one_for_this_comparison",
                    "Several copies. Choose one for this comparison.")
                saved.single().size != member.size -> tr("delivery_folder_check.size_differs_from_the_saved_receipt",
                    "Size differs from the saved receipt")
                else -> null
            }
            Plan(member, saved.singleOrNull()?.takeIf { reason == null }, reason,
                if (pending != null || saved.size < 2) emptyList() else saved.filter { it.size == member.size },
                pending?.takeIf { it.size == member.size }, missing = pending == null && saved.isEmpty())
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
                read: (Pending) -> Readback): List<Result>? = recoverSelection(reviewed, false, current, localDigest, read)

    fun recoverSelection(reviewed: List<Plan>, includeSaved: Boolean, current: () -> Boolean,
                         localDigest: (Member) -> String?, read: (Pending) -> Readback): List<Result>? {
        if (!current() || !unchanged(reviewed)) return null
        var stopped = false
        return reviewed.map { row ->
            if (!current()) return null
            val prior = row.pending ?: row.receipt?.takeIf { includeSaved }
                ?: return@map Result(row.reason ?: tr("delivery_folder_check.no_pending_copy_selected", "No pending copy selected."))
            if (stopped) return@map Result(Readback.NOT_CHECKED.description)
            if (!unchanged(listOf(row)) || !current()) return null
            val digest = localDigest(row.member)
            if (digest != prior.digest) {
                stopped = digest == null
                return@map Result(tr("delivery_folder_check.local_bytes_could_not_be_matched_webdav",
                    "Local bytes could not be matched. WebDAV not checked."),
                    if (digest == null) Status.UNVERIFIED else Status.CONFLICT)
            }
            if (!current() || !unchanged(listOf(row)) || !current()) return null
            val remote = try { read(prior) } catch (_: IOException) { Readback.UNKNOWN }
            if (!current()) return null
            stopped = remote == Readback.DENIED || remote == Readback.UNKNOWN
            if (row.pending == null) {
                if (remote == Readback.MATCH) Result(tr("delivery_folder_check.local_and_webdav_match_the_receipt_no",
                    "Local and WebDAV match the receipt. No copy needed."), Status.MATCH)
                else remote.failure("WebDAV · ")
            } else if (remote != Readback.MATCH) remote.failure(tr("delivery_folder_check.still_pending", "Still pending · "))
            else {
                if (!journal.confirm(prior)) return null
                Result(tr("delivery_folder_check.confirmed_saved_delivery", "Confirmed saved delivery · {priorName}", prior.name), Status.MATCH, recovered = prior)
            }
        }
    }

    /** Keep only exact checked versions when the journal now includes newly confirmed copies. */
    fun afterRecovery(reviewed: List<Plan>, results: List<Result>): List<Plan>? {
        if (reviewed.size != results.size) return null
        val fresh = plan(reviewed.map { it.member })
        return fresh.mapIndexed { index, row ->
            val before = reviewed[index]
            val recovered = results[index].recovered
            if (recovered != null && (recovered != before.pending || !results[index].matched)) return null
            val selected = recovered ?: before.receipt
            val next = if (selected != null && selected in row.choices) row.choose(selected) else row
            if (recovered == null && next != before) return null
            if (results[index].matched && (selected == null || next.receipt != selected)) return null
            next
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
                return@map Result(tr("delivery_folder_check.could_not_verify_local_bytes_webdav_not",
                    "Could not verify Local bytes. WebDAV not checked."), Status.UNVERIFIED)
            }
            if (digest != saved.digest) return@map Result(tr("delivery_folder_check.local_bytes_differ_from_receipt_webdav_not",
                "Local bytes differ from receipt. WebDAV not checked."), Status.CONFLICT)
            if (!current() || !unchanged(listOf(row)) || !current()) return null
            val remote = try { read(saved) } catch (_: IOException) { Readback.UNKNOWN }
            stopped = remote == Readback.DENIED || remote == Readback.UNKNOWN
            if (remote == Readback.MATCH) Result(tr("delivery_folder_check.local_and_webdav_match_the_receipt_no",
                "Local and WebDAV match the receipt. No copy needed."), Status.MATCH)
            else remote.failure("WebDAV · ")
        }
        return results.takeIf { current() && unchanged(reviewed) && current() }
    }
}

/** Only the shown selection. Unknown and refused reads give no evidence of a byte conflict. */
internal fun folderReviewSummary(plan: List<DeliveryFolderCheck.Plan>, results: List<DeliveryFolderCheck.Result>): String {
    require(plan.size == results.size && plan.size in 1..DeliveryFileFinder.MAX_TOGETHER)
    val matched = results.indices.filter { results[it].matched }
    val verifiedBytes = matched.sumOf { plan[it].member.size }
    val conflicts = results.count { it.status == DeliveryFolderCheck.Status.CONFLICT }
    val unknown = results.count { it.status == DeliveryFolderCheck.Status.UNVERIFIED }
    val skipped = results.count { it.status == DeliveryFolderCheck.Status.SKIPPED }
    return tr("delivery_folder_check.last_check_of_matched_of_bytes_verified",
        "Last check · {matchedCount} of {planCount} matched · {verifiedBytes} of {sumOf} bytes verified\nByte conflicts · {conflicts} " +
        "· Unable to verify · {unknown} · Skipped · {skipped}",
        matched.size, plan.size, verifiedBytes, plan.sumOf { it.member.size }, conflicts, unknown, skipped)
}

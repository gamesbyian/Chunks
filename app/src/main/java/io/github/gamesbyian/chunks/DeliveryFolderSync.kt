package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.sha256

/** Saved selection is a draft, never a credential or authority to dispatch after restart.
 * The individual fsynced intents, including uncertain submissions, take precedence. */
internal class DeliveryFolderSync(
    private val context: Context,
    private val sources: List<LocalWebDavDelivery.Source>,
    private val destination: WebDavDelivery.ReviewedPlace
) {
    private val place = destination.place.scope
    private val members = sources.map { DeliveryFolderCheck.Member(it.scope, it.size) }
    private val folder = DeliveryFolderCheck(LocalWebDavReceiptJournal(context), place)
    private val drafts = context.getSharedPreferences("webdav-folder-sync", Context.MODE_PRIVATE)
    private val key = sha256((place + members.sortedBy { it.scope }.joinToString { "${it.scope}/${it.size}" }).toByteArray())

    fun restore(rows: List<DeliveryFolderCheck.Plan>): Set<String> {
        require(rows.map { it.member } == members)
        val saved = drafts.getStringSet(key, emptySet()).orEmpty()
        return rows.filter { it.missing && it.member.scope in saved }.map { it.member.scope }.toSet()
    }

    /** One fresh approval for the exact saved page. Each publication independently owns its receipt. */
    fun relay(rows: List<DeliveryFolderCheck.Plan>, to: WebDavDelivery.ReviewedPlace, current: () -> Boolean): String {
        require(rows.size in 2..32 && rows.map { it.member } == members && rows.all { it.receipt != null })
        require(to.place.relayDestination() && !destination.place.sameFolder(to.place))
        val target = DeliveryFolderCheck(LocalWebDavReceiptJournal(context), to.place.scope)
        check(current() && folder.unchanged(rows) && current())
        val planned = target.plan(members)
        val completed = mutableListOf<String>()
        fun result(reason: String) = "${completed.size} of ${rows.size} verified at the destination. $reason" +
            completed.joinToString("") { "\n$it" }
        for ((index, row) in rows.withIndex()) {
            val prior = planned[index]
            val source = sources[index]
            val receipt = requireNotNull(row.receipt)
            fun active() = current() && LocalWebDavDelivery.matches(source) && current()
            check(active() && folder.unchanged(listOf(row)) && target.unchanged(listOf(prior)) && active())
            val existing = prior.receipt
            if (!prior.missing) {
                if (existing == null || existing.digest != receipt.digest ||
                    !to.owner.verify(to, existing.name, existing.size, existing.digest, existing.etag,
                        current = LocalWebDavDelivery.periodically(current, ::active)) ||
                    !target.unchanged(listOf(prior)) || !active())
                    return result("Stopped. Review pending or conflicting destination receipts before continuing.")
                completed += "${source.memberPath} → ${existing.name} · already present"
                continue
            }
            when (val outcome = LocalWebDavDelivery.relay(context, source, destination, receipt, to, current = current)) {
                is LocalWebDavDelivery.Outcome.Verified -> completed += "${source.memberPath} → ${outcome.name}"
                is LocalWebDavDelivery.Outcome.Held ->
                    return result("Check ${outcome.name} at the destination before continuing. Do not resend.")
                else -> return result("Copy stopped. Review the source and destination receipts.")
            }
        }
        return result("No files replaced.")
    }

    fun retrieve(rows: List<DeliveryFolderCheck.Plan>, current: () -> Boolean,
                 starting: (String) -> Unit, completed: (String, WebDavRetrieval.Copy) -> Unit) {
        require(rows.size in 2..32 && rows.map { it.member } == members && rows.all { it.receipt != null })
        check(current() && folder.unchanged(rows) && current())
        for ((index, row) in rows.withIndex()) {
            val source = sources[index]
            check(current() && folder.unchanged(listOf(row)) && current())
            starting(source.memberPath)
            val copy = WebDavRetrieval.copy(context, source, destination, requireNotNull(row.receipt), current = current)
                ?: return
            completed(source.memberPath, copy)
        }
    }

    fun copy(rows: List<DeliveryFolderCheck.Plan>, selected: Set<String>, current: () -> Boolean,
             starting: (String) -> Unit, completed: (String, LocalWebDavDelivery.Outcome) -> Unit) {
        require(selected.isNotEmpty() && rows.map { it.member } == members)
        val indices = rows.indices.filter { members[it].scope in selected }
        require(indices.size == selected.size && indices.all { rows[it].missing })
        check(current() && folder.unchanged(rows) && current())
        check(drafts.edit().putStringSet(key, selected.toSet()).commit())
        for (index in indices) {
            val source = sources[index]
            check(current() && folder.unchanged(listOf(rows[index])) && current())
            starting(source.memberPath)
            val result = LocalWebDavDelivery.send(context, source, destination.owner, destination,
                includeName = false, current = current, missingOnly = true)
            completed(source.scope, result)
            if (result !is LocalWebDavDelivery.Outcome.Verified) return
        }
        // Verified receipts exclude all of these members even if clearing the draft fails.
        drafts.edit().remove(key).commit()
    }
}

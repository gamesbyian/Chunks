package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.storage.sha256
import java.util.UUID
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** Separate namespace and one foreground writer. Only an acknowledged EXCL open permits resume. */
internal object LocalSftpDelivery {
    private val created = Regex("\"sftp-exclusive-create-([1-9][0-9]{0,9})\"")

    internal fun owner(row: LocalWebDavReceiptJournal.Pending) =
        created.matchEntire(row.etag.orEmpty())?.groupValues?.get(1)?.toIntOrNull()

    internal fun resumable(prior: LocalWebDavReceiptJournal.Pending, size: Long) =
        owner(prior) != null && prior.name == "copy-${prior.id}.bin" && prior.size == size

    class Review(
        val source: LocalWebDavDelivery.Source,
        val destination: SftpDelivery,
        val prior: LocalWebDavReceiptJournal.Pending?,
        val id: String,
        val attempts: List<String>?
    ) {
        val name = "copy-$id.bin"
        val blocked = attempts == null || (prior != null && !resumable(prior, source.size))
    }

    private fun journal(context: Context) =
        LocalWebDavReceiptJournal(context.noBackupFilesDir.toPath().resolve("sftp-delivery-receipts"))

    private fun scope(destination: SftpDelivery) = sha256(destination.identity().toByteArray())

    // Each attempt has a private write-ahead record. Only the random suffix travels to the server.
    private fun attemptScope(prior: LocalWebDavReceiptJournal.Pending, index: Int) =
        sha256("sftp-resume-v1:${prior.source}:${prior.id}:$index".toByteArray())

    internal fun attempts(context: Context, prior: LocalWebDavReceiptJournal.Pending): List<String>? {
        val receipts = journal(context)
        val result = mutableListOf<String>()
        repeat(SftpDelivery.MAX_ATTEMPTS) { index ->
            val row = receipts.findPending(attemptScope(prior, index), prior.place) ?: return result
            if (row.etag != prior.etag || row.name != "resume-${row.id}.part" || row.digest != prior.digest ||
                row.size != prior.size || row.id in result) return null
            result += row.id
        }
        return result
    }

    fun review(context: Context, source: LocalWebDavDelivery.Source, destination: SftpDelivery): Review {
        val prior = journal(context).findPending(source.scope, scope(destination))
        return Review(source, destination, prior, prior?.id ?: UUID.randomUUID().toString().replace("-", ""),
            if (prior == null) emptyList() else attempts(context, prior))
    }

    fun history(context: Context, review: Review) =
        journal(context).verified(review.source.scope, scope(review.destination))
            .filter { resumable(it, review.source.size) }

    data class Member(val review: Review, val verified: LocalWebDavReceiptJournal.Pending?) {
        val name get() = verified?.name ?: review.name
    }

    /** A folder grant covers exactly the displayed complete selection. Ambiguous or
     * unfinished members require individual reconciliation before another batch. */
    @Synchronized fun folder(context: Context, reviews: List<Review>): List<Member>? {
        if (reviews.size !in 2..32) return null
        val first = reviews.first()
        val source = first.source
        if (!first.destination.relayDestination() || reviews.map { it.source.file } != source.inventory ||
            reviews.distinctBy { it.source.scope }.size != reviews.size) return null
        val place = scope(first.destination)
        val receipts = journal(context)
        return reviews.map { item ->
            val file = item.source
            if (item.destination !== first.destination || file.engine !== source.engine ||
                file.transfer != source.transfer || file.root != source.root || file.inventory != source.inventory ||
                item.blocked || item.prior != null) return null
            val (pending, rows) = receipts.review(file.scope, place)
            if (pending != null || rows.size > 1 || rows.any { !resumable(it, file.size) }) return null
            Member(item, rows.singleOrNull())
        }.takeIf { rows -> rows.distinctBy { it.name }.size == reviews.size }
    }

    /** Source and destination are separately reviewed snapshots of this exact inventory. */
    @Synchronized fun siblingSync(context: Context, rows: List<Member>, targets: List<Member>,
                                  password: String, soleWriter: Boolean, completed: (Int) -> Unit,
                                  current: () -> Boolean): Int {
        if (!soleWriter || !current() || rows.size != targets.size ||
            folder(context, rows.map { it.review }) != rows ||
            folder(context, targets.map { it.review }) != targets) return 0
        val uid = rows.first().verified?.let(::owner) ?: return 0
        for ((row, target) in rows.zip(targets)) {
            val receipt = row.verified ?: return 0
            if (target.review.source !== row.review.source || owner(receipt) != uid ||
                !target.review.destination.siblingOf(row.review.destination)) return 0
            val saved = target.verified
            if (saved != null && (saved.digest != receipt.digest || owner(saved) != uid)) return 0
        }
        var count = 0
        for ((row, target) in rows.zip(targets)) {
            if (!current() || !LocalWebDavDelivery.matches(row.review.source)) break
            val saved = target.verified
            val verified = if (saved == null) deliver(context, target.review, password, soleWriter,
                FromSftp(row.review, requireNotNull(row.verified), current), allowed = current)
            else recheck(context, target.review, saved, password, current)
            if (!verified || !current()) break
            completed(++count)
        }
        return count
    }

    @Synchronized fun davSync(context: Context, rows: List<FromDav>, targets: List<Member>,
                              password: String, soleWriter: Boolean, completed: (Int) -> Unit,
                              current: () -> Boolean): Int {
        if (!soleWriter || rows.size !in 2..32 || rows.size != targets.size || !current() ||
            folder(context, targets.map { it.review }) != targets) return 0
        val journal = LocalWebDavReceiptJournal(context)
        val from = rows.first().place
        fun authorized() = current() && rows.all { it.active() } && current()
        for ((row, target) in rows.zip(targets)) {
            if (row.place !== from || target.review.source !== row.source || row.receipt.size != row.source.size ||
                !journal.isVerifiedWithoutPending(row.receipt, row.source.scope, from.place.scope) ||
                (target.verified != null && target.verified.digest != row.receipt.digest)) return 0
        }
        var count = 0
        for ((row, target) in rows.zip(targets)) {
            if (!authorized() || !LocalWebDavDelivery.matches(row.source) ||
                !journal.isVerifiedWithoutPending(row.receipt, row.source.scope, from.place.scope)) break
            val saved = target.verified
            val verified = if (saved == null) deliver(context, target.review, password, soleWriter,
                row, allowed = ::authorized)
            else recheck(context, target.review, saved, password, ::authorized)
            if (!verified || !authorized()) break
            completed(++count)
        }
        return count
    }

    @Synchronized fun sync(context: Context, rows: List<Member>, password: String, soleWriter: Boolean,
                           completed: (Int) -> Unit,
                           selected: Set<String> = rows.map { it.review.source.scope }.toSet(),
                           current: () -> Boolean): Int {
        val chosen = rows.filter { it.review.source.scope in selected }
        if (chosen.isEmpty() || chosen.size != selected.size) return 0
        if (!soleWriter || !current() || folder(context, rows.map { it.review }) != rows) return 0
        var count = 0
        for ((review, saved) in chosen) {
            if (!current() || !LocalWebDavDelivery.matches(review.source)) break
            val verified = if (saved != null) recheck(context, review, saved, password, current)
                else send(context, review, password, soleWriter, current)
            if (!verified || !current()) break
            completed(++count)
        }
        return count
    }

    @Synchronized
    fun recheck(context: Context, review: Review, record: LocalWebDavReceiptJournal.Pending,
                password: String, current: () -> Boolean): Boolean {
        val source = review.source
        if (!current() || record !in history(context, review)) return false
        if (LocalWebDavDelivery.localDigest(source, current) != record.digest || !current()) return false
        return review.destination.forOwner(checkNotNull(owner(record))).readBack(password, record.id, record.size,
            record.digest, LocalWebDavDelivery.whileUnchanged(source, current)) && current() && record in history(context, review) && current()
    }

    /** Observation only. Even a complete match leaves the pending receipt for a fresh delivery check. */
    @Synchronized
    fun progress(context: Context, review: Review, password: String, current: () -> Boolean): SftpDelivery.Progress? {
        val prior = review.prior ?: return null
        val stages = review.attempts ?: return null
        val source = review.source
        fun sameReview() = current() && journal(context).findPending(source.scope, scope(review.destination)) == prior &&
            attempts(context, prior) == stages && current()
        if (review.blocked || !sameReview()) return null
        return LocalWebDavDelivery.withContent(source, current) { content, digest ->
            if (digest != prior.digest || !sameReview()) null
            else review.destination.forOwner(checkNotNull(owner(prior))).progress(password, prior.id, content,
                stages.toTypedArray(), LocalWebDavDelivery.whileUnchanged(source, current))
        }?.takeIf { sameReview() }
    }

    /** Confirm only the reviewed final name. A missing or changed file never falls back to resume. */
    @Synchronized
    fun confirmFinal(context: Context, review: Review, password: String, current: () -> Boolean): Boolean {
        val prior = review.prior ?: return false
        val stages = review.attempts ?: return false
        if (review.blocked || prior.id != review.id) return false
        val source = review.source
        val receipts = journal(context)
        val place = scope(review.destination)
        fun unchanged() = current() && receipts.findPending(source.scope, place) == prior &&
            attempts(context, prior) == stages && current()
        if (!unchanged()) return false
        if (LocalWebDavDelivery.localDigest(source, current) != prior.digest || !unchanged()) return false
        val verified = review.destination.forOwner(checkNotNull(owner(prior))).readBack(password, prior.id, prior.size,
            prior.digest, LocalWebDavDelivery.whileUnchanged(source, current))
        return verified && unchanged() && LocalWebDavDelivery.matches(source) && current() && receipts.confirm(prior).also {
            if (it) LocalWebDavDelivery.recordDelivered(receipts, source, place)
        }
    }

    sealed class Origin(val source: LocalWebDavDelivery.Source, val receipt: LocalWebDavReceiptJournal.Pending,
                        val active: () -> Boolean)
    class FromSftp(val review: Review, receipt: LocalWebDavReceiptJournal.Pending, active: () -> Boolean) :
        Origin(review.source, receipt, active)
    class FromDav(source: LocalWebDavDelivery.Source,
                  val place: io.github.gamesbyian.chunks.storage.WebDavDelivery.ReviewedPlace,
                  receipt: LocalWebDavReceiptJournal.Pending, active: () -> Boolean) : Origin(source, receipt, active)

    fun send(context: Context, review: Review, password: String, soleWriter: Boolean,
             current: () -> Boolean) = deliver(context, review, password, soleWriter, null, allowed = current)

    @Synchronized
    fun deliver(context: Context, review: Review, password: String, soleWriter: Boolean,
             from: Origin?, report: (SftpDelivery.Phase, Long) -> Unit = { _, _ -> }, allowed: () -> Boolean): Boolean =
        deliverOnce(context, review, password, soleWriter, from, report, allowed).also {
            if (it) LocalWebDavDelivery.recordDelivered(journal(context), review.source, scope(review.destination))
        }

    private fun deliverOnce(context: Context, review: Review, password: String, soleWriter: Boolean,
             from: Origin?, report: (SftpDelivery.Phase, Long) -> Unit, allowed: () -> Boolean): Boolean {
        fun current() = allowed() && (from == null || from.active())
        if (!soleWriter) return false
        val source = review.source
        val destination = review.destination
        val place = scope(destination)
        val receipts = journal(context)
        val prior = review.prior
        if (review.blocked || !current() ||
            !receipts.matchesDeliveryReview(source.scope, place, prior, missingOnly = from != null)) return false
        val stages = review.attempts ?: return false
        if (prior != null && attempts(context, prior) != stages) return false
        fun transfer(bytes: SftpDelivery.Content, digest: String) =
            transferOnce(context, review, password, from, bytes, digest, stages, report, ::current)
        return (if (from is FromSftp) {
            val uid = owner(from.receipt) ?: return false
            if (source !== from.source || !destination.siblingOf(from.review.destination) ||
                (prior != null && owner(prior) != uid)) return false
            SftpRetrieval.withSibling(context, from, password, place, ::current) { transfer(it, from.receipt.digest) }
        } else if (from is FromDav) {
            val record = from.receipt
            val sourceReceipts = LocalWebDavReceiptJournal(context)
            fun sourceConfirmed() = sourceReceipts.hasVerifiedReceipt(source.scope, from.place.place.scope, record)
            if (!destination.relayDestination() || source !== from.source || record.size != source.size ||
                !sourceConfirmed() || !current()) return false
            WebDavRetrieval.withRelay(context, source, from.place, record, place, LocalWebDavDelivery.whileUnchanged(source, ::current)) {
                if (!current() || !sourceConfirmed()) null
                else transfer(it, record.digest)
            }
        } else LocalWebDavDelivery.withContent(source, ::current, ::transfer)) ?: false
    }

    /** [bytes] have been verified against [digest]. */
    private fun transferOnce(context: Context, review: Review, password: String, from: Origin?, bytes: SftpDelivery.Content,
                             digest: String, stages: List<String>, report: (SftpDelivery.Phase, Long) -> Unit,
                             current: () -> Boolean): Boolean {
        val source = review.source
        val destination = review.destination
        val place = scope(destination)
        val receipts = journal(context)
        val prior = review.prior
        if (!current()) return false
        if (prior != null && (prior.name != review.name || prior.size != source.size ||
                prior.digest != digest || owner(prior) == null)) return false

        var handle: ExclusiveFsyncJournal? = null
        val receipt = object : SftpDelivery.Receipt {
            override fun progress(phase: SftpDelivery.Phase, count: Long) = report(phase, count)
            override fun beforeCreate() {
                check(prior == null && current())
                val intent = LocalWebDavReceiptJournal.Intent(source.scope, place, review.name, source.size, digest)
                val reserved = checkNotNull(receipts.tryBegin(review.id, intent, missingOnly = from != null))
                handle = reserved
                // Still inside beforeCreate. No remote OPEN has been dispatched.
                if (!current()) {
                    reserved.append(LocalWebDavReceiptJournal.NOT_SENT)
                    throw java.io.IOException(tr("local_sftp_delivery.sftp_authorization_ended_before_create",
                        "SFTP authorization ended before create"))
                }
            }

            override fun previousAttempts() = stages.toTypedArray()

            override fun beforeResume(attempt: String) {
                check(prior != null && current() && stages.size < SftpDelivery.MAX_ATTEMPTS)
                check(receipts.matchesDeliveryReview(source.scope, place, prior, missingOnly = from != null) &&
                    attempts(context, prior) == stages)
                val intent = LocalWebDavReceiptJournal.Intent(attemptScope(prior, stages.size), place,
                    "resume-$attempt.part", source.size, digest)
                val reserved = checkNotNull(receipts.tryBegin(attempt, intent))
                handle = reserved
                if (!current()) {
                    reserved.append(LocalWebDavReceiptJournal.NOT_SENT)
                    throw java.io.IOException(tr("local_sftp_delivery.sftp_authorization_ended_before_resume",
                        "SFTP authorization ended before resume"))
                }
            }

            override fun resumeCreated(uid: Int) = created(uid)

            override fun created(uid: Int) {
                checkNotNull(handle).append(JSONObject().put("etag", "\"sftp-exclusive-create-$uid\"").toString())
            }
        }
        try {
            val endpoint = when {
                prior != null -> destination.forOwner(checkNotNull(owner(prior)))
                from is FromSftp -> destination.forOwner(checkNotNull(owner(from.receipt)))
                else -> destination
            }
            val verified = endpoint.deliver(password, review.id, bytes, prior != null,
                LocalWebDavDelivery.whileUnchanged(source, current), receipt)
            if (!verified || !current()) return false
            if (prior != null) return receipts.confirm(prior)
            checkNotNull(handle).append(LocalWebDavReceiptJournal.CONFIRMED)
            return true
        } finally {
            handle?.close()
        }
    }
}

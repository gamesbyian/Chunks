package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.PublicationAlreadyRecorded
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/** Publish one exact previously verified member through the owned Downloads journal. */
internal object LocalSevenZipDownloadsPublication {
    sealed interface Outcome {
        data class Published(val receipt: OwnedMediaStoreDocumentPublication.Receipt) : Outcome
        data class PreviouslyPublished(val operationId: String) : Outcome
        data class NeedsAttention(val operationId: String, val pendingBytesVerified: Boolean) : Outcome
        data object Refused : Outcome
    }

    fun publish(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, approved: LocalArchiveOutputManifest.Member,
        password: CharArray, authorized: () -> Boolean
    ): Outcome {
        // Saved under its base name; the owned publisher disallows commas.
        val name = requestedName(approved.path)
        val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(name) ?: return Outcome.Refused
        if (approved.size !in 1..LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES ||
            candidate !in reviewed.groups || !candidate.canExtract) return Outcome.Refused
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        fun current(): Boolean = !cancelled() && LocalSevenZipInventory.matches(engine, reviewed, candidate)

        if (!current()) return Outcome.Refused
        // Room for the private checked output plus the Downloads copy, beyond the storage reserve.
        val budget = LocalRarDownloadsExtraction.outputBudget(context.cacheDir) ?: return Outcome.Refused
        val staged = LocalArchiveInventory.captureFilesInputStage(engine, reviewed.hash, reviewed.token,
            reviewed.place, reviewed.full, candidate.files, context.cacheDir, ::cancelled, ::current) ?: return Outcome.Refused
        return staged.use { input ->
            if (!current() || input.sha256.size != candidate.files.size) return@use Outcome.Refused
            val key = operationId(context, reviewed, candidate, approved, input.sha256)
            val path = OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$key.log")
            // Without a decode there is no worker manifest to prove the archive's whole file list.
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@use check(context, key)
            if (approved.size > budget) return@use Outcome.Refused
            var outcome: Outcome = Outcome.Refused
            var whole: String? = null
            input.withReadOnlyVolumes { volumes ->
                LocalArchiveOutputStage.withVerifiedOutput(
                    context.cacheDir, approved.size, ::cancelled,
                    decodeAndRetire = { output, budget ->
                        LocalSevenZipAndroidWorker.decodeAndRetire(
                            context, volumes, password, ::cancelled, output, budget, approved.path,
                            wholeManifest = { whole = it }
                        )
                    }
                ) { manifest, verified ->
                    if (manifest.members.singleOrNull() != approved || !current() || !input.intact()) return@withVerifiedOutput null
                    outcome = try {
                        Outcome.Published(OwnedMediaStoreDocumentPublication.publishVerified(
                            context, name, mime, verified, approved.size, approved.sha256,
                            exactOperationId = key, cancelled = ::cancelled,
                            maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES
                        ))
                    } catch (_: PublicationAlreadyRecorded) {
                        check(context, key)
                    } catch (_: Exception) {
                        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) check(context, key) else Outcome.Refused
                    }
                    true
                }
            }
            outcome.also { result ->
                val members = whole?.let { LocalArchiveOutputManifest.parse(it, LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES) }?.members
                // Only the isolated worker's own manifest of these exact volumes says which files make the whole archive.
                if ((result is Outcome.Published || result is Outcome.PreviouslyPublished) && members != null)
                    recordWhole(context, reviewed, candidate, approved, members, input.sha256)
            }
        }
    }

    /**
     * Once every file of the reviewed archive is verified in Downloads, record that whole set so
     * "Delete archive after extraction" (O054) can later prove it from the volumes' own hashes.
     */
    private fun recordWhole(
        context: Context, reviewed: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group,
        approved: LocalArchiveOutputManifest.Member?, members: List<LocalArchiveOutputManifest.Member>, hashes: List<String>
    ): Boolean {
        if (approved != null && approved !in members || members.size > LocalArchiveOutputManifest.MAX_MEMBERS) return false
        val keys = members.map { operationId(context, reviewed, candidate, it, hashes) }
        return keys.all { OwnedMediaStorePublicationJournal.assess(context, it).verdict ==
                OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED } &&
            LocalRarGroupOutputs.record(context, groupId(context, reviewed, candidate, hashes), keys)
    }

    /**
     * When every file was already saved (so no save decoded the archive), one private verify of
     * the same staged volumes supplies the worker's whole manifest for the group record.
     */
    fun completeGroup(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, password: CharArray, authorized: () -> Boolean
    ): Boolean {
        if (candidate !in reviewed.groups || !candidate.canExtract) return false
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        fun current(): Boolean = !cancelled() && LocalSevenZipInventory.matches(engine, reviewed, candidate)
        if (!current()) return false
        val staged = LocalArchiveInventory.captureFilesInputStage(engine, reviewed.hash, reviewed.token,
            reviewed.place, reviewed.full, candidate.files, context.cacheDir, ::cancelled, ::current) ?: return false
        return staged.use { input ->
            if (input.sha256.size != candidate.files.size) return@use false
            if (LocalRarGroupOutputs.read(context, groupId(context, reviewed, candidate, input.sha256)) != null) return@use true
            val members = input.withReadOnlyVolumes { volumes ->
                LocalSevenZipAndroidWorker.verify(context, volumes, password, ::cancelled)
            } ?: return@use false
            current() && input.intact() && recordWhole(context, reviewed, candidate, null, members, input.sha256)
        }
    }

    /** The whole reviewed group, bound to each volume's index, path and SHA-256. */
    fun groupId(
        context: Context, review: LocalSevenZipInventory.Review, group: SevenZipVolumeReview.Group, hashes: List<String>
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun record(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        listOf("local-sevenzip-group-v1", context.packageName, review.full?.encode() ?: review.hash, review.place,
            group.path).forEach(::record)
        group.files.zip(hashes).forEach { (file, hash) ->
            record(file.index.toString())
            record(file.path)
            record(hash)
        }
        return digest.digest().take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    /**
     * Approved automatic extraction: verifies the unencrypted set, then saves each top-level file
     * that keeps its exact name, one receipt each. Null means nothing here can be extracted
     * automatically (no such file, or the set does not verify without a password).
     */
    fun extractAutomatically(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, authorized: () -> Boolean
    ): Outcome? {
        val members = LocalSevenZipInventory.verifyContents(context, engine, reviewed, candidate, CharArray(0), authorized)
            ?: return if (authorized()) null else Outcome.Refused
        val chosen = members.filter { requestedName(it.path) == it.path && OwnedMediaStoreDocumentPublication.zipMemberMime(it.path) != null }
        if (chosen.isEmpty()) return null
        var last: Outcome = Outcome.Refused
        for (member in chosen) {
            if (!authorized()) return Outcome.Refused
            last = publish(context, engine, reviewed, candidate, member, CharArray(0), authorized)
            if (last !is Outcome.Published && last !is Outcome.PreviouslyPublished) return last
        }
        return last
    }

    fun requestedName(path: String) = path.substringAfterLast('/').replace(',', '_')

    fun check(context: Context, id: String): Outcome =
        when (OwnedMediaStorePublicationJournal.assess(context, id).verdict) {
            OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED -> Outcome.PreviouslyPublished(id)
            OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PENDING -> Outcome.NeedsAttention(id, true)
            OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION -> Outcome.NeedsAttention(id, false)
        }

    private fun operationId(
        context: Context, review: LocalSevenZipInventory.Review, group: SevenZipVolumeReview.Group,
        member: LocalArchiveOutputManifest.Member, hashes: List<String>
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun record(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        listOf("local-sevenzip-downloads-v1", context.packageName, review.full?.encode() ?: review.hash, review.place, group.path,
            member.path, member.size.toString(), member.sha256).forEach(::record)
        group.files.zip(hashes).forEach { (file, hash) ->
            record(file.index.toString())
            record(file.path)
            record(hash)
        }
        return digest.digest().take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}

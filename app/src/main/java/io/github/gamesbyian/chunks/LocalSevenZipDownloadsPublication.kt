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
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@use check(context, key)
            if (approved.size > budget) return@use Outcome.Refused
            var outcome: Outcome = Outcome.Refused
            input.withReadOnlyVolumes { volumes ->
                LocalArchiveOutputStage.withVerifiedOutput(
                    context.cacheDir, approved.size, ::cancelled,
                    decodeAndRetire = { output, budget ->
                        LocalSevenZipAndroidWorker.decodeAndRetire(
                            context, volumes, password, ::cancelled, output, budget, approved.path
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
            outcome
        }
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

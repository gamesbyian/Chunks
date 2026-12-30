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
    ): Outcome = publishOne(context, engine, reviewed, candidate, approved, password, authorized).also {
        recordSavedFiles(engine, reviewed.hash, io.github.gamesbyian.chunks.model.TransferActionKind.EXTRACT, if (it is Outcome.Published) 1 else 0, all = true)
    }

    private fun AllOutcome?.recorded(engine: LocalTorrentEngine, hash: String): AllOutcome? = also {
        if (it != null) recordSavedFiles(engine, hash, io.github.gamesbyian.chunks.model.TransferActionKind.EXTRACT, it.saved, all = it.failed == null)
    }

    private fun publishOne(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, approved: LocalArchiveOutputManifest.Member,
        password: CharArray, authorized: () -> Boolean
    ): Outcome {
        // Saved under its base name; the owned publisher disallows commas.
        val name = requestedName(approved.path)
        val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(name) ?: return Outcome.Refused
        if (approved.size !in 0..LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES ||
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
                    context.cacheDir, maxOf(1L, approved.size), ::cancelled,
                    decodeAndRetire = { output, budget ->
                        LocalSevenZipAndroidWorker.decodeAndRetire(
                            context, volumes, password, ::cancelled, output, budget, approved,
                            wholeManifest = { whole = it }
                        )
                    }
                ) { manifest, verified ->
                    if (manifest.members.singleOrNull() != approved || !current() || !input.intact()) return@withVerifiedOutput null
                    if (!LocalArchiveSpace.fits(approved.size)) return@withVerifiedOutput null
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

    /** [failed] names the first file whose save could not be confirmed; later files were not attempted. */
    data class AllOutcome(val saved: Int, val previously: Int, val failed: Outcome? = null,
                          val failedPath: String? = null, val decodeRefused: Boolean = false,
                          /** Nothing was saved: this archive holds others that automatic extraction should open too. */
                          val holdsArchives: Boolean = false)

    /**
     * One decode for several files: the isolated worker writes every member in archive order, the
     * stage verifies them all against its manifest, and the chosen ones are saved in turn, each
     * under the same receipt a single save uses. [reviewed] (manual Save all) must all still be
     * in the manifest unchanged; without it, [choose] picks from the worker's manifest. Null
     * when nothing was chosen.
     */
    fun publishAll(
        context: Context, engine: LocalTorrentEngine, review: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, password: CharArray, authorized: () -> Boolean,
        reviewed: List<LocalArchiveOutputManifest.Member>? = null,
        choose: (LocalArchiveOutputManifest.Member) -> Boolean = { reviewed != null && it in reviewed }
    ): AllOutcome? = publishChosen(context, engine, review, candidate, password, authorized, reviewed, choose)
        .recorded(engine, review.hash)

    private fun publishChosen(
        context: Context, engine: LocalTorrentEngine, review: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, password: CharArray, authorized: () -> Boolean,
        reviewed: List<LocalArchiveOutputManifest.Member>?, choose: (LocalArchiveOutputManifest.Member) -> Boolean,
        defer: (List<LocalArchiveOutputManifest.Member>) -> Boolean = { false }
    ): AllOutcome? {
        val refused = AllOutcome(0, 0, Outcome.Refused)
        if (reviewed != null && (reviewed.isEmpty() || reviewed.toSet().size != reviewed.size ||
                reviewed.any { OwnedMediaStoreDocumentPublication.zipMemberMime(requestedName(it.path)) == null }))
            return refused
        if (candidate !in review.groups || !candidate.canExtract) return refused
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        fun current(): Boolean = !cancelled() && LocalSevenZipInventory.matches(engine, review, candidate)
        if (!current()) return refused
        val budget = LocalRarDownloadsExtraction.outputBudget(context.cacheDir) ?: return refused
        val staged = LocalArchiveInventory.captureFilesInputStage(engine, review.hash, review.token,
            review.place, review.full, candidate.files, context.cacheDir, ::cancelled, ::current) ?: return refused
        return staged.use { input ->
            if (!current() || input.sha256.size != candidate.files.size) return@use refused
            val directory = OwnedMediaStorePublicationJournal.journalRoot(context)
            val keys = mutableMapOf<LocalArchiveOutputManifest.Member, String>()
            fun key(member: LocalArchiveOutputManifest.Member) = keys.getOrPut(member) {
                operationId(context, review, candidate, member, input.sha256)
            }
            fun journaled(member: LocalArchiveOutputManifest.Member) =
                Files.exists(directory.resolve("${key(member)}.log"), LinkOption.NOFOLLOW_LINKS)
            // Receipts are never replayed. When every reviewed file already has one, nothing is decoded.
            if (reviewed != null && reviewed.all(::journaled)) {
                var previously = 0
                for (member in reviewed) when (val prior = check(context, key(member))) {
                    is Outcome.PreviouslyPublished -> previously++
                    else -> return@use AllOutcome(0, previously, prior, member.path)
                }
                return@use AllOutcome(0, previously)
            }
            // An automatic save that also opened the archives inside, and completed, is not decoded again.
            if (reviewed == null) ArchiveGroupPublicationReceipts.read(context, ArchiveGroupPublicationReceipts.automaticSubsetId(
                groupId(context, review, candidate, input.sha256)))?.let { return@use AllOutcome(0, it.size) }
            var result: AllOutcome? = refused
            var decodeRan = false
            input.withReadOnlyVolumes { volumes ->
                LocalArchiveOutputStage.withVerifiedOutput(context.cacheDir, budget, ::cancelled,
                    decodeAndRetire = { output, limit ->
                        decodeRan = true
                        LocalSevenZipAndroidWorker.decodeAllAndRetire(context, volumes, password, ::cancelled, output, limit)
                    }) { manifest, bytes ->
                    if (!current() || !input.intact() ||
                        reviewed != null && reviewed.any { it !in manifest.members }) return@withVerifiedOutput null
                    if (reviewed == null && defer(manifest.members)) {
                        result = AllOutcome(0, 0, holdsArchives = true)
                        return@withVerifiedOutput true
                    }
                    val chosen = manifest.members.filter {
                        choose(it) && OwnedMediaStoreDocumentPublication.zipMemberMime(requestedName(it.path)) != null
                    }
                    if (chosen.isEmpty()) { result = null; return@withVerifiedOutput true }
                    result = try {
                        saveInOrder(context, manifest.members, chosen, bytes, ::key, ::cancelled)
                    } catch (_: Exception) {
                        // A receipt read failed mid-way: report what reads back now, then stop.
                        val counted = chosen.count { runCatching { check(context, key(it)) }.getOrNull() is Outcome.PreviouslyPublished }
                        AllOutcome(counted, 0, Outcome.Refused)
                    }
                    recordWhole(context, review, candidate, null, manifest.members, input.sha256, ::key)
                    true
                }
            }
            // These exact volumes were decoded and refused (a password, an unsupported member or corruption).
            if (result == refused && decodeRan && authorized()) refused.copy(decodeRefused = true)
            else result
        }
    }

    private fun saveInOrder(
        context: Context, members: List<LocalArchiveOutputManifest.Member>, chosen: List<LocalArchiveOutputManifest.Member>,
        bytes: java.io.InputStream, key: (LocalArchiveOutputManifest.Member) -> String, cancelled: () -> Boolean
    ): AllOutcome {
        var saved = 0
        var previously = 0
        val selected = chosen.toHashSet()
        val stream = LocalArchiveMemberStream(bytes)
        val directory = OwnedMediaStorePublicationJournal.journalRoot(context)
        for (member in members) {
            if (member !in selected) {
                if (!stream.discard(member.size, cancelled))
                    return AllOutcome(saved, previously, Outcome.Refused, member.path)
                continue
            }
            val id = key(member)
            val journal = directory.resolve("$id.log")
            if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) {
                if (!stream.discard(member.size, cancelled))
                    return AllOutcome(saved, previously, Outcome.Refused, member.path)
                when (val prior = check(context, id)) {
                    is Outcome.PreviouslyPublished -> previously++
                    else -> return AllOutcome(saved, previously, prior, member.path)
                }
                continue
            }
            if (cancelled() || !LocalArchiveSpace.fits(member.size))
                return AllOutcome(saved, previously, Outcome.Refused, member.path)
            val name = requestedName(member.path)
            val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(name)
                ?: return AllOutcome(saved, previously, Outcome.Refused, member.path)
            try {
                OwnedMediaStoreDocumentPublication.publishVerified(context, name, mime,
                    stream.member(member.size), member.size, member.sha256,
                    exactOperationId = id, cancelled = cancelled, maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
            } catch (_: Exception) {
                // The stream position and the row are both uncertain: stop, keeping earlier files.
                val outcome = if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) check(context, id) else Outcome.Refused
                if (outcome is Outcome.PreviouslyPublished) return AllOutcome(saved + 1, previously, Outcome.Refused)
                return AllOutcome(saved, previously, outcome, member.path)
            }
            saved++
        }
        return AllOutcome(saved, previously)
    }

    /**
     * Once every file of the reviewed archive is verified in Downloads, record that whole set so
     * "Delete archive after extraction" (O054) can later prove it from the volumes' own hashes.
     */
    private fun recordWhole(
        context: Context, reviewed: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group,
        approved: LocalArchiveOutputManifest.Member?, members: List<LocalArchiveOutputManifest.Member>, hashes: List<String>,
        key: (LocalArchiveOutputManifest.Member) -> String = { operationId(context, reviewed, candidate, it, hashes) }
    ): Boolean {
        if (approved != null && approved !in members || members.size > LocalArchiveOutputManifest.MAX_MEMBERS) return false
        val keys = members.map(key)
        return keys.all { OwnedMediaStorePublicationJournal.assess(context, it).verdict ==
                OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED } &&
            ArchiveGroupPublicationReceipts.record(context, groupId(context, reviewed, candidate, hashes), keys)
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
            if (ArchiveGroupPublicationReceipts.read(context, groupId(context, reviewed, candidate, input.sha256)) != null) return@use true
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
     * Approved automatic extraction: one decode of the unencrypted set saves each top-level file
     * that keeps its exact name, one receipt each. Null means no such file; [AllOutcome.decodeRefused]
     * that the set does not decode without a password.
     */
    fun extractAutomatically(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, defer: (List<LocalArchiveOutputManifest.Member>) -> Boolean = { false },
        authorized: () -> Boolean
    ): AllOutcome? = saveExactNames(context, engine, reviewed, candidate, defer, authorized).recorded(engine, reviewed.hash)

    private fun saveExactNames(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, defer: (List<LocalArchiveOutputManifest.Member>) -> Boolean, authorized: () -> Boolean
    ): AllOutcome? {
        fun exact(member: LocalArchiveOutputManifest.Member) = requestedName(member.path) == member.path
        val once = publishChosen(context, engine, reviewed, candidate, CharArray(0), authorized, null, ::exact, defer)
        if (once?.decodeRefused != true) return once
        // The whole set did not decode within the space budget (or at all): verify without output,
        // then save each chosen file on its own, as a single save would.
        val members = LocalSevenZipInventory.verifyContents(context, engine, reviewed, candidate, CharArray(0), authorized)
            ?: return if (authorized()) null else AllOutcome(0, 0, Outcome.Refused)
        val chosen = members.filter { exact(it) && OwnedMediaStoreDocumentPublication.zipMemberMime(it.path) != null }
        if (chosen.isEmpty()) return null
        var saved = 0
        var previously = 0
        for (member in chosen) {
            if (!authorized()) return AllOutcome(saved, previously, Outcome.Refused, member.path)
            when (val outcome = publishOne(context, engine, reviewed, candidate, member, CharArray(0), authorized)) {
                is Outcome.Published -> saved++
                is Outcome.PreviouslyPublished -> previously++
                else -> return AllOutcome(saved, previously, outcome, member.path)
            }
        }
        return AllOutcome(saved, previously)
    }

    fun requestedName(path: String) = path.substringAfterLast('/').replace(',', '_')

    fun check(context: Context, id: String): Outcome =
        when (OwnedMediaStorePublicationJournal.assess(context, id).verdict) {
            OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED -> Outcome.PreviouslyPublished(id)
            OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PENDING -> Outcome.NeedsAttention(id, true)
            OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION -> Outcome.NeedsAttention(id, false)
        }

    internal fun operationId(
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

package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One private write-ahead receipt per independently dispatched folder operation.
 * Receipt paths are display data only. They never grant access, trigger a retry,
 * or restore the in-memory authority to remove originals.
 */
internal class LocalFolderHistory(root: () -> File) {
    constructor(directory: File) : this({ directory })
    private val privateRoot by lazy(root)

    enum class Action(private val labelMessage: Message) {
        CANDIDATE(message("engine.local_folder_history.independent_cross_seed_copy", "Independent cross-seed copy")), COPY(message("engine.local_folder_history.copy_files", "Copy files")), SWITCH(message("engine.local_folder_history.switch_to_copy",
            "Switch to copy")), FIND(message("engine.local_folder_history.use_found_folder",
            "Use found folder")), REMOVE(message("engine.local_folder_history.remove_originals",
            "Remove originals"));
        val label: String get() = labelMessage.text
    }

    private fun directory(owner: LocalFolderOwner) =
        File(privateRoot, "local-folder-" + digest(owner.identity.encode()))
    private val name = Regex("[0-9a-f]{32}\\.log")

    private fun encoded(path: String): String {
        require(File(path).isAbsolute && path.none { it.isISOControl() })
        return Base64.getUrlEncoder().withoutPadding().encodeToString(path.encodeToByteArray())
    }

    private fun decoded(field: String): String =
        Base64.getUrlDecoder().decode(field).decodeToString(throwOnInvalidSequence = true)
            .also { require(encoded(it) == field) }

    private fun digest(token: String) =
        MessageDigest.getInstance("SHA-256").digest(token.encodeToByteArray()).toHexString()

    private fun logs(directory: File): List<File> {
        require(Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS))
        return requireNotNull(directory.listFiles()).also { require(it.size <= LIMIT) }
            .filter { name.matches(it.name) }
    }

    private fun begin(owner: LocalFolderOwner, action: Action, from: File, to: File, candidate: TorrentIdentity?): ExclusiveFsyncJournal =
        synchronized(lock) {
            require(owner.token.isNotBlank())
            val directory = directory(owner)
            if (!directory.exists()) require(directory.mkdir())
            require(logs(directory).size < LIMIT)
            FileChannel.open(privateRoot.toPath(), StandardOpenOption.READ).use { it.force(true) }
            require((action == Action.CANDIDATE) == (candidate != null))
            val details = "${owner.identity.encode()} ${digest(owner.token)} $action ${encoded(from.path)} ${encoded(to.path)}"
            val header = if (candidate == null) "V1 $details" else "V2 $details ${candidate.encode()}"
            require(header.length <= 4096)
            val journal = ExclusiveFsyncJournal.create(directory.toPath(), UUID.randomUUID().toString().replace("-", ""))
            try {
                journal.append(header)
                journal
            } catch (error: Exception) {
                journal.close()
                throw error
            }
        }

    // Never turn failure to persist the result into a false pre-dispatch refusal.
    // An incomplete record is deliberately read back as unconfirmed.
    internal fun <T> record(owner: LocalFolderOwner, action: Action, from: File, to: File,
                            refused: T, describe: (T) -> String, dispatch: () -> T): T {
        return writeRecord(owner, action, from, to, null, refused, describe, dispatch)
    }

    enum class CandidateResult(private val messageMessage: Message) {
        REFUSED(message("engine.local_folder_history.no_copy_made", "No copy made.")),
        CLEANED(message("engine.local_folder_history.copy_stopped_and_cleaned_up", "Copy stopped and cleaned up.")),
        REMAINS(message("engine.local_folder_history.unverified_files_may_remain_check_the_destination",
            "Unverified files may remain. Check the destination before Add.")),
        VERIFIED(message("engine.local_folder_history.the_independent_copy_matched_the_candidate_pieces",
            "The independent copy matched the candidate pieces. No job was added."));
        val message: String get() = messageMessage.text
    }

    fun candidate(owner: LocalFolderOwner, to: File, target: TorrentIdentity, dispatch: () -> CandidateResult) =
        writeRecord(owner, Action.CANDIDATE, File(owner.place), to, target, CandidateResult.REFUSED,
            { it.name }, dispatch)

    private fun <T> writeRecord(owner: LocalFolderOwner, action: Action, from: File, to: File, candidate: TorrentIdentity?,
                                refused: T, describe: (T) -> String, dispatch: () -> T): T {
        val journal = try { begin(owner, action, from, to, candidate) } catch (_: Exception) { return refused }
        try {
            val result = dispatch()
            try { journal.append(describe(result)) } catch (_: Exception) { /* retain intent */ }
            return result
        } finally {
            try { journal.close() } catch (_: Exception) { /* no replay */ }
        }
    }

    fun copy(owner: LocalFolderOwner, to: File, dispatch: () -> Pair<LocalRelocationCopy?, LocalPayloadCopy.Result>) =
        record(owner, Action.COPY, File(owner.place), to, null to LocalPayloadCopy.Result.Refused(UNAVAILABLE),
            { (_, result) ->
                when (result) {
                    is LocalPayloadCopy.Result.Copied -> "COPIED ${result.originals.size} ${result.bytes}"
                    is LocalPayloadCopy.Result.Refused -> "REFUSED"
                    is LocalPayloadCopy.Result.Stopped -> if (result.cleaned) "CLEANED" else "REMAINS"
                }
            }, dispatch)

    fun switch(candidate: LocalMovedFolderFinder.Candidate, copied: Boolean,
               dispatch: () -> LocalMovedFolderRebind): LocalMovedFolderRebind {
        val review = candidate.rebindReview ?: return LocalMovedFolderRebind.Refused(UNAVAILABLE)
        val owner = LocalFolderOwner(review.identity, review.nativeReviewToken, review.original.path)
        return record(owner, if (copied) Action.SWITCH else Action.FIND, review.original, candidate.saveFolder,
            LocalMovedFolderRebind.Refused(UNAVAILABLE), { result ->
                when (result) {
                    is LocalMovedFolderRebind.Rebound -> if (result.persisted) "SAVED" else "VOLATILE"
                    is LocalMovedFolderRebind.Refused -> "REFUSED"
                    is LocalMovedFolderRebind.Uncertain -> "UNKNOWN"
                }
            }, dispatch)
    }

    fun remove(copy: LocalRelocationCopy, dispatch: () -> LocalOriginalRemoval): LocalOriginalRemoval {
        val review = copy.candidate.rebindReview ?: return LocalOriginalRemoval.Refused(UNAVAILABLE)
        val owner = LocalFolderOwner(review.identity, review.nativeReviewToken, copy.destination.path)
        return record(owner, Action.REMOVE, copy.original, copy.destination, LocalOriginalRemoval.Refused(UNAVAILABLE),
            { result ->
                when (result) {
                    is LocalOriginalRemoval.Removed -> "REMOVED ${result.files} ${result.bytes}"
                    is LocalOriginalRemoval.Partial -> "PARTIAL ${result.removed} ${result.total}"
                    is LocalOriginalRemoval.Refused -> "REFUSED"
                }
            }, dispatch)
    }

    fun review(owner: LocalFolderOwner, engine: LocalTorrentEngine, checkActive: () -> Unit = {}): List<String> {
        val records = read(owner, checkActive)
        checkActive()
        val key = owner.identity.legacyLocator()
        val current = engine.exactStatus(key)
        val proof = engine.readVerifiedInfohashes(key)
        require(current != null && !current.identityUnresolved && current.nativeReviewToken == owner.token &&
            current.savePath == owner.place && proof?.identity == owner.identity && proof.nativeRegistration == owner.token)
        if (records.isEmpty()) return records
        val saved = when (engine.savedFolderMatches(owner)) {
            true -> tr("engine.local_folder_history.the_saved_resume_and_live_transfer_name",
                "The saved resume and live transfer name the same folder. Recheck files to verify the contents.")
            false -> tr("engine.local_folder_history.the_saved_resume_names_a_different_folder",
                "The saved resume names a different folder. Keep both copies and reopen before making changes.")
            null -> tr("engine.local_folder_history.could_not_confirm_the_saved_folder_keep",
                "Could not confirm the saved folder. Keep both copies.")
        }
        return listOf(tr("engine.local_folder_history.live_folder",
            "Live folder\n{place}\n{saved}\n\n{recordsFirst}",
            owner.place, saved, records.first())) + records.drop(1)
    }

    fun read(owner: LocalFolderOwner, checkActive: () -> Unit = {}): List<String> {
        checkActive()
        val directory = directory(owner)
        if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val tokenDigest = digest(owner.token)
        var damaged = false
        val dated = logs(directory).mapNotNull { log ->
            checkActive()
            val path = log.toPath()
            try {
                path to Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS)
            } catch (_: java.io.IOException) {
                damaged = true
                null
            }
        }
        val records = dated.sortedByDescending { it.second }.mapNotNull { (path, _) ->
            checkActive()
            try {
                val lines = requireNotNull(ExclusiveFsyncJournal.readCompleteLines(path))
                val fields = lines.first().split(' ')
                val candidate = fields.size == 7 && fields[0] == "V2"
                require(candidate || fields.size == 6 && fields[0] == "V1")
                if (requireNotNull(TorrentIdentity.decode(fields[1])) != owner.identity) return@mapNotNull null
                val action = Action.valueOf(fields[3])
                require((action == Action.CANDIDATE) == candidate)
                val target = if (candidate) {
                    val id = requireNotNull(TorrentIdentity.decode(fields[6]))
                    tr("engine.local_folder_history.candidate",
                        "\nCandidate {listOfNotNull}",
                        listOfNotNull(id.v1, id.v2).joinToString(" / "))
                } else ""
                val from = decoded(fields[4])
                val to = decoded(fields[5])
                val registration = if (fields[2] == tokenDigest) "" else tr("engine.local_folder_history.earlier_registration",
                    " Earlier registration.")
                val place = when (owner.place) {
                    to -> tr("engine.local_folder_history.currently_at_the_destination", "Currently at the destination.")
                    from -> tr("engine.local_folder_history.currently_at_the_original_folder", "Currently at the original folder.")
                    else -> tr("engine.local_folder_history.currently_at_another_folder", "Currently at another folder.")
                }
                val status = describe(action, lines.drop(1).singleOrNull())
                tr("engine.local_folder_history.from_to",
                    "{actionLabel}. {status}{registration} {place}\nFrom {from}\nTo {to}{target}",
                    action.label, status, registration, place, from, to, target)
            } catch (_: Exception) {
                damaged = true
                null
            }
        }
        return if (damaged) records + tr("engine.local_folder_history.some_folder_records_could_not_be_read",
            "Some folder records could not be read. Check both folders.") else records
    }

    private fun describe(action: Action, result: String?): String {
        if (result == "REFUSED") return tr("engine.local_folder_history.refused", "Refused.")
        val fields = result.orEmpty().split(' ')
        val counts = fields.size == 3 && fields.drop(1).all { (it.toLongOrNull() ?: -1) >= 0 }
        return when (action) {
            Action.CANDIDATE -> CandidateResult.entries.firstOrNull { it.name == result }?.message
                ?: tr("engine.local_folder_history.copy_unconfirmed_partial_files_may_remain",
                    "Copy unconfirmed. Partial files may remain.")
            Action.COPY -> when {
                result == "CLEANED" -> tr("engine.local_folder_history.copy_stopped_and_cleaned_up", "Copy stopped and cleaned up.")
                result == "REMAINS" -> tr("engine.local_folder_history.copy_stopped_review_remaining_files",
                    "Copy stopped. Review remaining files.")
                counts && fields.first() == "COPIED" -> tr("engine.local_folder_history.copied_files_bytes",
                    "Copied {fields} files ({fields2} bytes).",
                    fields[1], fields[2])
                else -> tr("engine.local_folder_history.copy_unconfirmed_partial_files_may_remain",
                    "Copy unconfirmed. Partial files may remain.")
            }
            Action.SWITCH, Action.FIND -> when (result) {
                "SAVED" -> tr("engine.local_folder_history.folder_change_saved_check_pieces_before_starting",
                    "Folder change saved. Check pieces before starting.")
                "VOLATILE" -> tr("engine.local_folder_history.folder_changed_but_saving_was_unconfirmed",
                    "Folder changed but saving was unconfirmed.")
                else -> tr("engine.local_folder_history.folder_change_unconfirmed_check_pieces_before_starting",
                    "Folder change unconfirmed. Check pieces before starting.")
            }
            Action.REMOVE -> when {
                counts && fields.first() == "REMOVED" -> tr("engine.local_folder_history.removed_files_bytes",
                    "Removed {fields} files ({fields2} bytes).",
                    fields[1], fields[2])
                counts && fields.first() == "PARTIAL" -> tr("engine.local_folder_history.removed_of_originals",
                    "Removed {fields} of {fields2} originals.",
                    fields[1], fields[2])
                else -> tr("engine.local_folder_history.removal_unconfirmed_some_originals_may_be_missing",
                    "Removal unconfirmed. Some originals may be missing.")
            }
        }
    }

    private companion object {
        val lock = Any()
        const val LIMIT = 1024
        val UNAVAILABLE: String get() = tr("engine.local_folder_history.cannot_save_a_folder_recovery_record_no",
            "Cannot save a folder recovery record. No operation started")
    }
}

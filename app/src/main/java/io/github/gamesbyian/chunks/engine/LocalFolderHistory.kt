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

/**
 * One private write-ahead receipt per independently dispatched folder operation.
 * Receipt paths are display data only. They never grant access, trigger a retry,
 * or restore the in-memory authority to remove originals.
 */
internal class LocalFolderHistory(root: () -> File) {
    constructor(directory: File) : this({ directory })
    private val privateRoot by lazy(root)

    enum class Action(val label: String) {
        CANDIDATE("Independent cross-seed copy"), COPY("Copy files"), SWITCH("Switch to copy"), FIND("Use found folder"), REMOVE("Remove originals")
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

    enum class CandidateResult(val message: String) {
        REFUSED("No copy made."),
        CLEANED("Copy stopped and cleaned up."),
        REMAINS("Unverified files may remain. Check the destination before Add."),
        VERIFIED("The independent copy matched the candidate pieces. No job was added.")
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
            true -> "The saved resume and live transfer name the same folder. Recheck files to verify the contents."
            false -> "The saved resume names a different folder. Keep both copies and reopen before making changes."
            null -> "Could not confirm the saved folder. Keep both copies."
        }
        return listOf("Live folder\n${owner.place}\n$saved\n\n${records.first()}") + records.drop(1)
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
                    "\nCandidate " + listOfNotNull(id.v1, id.v2).joinToString(" / ")
                } else ""
                val from = decoded(fields[4])
                val to = decoded(fields[5])
                val registration = if (fields[2] == tokenDigest) "" else " Earlier registration."
                val place = when (owner.place) {
                    to -> "Currently at the destination."
                    from -> "Currently at the original folder."
                    else -> "Currently at another folder."
                }
                val status = describe(action, lines.drop(1).singleOrNull())
                "${action.label}. $status$registration $place\nFrom $from\nTo $to$target"
            } catch (_: Exception) {
                damaged = true
                null
            }
        }
        return if (damaged) records + "Some folder records could not be read. Check both folders." else records
    }

    private fun describe(action: Action, result: String?): String {
        if (result == "REFUSED") return "Refused."
        val fields = result.orEmpty().split(' ')
        val counts = fields.size == 3 && fields.drop(1).all { (it.toLongOrNull() ?: -1) >= 0 }
        return when (action) {
            Action.CANDIDATE -> CandidateResult.entries.firstOrNull { it.name == result }?.message
                ?: "Copy unconfirmed. Partial files may remain."
            Action.COPY -> when {
                result == "CLEANED" -> "Copy stopped and cleaned up."
                result == "REMAINS" -> "Copy stopped. Review remaining files."
                counts && fields.first() == "COPIED" -> "Copied ${fields[1]} files (${fields[2]} bytes)."
                else -> "Copy unconfirmed. Partial files may remain."
            }
            Action.SWITCH, Action.FIND -> when (result) {
                "SAVED" -> "Folder change saved. Check pieces before starting."
                "VOLATILE" -> "Folder changed but saving was unconfirmed."
                else -> "Folder change unconfirmed. Check pieces before starting."
            }
            Action.REMOVE -> when {
                counts && fields.first() == "REMOVED" -> "Removed ${fields[1]} files (${fields[2]} bytes)."
                counts && fields.first() == "PARTIAL" -> "Removed ${fields[1]} of ${fields[2]} originals."
                else -> "Removal unconfirmed. Some originals may be missing."
            }
        }
    }

    private companion object {
        val lock = Any()
        const val LIMIT = 1024
        const val UNAVAILABLE = "Cannot save a folder recovery record. No operation started"
    }
}

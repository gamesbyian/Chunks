package io.github.gamesbyian.chunks

import android.system.Os
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalFileReattachment.Outcome
import io.github.gamesbyian.chunks.LocalReattachmentBackingProof.Place
import io.github.gamesbyian.chunks.engine.LocalBackingIdentity
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalPayloadCollisionSurvey
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

/** Reattach a whole already-renamed directory in the same private Place. Never move a file. */
internal object LocalFolderReattachment {
    class Review(val owner: LocalFolderOwner, val old: String, val replacement: String, val bytes: Long,
                 val paths: Map<Int, String>, val pins: Map<Int, LocalPinnedReadIdentity>,
                 val place: Place, val directory: Place) {
        fun current() = place.current() && directory.current() &&
            LocalExclusiveRename.absent(File(place.root, old).toPath()) &&
            paths.all { (index, path) -> LocalReattachmentBackingProof.stillCurrent(place, path, pins.getValue(index)) }
    }

    fun check(port: LocalDetailsPort, owner: LocalFolderOwner, name: String, cancelled: () -> Boolean): Review? {
        return try {
            val hash = owner.identity.legacyLocator()
            if (cancelled() || name.isBlank() || name.any { it.isISOControl() || it.category == CharCategory.FORMAT } || '/' in name || '\\' in name ||
                LocalPayloadCollisionSurvey.relativePathProblem(name) != null ||
                port.fileRenamePlaceProblem(owner.place) != null) return null
            val source = LocalCrossSeedComparison.capture(port, hash)?.takeIf { it.owner() == owner } ?: return null
            if (port.status(hash)?.stopped != true) return null
            val definition = port.comparisonMetainfo(hash) ?: return null
            val preview = TorrentMetainfoReader.reviewLocalFile(definition)
            if (!source.matches(preview) || preview.sizeBytes !in 1L..256L * 1024 * 1024 ||
                preview.files.size !in 2..256 || cancelled()) return null
            val files = port.files(hash) ?: return null
            if (files.size !in 2..256 || files.any { it.sizeBytes <= 0 || !it.wanted || it.registration != owner } ||
                port.declaredRelinkRoster(owner, files) != files) return null
            val old = files.first().path.substringBefore('/', "")
            if (old.isBlank() || old == name || LocalPayloadCollisionSurvey.relativePathProblem(old) != null ||
                files.any { !it.path.startsWith("$old/") }) return null
            val place = Place.observe(File(owner.place)) ?: return null
            val folder = File(place.root, name)
            // The approved Place can have an Android-managed ancestor alias. Place.current()
            // rechecks both the supplied path and canonical root. Never allow aliases below it.
            if (!LocalExclusiveRename.absent(File(place.root, old).toPath()) ||
                folder.canonicalFile != folder) return null
            val directory = Place.observe(folder) ?: return null
            val paths = files.associate { it.index to "$name/${it.path.substringAfter('/')}" }
            if (paths.size != files.size || paths.values.any { LocalPayloadCollisionSurvey.relativePathProblem(it) != null } ||
                LocalPayloadCollisionSurvey.inspect(place.root, paths.values.toList()) is LocalPayloadCollisionSurvey.Result.Unknown)
                return null
            val pins = files.associate { file ->
                if (cancelled()) return null
                val path = paths.getValue(file.index)
                val backing = File(place.root, path)
                if (backing.canonicalFile != backing) return null
                val pin = LocalPinnedReadIdentity.from(Os.lstat(backing.path))
                if (pin.size != file.sizeBytes || !LocalReattachmentBackingProof.stillCurrent(place, path, pin)) return null
                file.index to pin
            }
            val review = Review(owner, old, name, files.sumOf { it.sizeBytes }, paths, pins, place, directory)
            val hashes = if (preview is TorrentMetainfoPreview) TorrentMetainfoReader.reviewedPieceHashes(definition, preview)
                else byteArrayOf()
            val v2 = owner.identity.v2?.let { TorrentMetainfoReader.inspectV2(definition) }
            var ordinal = 0
            // Stream the original metainfo order including virtual padding and shared pieces.
            val ticket = LocalCrossSeedComparison.VerificationTicket(source, preview.files, preview.files,
                preview.files.map { if (it.padding) null else ordinal++ }, preview.sizeBytes, preview.pieceLength.toInt(),
                hashes, owner.identity, false, v2)
            val names = files.associate { it.path to paths.getValue(it.index) }
            if (cancelled() || !review.current() || LocalCrossSeedComparison.verifyAt(port, hash, ticket, place.root,
                    cancelled, names) != LocalCrossSeedComparison.Verification.MATCH) return null
            review.takeIf { !cancelled() && it.current() }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }

    fun apply(port: LocalDetailsPort, approved: Review, cancelled: () -> Boolean): Outcome {
        val refused = Outcome.Refused(tr("local_folder_reattachment.the_folder_files_or_registration_changed_check",
            "The folder, files or registration changed. Check again."))
        val owner = approved.owner
        if (cancelled() || !approved.current()) return refused
        val fresh = check(port, owner, approved.replacement, cancelled) ?: return refused
        if (fresh.old != approved.old || fresh.paths != approved.paths || fresh.pins != approved.pins ||
            !approved.current() || cancelled()) return refused
        val identities = fresh.pins.mapValues { (_, pin) -> LocalBackingIdentity(pin.dev, pin.inode, pin.size) }
        return when (val result = port.relinkFiles(owner.identity.legacyLocator(), owner.token, owner.place,
            fresh.paths, identities) { !cancelled() && approved.current() }) {
            is LocalFileRelink.Relinked -> Outcome.Group(fresh.paths.size, result.verified)
            is LocalFileRelink.Refused -> Outcome.Refused(result.reason)
            is LocalFileRelink.Uncertain -> Outcome.Uncertain(result.reason)
        }
    }
}

@Composable
internal fun LocalFolderReattachmentPanel(owner: LocalFolderOwner, access: DetailCopyOwner, engine: () -> LocalDetailsPort?) =
    key(owner, access.generation) {
        val scope = rememberCoroutineScope()
        val port by rememberUpdatedState(engine)
        val allowed by rememberUpdatedState(access)
        val fence = LocalMutationFence.revision
        var open by remember { mutableStateOf(false) }
        var name by remember { mutableStateOf("") }
        var work by remember { mutableStateOf<Job?>(null) }
        var review by remember { mutableStateOf<LocalFolderReattachment.Review?>(null) }
        var revision by remember { mutableLongStateOf(-1L) }
        var message by remember { mutableStateOf("") }
        val touch = Modifier.heightIn(min = 48.dp)
        var checking by remember { mutableStateOf(false) }
        val ready = work == null && !fence.blockingState.value
        OutlinedButton({
            review = null
            message = ""
            open = !open
        }, touch, enabled = ready) { Text(if (open) tr("local_folder_reattachment.close_folder_check", "Close folder check") else tr("local_folder_reattachment.check_a_renamed_folder",
            "Check a renamed folder…")) }
        if (open) {
            Text(tr("local_folder_reattachment.find_a_missing_top_folder_under_enter",
                "Find a missing top folder under {place}. Enter its new name. Check every wanted file together, up to 256 entries and " +
                "256 MiB. All files must be wanted.",
                owner.place))
            OutlinedTextField(name, { name = it; review = null; message = "" }, enabled = work == null,
                singleLine = true, label = { Text(tr("local_folder_reattachment.current_folder_name", "Current folder name")) }, modifier = Modifier.testTag("local.folderMatch"))
            OutlinedButton({
                if (allowed.current() && work == null) {
                    review = null
                    revision = fence.snapshot()
                    val selected = name
                    checking = true
                    message = tr("local_folder_reattachment.checking_all_files", "Checking all files…")
                    work = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            val found = withContext(Dispatchers.IO) {
                                val operation = currentCoroutineContext()
                                port()?.let { LocalFolderReattachment.check(it, owner, selected) {
                                    !operation.isActive || !allowed.current() || !fence.isCurrent(revision) || fence.blocksMutations()
                                } }
                            }
                            if (allowed.current() && fence.isCurrent(revision)) review = found
                            message = if (review == null) tr("local_folder_reattachment.could_not_verify_this_folder_nothing_changed",
                                "Could not verify this folder. Nothing changed.") else ""
                        } finally { checking = false; work = null }
                    }
                    work?.start()
                }
            }, touch, enabled = ready && name.isNotBlank()) { Text(tr("local_folder_reattachment.read_and_check_folder",
                "Read and check folder")) }
            val approved = review
            if (approved != null) {
                Text(tr("local_folder_reattachment.use_in_place_of_for_files_bytes",
                    "Use {replacement} in place of {old} for {pathsCount} files ({approvedBytes} bytes)? Chunks will recheck the " +
                    "files and save their paths together. Files stay where they are and the transfer stays stopped.",
                    approved.replacement, approved.old, approved.paths.size, approved.bytes))
                OutlinedButton({
                    if (allowed.current() && work == null && review === approved) {
                        review = null
                        message = tr("local_folder_reattachment.rechecking_and_saving_paths", "Rechecking and saving paths…")
                        work = scope.launch(start = CoroutineStart.LAZY) {
                            try {
                                message = if (!fence.isCurrent(revision) || !fence.beginMutation()) tr("local_folder_reattachment.review_the_folder_again",
                                    "Review the folder again.")
                                else try {
                                    withContext(Dispatchers.IO) {
                                        val operation = currentCoroutineContext()
                                        val active = port() ?: return@withContext tr("local_folder_reattachment.the_engine_is_unavailable",
                                            "The engine is unavailable.")
                                        LocalFolderReattachment.apply(active, approved) {
                                            !operation.isActive || !allowed.current()
                                        }.message
                                    }
                                } finally { fence.settledMutation() }
                            } finally { work = null }
                        }
                        work?.start()
                    }
                }, touch, enabled = ready) { Text(tr("local_folder_reattachment.use_verified_folder_and_recheck",
                    "Use verified folder and recheck")) }
            }
            if (work != null && checking) OutlinedButton({
                work?.cancel()
                message = tr("local_folder_reattachment.folder_check_cancelled", "Folder check cancelled.")
            }, touch) { Text(tr("local_folder_reattachment.cancel_folder_check", "Cancel folder check")) }
            if (message.isNotEmpty()) Text(message)
        }
    }

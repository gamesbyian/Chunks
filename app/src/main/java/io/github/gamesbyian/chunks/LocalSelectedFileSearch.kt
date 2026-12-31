package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.system.Os
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

/** Read selected documents only. No filename or document ID can determine a match. */
internal object LocalSelectedFileSearch {
    const val MAX_FILES = 8
    private const val MAX_PAIRS = 32
    private const val MAX_PASS = LocalPinnedPayloadRead.MAX_BYTES

    class Report(val matches: List<LocalFileReattachment.Offer>, val checked: Int) {
        // Never choose among alternatives, even when one path already has the declared name.
        val together = matches.filter { it.relative != it.review.window.path }.takeIf {
            it.size >= 2 && matches.distinctBy { match -> match.relative }.size == matches.size &&
                matches.distinctBy { match -> match.review.window.index }.size == matches.size &&
                LocalFileReattachment.coversSiblings(it)
        }
    }

    fun check(resolver: ContentResolver, documents: List<Uri>, owner: LocalFolderOwner,
              port: () -> LocalDetailsPort?, cancelled: () -> Boolean): Report? {
        if (documents.size !in 1..MAX_FILES || documents.distinct().size != documents.size || cancelled()) return null
        val hash = owner.identity.legacyLocator()
        val independent = LocalRenamedFileCheck.capture(port(), hash, owner = owner) ?: return null
        val shared = if (owner.identity.v2 != null || documents.size < 2) emptyList()
            else LocalRenamedFileCheck.capture(port(), hash, withSibling = true, owner = owner) ?: return null
        val reviews = independent + shared
        val seen = mutableSetOf<Pair<Long, Long>>()
        val inputs = documents.map { uri ->
            if (uri.scheme != ContentResolver.SCHEME_CONTENT || cancelled()) return null
            val pin = resolver.openFileDescriptor(uri, "r")?.use {
                val stat = Os.fstat(it.fileDescriptor)
                LocalPinnedReadIdentity.from(stat).takeIf { id -> id.matches(stat) && id.inode > 0 }
            } ?: return null
            if (!seen.add(pin.dev to pin.inode)) return null
            uri to pin
        }
        // Count complete windows including neighbours before reading. Try every
        // assignment of equal-sized documents, never infer order from the picker.
        val byLength = inputs.indices.groupBy { inputs[it].second.size }
        val checks = ArrayList<Pair<LocalRenamedFileCheck.Review, IntArray>>(MAX_PAIRS)
        var budget = MAX_PASS
        for (review in reviews) {
            if (cancelled()) return null
            val window = review.window
            val candidates = List(window.siblings.size + 1) { index ->
                val length = if (index == 0) window.length else window.siblings[index - 1].fileLength
                byLength[length].orEmpty()
            }
            if (candidates.any { it.isEmpty() }) continue
            val assignment = IntArray(candidates.size)
            fun addAssignments(slot: Int, used: Int): Boolean {
                if (slot == candidates.size) {
                    if (checks.size >= MAX_PAIRS || window.spanLength > budget) return false
                    checks += review to assignment.copyOf()
                    budget -= window.spanLength
                    return true
                }
                for (input in candidates[slot]) {
                    val bit = 1 shl input
                    if ((used and bit) != 0) continue
                    assignment[slot] = input
                    if (!addAssignments(slot + 1, used or bit)) return false
                }
                return true
            }
            if (!addAssignments(0, 0)) return null
        }
        val matches = mutableListOf<LocalFileReattachment.Offer>()
        val copyFolder = LocalFoundFileCopy.newFolder()
        for ((review, assignment) in checks) {
            if (cancelled()) return null
            val chosen = assignment.map { inputs[it].first }
            val expected = assignment.map { inputs[it].second }
            var offer: LocalFileReattachment.Offer? = null
            val result = LocalRenamedFileCheck.check(resolver, chosen.first(), review, port, chosen.drop(1),
                expected.first(), expected.drop(1), matched = { fd, pins ->
                    offer = LocalFileReattachment.offer(review, chosen, port(), fd, pins, copyFolder, cancelled)
                }, cancelled = cancelled)
            when (result) {
                LocalRenamedFileCheck.Result.MATCH -> matches += offer ?: return null
                LocalRenamedFileCheck.Result.MISMATCH -> Unit
                else -> return null
            }
        }
        // Equal documents have equal bytes, so one copy is enough, and none when the folder already holds the file.
        val (copies, inPlace) = matches.partition { it.copyIn }
        val offers = inPlace + copies.filter { copy -> inPlace.none { it.review.window.index == copy.review.window.index } }
            .distinctBy { it.review.window.index }
        if (cancelled() || offers.any { !it.review.current(port()) || !it.copyIn &&
                !LocalReattachmentBackingProof.stillCurrent(it.place, it.relative, it.pins.first()) }) return null
        return Report(offers, checks.size)
    }
}

@Composable
internal fun LocalSelectedFileSearchPanel(owner: LocalFolderOwner, access: DetailCopyOwner,
    engine: () -> LocalDetailsPort?, enabled: Boolean, choose: (List<LocalFileReattachment.Offer>) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val permitted by rememberUpdatedState(access)
    val port by rememberUpdatedState(engine)
    val fence = LocalMutationFence.revision
    var pending by remember { mutableStateOf<Long?>(null) }
    var work by remember { mutableStateOf<Job?>(null) }
    var report by remember { mutableStateOf<LocalSelectedFileSearch.Report?>(null) }
    var message by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(remember {
        object : ActivityResultContracts.OpenMultipleDocuments() {
            override fun createIntent(context: Context, input: Array<String>) =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }) { files ->
        val revision = pending
        pending = null
        if (files.isEmpty() || revision == null || !enabled || work != null) return@rememberLauncherForActivityResult
        work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val found = withContext(Dispatchers.IO) {
                    LocalSelectedFileSearch.check(context.contentResolver, files, owner, { port() }) {
                        !isActive || !permitted.current() || !fence.isCurrent(revision) || fence.blocksMutations()
                    }
                }
                if (permitted.current() && fence.isCurrent(revision)) {
                    report = found
                    message = if (found == null) tr("local_selected_file_search.could_not_complete_the_search_check_the",
                        "Could not complete the search. Check the transfer and choose fewer distinct files.")
                    else tr("local_selected_file_search.checked_file_combinations_matches_in_this_folder",
                        "Checked {checked} file combinations. Matches in this folder · {matchesCount}. Matches elsewhere that can be " +
                        "copied in · {matchesCount2}.",
                        found.checked, found.matches.count { !it.copyIn }, found.matches.count { it.copyIn })
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { message = tr("local_selected_file_search.the_selected_documents_could_not_be_verified",
                "The selected documents could not be verified.") }
            finally { work = null }
        }
        work?.start()
    }
    val touch = Modifier.heightIn(min = 48.dp)
    Text(tr("local_selected_file_search.choose_up_to_8_local_documents_for",
        "Choose up to 8 local documents. For shared v1 pieces include up to two neighbours per file. The files can be in different " +
        "folders. Up to 32 file combinations are checked, and large files take a while. Review unique matches together or confirm " +
        "individual files."))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({
            if (permitted.current() && !fence.blocksMutations()) {
                report = null
                message = ""
                pending = fence.snapshot()
                try { picker.launch(arrayOf("*/*")) }
                catch (_: android.content.ActivityNotFoundException) {
                    pending = null
                    message = tr("common.no_document_picker_is_available", "No document picker is available.")
                }
            }
        }, place, enabled = enabled && pending == null && work == null) { Text(tr("local_selected_file_search.find_matches_in_selected_files",
            "Find matches in selected files…")) }
        if (work != null) OutlinedButton({ work?.cancel() }, place) { Text(tr("common.cancel_file_search", "Cancel file search")) }
    }
    if (message.isNotEmpty()) Text(message)
    val found = report ?: return
    val matches = found.matches
    val together = found.together
    if (together != null) OutlinedButton({
        if (permitted.current() && !fence.blocksMutations()) {
            report = null
            message = ""
            choose(together)
        }
    }, touch, enabled = enabled) { Text(tr("local_selected_file_search.review_matches_together",
        "Review {togetherCount} matches together",
        together.size)) }
    if (together == null && matches.any { it.review.window.siblings.isNotEmpty() })
        Text(tr("local_selected_file_search.shared_pieces_need_a_unique_match_for",
            "Shared pieces need a unique match for every neighbour. Select all changed files together or check with sibling " +
            "documents."))
    for (offer in matches) {
        if (offer.review.window.siblings.isNotEmpty()) continue
        val ambiguous = matches.count { it.relative == offer.relative || it.review.window.index == offer.review.window.index } > 1
        if (ambiguous) Text(tr("local_selected_file_search.multiple_matches_review_the_intended_file_and",
            "Multiple matches. Review the intended file and path."))
        OutlinedButton({
            if (permitted.current() && !fence.blocksMutations()) {
                report = null
                message = ""
                choose(listOf(offer))
            }
        }, touch, enabled = enabled) {
            Text(if (offer.copyIn) tr("local_selected_file_search.review_a_copy_for_bytes",
                "Review a copy for {path} · {windowLength} bytes",
                offer.review.window.path, offer.review.window.length)
                else tr("local_selected_file_search.review_bytes",
                    "Review {path} → {relative} · {windowLength} bytes",
                    offer.review.window.path, offer.relative, offer.review.window.length))
        }
    }
}

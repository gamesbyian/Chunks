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
        val checks = mutableListOf<Pair<LocalRenamedFileCheck.Review, List<Int>>>()
        var budget = MAX_PASS
        for (review in reviews) {
            val window = review.window
            val lengths = listOf(window.length) + window.siblings.map { it.fileLength }
            var assignments = listOf(emptyList<Int>())
            for (length in lengths) {
                val candidates = inputs.indices.filter { inputs[it].second.size == length }
                assignments = assignments.flatMap { prefix ->
                    candidates.filterNot { it in prefix }.map { prefix + it }
                }
            }
            for (assignment in assignments) {
                if (checks.size >= MAX_PAIRS || window.spanLength > budget) return null
                checks += review to assignment
                budget -= window.spanLength
            }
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
                    message = if (found == null) "Could not complete the search. Check the transfer and choose fewer distinct files."
                    else "Checked ${found.checked} file combinations. Matches in this folder · ${found.matches.count { !it.copyIn }}. " +
                        "Matches elsewhere that can be copied in · ${found.matches.count { it.copyIn }}."
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { message = "The selected documents could not be verified." }
            finally { work = null }
        }
        work?.start()
    }
    val touch = Modifier.heightIn(min = 48.dp)
    Text("Choose up to 8 local documents. For shared v1 pieces include up to two neighbours per file. The files can be in different folders. Up to 32 file combinations are checked, and large files take a while. Review unique matches together or confirm individual files.")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({
            if (permitted.current() && !fence.blocksMutations()) {
                report = null
                message = ""
                pending = fence.snapshot()
                try { picker.launch(arrayOf("*/*")) }
                catch (_: android.content.ActivityNotFoundException) {
                    pending = null
                    message = "No document picker is available."
                }
            }
        }, place, enabled = enabled && pending == null && work == null) { Text("Find matches in selected files…") }
        if (work != null) OutlinedButton({ work?.cancel() }, place) { Text("Cancel file search") }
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
    }, touch, enabled = enabled) { Text("Review ${together.size} matches together") }
    if (together == null && matches.any { it.review.window.siblings.isNotEmpty() })
        Text("Shared pieces need a unique match for every neighbour. Select all changed files together or check with sibling documents.")
    for (offer in matches) {
        if (offer.review.window.siblings.isNotEmpty()) continue
        val ambiguous = matches.count { it.relative == offer.relative || it.review.window.index == offer.review.window.index } > 1
        if (ambiguous) Text("Multiple matches. Review the intended file and path.")
        OutlinedButton({
            if (permitted.current() && !fence.blocksMutations()) {
                report = null
                message = ""
                choose(listOf(offer))
            }
        }, touch, enabled = enabled) {
            Text(if (offer.copyIn) "Review a copy for ${offer.review.window.path} · ${offer.review.window.length} bytes"
                else "Review ${offer.review.window.path} → ${offer.relative} · ${offer.review.window.length} bytes")
        }
    }
}

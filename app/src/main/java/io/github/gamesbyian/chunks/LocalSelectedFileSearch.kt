package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.system.Os
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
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
    private const val MAX_PASS = 256L * 1024 * 1024

    class Report(val matches: List<LocalFileReattachment.Offer>, val checked: Int, val outside: Int) {
        // Never choose among alternatives, even when one path already has the declared name.
        val together = matches.filter { it.relative != it.review.window.path }.takeIf {
            it.size >= 2 && outside == 0 && matches.distinctBy { match -> match.relative }.size == matches.size &&
                matches.distinctBy { match -> match.review.window.index }.size == matches.size
        }
    }

    fun check(resolver: ContentResolver, documents: List<Uri>, owner: LocalFolderOwner,
              port: () -> LocalDetailsPort?, cancelled: () -> Boolean): Report? {
        if (documents.size !in 1..MAX_FILES || documents.distinct().size != documents.size || cancelled()) return null
        val reviews = LocalRenamedFileCheck.capture(port(), owner.identity.legacyLocator(), owner = owner) ?: return null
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
        // Count all same-size alternatives before reading payload. Do not silently truncate
        // an ambiguous set, or hash the same large file an unbounded number of times.
        val pairs = inputs.flatMap { (_, pin) -> reviews.filter { it.window.length == pin.size } }
        if (pairs.size > MAX_PAIRS || pairs.sumOf { it.window.length } > MAX_PASS) return null
        val matches = mutableListOf<LocalFileReattachment.Offer>()
        var outside = 0
        for ((uri, pin) in inputs) {
            for (review in reviews) {
                if (pin.size != review.window.length) continue
                if (cancelled()) return null
                var offer: LocalFileReattachment.Offer? = null
                val result = LocalRenamedFileCheck.check(resolver, uri, review, port, expected = pin,
                    matched = { fd, pins ->
                        offer = LocalFileReattachment.offer(review, listOf(uri), port(), fd, pins, cancelled)
                    }, cancelled = cancelled)
                when (result) {
                    LocalRenamedFileCheck.Result.MATCH -> {
                        val found = offer
                        if (found == null) outside++ else matches += found
                    }
                    LocalRenamedFileCheck.Result.MISMATCH -> Unit
                    else -> return null
                }
            }
        }
        if (cancelled() || matches.any { !it.review.current(port()) ||
                !LocalReattachmentBackingProof.stillCurrent(it.place, it.relative, it.pins.first()) }) return null
        return Report(matches, pairs.size, outside)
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
                    else "Checked ${found.checked} same-size pairs. Matches in this folder · ${found.matches.size}. " +
                        "Other matching documents without a confirmed path · ${found.outside}."
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { message = "The selected documents could not be verified." }
            finally { work = null }
        }
        work?.start()
    }
    val touch = Modifier.heightIn(min = 48.dp)
    Text("Choose up to 8 local documents. Check all same-size pairs with independently verifiable files, up to 32 pairs and 256 MiB per pass. Review unique matches together or confirm individual files.")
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
    }, touch, enabled = enabled && pending == null && work == null) { Text("Find matches in selected files…") }
    if (work != null) OutlinedButton({ work?.cancel() }, touch) { Text("Cancel file search") }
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
    for (offer in matches) {
        val ambiguous = matches.count { it.relative == offer.relative || it.review.window.index == offer.review.window.index } > 1
        if (ambiguous) Text("Multiple matches. Review the intended file and path.")
        OutlinedButton({
            if (permitted.current() && !fence.blocksMutations()) {
                report = null
                message = ""
                choose(listOf(offer))
            }
        }, touch, enabled = enabled) {
            Text("Review ${offer.review.window.path} → ${offer.relative} · ${offer.review.window.length} bytes")
        }
    }
}

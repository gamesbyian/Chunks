package io.github.gamesbyian.chunks.exports

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * **Save file** for exports: the person picks a place in Android's document picker, on this device or in any other
 * writable document provider, and the exact reviewed bytes are written there and read back.
 *
 * The bytes wait here while the picker is open, because the lock or a rotation can replace the screen that asked.
 */
internal object SaveFile {
    private class Pending(val name: String, val mime: String, val bytes: ByteArray, var activity: ComponentActivity?)
    /** [name] is the suggested file name of the export this is about. */
    class Outcome(val name: String, val text: String, val finished: Boolean, val saved: Boolean)

    private const val KEY = "chunks.save_file"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pending: Pending? = null
    var outcome by mutableStateOf<Outcome?>(null)
        private set

    /**
     * Call on the main thread with bytes the person has just reviewed. One file at a time: the picker that is open keeps the
     * file it was opened for, and another request is refused until it is answered.
     */
    fun start(context: Context, name: String, mime: String, bytes: ByteArray) {
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }.firstNotNullOfOrNull { it as? ComponentActivity }
        if (activity == null) { outcome = Outcome(name, "This file cannot be saved from here.", true, false); return }
        // Android always answers the activity that asked, or the one it was recreated as. A closed one never gets an answer.
        if (pending?.activity?.isDestroyed == false) {
            outcome = Outcome(name, "Another file is still waiting for a place. Finish or cancel that first.", true, false)
            return
        }
        val next = Pending(name, mime, bytes.copyOf(), activity)
        pending = next
        outcome = Outcome(name, "Choose where to save the file.", false, false)
        try { attach(activity, next).launch(name) } catch (_: ActivityNotFoundException) { end(next, "No app is available to choose a place.") }
    }

    /** Android replaced the activity while its picker was open. A newly started one has no picker to hear from. */
    fun reattach(activity: ComponentActivity, recreated: Boolean = true) {
        val file = pending ?: return
        if (!recreated) {
            if (file.activity?.isDestroyed != false) end(file, "Not saved.")
            return
        }
        file.activity = activity
        attach(activity, file)
    }

    private fun attach(activity: ComponentActivity, wanted: Pending): ActivityResultLauncher<String> {
        val resolver = activity.applicationContext.contentResolver
        return activity.activityResultRegistry.register(KEY, ActivityResultContracts.CreateDocument(wanted.mime)) { uri ->
            if (pending !== wanted) return@register
            if (uri == null) end(wanted, "Not saved.")
            else {
                pending = null
                outcome = Outcome(wanted.name, "Saving…", false, false)
                scope.launch {
                    val problem = withContext(Dispatchers.IO) { write(resolver, uri, wanted.bytes) }
                    outcome = Outcome(wanted.name, problem ?: "Saved and checked.", true, problem == null)
                }
            }
        }
    }

    private fun end(file: Pending, text: String) {
        pending = null
        outcome = Outcome(file.name, text, true, false)
    }

    fun clear(name: String) { if (outcome?.let { it.name == name && it.finished } == true) outcome = null }

    /**
     * Null when the document holds exactly [bytes]. Android can return a file that exists already, so only one that reads as
     * empty, and that its provider does not call longer, is written to.
     */
    fun write(resolver: ContentResolver, uri: Uri, bytes: ByteArray): String? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return "That place cannot be used. Nothing was written."
        val empty = try {
            (resolver.openInputStream(uri) ?: throw IOException()).use { it.read() < 0 } && (sizeOf(resolver, uri) ?: 0L) == 0L
        } catch (_: Exception) { false }
        if (!empty) return "That file already has something in it, or could not be checked. Nothing was written. Choose a new name."
        try { (resolver.openOutputStream(uri, "w") ?: throw IOException()).use { it.write(bytes) } }
        catch (_: Exception) { return "The file could not be written completely. Delete it and try again." }
        val back = try { read(resolver, uri, bytes.size) } catch (_: Exception) { return "The file was written, but Chunks could not read it back to check it." }
        return if (back.contentEquals(bytes)) null else "The file does not hold what was written. Delete it and try again."
    }

    /** At most one byte more than [max], which tells a longer document from one that fits. */
    fun read(resolver: ContentResolver, uri: Uri, max: Int): ByteArray {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("Not a document")
        val out = ByteArrayOutputStream()
        (resolver.openInputStream(uri) ?: throw IOException("No document")).use { input ->
            val buffer = ByteArray(8192)
            while (out.size() <= max) {
                val count = input.read(buffer, 0, minOf(buffer.size, max + 1 - out.size()))
                if (count <= 0) break
                out.write(buffer, 0, count)
            }
        }
        return out.toByteArray()
    }

    private fun sizeOf(resolver: ContentResolver, uri: Uri): Long? = try {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
    } catch (_: Exception) { null }
}

/** How saving the file with this suggested [name] went. */
@Composable
internal fun SaveFileNotice(name: String, modifier: Modifier = Modifier) {
    DisposableEffect(name) { onDispose { SaveFile.clear(name) } }
    SaveFile.outcome?.takeIf { it.name == name }?.let { Text(it.text, modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

package io.github.gamesbyian.chunks.exports

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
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
import io.github.gamesbyian.chunks.privacy.activityOrNull
import java.io.IOException
import java.io.InputStream
import java.lang.ref.WeakReference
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
    private sealed interface Request {
        class Picking(val name: String, val mime: String, val bytes: ByteArray, activity: ComponentActivity) : Request {
            var owner = WeakReference(activity)
        }
        data object Writing : Request
    }
    /** [name] is the suggested file name of the export this is about. */
    class Outcome(val name: String, val text: String, val finished: Boolean, val saved: Boolean)

    private const val KEY = "chunks.save_file"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var active: Request? = null
    var outcome by mutableStateOf<Outcome?>(null)
        private set

    /**
     * Call on the main thread with bytes the person has just reviewed. One file at a time: the picker that is open keeps the
     * file it was opened for, and another request is refused until it is answered.
     */
    fun start(context: Context, name: String, mime: String, bytes: ByteArray) {
        val activity = context.activityOrNull() as? ComponentActivity
        if (activity == null) { outcome = Outcome(name, "This file cannot be saved from here.", true, false); return }
        val existing = active
        val busy = when (existing) {
            is Request.Picking -> if (existing.owner.get()?.isDestroyed == false)
                "Another file is still waiting for a place. Finish or cancel that first." else null
            Request.Writing -> "Another file is still being saved. Wait for it to finish first."
            null -> null
        }
        if (busy != null) {
            if (outcome?.name != name) outcome = Outcome(name, busy, true, false)
            return
        }
        val next = Request.Picking(name, mime, bytes.copyOf(), activity)
        active = next
        outcome = Outcome(name, "Choose where to save the file.", false, false)
        val picker = attach(activity, next)
        try {
            picker.launch(name)
        } catch (_: ActivityNotFoundException) {
            picker.unregister()
            finish(name, "No app is available to choose a place.")
        }
    }

    /** Android replaced the activity while its picker was open. A newly started one has no picker to hear from. */
    fun reattach(activity: ComponentActivity, recreated: Boolean = true) {
        val file = active as? Request.Picking ?: return
        if (!recreated) {
            if (file.owner.get()?.isDestroyed != false) finish(file.name, "Not saved.")
            return
        }
        file.owner = WeakReference(activity)
        attach(activity, file)
    }

    private fun attach(activity: ComponentActivity, wanted: Request.Picking): ActivityResultLauncher<String> {
        val resolver = activity.applicationContext.contentResolver
        var launcher: ActivityResultLauncher<String>? = null
        val registered = activity.activityResultRegistry.register(KEY, ActivityResultContracts.CreateDocument(wanted.mime)) { uri ->
            launcher?.unregister()
            if (active !== wanted || wanted.owner.get() !== activity) return@register
            if (uri == null) finish(wanted.name, "Not saved.")
            else {
                active = Request.Writing
                outcome = Outcome(wanted.name, "Saving…", false, false)
                scope.launch {
                    val problem = withContext(Dispatchers.IO) { write(resolver, uri, wanted.bytes) }
                    finish(wanted.name, problem)
                }
            }
        }
        // The ActivityResultRegistry may have delivered a result synchronously during recreation.
        if (active === wanted) launcher = registered else registered.unregister()
        return registered
    }

    private fun finish(name: String, problem: String?) {
        active = null
        outcome = Outcome(name, problem ?: "Saved and checked.", true, problem == null)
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
        val verified = try {
            (resolver.openInputStream(uri) ?: throw IOException()).use { it.matches(bytes) }
        } catch (_: Exception) {
            return "The file was written, but Chunks could not read it back to check it."
        }
        return if (verified) null else "The file does not hold what was written. Delete it and try again."
    }

    private fun InputStream.matches(expected: ByteArray): Boolean {
        val buffer = ByteArray(minOf(expected.size, 8192))
        var offset = 0
        while (offset < expected.size) {
            val count = read(buffer, 0, minOf(buffer.size, expected.size - offset))
            if (count < 0) return false
            if (count == 0) throw IOException("Document read made no progress")
            for (index in 0 until count) if (buffer[index] != expected[offset + index]) return false
            offset += count
        }
        return read() == -1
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

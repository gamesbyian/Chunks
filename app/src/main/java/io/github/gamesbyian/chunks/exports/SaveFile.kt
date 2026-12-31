package io.github.gamesbyian.chunks.exports

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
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
import io.github.gamesbyian.chunks.storage.IndependentReadbackWitness
import io.github.gamesbyian.chunks.storage.openableDocumentSize
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * **Save file** for exports: the person picks a place in Android's document picker, on this device or in any other
 * writable document provider, and the exact reviewed bytes are written there and read back.
 *
 * The bytes wait here while the picker is open, because the lock or a rotation can replace the screen that asked.
 */
internal object SaveFile {
    private sealed interface Request {
        class Picking(val name: String, val mime: String, val bytes: ByteArray, activity: ComponentActivity) : Request {
            val resultKey = "chunks.save_file.${UUID.randomUUID()}"
            var owner = WeakReference(activity)
        }
        data object Writing : Request
    }
    /** [name] is the suggested file name of the export this is about. */
    class Outcome(val name: String, val text: String, val finished: Boolean, val saved: Boolean)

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
        if (activity == null) { outcome = Outcome(name, tr("exports.save_file.this_file_cannot_be_saved_from_here",
            "This file cannot be saved from here."), true, false); return }
        val existing = active
        val busy = when (existing) {
            is Request.Picking -> if (existing.owner.get()?.isDestroyed == false)
                tr("exports.save_file.another_file_is_still_waiting_for_a",
                    "Another file is still waiting for a place. Finish or cancel that first.") else null
            Request.Writing -> tr("exports.save_file.another_file_is_still_being_saved_wait",
                "Another file is still being saved. Wait for it to finish first.")
            null -> null
        }
        if (busy != null) {
            if (outcome?.name != name) outcome = Outcome(name, busy, true, false)
            return
        }
        val next = Request.Picking(name, mime, bytes.copyOf(), activity)
        active = next
        outcome = Outcome(name, tr("exports.save_file.choose_where_to_save_the_file", "Choose where to save the file."), false, false)
        val picker = attach(activity, next)
        try {
            picker.launch(name)
        } catch (_: ActivityNotFoundException) {
            picker.unregister()
            finish(name, tr("exports.save_file.no_app_is_available_to_choose_a", "No app is available to choose a place."))
        }
    }

    /** Android replaced the activity while its picker was open. A newly started one has no picker to hear from. */
    fun reattach(activity: ComponentActivity, recreated: Boolean = true) {
        val file = active as? Request.Picking ?: return
        if (!recreated) {
            if (file.owner.get()?.isDestroyed != false) finish(file.name, tr("exports.save_file.not_saved", "Not saved."))
            return
        }
        file.owner = WeakReference(activity)
        attach(activity, file)
    }

    private fun attach(activity: ComponentActivity, wanted: Request.Picking): ActivityResultLauncher<String> {
        val resolver = activity.applicationContext.contentResolver
        var launcher: ActivityResultLauncher<String>? = null
        val registered = activity.activityResultRegistry.register(wanted.resultKey, ActivityResultContracts.CreateDocument(wanted.mime)) { uri ->
            // AndroidX clears the in-flight request code after the callback returns.
            // Posting also handles delivery from a restored result during register().
            activity.mainExecutor.execute { launcher?.unregister() }
            if (active !== wanted || wanted.owner.get() !== activity) return@register
            if (uri == null) finish(wanted.name, tr("exports.save_file.not_saved", "Not saved."))
            else {
                active = Request.Writing
                outcome = Outcome(wanted.name, tr("common.saving", "Saving…"), false, false)
                scope.launch {
                    val problem = withContext(Dispatchers.IO) { write(resolver, uri, wanted.bytes) }
                    finish(wanted.name, problem)
                }
            }
        }
        launcher = registered
        return registered
    }

    private fun finish(name: String, problem: String?) {
        active = null
        outcome = Outcome(name, problem ?: tr("exports.save_file.saved_and_checked", "Saved and checked."), true, problem == null)
    }

    fun clear(name: String) { if (outcome?.let { it.name == name && it.finished } == true) outcome = null }

    /**
     * Null when the document holds exactly [bytes]. Android can return a file that exists already, so only one that reads as
     * empty, and that its provider does not call longer, is written to.
     */
    fun write(resolver: ContentResolver, uri: Uri, bytes: ByteArray): String? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return tr("exports.save_file.that_place_cannot_be_used_nothing_was",
            "That place cannot be used. Nothing was written.")
        val empty = try {
            (resolver.openInputStream(uri) ?: throw IOException()).use { it.read() < 0 } && (sizeOf(resolver, uri) ?: 0L) == 0L
        } catch (_: Exception) { false }
        if (!empty) return tr("exports.save_file.that_file_already_has_something_in_it",
            "That file already has something in it, or could not be checked. Nothing was written. Choose a new name.")
        try { (resolver.openOutputStream(uri, "w") ?: throw IOException()).use { it.write(bytes) } }
        catch (_: Exception) { return tr("exports.save_file.the_file_could_not_be_written_completely",
            "The file could not be written completely. Delete it and try again.") }
        val verified = try {
            (resolver.openInputStream(uri) ?: throw IOException()).use {
                IndependentReadbackWitness.matchesBytes(it, bytes)
            }
        } catch (_: Exception) {
            return tr("exports.save_file.the_file_was_written_but_chunks_could",
                "The file was written, but Chunks could not read it back to check it.")
        }
        return if (verified) null else tr("exports.save_file.the_file_does_not_hold_what_was",
            "The file does not hold what was written. Delete it and try again.")
    }

    private fun sizeOf(resolver: ContentResolver, uri: Uri): Long? = try {
        resolver.openableDocumentSize(uri)
    } catch (_: Exception) { null }
}

/** How saving the file with this suggested [name] went. */
@Composable
internal fun SaveFileNotice(name: String, modifier: Modifier = Modifier) {
    DisposableEffect(name) { onDispose { SaveFile.clear(name) } }
    SaveFile.outcome?.takeIf { it.name == name }?.let { Text(it.text, modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The secret of one sign-in form. [typed] is what the person enters now, and the only part a field may show.
 * A saved secret is held apart: the form can use it through [use], but nothing on screen ever reads it. It belongs
 * to the server and account it was saved for, so a form calls [clear] when either is changed.
 */
@Stable
internal class SecretDraft {
    var typed by mutableStateOf("")
        private set
    private var stored by mutableStateOf<String?>(null)
    var replacing by mutableStateOf(false)
        private set

    /** The held secret came with an imported file. It was never saved here. */
    var supplied by mutableStateOf(false)
        private set

    /** A secret that is not shown stands behind this form. */
    val saved: Boolean get() = stored != null
    val isEmpty: Boolean get() = typed.isEmpty() && stored == null

    /** For signing in only, never for text, semantics, saved state, the clipboard or a log. */
    fun use(): String = typed.ifEmpty { stored.orEmpty() }

    fun type(value: String) { typed = value }
    fun useSaved(secret: String) { clear(); stored = secret.takeIf { it.isNotEmpty() } }
    fun useSupplied(secret: String) { useSaved(secret); supplied = saved }
    fun replace() { replacing = true }
    fun keep() { typed = ""; replacing = false }
    /** The server or account changed: a saved secret never goes to another one. What was typed stays. */
    fun moved() { if (stored != null) { stored = null; replacing = false; supplied = false } }
    fun clear() { typed = ""; stored = null; replacing = false; supplied = false }

    override fun toString() = "SecretDraft(private)"
}

/** A secret field that says "Password saved" in place of a saved secret, with Replace and Clear. */
@Composable
internal fun SecretInput(draft: SecretDraft, modifier: Modifier = Modifier, enabled: Boolean = true,
                         /** Null for an ordinary password, so that its field and eye read as other password fields do. */
                         label: String? = null,
                         max: Int = 4096, onGo: (() -> Unit)? = null, onChange: () -> Unit = {}) {
    val name = label ?: tr("common.password", "Password")
    if (draft.saved && !draft.replacing) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(if (draft.supplied) tr("secret_draft.from_file", "{label} from the file", name) else tr("secret_draft.saved", "{label} saved", name), Modifier.testTag(SECRET_SAVED).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleSmall)
            Text(tr("secret_draft.chunks_uses_it_to_sign_in_and", "Chunks uses it to sign in and never shows it."), style = MaterialTheme.typography.bodySmall)
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton({ draft.replace(); onChange() }, place.testTag(SECRET_REPLACE), enabled = enabled) { Text(tr("secret_draft.replace",
                    "Replace")) }
                OutlinedButton({ draft.clear(); onChange() }, place.testTag(SECRET_CLEAR), enabled = enabled) { Text(tr("common.clear",
                    "Clear")) }
            }
        }
        return
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SecurePasswordInput(draft.typed, { draft.type(it.take(max)); onChange() }, modifier, enabled, label, onGo)
        if (draft.saved) TextButton({ draft.keep(); onChange() }, Modifier.heightIn(min = 48.dp).testTag(SECRET_KEEP), enabled = enabled) {
            Text(if (draft.supplied) tr("secret_draft.keep_the_one_from_the_file", "Keep the one from the file")
                else tr("secret_draft.keep_the_saved_one", "Keep the saved one")) }
    }
}

internal const val SECRET_SAVED = "chunks.secret.saved"
internal const val SECRET_REPLACE = "chunks.secret.replace"
internal const val SECRET_CLEAR = "chunks.secret.clear"
internal const val SECRET_KEEP = "chunks.secret.keep"

package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.privacy.rememberDisclosureGate
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import org.json.JSONArray
import org.json.JSONObject

/** The sign-in that a file holds for one client. Each half can be missing. */
internal data class PortableSignIn(val username: String? = null, val secret: String? = null) {
    val isEmpty get() = username == null && secret == null
    /** Nothing that this client can ask for is missing, so nobody has to type anything before a check. */
    fun completes(client: RemoteBackendKind) = secret != null && (username != null || SignInField.USERNAME !in SignInField.of(client))
    override fun toString() = "PortableSignIn(private)"

    companion object {
        /** Stands for a secret in everything that is shown before the file is written. */
        const val MASK = "••••••••"
        fun secretField(client: RemoteBackendKind) = SignInField.of(client).first { it == SignInField.PASSWORD || it == SignInField.RPC_SECRET }
        fun validName(value: String) = value.length in 1..512 && value == value.trim() && value.none(Char::isISOControl)
        fun validSecret(value: String) = value.length in 1..4096 && value.none(Char::isISOControl)

        /** The optional sign-in members of one client in a file. Throws for a value that no client can have. */
        fun read(client: RemoteBackendKind, row: JSONObject): PortableSignIn? {
            fun text(field: SignInField, valid: (String) -> Boolean) =
                if (field in SignInField.of(client) && row.has(field.key)) (row.get(field.key) as String).also { require(valid(it)) } else null
            return PortableSignIn(text(SignInField.USERNAME, ::validName), text(secretField(client), ::validSecret)).takeUnless { it.isEmpty }
        }

        fun members(client: RemoteBackendKind) =
            SignInField.of(client).filter { it != SignInField.DAEMON }.mapTo(mutableSetOf("client", "label", "address")) { it.key }
    }
}

/** The saved sign-ins, for the one file in which a person may put them. Screens get [account], never a secret. */
internal class PortableSignIns(private val saved: (id: String) -> RemoteCredentials?) {
    class Account(val username: String?, val hasSecret: Boolean)

    fun account(id: String): Account? = saved(id)?.let {
        Account(it.username.takeIf(PortableSignIn::validName), PortableSignIn.validSecret(it.password)) }

    /** Puts the chosen secrets where the reviewed document has a mask. Null when one is not saved any more. */
    fun fill(setup: JSONObject, ids: List<String?>): JSONObject? {
        val rows = setup.getJSONArray("profiles")
        if (rows.length() != ids.size) return null
        ids.forEachIndexed { index, id ->
            if (id == null) return@forEachIndexed
            val row = rows.getJSONObject(index)
            val key = PortableSignIn.secretField(RemoteBackendKind.entries.single { PortableSetup.clientKey(it) == row.get("client") }).key
            val secret = saved(id)?.password?.takeIf(PortableSignIn::validSecret)
            if (row.opt(key) != PortableSignIn.MASK || secret == null) return null
            row.put(key, secret)
        }
        return setup
    }

    override fun toString() = "PortableSignIns(private)"
}

internal val LocalSetupSignIn = staticCompositionLocalOf<SetupSignIn?> { null }

/** One client whose saved sign-in can go into the file. */
internal class SignInExportRow(val id: String, val client: RemoteBackendKind, val name: String, val account: PortableSignIns.Account)

/** What goes into this one export: user names unless left out, secrets only when asked for. It is never saved. */
internal class SignInExport {
    var withoutName by mutableStateOf(emptySet<String>())
    var withSecret by mutableStateOf(emptySet<String>())

    /** What the review shows and the file gets, with a mask for each secret. */
    fun reviewed(row: SignInExportRow) = PortableSignIn(row.account.username.takeIf { row.id !in withoutName },
        PortableSignIn.MASK.takeIf { row.account.hasSecret && row.id in withSecret }).takeUnless { it.isEmpty }
}

@Composable
internal fun SignInExportChoices(rows: List<SignInExportRow>, state: SignInExport, enabled: Boolean, onChange: () -> Unit = {}) {
    val names = rows.filter { it.account.username != null }.map { it.id }.toSet()
    val secrets = rows.filter { it.account.hasSecret }.map { it.id }.toSet()
    if (names.isEmpty() && secrets.isEmpty()) return
    fun name(ids: Set<String>, on: Boolean) { state.withoutName = if (on) state.withoutName - ids else state.withoutName + ids; onChange() }
    fun secret(ids: Set<String>, on: Boolean) { state.withSecret = if (on) state.withSecret + ids else state.withSecret - ids; onChange() }
    Column(Modifier.fillMaxWidth().testTag(TAG), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (names.size > 1) Choice(tr("portable_sign_ins.all_names", "All usernames"), "$TAG.names", names.none { it in state.withoutName }, enabled) { name(names, it) }
        if (secrets.size > 1) Choice(tr("portable_sign_ins.all_secrets", "All passwords and secrets, as readable text"), "$TAG.secrets",
            state.withSecret.containsAll(secrets), enabled) { secret(secrets, it) }
        rows.forEach { row ->
            row.account.username?.let { value ->
                Choice(tr("portable_sign_ins.name_of", "{client}: username {name}", row.name, value), "$TAG.name.${row.name}", row.id !in state.withoutName, enabled) {
                    name(setOf(row.id), it) } }
            if (row.account.hasSecret) Choice(tr("portable_sign_ins.secret_of", "{client}: {field}, as readable text", row.name,
                PortableSignIn.secretField(row.client).label), "$TAG.secret.${row.name}", row.id in state.withSecret, enabled) { secret(setOf(row.id), it) }
        }
        if (secrets.any { it in state.withSecret }) Text(tr("portable_sign_ins.warning",
            "The chosen passwords and secrets will be readable in the file. Anyone who has it may be able to sign in as you, and copies in " +
            "shared folders, cloud storage, chats or the clipboard can stay there. They are hidden in this review."),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun Choice(text: String, tag: String, on: Boolean, enabled: Boolean, change: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag).toggleable(on, enabled = enabled, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox("PortableSignIns.1", on, null, enabled = enabled)
        Text(text, Modifier.weight(1f))
    }

/**
 * Runs [action][rememberPlaintextGate] at once for a file without secrets. With secrets it warns every time, and then Android asks
 * for the fingerprint, face or screen lock, as it does before a recovery file.
 */
@Composable
internal fun rememberPlaintextGate(): (secrets: Int, action: () -> Unit) -> Unit {
    var asked by remember { mutableStateOf<Pair<Int, () -> Unit>?>(null) }
    val confirm = rememberDisclosureGate()
    asked?.let { (secrets, action) ->
        ReviewableAlertDialog(onDismissRequest = { asked = null }, modifier = Modifier.testTag("$TAG.warning"),
            title = { Text(tr("portable_sign_ins.warning_title", "Include readable passwords?")) },
            text = { Text(tr("portable_sign_ins.warning_text",
                "{count} passwords or secrets will be readable text. Anyone who gets this copy may be able to sign in and act as you. Copies that are " +
                "shared, synchronized to a cloud or left on the clipboard can stay there, and Chunks cannot remove them. If one gets out, change the " +
                "passwords on the servers.", secrets)) },
            confirmButton = { TextButton({ asked = null; confirm(tr("portable_sign_ins.confirm_title", "Include saved passwords in a file"), action) },
                Modifier.heightIn(min = 48.dp).testTag("$TAG.include")) { Text(tr("portable_sign_ins.include", "Include them")) } },
            dismissButton = { TextButton({ asked = null }, Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) } })
    }
    return { secrets, action -> if (secrets == 0) action() else asked = secrets to action }
}

/** Says what a file holds for this client, without showing the secret. */
@Composable
internal fun SuppliedSignInText(client: RemoteBackendKind, signIn: PortableSignIn?) {
    if (signIn == null) return
    Text(listOfNotNull(signIn.username?.let { tr("portable_sign_ins.has_name", "Username in the file: {name}", it) },
        signIn.secret?.let { tr("portable_sign_ins.has_secret", "{field} in the file, hidden here", PortableSignIn.secretField(client).label) }).joinToString("\n"),
        style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun SuppliedSignInsNote(setup: PortableSetup.Parsed.Ok) {
    if (setup.signIns.values.any { it.secret != null }) Text(tr("portable_sign_ins.file_warning",
        "This file holds passwords or secrets as readable text. Anyone with a copy can use them, so delete the copies you do not need. Chunks " +
        "sends a sign-in only to the address shown with it, and only when you press a button that checks it."),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

/** Names of files that hold readable secrets, so that a person can tell them apart. */
internal fun signInFileName(name: String, secrets: Int) = if (secrets == 0) name else name.removeSuffix(".json") + SIGN_IN_SUFFIX + ".json"

/** A receiving app reads a shared file soon after it opens. Copies with secrets do not stay in the private cache after that. */
internal fun retireSharedSignIns(context: Context, olderThanMillis: Long = 60 * 60_000L, now: Long = System.currentTimeMillis()) {
    OwnedDiagnosticExportProvider.folder(context).listFiles { file -> "$SIGN_IN_SUFFIX-" in file.name && now - file.lastModified() >= olderThanMillis }
        ?.forEach { it.delete() }
}

private const val SIGN_IN_SUFFIX = "-with-passwords"
private const val TAG = "portable.sign_ins"

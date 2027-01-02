package io.github.gamesbyian.chunks

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.rpc.RemoteProviderCatalog
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import java.io.IOException
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.userauth.UserAuthException

/** The separate things a connection to a client's files has to get past. Each is said only once it was observed. */
internal enum class FileAccessStep {
    /** The server answered and its host key has the fingerprint the person entered. Nothing secret was sent before this. */
    SERVER,
    /** The server accepted the account and password. */
    SIGN_IN,
    /** The folder could be listed as that account. */
    FOLDER,
    /** A finished transfer's pieces match there. */
    FILES,
    /** The folder is stored on this device. */
    SAVED;

    fun running() = when (this) {
        SERVER -> tr("file_access_steps.server_running", "Connecting and checking the server’s identity…")
        SIGN_IN -> tr("file_access_steps.sign_in_running", "Signing in…")
        FOLDER -> tr("file_access_steps.folder_running", "Opening the folder…")
        FILES -> tr("file_access_steps.files_running", "Comparing files with a finished transfer…")
        SAVED -> tr("file_access_steps.saved_running", "Saving…")
    }

    fun done() = when (this) {
        SERVER -> tr("file_access_steps.server_identity_confirmed", "Server identity confirmed")
        SIGN_IN -> tr("file_access_steps.sign_in_done", "Password accepted")
        FOLDER -> tr("file_access_steps.folder_done", "Folder can be searched")
        FILES -> tr("file_access_steps.files_done", "Files match")
        SAVED -> tr("file_access_steps.saved_done", "Saved on this device")
    }

    fun failed() = when (this) {
        SERVER -> tr("file_access_steps.server_failed", "No verified connection; the password was not sent")
        SIGN_IN -> tr("file_access_steps.sign_in_failed", "Not signed in")
        FOLDER -> tr("file_access_steps.folder_failed", "The folder could not be searched")
        FILES -> tr("file_access_steps.files_failed", "The files could not be confirmed")
        SAVED -> tr("file_access_steps.saved_failed", "Not saved")
    }
}

/** How far one attempt has come. [at] is under way, or is where it stopped when [failed]. */
internal data class FileAccessAttempt(val done: List<FileAccessStep> = emptyList(), val at: FileAccessStep? = null, val failed: Boolean = false) {
    fun past(step: FileAccessStep, next: FileAccessStep?) = FileAccessAttempt(if (step in done) done else done + step, next)
    fun stopped() = copy(failed = at != null)
}

/** Why a server's folder cannot be used, and at which step that was seen. */
internal class FileAccessRefusal(val step: FileAccessStep, val why: String, /** The server said no to this account or password. */
                                 val signIn: Boolean = false)

/** Puts an SSH failure at [step] into words that say only what was observed. */
internal fun fileAccessRefusal(step: FileAccessStep, place: SftpReadPlace, failure: Exception): FileAccessRefusal {
    val address = "${place.host}:${place.port}"
    val causes = generateSequence<Throwable>(failure) { it.cause }.take(8).toList()
    return when {
        causes.any { it is SSHException && it.disconnectReason == DisconnectReason.HOST_KEY_NOT_VERIFIABLE } ->
            FileAccessRefusal(FileAccessStep.SERVER, tr("file_access_steps.other_host_key",
                "{address} showed a different host key than the fingerprint entered, so the password was not sent. A server can have " +
                "several keys: use the ED25519 fingerprint if there is a choice, and check the server name.", address))
        causes.any { it is UserAuthException } -> FileAccessRefusal(FileAccessStep.SIGN_IN, tr("file_access_steps.refused",
            "{address} did not accept this password for {account}. Check that it is the SSH or SFTP password.", address, place.user), signIn = true)
        step == FileAccessStep.SERVER && causes.any { it is java.net.UnknownHostException } -> FileAccessRefusal(step, tr("file_access_steps.unknown_host",
            "The server name {host} could not be found. Check it and your connection.", place.host))
        step == FileAccessStep.SERVER -> FileAccessRefusal(step, tr("file_access_steps.no_answer",
            "{address} could not be reached over SSH. Check the server, the port and your connection, then try again.", address))
        step == FileAccessStep.SIGN_IN -> FileAccessRefusal(step, tr("file_access_steps.sign_in_unknown",
            "The connection ended before {address} answered the sign-in, so it is not known whether the password is right. Try again.", address))
        failure is MappedTree.Refused -> FileAccessRefusal(step, failure.message)
        causes.any { it is SFTPException && it.statusCode == Response.StatusCode.PERMISSION_DENIED } -> FileAccessRefusal(step,
            tr("file_access_steps.no_permission", "The password was accepted, but {account} may not list {folder}.", place.user, place.root))
        causes.any { it is SFTPException && it.statusCode == Response.StatusCode.NO_SUCH_FILE } -> FileAccessRefusal(step,
            tr("file_access_steps.no_folder", "The password was accepted, but {folder} does not exist over SFTP. Check the folder.", place.root))
        else -> FileAccessRefusal(step, tr("file_access_steps.folder_unknown",
            "The password was accepted, but {folder} could not be listed. Try again.", place.root))
    }
}

/**
 * Visits a signed-in SFTP folder once, on its own connection, and reads one directory entry. This is what a moved-file
 * search needs: an exact folder that can be listed. Blocking; call off the main thread.
 */
internal fun visitSftpFolder(route: String, current: () -> Boolean = { true }, seen: (FileAccessStep) -> Unit): FileAccessRefusal? {
    val place = SftpReadRoutes.place(route)
    var step = FileAccessStep.SERVER
    fun reached(done: FileAccessStep, next: FileAccessStep) { if (step == done) { seen(done); step = next } }
    val access = SftpReadRoutes.recoveryAccess(route, atLogin = { reached(FileAccessStep.SERVER, FileAccessStep.SIGN_IN) },
        loggedIn = { reached(FileAccessStep.SIGN_IN, FileAccessStep.FOLDER) })
    if (place == null || access == null) return FileAccessRefusal(FileAccessStep.SIGN_IN, tr("common.sign_in_first", "Sign in first"))
    return try {
        access.tree.use { tree ->
            val root = tree.root() ?: throw MappedTree.Refused(tr("file_access_steps.not_a_folder",
                "{folder} is not a folder on this server.", place.root))
            // One entry is enough to know that the folder can be listed.
            try { tree.children(root, 1) { if (!current()) throw IOException("ended") } } catch (_: MappedTree.Limit) { }
            seen(FileAccessStep.FOLDER)
            null
        }
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        fileAccessRefusal(step, place, failure)
    }
}

/** The steps of the running or last attempt and its words, beside the button that started it. */
@Composable
internal fun FileAccessProgress(access: FileAccessState) {
    DisposableEffect(access) { access.shownBeside++; onDispose { access.shownBeside-- } }
    FileAccessLines(access)
}

@Composable
internal fun FileAccessLines(access: FileAccessState) {
    val attempt = access.attempt
    val status = if (access.busy && attempt == null) tr("common.checking", "Checking…") else access.status
    if (attempt == null && status == null) return
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        attempt?.done?.forEach { Text("✓ " + it.done(), style = MaterialTheme.typography.bodySmall) }
        attempt?.at?.let {
            if (attempt.failed) Text("✗ " + it.failed(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            else Text("… " + it.running(), style = MaterialTheme.typography.bodySmall)
        }
        status?.let { Text(it, Modifier.testTag("$REMOTE_PATHS_TAG.status"), style = MaterialTheme.typography.bodySmall) }
    }
}

/** Opens one reviewed help page in a browser. Nothing about the account or the transfer goes with it. */
@Composable
internal fun ProviderPage(label: String, address: String) {
    val context = LocalContext.current
    var unavailable by remember(address) { mutableStateOf(false) }
    TextButton(onClick = {
        unavailable = try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE))
            false
        } catch (_: ActivityNotFoundException) { true } catch (_: SecurityException) { true }
    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("$label ↗") }
    if (unavailable) Text(tr("file_access_steps.no_browser", "No browser is available. The page is {address}", address),
        style = MaterialTheme.typography.bodySmall)
}

/** Which password SFTP needs and where the provider shows it. */
@Composable
internal fun SftpPasswordHelp(provider: RemoteProviderCatalog.Provider?) {
    val help = provider?.files?.sftp
    Text(help?.password ?: tr("file_access_steps.any_provider",
        "Use the SSH or SFTP user name and password from your provider or server. They can differ from this client’s own."),
        style = MaterialTheme.typography.bodySmall)
    if (help != null) Column {
        help.portal?.let { ProviderPage(tr("file_access_steps.portal", "Open {provider}’s client area", provider.name), it) }
        ProviderPage(tr("file_access_steps.instructions", "{provider}’s SSH instructions", provider.name), help.instructions)
    }
}

/** How to learn a server's fingerprint from somewhere other than this connection. */
@Composable
internal fun FingerprintHelp() {
    var open by remember { mutableStateOf(false) }
    AboutToggle(tr("file_access_steps.fingerprint", "the host fingerprint"), open) { open = !open }
    if (open) Text(tr("file_access_steps.fingerprint_help",
        "The fingerprint proves that this is your server before your password is sent. Ask your provider’s support for the SHA256 " +
        "fingerprint of the server’s ED25519 host key. If you already sign in to this server from a computer you trust, " +
        "run there: ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub and copy the part that begins with SHA256:."),
        style = MaterialTheme.typography.bodySmall)
}

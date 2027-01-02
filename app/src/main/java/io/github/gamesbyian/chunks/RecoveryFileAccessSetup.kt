package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.rpc.RemoteProviderCatalog
import io.github.gamesbyian.chunks.storage.SftpReadPlace

internal class RecoverySetupFooter {
    class Action(val label: String, val enabled: Boolean, val testModifier: Modifier, val run: () -> Unit)
    var action by mutableStateOf<Action?>(null)
}

internal val LocalRecoverySetupFooter = compositionLocalOf<RecoverySetupFooter?> { null }

/** The recovery window keeps the single current setup action visible while its fields and help scroll. */
@Composable
internal fun RecoverySetupAction(label: String, enabled: Boolean, testModifier: Modifier = Modifier, connect: () -> Unit) {
    val footer = LocalRecoverySetupFooter.current
    if (footer == null) {
        OutlinedButton(connect, enabled = enabled, modifier = testModifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(label) }
    } else {
        val liveConnect by rememberUpdatedState(connect)
        val action = remember(footer, label, enabled, testModifier) {
            RecoverySetupFooter.Action(label, enabled, testModifier) { liveConnect() }
        }
        DisposableEffect(footer, action) {
            footer.action = action
            onDispose { if (footer.action === action) footer.action = null }
        }
    }
}

/** Only use a single consistent saved identity on the exact documented server, port and account of this client. */
internal fun savedSftpIdentity(
    saved: List<RemotePathRule>, suggested: SeedboxFileAccess.Companion.Sftp?, root: String
): SftpReadPlace? {
    if (suggested == null || suggested.needsPort) return null
    return saved.mapNotNull { rule ->
        val previous = SftpReadRoutes.place(rule.treeUri) ?: return@mapNotNull null
        val candidate = SftpReadPlace.of(suggested.server, suggested.user, previous.pin, root) ?: return@mapNotNull null
        candidate.takeIf { it.host == previous.host && it.port == previous.port && it.user == previous.user }
    }.distinct().singleOrNull()
}

@Composable
internal fun RecoveryFileAccessSetup(
    root: String, enabled: Boolean, provider: RemoteProviderCatalog.Provider?,
    suggested: SeedboxFileAccess.Companion.Sftp?, trusted: SftpReadPlace?, offered: (() -> String?)?,
    keep: Boolean, chooseKeep: (Boolean) -> Unit, access: FileAccessState, current: () -> Boolean,
    connect: (String, String) -> Unit
) {
    var advanced by remember(suggested, trusted, root) { mutableStateOf(false) }
    val refusedServer = access.attempt?.let { it.failed && it.at == FileAccessStep.SERVER } == true
    if (trusted == null || refusedServer || advanced) {
        ConfirmRecoveryServer(provider, suggested, refusedServer, current)
        DisclosureHeading(tr("recovery_file_access.advanced", "Advanced manual setup"), advanced) { advanced = !advanced }
        if (advanced) SftpReadSetup(root, enabled, null, suggested = suggested, opened = true, brief = true,
            action = tr("recovery_file_access.connect_and_search", "Connect and search"),
            passwordHelp = { RecoveryPasswordHelp(provider) },
            beforeAction = { KeepPasswordChoice(keep, enabled, chooseKeep) },
            savedSignIn = offered, test = connect)
    } else {
        val password = remember(trusted) { SecretDraft() }
        var useSaved by remember(trusted, offered != null) { mutableStateOf(offered != null) }
        Text(tr("recovery_file_access.verified_server", "Chunks has a saved identity for this server."),
            style = MaterialTheme.typography.bodySmall)
        if (useSaved) Text(tr("recovery_file_access.use_saved_sign_in_now",
            "Use your saved sign-in to connect and search."), style = MaterialTheme.typography.bodySmall)
        else SecretInput(password, Modifier.testTag("$REMOTE_PATHS_TAG.sftp.password"), enabled,
            tr("recovery_file_access.file_access_password", "File access password"), 512)
        RecoverySetupAction(tr("recovery_file_access.connect_and_search", "Connect and search"),
            enabled && (useSaved || !password.isEmpty), Modifier.testTag("$REMOTE_PATHS_TAG.sftp.test")) {
            if (!current()) return@RecoverySetupAction
            val value = if (useSaved) offered?.invoke().orEmpty() else password.use()
            useSaved = false
            password.clear()
            val route = SftpReadRoutes.encode(trusted)
            if (SftpReadRoutes.signIn(route, value)) connect(route, value)
        }
        if (useSaved) TextButton(onClick = { useSaved = false }, enabled = enabled) {
            Text(tr("file_access_editor.use_a_different_password", "Use a different password"))
        } else RecoveryPasswordHelp(provider)
        KeepPasswordChoice(keep, enabled, chooseKeep)
    }
    FileAccessProgress(access)
}

@Composable
private fun ConfirmRecoveryServer(provider: RemoteProviderCatalog.Provider?, suggested: SeedboxFileAccess.Companion.Sftp?,
                                  refusedServer: Boolean, current: () -> Boolean) {
    Text(tr("recovery_file_access.confirm_server", "Confirm this is your server"), style = MaterialTheme.typography.titleSmall)
    Text(if (refusedServer) tr("recovery_file_access.server_check_failed",
        "Chunks could not confirm the server’s identity. Check the connection or get the current identity from support.")
    else tr("recovery_file_access.server_check_required",
        "Chunks needs a trusted way to recognize your file server before it can send a password. Ask your provider or server administrator for its identity."))
    if (provider?.id == "seedhost") {
        ProviderPage(tr("recovery_file_access.open_seedhost_support", "Contact SeedHost support"),
            "https://www.seedhost.eu/client-area/submitticket.php")
        Text(tr("recovery_file_access.seedhost_password_page",
            "The password page provides your sign-in details. Contact support for the server identity."),
            style = MaterialTheme.typography.bodySmall)
    } else provider?.files?.sftp?.portal?.let {
        ProviderPage(tr("file_access_steps.portal", "Open {provider}’s client area", provider.name), it)
    }
    if (suggested != null) {
        val clipboard = rememberInformationClipboard(suggested.server, sensitive = true, authorized = current)
        val request = tr("recovery_file_access.server_identity_request",
            "What is the SHA256 fingerprint of the ED25519 SSH host key for my file server at {server}? I need it to confirm the server’s identity.",
            suggested.server)
        TextButton(onClick = { clipboard.copy(request) }) {
            Text(tr("recovery_file_access.copy_support_request", "Copy what to ask support"))
        }
    }
}

@Composable
internal fun RecoveryPasswordHelp(provider: RemoteProviderCatalog.Provider?) {
    var show by remember(provider?.id) { mutableStateOf(false) }
    DisclosureHeading(tr("recovery_file_access.where_password", "Where do I find my password?"), show) { show = !show }
    if (!show) return
    if (provider?.id == "seedhost") {
        Text(tr("recovery_file_access.seedhost_file_access_password",
            "Open My Services, choose your service, then open Information. Use the password under FTP & SSH details.",
        ), style = MaterialTheme.typography.bodySmall)
        ProviderPage(tr("recovery_file_access.open_seedhost_services", "Open SeedHost My Services"),
            "https://www.seedhost.eu/client-area/clientarea.php?action=services")
    } else SftpPasswordHelp(provider)
}

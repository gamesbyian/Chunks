package io.github.gamesbyian.chunks.privacy

import android.app.Activity
import android.os.Build
import android.content.Context
import android.content.ContextWrapper
import android.os.CancellationSignal
import io.github.gamesbyian.chunks.LocalEngineService
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.selection.toggleable
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.ChunksSwitch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

private data class Android10CredentialChallenge(
    val ticket: TransferPrivacySession.Ticket,
    val originalMode: TransferLockMode,
    val requested: PrivacyPolicyEdit?
)

/** One change to a scope's lock. Each needs its own fresh Android authentication while the lock is on. */
internal sealed interface PrivacyPolicyEdit {
    data class Mode(val mode: TransferLockMode) : PrivacyPolicyEdit
    data class Method(val method: TransferUnlockMethod) : PrivacyPolicyEdit
    data class ConfirmSensitive(val on: Boolean) : PrivacyPolicyEdit
}

internal fun Context.activityOrNull(): Activity? {
    var here: Context? = this
    repeat(8) {
        if (here is Activity) return here as Activity
        here = (here as? ContextWrapper)?.baseContext
    }
    return null
}

/**
 * These wrappers deliberately have separate scopes and UI captions. An OS
 * authentication grants only the exact scope whose ticket was verified.
 * Local/remote engine lifecycles are NEVER tied to this Compose gate.
 */
@Composable
internal fun LocalTransferPrivacyGate(
    scope: String,
    onBack: () -> Unit = {},
    /** True when [content] places [LocalPrivacyControls] in its own Options area. */
    controlsInContent: Boolean = false,
    content: @Composable () -> Unit
) {
    TransferPrivacyGate(scope, onBack, tr("common.transfers_on_this_device", "Transfers on this device"), tr("privacy.local_transfer_privacy_gate.transfers_on_this_device",
        "transfers on this device"),
        redactLocalService = true, controlsInContent = controlsInContent, content = content)
}

@Composable
internal fun RemoteTransferPrivacyGate(
    scope: String,
    onBack: () -> Unit,
    controlsInContent: Boolean = false,
    content: @Composable () -> Unit
) {
    TransferPrivacyGate(scope, onBack, "rTorrent profile", "rTorrent profile",
        redactLocalService = false, controlsInContent = controlsInContent, content = content)
}

/**
 * A typed Transmission/qBittorrent/Deluge client's own gate, for the exact
 * client principal's privacy scope (`CombinedReadOnlyProtocolAdmission.privacyScope`).
 * Same lock modes, OS authentication and secure-window rules as Local and rTorrent;
 * unlocking it grants only that one client.
 */
@Composable
internal fun ProtocolTransferPrivacyGate(
    scope: String,
    clientKind: String,
    onBack: () -> Unit,
    controlsInContent: Boolean = false,
    /** See [TransferPrivacyGate]: false when the host calls [TransferPrivacySession.onExit] itself. */
    exitOnDispose: Boolean = true,
    content: @Composable () -> Unit
) {
    TransferPrivacyGate(scope, onBack, tr("privacy.local_transfer_privacy_gate.client", "{clientKind} client", clientKind), tr("privacy.local_transfer_privacy_gate.client",
        "{clientKind} client",
        clientKind),
        redactLocalService = false, controlsInContent = controlsInContent,
        exitOnDispose = exitOnDispose, content = content)
}

/**
 * The unlocked gate's Privacy & authentication controls, provided to content
 * that hosts them in its Options area instead of a row pinned above every
 * screen (UX: Options contains Privacy and authentication). Null outside a
 * hosting gate. The controls and their authentication rules are unchanged.
 */
internal val LocalPrivacyControls =
    androidx.compose.runtime.compositionLocalOf<(@Composable () -> Unit)?> { null }

/** The lock scope of the gate around this content, for [confirmSensitiveAction]. Null outside a single client's gate. */
internal val LocalPrivacyScope = androidx.compose.runtime.compositionLocalOf<String?> { null }

/** Never composes protected content while a scope is locked. */
@Composable
private fun TransferPrivacyGate(
    scope: String,
    onBack: () -> Unit,
    lockedTitle: String,
    subject: String,
    redactLocalService: Boolean,
    controlsInContent: Boolean = false,
    /**
     * False when the host owns route exit (a gate row in a lazy list is disposed by scrolling
     * or by opening Details, neither of which leaves the protected route).
     */
    exitOnDispose: Boolean = true,
    content: @Composable () -> Unit
) {
    // The same route slot can switch exact principals without unmounting. All transient
    // authentication state, launchers, notices and settings UI must belong to the scope,
    // not just the saved policy mode. Disposal cancels the previous scope's own tickets.
    androidx.compose.runtime.key(scope) {
        ScopedTransferPrivacyGate(
            scope, onBack, lockedTitle, subject, redactLocalService,
            controlsInContent, exitOnDispose, content)
    }
}

@Composable
private fun ScopedTransferPrivacyGate(
    scope: String,
    onBack: () -> Unit,
    lockedTitle: String,
    subject: String,
    redactLocalService: Boolean,
    controlsInContent: Boolean,
    /**
     * False when the host owns route exit (a gate row in a lazy list is disposed by scrolling
     * or by opening Details, neither of which leaves the protected route).
     */
    exitOnDispose: Boolean,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val store = remember(context) { TransferPrivacyPolicyStore(context) }
    val session = TransferPrivacyRuntime.session

    // Read the durable policy before any protected content, including edits from another surface.
    val saved = remember(scope, store, TransferPrivacyPolicyStore.revision) { store.mode(scope) }
    val policyCurrent = session.configure(scope, saved, authenticatedForChange = false)
    val mode = if (policyCurrent) saved else TransferLockMode.ONCE_PER_PROCESS
    var settingsOpen by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var signal by remember { mutableStateOf<CancellationSignal?>(null) }
    var unlockTicket by remember { mutableStateOf<TransferPrivacySession.Ticket?>(null) }
    var policyTicket by remember { mutableStateOf<TransferPrivacySession.Ticket?>(null) }
    var android10Challenge by remember { mutableStateOf<Android10CredentialChallenge?>(null) }
    val currentSignal by rememberUpdatedState(signal)
    val currentUnlockTicket by rememberUpdatedState(unlockTicket)
    val currentPolicyTicket by rememberUpdatedState(policyTicket)
    val currentAndroid10Challenge by rememberUpdatedState(android10Challenge)

    // Observe grants and foreground changes from the same process owner as Combined.
    @Suppress("UNUSED_VARIABLE")
    val visibilityRevision = TransferPrivacyRuntime.visibilityRevision
    @Suppress("UNUSED_VARIABLE")
    val lifecycleRevision = TransferPrivacyRuntime.lifecycleRevision
    val deviceStillSecure = mode != TransferLockMode.NEVER && activity != null &&
        TransferDeviceAuthenticator.hasSecureLock(activity)
    val sessionMayView = policyCurrent && saved != TransferLockMode.NEVER && deviceStillSecure && session.mayView(scope)
    val visibility = TransferPrivacyVisibility.decide(saved, policyCurrent, deviceStillSecure, sessionMayView)
    SecureWindowFlag.Protect(activity, visibility.needsSecureWindow)
    DisposableEffect(scope, activity) {
        onDispose {
            currentSignal?.cancel()
            currentUnlockTicket?.let { session.onCancelUnlock(it) }
            currentPolicyTicket?.let { session.onCancelPolicyChange(it) }
            currentAndroid10Challenge?.let { challenge ->
                if (challenge.requested == null)
                    session.onCancelUnlock(challenge.ticket)
                else session.onCancelPolicyChange(challenge.ticket)
            }
            // An Android rotation preserves the process's once-per-session
            // grant. An actual exit from the transfer route does not satisfy
            // EVERY_ENTRY on the next visit.
            if (exitOnDispose && activity?.isChangingConfigurations != true) session.onExit(scope)
        }
    }

    /** Saves one authenticated change. False leaves the policy as it was. */
    fun apply(edit: PrivacyPolicyEdit): Boolean {
        val saved = when (edit) {
            is PrivacyPolicyEdit.Mode -> store.setMode(scope, edit.mode, authenticatedForChange = true) &&
                session.configure(scope, edit.mode, authenticatedForChange = true)
            is PrivacyPolicyEdit.Method -> store.setMethod(scope, edit.method, authenticatedForChange = true)
            is PrivacyPolicyEdit.ConfirmSensitive ->
                store.setConfirmsSensitive(scope, edit.on, authenticatedForChange = true)
        }
        if (saved && edit is PrivacyPolicyEdit.Mode) {
            settingsOpen = false
            if (edit.mode != TransferLockMode.NEVER && redactLocalService)
                LocalEngineService.redactActiveNotification(context)
        }
        return saved
    }

    // Android 10's credential confirmation returns via a distinct system
    // Activity. Its prelaunch ticket is invalidated when Chunks backgrounds;
    // after RESULT_OK, require the same scope/policy and issue a NEW ticket
    // in this foreground. This never reuses a stale callback authorization.
    val android10Credential = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { outcome ->
        val challenge = android10Challenge
        android10Challenge = null
        signal = null
        busy = false
        if (challenge != null) {
            if (challenge.requested == null)
                session.onCancelUnlock(challenge.ticket)
            else session.onCancelPolicyChange(challenge.ticket)
            unlockTicket = null
            policyTicket = null
            val successful = outcome.resultCode == Activity.RESULT_OK &&
                mode == challenge.originalMode &&
                store.mode(scope) == challenge.originalMode &&
                activity != null && TransferDeviceAuthenticator.hasSecureLock(activity)
            if (!successful) {
                notice = tr("privacy.local_transfer_privacy_gate.screen_lock_confirmation_was_cancelled_or_expired",
                    "Screen-lock confirmation was cancelled or expired.")
            } else if (challenge.requested == null) {
                val fresh = session.beginUnlock(scope)
                val admitted = fresh != null && session.finishUnlock(fresh, true)
                notice = if (admitted) null else
                    tr("privacy.local_transfer_privacy_gate.chunks_couldnt_confirm_your_unlock_try_again",
                        "Chunks couldn't confirm your unlock. Try again.")
            } else {
                // A foreground-return policy may revoke the earlier view grant.
                // The trusted OS result first restores it, then authorizes one
                // exact requested policy change, never another scope's state.
                if (!session.mayView(scope)) {
                    session.beginUnlock(scope)?.let { session.finishUnlock(it, true) }
                }
                val fresh = session.beginPolicyChange(scope)
                val admitted = fresh != null && session.finishPolicyChange(fresh, true)
                if (admitted && apply(challenge.requested)) {
                    notice = tr("privacy.local_transfer_privacy_gate.privacy_settings_updated_after_screen_lock_confirmation",
                        "Privacy settings updated after screen-lock confirmation.")
                } else {
                    notice = tr("privacy.local_transfer_privacy_gate.privacy_settings_werent_changed_chunks_couldnt_confirm",
                        "Privacy settings weren't changed. Chunks couldn't confirm your screen-lock approval.")
                }
            }
        }
    }

    fun launchAndroid10Credential(
        ticket: TransferPrivacySession.Ticket,
        requested: PrivacyPolicyEdit?
    ) {
        val activityNow = activity
        val confirmation = activityNow?.let {
            TransferDeviceAuthenticator.android10CredentialIntent(
                it, if (requested == null)
                    tr("privacy.local_transfer_privacy_gate.unlock_chunks", "Unlock Chunks {subject}", subject) else tr("privacy.local_transfer_privacy_gate.confirm_chunks_privacy_change",
                        "Confirm Chunks privacy change"))
        }
        if (confirmation == null) {
            if (requested == null) session.onCancelUnlock(ticket)
            else session.onCancelPolicyChange(ticket)
            busy = false
            notice = tr("privacy.local_transfer_privacy_gate.android_couldnt_open_screen_lock_confirmation",
                "Android couldn't open screen-lock confirmation.")
            return
        }
        android10Challenge = Android10CredentialChallenge(ticket, mode, requested)
        busy = true
        notice = null
        try {
            android10Credential.launch(confirmation)
        } catch (_: Exception) {
            android10Challenge = null
            if (requested == null) session.onCancelUnlock(ticket)
            else session.onCancelPolicyChange(ticket)
            unlockTicket = null
            policyTicket = null
            busy = false
            notice = tr("privacy.local_transfer_privacy_gate.android_could_not_start_screen_lock_verification",
                "Android could not start screen-lock verification.")
        }
    }

    fun authenticateUnlock() {
        if (busy || activity == null) return
        val ticket = session.beginUnlock(scope)
        if (ticket == null) {
            notice = tr("privacy.local_transfer_privacy_gate.this_screen_is_already_unlocked_or_an",
                "This screen is already unlocked, or an unlock is in progress.")
            return
        }
        unlockTicket = ticket
        busy = true
        notice = null
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            launchAndroid10Credential(ticket, requested = null)
            return
        }
        signal = TransferDeviceAuthenticator.authenticate(activity,
            tr("privacy.local_transfer_privacy_gate.unlock_chunks", "Unlock Chunks {subject}", subject), store.method(scope)) { success ->
            val authorized = session.finishUnlock(ticket, success)
            unlockTicket = null
            signal = null
            busy = false
            if (!authorized)
                notice = tr("privacy.local_transfer_privacy_gate.device_authentication_cancelled_unavailable_or_expired_t",
                    "Device authentication cancelled, unavailable or expired. Try again.")
        }
    }

    fun change(requested: PrivacyPolicyEdit) {
        if (busy || activity == null) return
        if (mode == TransferLockMode.NEVER) {
            val first = (requested as? PrivacyPolicyEdit.Mode)?.mode ?: return
            if (!TransferDeviceAuthenticator.hasSecureLock(activity)) {
                notice = tr("privacy.local_transfer_privacy_gate.set_up_a_secure_screen_lock_in",
                    "Set up a secure screen lock in Android Settings before enabling protection.")
                return
            }
            val saved = store.setMode(scope, first, authenticatedForChange = false)
            val configured = saved && session.configure(scope, first,
                authenticatedForChange = false)
            if (configured) {
                // Remove stale, clickable foreground-service Stop all actions
                // immediately when protection becomes enabled.
                if (redactLocalService)
                    LocalEngineService.redactActiveNotification(context)
                settingsOpen = false
                notice = null
            } else {
                notice = tr("privacy.local_transfer_privacy_gate.couldnt_save_privacy_protection_this_screen_remains",
                    "Couldn't save privacy protection. This screen remains locked.")
            }
            return
        }
        if (!session.mayView(scope)) {
            notice = tr("privacy.local_transfer_privacy_gate.unlock_this_transfer_screen_before_changing_privacy",
                "Unlock this transfer screen before changing privacy settings.")
            return
        }
        val ticket = session.beginPolicyChange(scope)
        if (ticket == null) {
            notice = tr("privacy.local_transfer_privacy_gate.another_authentication_is_already_pending_try_again",
                "Another authentication is already pending. Try again.")
            return
        }
        busy = true
        policyTicket = ticket
        notice = null
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            launchAndroid10Credential(ticket, requested = requested)
            return
        }
        signal = TransferDeviceAuthenticator.authenticate(activity,
            tr("privacy.local_transfer_privacy_gate.confirm_chunks_privacy_policy_change", "Confirm Chunks privacy policy change"), store.method(scope)) { success ->
            val fresh = session.finishPolicyChange(ticket, success)
            policyTicket = null
            signal = null
            busy = false
            if (fresh && apply(requested)) {
                notice = tr("privacy.local_transfer_privacy_gate.privacy_setting_saved", "Privacy setting saved.")
            } else {
                notice = tr("privacy.local_transfer_privacy_gate.policy_unchanged_fresh_device_authentication_was_not",
                    "Policy unchanged. Fresh device authentication was not verified.")
            }
        }
    }

    if (!visibility.mayShow) {
        Column(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OutlinedButton(onClick = onBack,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("privacy.local_transfer_privacy_gate.back_to_chunks", "Back to Chunks"))
            }
            Text(if (redactLocalService) tr("privacy.local_transfer_privacy_gate.transfers_on_this_device_are_locked",
                "Transfers on this device are locked")
                else tr("privacy.local_transfer_privacy_gate.locked", "{lockedTitle} locked", lockedTitle), style = MaterialTheme.typography.headlineMedium)
            Text(tr("privacy.local_transfer_privacy_gate.your_torrent_names_files_folders_collections_and",
                "Your torrent names, files, folders, Collections and transfer controls are hidden until Android verifies your " +
                "fingerprint, face or device screen lock."))
            OutlinedButton(
                onClick = ::authenticateUnlock, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            ) {
                Text(if (busy) tr("privacy.local_transfer_privacy_gate.authenticating", "Authenticating…")
                    else if (redactLocalService) tr("privacy.local_transfer_privacy_gate.unlock_transfers_on_this_device",
                        "Unlock transfers on this device")
                    else tr("privacy.local_transfer_privacy_gate.unlock", "Unlock {lockedTitle}", lockedTitle.lowercase()))
            }
            if (!deviceStillSecure)
                Text(tr("privacy.local_transfer_privacy_gate.this_device_needs_a_secure_screen_lock",
                    "This device needs a secure screen lock. Set up a PIN, pattern or password in Android Settings, then retry."),
                    color = MaterialTheme.colorScheme.error)
            notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text(if (redactLocalService)
                tr("privacy.local_transfer_privacy_gate.locked_chunks_ui_does_not_pause_or",
                    "Locked Chunks UI does not pause or stop already-running local torrents.")
                else tr("privacy.local_transfer_privacy_gate.this_lock_neither_disconnects_the_nor_stops",
                    "This lock neither disconnects the {detail} nor stops transfers on this device.",
                    (if (subject == "rTorrent profile") tr("common.rtorrent_client", "rTorrent client") else subject)),
                style = MaterialTheme.typography.bodySmall)
        }
    } else {
        val lockNow: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedButton(
                onClick = {
                    session.lockNow(scope)
                    settingsOpen = false
                    notice = null
                },
                enabled = !busy,
                modifier = modifier.heightIn(min = 48.dp)
            ) { Text(tr("privacy.local_transfer_privacy_gate.lock_now", "Lock now")) }
        }
        val settings: @Composable () -> Unit = {
            if (settingsOpen) PrivacyPolicySettings(
                mode, store.method(scope).takeIf { mode != TransferLockMode.NEVER },
                store.confirmsSensitive(scope), subject, redactLocalService, activity, enabled = !busy, change = ::change)
        }
        val privacyButton: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedButton(
                onClick = { settingsOpen = !settingsOpen },
                enabled = !busy,
                modifier = modifier.heightIn(min = 48.dp)
            ) {
                Text(tr("common.privacy_authentication", "Privacy & authentication"))
            }
        }
        Column(Modifier.fillMaxSize()) {
            // Hosted: only contextual security stays on top (Lock now while a
            // policy is active, and any authentication notice).
            if (!controlsInContent || mode != TransferLockMode.NEVER) Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (!controlsInContent) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        privacyButton(Modifier.weight(1f))
                        if (mode != TransferLockMode.NEVER) lockNow(Modifier.weight(1f))
                    }
                    settings()
                    notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                } else {
                    lockNow(Modifier.fillMaxWidth())
                }
            }
            // A Column, not a Box: the connected route passes several
            // siblings (tabs, notices, screen) that must stack, not overlap.
            Column(Modifier.fillMaxWidth().weight(1f)) {
                if (controlsInContent) {
                    val hosted: @Composable () -> Unit = {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            privacyButton(Modifier.fillMaxWidth())
                            settings()
                            // Outcomes of these controls appear where they were used.
                            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                    androidx.compose.runtime.CompositionLocalProvider(
                        LocalPrivacyControls provides hosted, LocalPrivacyScope provides scope) { content() }
                } else androidx.compose.runtime.CompositionLocalProvider(LocalPrivacyScope provides scope) { content() }
            }
        }
    }
}

@Composable
private fun PrivacyPolicySettings(
    mode: TransferLockMode, method: TransferUnlockMethod?, confirmsSensitive: Boolean, subject: String,
    local: Boolean, activity: Activity?, enabled: Boolean, change: (PrivacyPolicyEdit) -> Unit
) {
    Text(if (mode == TransferLockMode.NEVER)
        (if (local) tr("privacy.local_transfer_privacy_gate.privacy_for_transfers_on_this_device_is",
            "Privacy for transfers on this device is off. ") else tr("privacy.local_transfer_privacy_gate.privacy_is_off",
            "{subject} privacy is off. ",
            subject)) +
            tr("privacy.local_transfer_privacy_gate.enabling_it_requires_a_device_screen_lock",
                "Enabling it requires a device screen lock and will immediately hide transfers.")
        else tr("privacy.local_transfer_privacy_gate.current_privacy_mode_every_change_including_disabling",
            "Current privacy mode: {replace}. Every change, including disabling, requires fresh Android authentication.",
            mode.name.replace('_', ' ').lowercase()),
        style = MaterialTheme.typography.bodySmall)
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val secure = activity != null && TransferDeviceAuthenticator.hasSecureLock(activity)
    listOf(
        TransferLockMode.NEVER to tr("privacy.local_transfer_privacy_gate.never_disable", "Never (disable)"),
        TransferLockMode.ONCE_PER_PROCESS to tr("privacy.local_transfer_privacy_gate.once_per_app_process", "Once per app process"),
        TransferLockMode.EACH_FOREGROUND_RETURN to tr("privacy.local_transfer_privacy_gate.on_return_from_background",
            "On return from background"),
        TransferLockMode.AFTER_FIVE_MINUTES_BACKGROUND to tr("privacy.local_transfer_privacy_gate.after_5_minutes_away",
            "After 5 minutes away"),
        TransferLockMode.EVERY_ENTRY to tr("privacy.local_transfer_privacy_gate.every_time_opening_transfers",
            "Every time opening transfers")
    ).filter { it.first != mode }.forEach { (choice, label) ->
        OutlinedButton(onClick = { change(PrivacyPolicyEdit.Mode(choice)) },
            enabled = enabled && (mode != TransferLockMode.NEVER || secure), modifier = touch) { Text(label) }
    }
    if (method == null || activity == null) return
    Row(touch.toggleable(value = confirmsSensitive, enabled = enabled, role = Role.Switch,
        onValueChange = { change(PrivacyPolicyEdit.ConfirmSensitive(it)) }),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("privacy.local_transfer_privacy_gate.ask_again_before_deleting_files_removing_several",
            "Ask again before deleting files, removing several transfers or changing saved logins"), Modifier.weight(1f))
        ChunksSwitch(identity = "confirm-sensitive", checked = confirmsSensitive, onCheckedChange = null, enabled = enabled)
    }
    Text(tr("privacy.local_transfer_privacy_gate.unlock_with", "Unlock with: {methodLabel}", method.label), style = MaterialTheme.typography.bodyMedium)
    val available = remember(activity, TransferPrivacyRuntime.lifecycleRevision) {
        TransferDeviceAuthenticator.availableMethods(activity)
    }
    if (method !in available) Text(tr("privacy.local_transfer_privacy_gate.that_is_not_available_on_this_device",
        "That is not available on this device now, so Android asks for your screen lock."),
        style = MaterialTheme.typography.bodySmall)
    TransferUnlockMethod.entries.filter { it != method && it in available }.forEach { choice ->
        OutlinedButton(onClick = { change(PrivacyPolicyEdit.Method(choice)) }, enabled = enabled, modifier = touch) {
            Text(tr("privacy.local_transfer_privacy_gate.use", "Use {choiceLabel}", choice.label.replaceFirstChar(Char::lowercase)))
        }
    }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
        Text(tr("privacy.local_transfer_privacy_gate.this_android_version_always_asks_for_your",
            "This Android version always asks for your PIN, pattern or password."), style = MaterialTheme.typography.bodySmall)
    else if (TransferUnlockMethod.STRONG_BIOMETRIC_ONLY !in available)
        Text(tr("privacy.local_transfer_privacy_gate.fingerprint_or_face_only_needs_a_strong",
            "Fingerprint or face only needs a strong biometric set up in Android Settings."), style = MaterialTheme.typography.bodySmall)
}

/**
 * Add to one typed client: never composes for an unverifiable client identity (no privacy
 * scope), and otherwise only through that client's own gate. Extracted from `ChunksApp` so the
 * wiring itself is testable (invariant control `protocol-add-ungated`).
 */
@Composable
internal fun GatedProtocolAdd(
    privacyScope: String?,
    clientKind: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    if (privacyScope == null) {
        Text(tr("privacy.local_transfer_privacy_gate.cannot_verify_which_client_this_add_is",
            "Cannot verify which client this Add is for. Reconnect it from Connections."),
            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
        return
    }
    ProtocolTransferPrivacyGate(scope = privacyScope, clientKind = clientKind, onBack = onBack,
        controlsInContent = true, content = content)
}

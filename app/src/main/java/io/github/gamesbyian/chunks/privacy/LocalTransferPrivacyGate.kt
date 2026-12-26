package io.github.gamesbyian.chunks.privacy

import android.app.Activity
import android.os.Build
import android.content.Context
import android.content.ContextWrapper
import android.os.CancellationSignal
import io.github.gamesbyian.chunks.LocalEngineService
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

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
    TransferPrivacyGate(scope, onBack, "Transfers on this device", "transfers on this device",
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
    TransferPrivacyGate(scope, onBack, "$clientKind client", "$clientKind client",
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
    val activity = remember(context) { context.activityOrNull() }
    val store = remember(context) { TransferPrivacyPolicyStore(context) }
    val session = TransferPrivacyRuntime.session

    // Load persisted settings synchronously, BEFORE deciding whether protected
    // content can be composed. The new process session begins locked by default.
    var mode by remember(scope, store) {
        val saved = store.mode(scope)
        val synchronized = session.configure(
            scope, saved, authenticatedForChange = false)
        // If a saved policy and an already-live process gate disagree,
        // a failed configure must NEVER cause a stale opt-out to reveal
        // transfer content. The user must reauthenticate/reconcile.
        mutableStateOf(if (synchronized) saved else TransferLockMode.ONCE_PER_PROCESS)
    }
    var localRevision by remember { mutableIntStateOf(0) }
    val foregroundRevision = TransferPrivacyRuntime.lifecycleRevision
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

    // Read both revisions so a background policy revocation or an auth callback
    // updates the visible gate immediately, without polling or persisted tokens.
    @Suppress("UNUSED_VARIABLE")
    val observedRevisions = foregroundRevision to localRevision
    // Removing Android's secure screen lock cannot leave a previously granted
    // Chunks UI scope visibly unlocked within this process.
    val deviceStillSecure = activity != null &&
        TransferDeviceAuthenticator.hasSecureLock(activity)
    val allowed = mode == TransferLockMode.NEVER ||
        (deviceStillSecure && session.mayView(scope))

    // Capture the mode this effect applied: onDispose must undo exactly that,
    // not re-read state that may already say NEVER after a policy change.
    val secureWindow = mode != TransferLockMode.NEVER
    DisposableEffect(activity, secureWindow) {
        if (secureWindow) SecureWindowFlag.acquire(activity)
        onDispose { if (secureWindow) SecureWindowFlag.release(activity) }
    }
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
            mode = edit.mode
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
                notice = "Screen-lock confirmation was cancelled or expired."
            } else if (challenge.requested == null) {
                val fresh = session.beginUnlock(scope)
                val admitted = fresh != null && session.finishUnlock(fresh, true)
                notice = if (admitted) null else
                    "Chunks couldn't confirm your unlock. Try again."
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
                    notice = "Privacy settings updated after screen-lock confirmation."
                } else {
                    notice = "Privacy settings weren't changed. Chunks couldn't confirm your screen-lock approval."
                }
            }
        }
        localRevision++
    }

    fun launchAndroid10Credential(
        ticket: TransferPrivacySession.Ticket,
        requested: PrivacyPolicyEdit?
    ) {
        val activityNow = activity
        val confirmation = activityNow?.let {
            TransferDeviceAuthenticator.android10CredentialIntent(
                it, if (requested == null)
                    "Unlock Chunks " + subject else "Confirm Chunks privacy change")
        }
        if (confirmation == null) {
            if (requested == null) session.onCancelUnlock(ticket)
            else session.onCancelPolicyChange(ticket)
            busy = false
            notice = "Android couldn't open screen-lock confirmation."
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
            notice = "Android could not start screen-lock verification."
        }
    }

    fun authenticateUnlock() {
        if (busy || activity == null) return
        val ticket = session.beginUnlock(scope)
        if (ticket == null) {
            notice = "This screen is already unlocked, or an unlock is in progress."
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
            "Unlock Chunks " + subject, store.method(scope)) { success ->
            val authorized = session.finishUnlock(ticket, success)
            unlockTicket = null
            signal = null
            busy = false
            localRevision++
            if (!authorized)
                notice = "Device authentication cancelled, unavailable or expired. Try again."
        }
    }

    fun change(requested: PrivacyPolicyEdit) {
        if (busy || activity == null) return
        if (mode == TransferLockMode.NEVER) {
            val first = (requested as? PrivacyPolicyEdit.Mode)?.mode ?: return
            if (!TransferDeviceAuthenticator.hasSecureLock(activity)) {
                notice = "Set up a secure screen lock in Android Settings before enabling protection."
                return
            }
            val saved = store.setMode(scope, first, authenticatedForChange = false)
            val configured = saved && session.configure(scope, first,
                authenticatedForChange = false)
            if (configured) {
                mode = first
                // Remove stale, clickable foreground-service Stop all actions
                // immediately when protection becomes enabled.
                if (redactLocalService)
                    LocalEngineService.redactActiveNotification(context)
                settingsOpen = false
                notice = null
                localRevision++
            } else {
                notice = "Couldn't save privacy protection. This screen remains locked."
            }
            return
        }
        if (!session.mayView(scope)) {
            notice = "Unlock this transfer screen before changing privacy settings."
            return
        }
        val ticket = session.beginPolicyChange(scope)
        if (ticket == null) {
            notice = "Another authentication is already pending. Try again."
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
            "Confirm Chunks privacy policy change", store.method(scope)) { success ->
            val fresh = session.finishPolicyChange(ticket, success)
            policyTicket = null
            signal = null
            busy = false
            if (fresh && apply(requested)) {
                notice = "Privacy setting saved."
            } else {
                notice = "Policy unchanged. Fresh device authentication was not verified."
            }
            localRevision++
        }
    }

    if (!allowed) {
        Column(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OutlinedButton(onClick = onBack,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Back to Chunks")
            }
            Text(if (redactLocalService) "Transfers on this device are locked"
                else lockedTitle + " locked", style = MaterialTheme.typography.headlineMedium)
            Text("Your torrent names, files, folders, Collections and transfer controls " +
                "are hidden until Android verifies your fingerprint, face or device screen lock.")
            OutlinedButton(
                onClick = ::authenticateUnlock, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            ) {
                Text(if (busy) "Authenticating…"
                    else if (redactLocalService) "Unlock transfers on this device"
                    else "Unlock " + lockedTitle.lowercase())
            }
            if (activity == null || !TransferDeviceAuthenticator.hasSecureLock(activity))
                Text("This device needs a secure screen lock. " +
                    "Set up a PIN, pattern or password in Android Settings, then retry.",
                    color = MaterialTheme.colorScheme.error)
            notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text(if (redactLocalService)
                "Locked Chunks UI does not pause or stop already-running local torrents."
                else "This lock neither disconnects the " +
                    (if (subject == "rTorrent profile") "rTorrent client" else subject) +
                    " nor stops transfers on this device.",
                style = MaterialTheme.typography.bodySmall)
        }
    } else {
        val lockNow: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedButton(
                onClick = {
                    session.lockNow(scope)
                    localRevision++
                    settingsOpen = false
                    notice = null
                },
                enabled = !busy,
                modifier = modifier.heightIn(min = 48.dp)
            ) { Text("Lock now") }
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
                Text("Privacy & authentication")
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
        (if (local) "Privacy for transfers on this device is off. " else subject + " privacy is off. ") +
            "Enabling it requires a device screen lock and will immediately hide transfers."
        else "Current privacy mode: " + mode.name.replace('_', ' ').lowercase() +
            ". Every change, including disabling, requires fresh Android authentication.",
        style = MaterialTheme.typography.bodySmall)
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val secure = activity != null && TransferDeviceAuthenticator.hasSecureLock(activity)
    listOf(
        TransferLockMode.NEVER to "Never (disable)",
        TransferLockMode.ONCE_PER_PROCESS to "Once per app process",
        TransferLockMode.EACH_FOREGROUND_RETURN to "On return from background",
        TransferLockMode.AFTER_FIVE_MINUTES_BACKGROUND to "After 5 minutes away",
        TransferLockMode.EVERY_ENTRY to "Every time opening transfers"
    ).filter { it.first != mode }.forEach { (choice, label) ->
        OutlinedButton(onClick = { change(PrivacyPolicyEdit.Mode(choice)) },
            enabled = enabled && (mode != TransferLockMode.NEVER || secure), modifier = touch) { Text(label) }
    }
    if (method == null || activity == null) return
    Row(touch.toggleable(value = confirmsSensitive, enabled = enabled, role = Role.Switch,
        onValueChange = { change(PrivacyPolicyEdit.ConfirmSensitive(it)) }),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Ask again before deleting files, removing several transfers or changing saved logins", Modifier.weight(1f))
        ChunksSwitch(identity = "confirm-sensitive", checked = confirmsSensitive, onCheckedChange = null, enabled = enabled)
    }
    Text("Unlock with: " + method.label, style = MaterialTheme.typography.bodyMedium)
    val available = remember(activity, TransferPrivacyRuntime.lifecycleRevision) {
        TransferDeviceAuthenticator.availableMethods(activity)
    }
    if (method !in available) Text("That is not available on this device now, so Android asks for your screen lock.",
        style = MaterialTheme.typography.bodySmall)
    TransferUnlockMethod.entries.filter { it != method && it in available }.forEach { choice ->
        OutlinedButton(onClick = { change(PrivacyPolicyEdit.Method(choice)) }, enabled = enabled, modifier = touch) {
            Text("Use " + choice.label.replaceFirstChar(Char::lowercase))
        }
    }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
        Text("This Android version always asks for your PIN, pattern or password.", style = MaterialTheme.typography.bodySmall)
    else if (TransferUnlockMethod.STRONG_BIOMETRIC_ONLY !in available)
        Text("Fingerprint or face only needs a strong biometric set up in Android Settings.", style = MaterialTheme.typography.bodySmall)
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
        Text("Cannot verify which client this Add is for. Reconnect it from Connections.",
            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
        return
    }
    ProtocolTransferPrivacyGate(scope = privacyScope, clientKind = clientKind, onBack = onBack,
        controlsInContent = true, content = content)
}

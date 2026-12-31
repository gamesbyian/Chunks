package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import io.github.gamesbyian.chunks.SecurePasswordInput
import io.github.gamesbyian.chunks.WebTraffic
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun AtomDeliveryPanel(selection: AtomDelivery.ReviewedRevision, enabled: Boolean, current: () -> Boolean) {
    val revision = TransferPrivacyPolicyStore.revision
    var open by remember(selection, revision) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(tr("create.atom_delivery_panel.deliver_atom_snapshot_to_webdav", "Deliver Atom snapshot to WebDAV"))
    }
    if (!open) return
    val route = remember { WebTraffic.DAV_ATOM.lease() }
    val app = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val authorized by rememberUpdatedState(current)
    var address by remember { mutableStateOf("") }
    var account by remember { mutableStateOf("") }
    var password by remember(address, account) { mutableStateOf("") }
    var review by remember { mutableStateOf<AtomDelivery?>(null) }
    var verified by remember { mutableStateOf<AtomDelivery.ReviewedRevision?>(null) }
    var busy by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    fun perform(upload: Boolean) {
        val plan = review
        if (busy || !authorized() || upload && (plan == null || attempted)) return
        val place = if (plan == null) WebDavPlace.review(address, account, password) else null
        if (plan == null && place == null) {
            message = tr("create.atom_delivery_panel.check_the_https_folder_address_username_and",
                "Check the HTTPS folder address, username and password.")
            return
        }
        password = ""
        busy = true
        if (upload) attempted = true
        message = if (upload) tr("create.atom_delivery_panel.sending_the_reviewed_snapshot", "Sending the reviewed snapshot…") else tr("create.atom_delivery_panel.checking_webdav", "Checking WebDAV…")
        scope.launch {
            try {
                val job = currentCoroutineContext()
                fun active() = job.isActive && route.current() && open && authorized() && selection.current() &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    TransferPrivacyPolicyStore.revision == revision
                if (plan == null) {
                    review = withContext(Dispatchers.IO) {
                        val inspected = WebDavDelivery(WebTraffic.DAV_ATOM, route).inspect(requireNotNull(place), ::active)
                        AtomDelivery.review(selection, inspected)
                    }
                    message = if (review == null) tr("create.atom_delivery_panel.reload_and_review_the_saved_entries_again",
                        "Reload and review the saved entries again.") else null
                } else {
                    val result = withContext(Dispatchers.IO) { plan.run(app.filesDir.toPath(), upload, ::active) }
                    message = when (result) {
                        AtomDelivery.Result.MATCH -> {
                            attempted = true
                            verified = plan.revision
                            review = null
                            address = ""
                            account = ""
                            null
                        }
                        AtomDelivery.Result.STALE -> tr("create.atom_delivery_panel.review_expired_reload_and_select_the_entries",
                            "Review expired. Reload and select the entries again.")
                        AtomDelivery.Result.UNCONFIRMED -> tr("create.atom_delivery_panel.exact_file_unconfirmed_a_copy_may_exist",
                            "Exact file unconfirmed. A copy may exist. Check again without uploading.")
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = if (plan == null) tr("create.atom_delivery_panel.could_not_confirm_the_collection_re_enter",
                    "Could not confirm the collection. Re-enter credentials to review.")
                    else tr("create.atom_delivery_panel.delivery_unconfirmed_check_the_same_snapshot_and",
                        "Delivery unconfirmed. Check the same snapshot and folder without resending.")
            } finally { busy = false }
        }
    }

    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text(tr("create.atom_delivery_panel.deliver_an_atom_snapshot",
        "Deliver an Atom snapshot")) },
        confirmButton = { TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.close",
            "Close")) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val plan = review
                val delivered = verified
                if (delivered != null) {
                    val filename = delivered.name
                    Text(tr("create.atom_delivery_panel.exact_file_verified_with_your_account_public",
                        "Exact file verified with your account. Public access is still unverified."))
                    Text(filename)
                    val clipboard = rememberInformationClipboard(filename, sensitive = true) {
                        open && authorized() && delivered.current() && TransferPrivacyPolicyStore.revision == revision
                    }
                    OutlinedButton(onClick = { clipboard.copy(filename) }, modifier = button) {
                        Text(tr("create.atom_delivery_panel.copy_snapshot_filename", "Copy snapshot filename"))
                    }
                    HostedAtomPanel(enabled && !busy, delivered, filename) {
                        open && verified === delivered && authorized() && delivered.current() &&
                            TransferPrivacyPolicyStore.revision == revision
                    }
                } else if (plan == null) {
                    Text(tr("create.atom_delivery_panel.choose_a_folder_you_control_checking_sends",
                        "Choose a folder you control. Checking sends your sign-in to this HTTPS address using the WebDAV Atom route. " +
                        "Credentials stay in this dialog."))
                    OutlinedTextField(address, { password = ""; address = it }, enabled = !busy, singleLine = true,
                        label = { Text(tr("common.https_folder_ending_in", "HTTPS folder ending in /")) })
                    OutlinedTextField(account, { password = ""; account = it }, enabled = !busy, singleLine = true,
                        label = { Text(tr("create.atom_delivery_panel.username", "Username")) })
                    SecurePasswordInput(password, { password = it }, enabled = !busy,
                        label = tr("common.password", "Password"))
                    OutlinedButton(onClick = { perform(false) }, enabled = !busy, modifier = button) { Text(tr("common.review_destination",
                        "Review destination")) }
                } else {
                    Text(plan.destination.place.principal)
                    Text(plan.url)
                    val clipboard = rememberInformationClipboard(plan, sensitive = true) {
                        open && authorized() && selection.current() && TransferPrivacyPolicyStore.revision == revision
                    }
                    OutlinedButton(onClick = { clipboard.copy(plan.name) }, modifier = button) {
                        Text(tr("create.atom_delivery_panel.copy_snapshot_filename", "Copy snapshot filename"))
                    }
                    Text(tr("create.atom_delivery_panel.send_public_entries_with_titles_descriptions_dates",
                        "Send {planCount} public entries with titles, descriptions, dates and magnets. Anyone with folder access may " +
                        "keep copies. Revisions create new files. Removing saved entries never withdraws remote copies.",
                        plan.count))
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        if (!attempted) OutlinedButton(onClick = { perform(true) }, enabled = !busy, modifier = place) {
                            Text(tr("create.atom_delivery_panel.create_this_snapshot_once", "Create this snapshot once"))
                        }
                        OutlinedButton(onClick = { perform(false) }, enabled = !busy, modifier = place) {
                            Text(tr("create.atom_delivery_panel.check_existing_file_only", "Check existing file only"))
                        }
                    }
                }
                if (delivered == null && plan != null) AtomWithdrawalPanel(plan.destination, enabled && !busy) {
                    route.current() && open && authorized() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        TransferPrivacyPolicyStore.revision == revision
                }
                message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            }
        })
}

package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.model.LocalReachability
import io.github.gamesbyian.chunks.privacy.TransferPrivacyVisibility
import io.github.gamesbyian.chunks.rememberInformationClipboard
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

private data class LanRoute(val network: Network, val name: String, val address: Inet4Address, val prefix: Int)

private fun localNetworkAllowed(context: Context): Boolean = Build.VERSION.SDK_INT < 37 ||
    context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

/** The current default Wi-Fi/Ethernet network must have one unambiguous private IPv4 address. */
private fun lanRoute(context: Context): LanRoute? {
    if (!localNetworkAllowed(context) || LocalEngineHolder.peerProxySaved(context) ||
        LocalEngineHolder.vpnRequiredSaved(context)) return null
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val network = connectivity.activeNetwork ?: return null
    val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
    if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
        !(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return null
    val properties = connectivity.getLinkProperties(network) ?: return null
    val name = properties.interfaceName ?: return null
    val address = properties.linkAddresses.singleOrNull {
        it.address is Inet4Address && it.address.isSiteLocalAddress && it.prefixLength in 1..30
    } ?: return null
    return LanRoute(network, name, address.address as Inet4Address, address.prefixLength)
}

private fun seedPort(engine: LocalTorrentEngine, seed: CreateSeedCopy.Outcome.Seeding): Int? {
    if (LocalEngineHolder.current() !== engine || seed.infoHash != seed.registration.infoHash) return null
    val row = engine.registeredStatus(seed.registration, readTrackers = false) ?: return null
    if (row.stopped || row.progressPpm != 1_000_000 || row.error != null || row.state != LocalTransferState.SEEDING)
        return null
    val transport = engine.transportStatus() ?: return null
    if (!transport.verified || transport.proxied || !transport.effective.acceptTcp) return null
    return engine.listenPortIfBound()
}

private class TrackerReview(
    val route: LanRoute,
    val invitation: LanSeedTracker.Invitation,
    val seedPort: Int,
    val engine: LocalTorrentEngine,
    val preparedAt: Long,
    /** Starting values for an outside address: what peers and the router last reported. */
    val reported: LocalReachability? = null
) {
    fun from(outside: LanSeedTracker.Outside) = TrackerReview(route, invitation.from(outside), seedPort, engine, preparedAt, reported)
}

private fun reviewTracker(app: Context, seed: CreateSeedCopy.Outcome.Seeding): TrackerReview? {
    return try {
        val route = lanRoute(app) ?: return null
        val engine = LocalEngineHolder.current() ?: return null
        val port = seedPort(engine, seed) ?: return null
        TrackerReview(route, LanSeedTracker.prepare(route.address, route.prefix, port, seed.infoHash),
            port, engine, SystemClock.elapsedRealtime(), engine.reachability(seed.infoHash)?.takeIf { it.listenPort == port })
    } catch (_: RuntimeException) {
        null
    }
}

@Composable
internal fun LanSeedTrackerPanel(seed: CreateSeedCopy.Outcome.Seeding, isCurrent: () -> Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var review by remember { mutableStateOf<TrackerReview?>(null) }
    var active by remember { mutableStateOf<LanSeedTracker?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var permission by remember { mutableStateOf(true) }
    var restrictPeers by remember(review) { mutableStateOf(false) }
    var addresses by remember(review) { mutableStateOf("") }
    var singleReply by remember(review) { mutableStateOf(false) }
    var lastObservation by remember(seed) { mutableStateOf<TrackerReceipt?>(null) }
    var announced by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<AtomicBoolean?>(null) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permission = granted
        if (granted) message = tr("create.lan_seed_tracker_panel.local_network_access_is_allowed_review_the",
            "Local network access is allowed. Review the tracker again.")
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun mayDisclose() = TransferPrivacyVisibility.current(app, activity,
        TransferCollectionStore.LOCAL_ENGINE_SCOPE).mayShow
    fun foreground() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && isCurrent()
    fun stop() {
        pending?.set(false)
        active?.let { session ->
            session.close()
            review?.invitation?.let { endpoint ->
                lastObservation = TrackerReceipt(seed.infoHash, endpoint.addressText, endpoint.trackerPort,
                    java.time.Instant.now(), session.singleReply, session.peerAnnounced, session.spent)
            }
        }
        active = null
        review = null
        announced = false
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                pending?.set(false)
                if (active != null) {
                    stop()
                    message = tr("create.lan_seed_tracker_panel.tracker_stopped_when_chunks_left_the_foreground",
                        "Tracker stopped when Chunks left the foreground. The seed may still be running.")
                }
            }
            if (event == Lifecycle.Event.ON_RESUME && review != null && !mayDisclose()) stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            pending?.set(false)
            active?.close()
        }
    }
    LaunchedEffect(active) {
        val tracker = active ?: return@LaunchedEffect
        while (tracker.isRunning()) {
            announced = tracker.peerAnnounced
            delay(250)
        }
        if (active === tracker) {
            stop()
            message = when {
                tracker.spent && tracker.peerAnnounced -> tr("create.lan_seed_tracker_panel.tracker_stopped_after_one_seed_reply_download",
                    "Tracker stopped after one seed reply. Download and recipient identity are unverified.")
                tracker.spent -> tr("create.lan_seed_tracker_panel.tracker_stopped_after_one_reply_attempt_delivery",
                    "Tracker stopped after one reply attempt. Delivery is uncertain.")
                else -> tr("create.lan_seed_tracker_panel.tracker_stopped_its_invitation_expired_or_the",
                    "Tracker stopped. Its invitation expired or the seed, network or permission changed.")
            }
        }
    }
    if (active == null && review == null) lastObservation?.let { TrackerHistory(it, isCurrent) }
    Text(tr("create.lan_seed_tracker_panel.local_network_tracker", "Local network tracker"), modifier = Modifier.semantics { heading() })
    Text(tr("create.lan_seed_tracker_panel.a_torrent_app_on_the_same_network",
        "A torrent app on the same network can use a temporary link to find this seed. The tracker works for up to 15 minutes while " +
        "this screen is open. Its invitation uses unencrypted HTTP. Share it only with people you trust on this network. The " +
        "underlying torrent is public. Stopping the tracker revokes discovery through this link. Existing peer connections and the " +
        "seed can continue."))
    if (!permission && Build.VERSION.SDK_INT >= 37) OutlinedButton(onClick = {
        if (runCatching { request.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }.isFailure)
            message = tr("create.lan_seed_tracker_panel.open_android_app_settings_to_allow_local",
                "Open Android app settings to allow local network access.")
    }, modifier = button) { Text(tr("common.allow_local_network_access", "Allow local network access")) }
    val reviewed = review
    val tracker = active
    if (reviewed == null) {
        OutlinedButton(onClick = {
            if (!foreground() || !mayDisclose()) {
                message = tr("create.lan_seed_tracker_panel.unlock_transfers_on_this_device_before_reviewing",
                    "Unlock transfers on this device before reviewing a tracker.")
            } else if (!localNetworkAllowed(app)) {
                permission = false
                message = tr("create.lan_seed_tracker_panel.android_local_network_permission_is_required",
                    "Android local network permission is required.")
            } else {
                permission = true
                busy = true
                val authority = AtomicBoolean(true)
                pending = authority
                scope.launch {
                    val next = withContext(Dispatchers.IO) { reviewTracker(app, seed) }
                    if (authority.get() && foreground() && mayDisclose()) {
                        review = next
                        message = if (next == null) tr("create.lan_seed_tracker_panel.a_verified_seed_accepting_tcp_and_a",
                            "A verified seed accepting TCP and a private Wi-Fi or Ethernet address are required. The tracker is " +
                            "unavailable with a peer proxy or VPN.") else null
                    }
                    busy = false
                }
            }
        }, enabled = !busy, modifier = button) { Text(tr("create.lan_seed_tracker_panel.review_local_tracker", "Review local tracker")) }
    } else {
        val invitation = reviewed.invitation
        fun freshReview() = foreground() && review === reviewed && mayDisclose() &&
            SystemClock.elapsedRealtime() - reviewed.preparedAt < LanSeedTracker.LIFETIME_MS
        val sharingOpen = TrackerTimeRemaining(reviewed, tracker)
        val clipboard = rememberInformationClipboard(reviewed, sensitive = true) { freshReview() }
        Text(tr("create.lan_seed_tracker_panel.local_network_only",
            "{routeName} · {addressText}:{trackerPort}{outside, select, yes { · Local network only} other {}}",
            reviewed.route.name, invitation.addressText, invitation.trackerPort, invitation.outside == null))
        invitation.outside?.let { OutsideAddressSummary(it, invitation, reviewed.seedPort) }
        Text(if (tracker == null) tr("create.lan_seed_tracker_panel.tracker_stopped_share_the_invitation_then_return",
            "Tracker stopped. Share the invitation, then return here and start the tracker.")
            else if (tracker.reachedFromInternet) tr("create.lan_seed_tracker_panel.tracker_running_a_peer_on_the_internet",
                "Tracker running · A peer on the internet reached it and got the seed address. Download is unverified.")
            else if (announced && invitation.outside != null) tr("create.lan_seed_tracker_panel.tracker_running_a_peer_requested_the_seed",
                "Tracker running · A peer requested the seed address. Not yet reached from the internet.")
            else if (invitation.outside != null) tr("create.lan_seed_tracker_panel.tracker_running_not_yet_reached_from_the",
                "Tracker running · Not yet reached from the internet.")
            else if (announced) tr("create.lan_seed_tracker_panel.tracker_running_a_peer_requested_the_seed_2",
                "Tracker running · A peer requested the seed address. Download is unverified.")
            else tr("create.lan_seed_tracker_panel.tracker_running_waiting_for_a_peer_on",
                "Tracker running · Waiting for a peer on this network."),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { clipboard.copy(invitation.magnet) }, enabled = sharingOpen && !busy, modifier = place) {
                Text(tr("create.lan_seed_tracker_panel.copy_tracker_invitation", "Copy tracker invitation"))
            }
            OutlinedButton(onClick = { clipboard.copy(invitation.announceUrl) }, enabled = sharingOpen && !busy, modifier = place) {
                Text(tr("create.lan_seed_tracker_panel.copy_announce_url", "Copy announce URL"))
            }
        }
        if (tracker != null) {
            if (restrictPeers) Text(tr("create.lan_seed_tracker_panel.only_accepting_connections_from",
                "Only accepting connections from {addresses}",
                addresses))
            if (tracker.singleReply) Text(tr("create.lan_seed_tracker_panel.stops_after_one_seed_reply_attempt",
                "Stops after one seed reply attempt."))
            if (sharingOpen) LanInvitationQr(invitation) { tracker.isRunning() && freshReview() }
            OutlinedButton(onClick = {
                stop()
                message = tr("create.lan_seed_tracker_panel.tracker_stopped_and_invitation_revoked_the_seed",
                    "Tracker stopped and invitation revoked. The seed may still be running.")
            }, modifier = button) { Text(tr("create.lan_seed_tracker_panel.stop_tracker_and_revoke_invitation",
                "Stop tracker and revoke invitation")) }
        } else {
            OutlinedButton(onClick = {
                if (freshReview()) {
                    val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, invitation.magnet)
                    if (runCatching { context.startActivity(Intent.createChooser(intent, tr("create.lan_seed_tracker_panel.share_tracker_invitation",
                        "Share tracker invitation"))) }.isFailure)
                        message = tr("create.lan_seed_tracker_panel.the_share_sheet_is_unavailable_you_can",
                            "The share sheet is unavailable. You can copy the invitation.")
                }
            }, enabled = sharingOpen && !busy, modifier = button) { Text(tr("create.lan_seed_tracker_panel.share_tracker_invitation",
                "Share tracker invitation")) }
            val validPeers = !restrictPeers || invitation.peerList(addresses) != null
            if (invitation.outside == null) androidx.compose.material3.FilterChip(selected = restrictPeers,
                onClick = { if (!busy && active == null) restrictPeers = !restrictPeers },
                enabled = sharingOpen && !busy, modifier = button,
                label = { Text(tr("create.lan_seed_tracker_panel.limit_tracker_replies_to_specific_devices",
                    "Limit tracker replies to specific devices")) })
            if (restrictPeers) {
                io.github.gamesbyian.chunks.OutlinedTextField(addresses, {
                    if (!busy && active == null) addresses = it
                }, enabled = sharingOpen && !busy, singleLine = true, isError = !validPeers,
                    label = { Text(tr("create.lan_seed_tracker_panel.allowed_lan_ipv4_addresses", "Allowed LAN IPv4 addresses")) })
                Text(tr("create.lan_seed_tracker_panel.enter_1_8_different_addresses_on_this",
                    "Enter 1–8 different addresses on this subnet, separated by commas. Each device also needs the invitation. " +
                    "Addresses can be reassigned or shared. This only limits tracker replies. It cannot restrict connections to the " +
                    "public torrent."))
            }
            androidx.compose.material3.FilterChip(
                selected = singleReply, onClick = { if (!busy && active == null) singleReply = !singleReply },
                enabled = sharingOpen && !busy, modifier = button,
                label = { Text(tr("create.lan_seed_tracker_panel.stop_after_one_seed_reply", "Stop after one seed reply")) }
            )
            if (singleReply) Text(tr("create.lan_seed_tracker_panel.the_first_app_with_this_link_to",
                "The first app with this link to request a seed consumes the invitation, even if the reply is interrupted. Anyone on " +
                "this network with the link could use it first."))
            OutlinedButton(onClick = {
                if (busy || active != null) return@OutlinedButton
                val peers = if (restrictPeers) addresses else null
                if (peers != null && invitation.peerList(peers) == null) return@OutlinedButton
                if (!freshReview()) {
                    stop()
                    message = tr("create.lan_seed_tracker_panel.the_tracker_review_expired_review_a_new",
                        "The tracker review expired. Review a new invitation.")
                } else {
                    busy = true
                    val once = singleReply
                    val authority = AtomicBoolean(true)
                    pending = authority
                    scope.launch {
                        val started = withContext(Dispatchers.IO) {
                            // The worker owns the listener until main has accepted the foreground result.
                            // Revocation is visible to it even if this coroutine is cancelled on disposal.
                            LanSeedTracker.start(invitation, allowed = {
                                authority.get() && mayDisclose() && lanRoute(app) == reviewed.route &&
                                    seedPort(reviewed.engine, seed) == reviewed.seedPort && authority.get()
                            }, elapsedMillis = SystemClock::elapsedRealtime, singleReply = once, peerList = peers)
                        }
                        if (started != null && authority.get() && freshReview()) {
                            lastObservation = null
                            active = started
                            message = null
                        } else {
                            started?.close()
                            stop()
                            message = tr("create.lan_seed_tracker_panel.the_tracker_could_not_start_on_the",
                                "The tracker could not start on the reviewed address. Review a new invitation.")
                        }
                        busy = false
                    }
                }
            }, enabled = sharingOpen && !busy && validPeers, modifier = button) { Text(tr("create.lan_seed_tracker_panel.start_local_tracker",
                "Start local tracker")) }
            if (invitation.outside == null && !restrictPeers) OutsideAddressReview(reviewed, sharingOpen && !busy, button) { outside ->
                if (review === reviewed && active == null) review = reviewed.from(outside)
            }
            OutlinedButton(onClick = { stop() }, enabled = !busy, modifier = button) { Text(tr("create.lan_seed_tracker_panel.discard_invitation",
                "Discard invitation")) }
        }
    }
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

/** What the person has to forward on the router. Chunks never changes the router. */
@Composable
private fun OutsideAddressSummary(outside: LanSeedTracker.Outside, invitation: LanSeedTracker.Invitation, seedPort: Int) {
    val address = outside.address.hostAddress.orEmpty()
    Text(tr("create.lan_seed_tracker_panel.the_invitation_uses_your_router_must_forward",
        "The invitation uses {address}:{trackerPort}. Your router must forward TCP port {trackerPort} to " +
        "{addressText}:{trackerPort2}, and port {seedPort} to {addressText}:{seedPort2}. Anyone on the internet with this link can " +
        "use it while the tracker runs. Remove the forward for the tracker afterwards.",
        address, outside.trackerPort, invitation.addressText, invitation.trackerPort, outside.seedPort, seedPort))
}

@Composable
private fun OutsideAddressReview(review: TrackerReview, enabled: Boolean, button: Modifier, use: (LanSeedTracker.Outside) -> Unit) {
    var open by remember(review) { mutableStateOf(false) }
    if (!open) {
        OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = button) { Text(tr("create.lan_seed_tracker_panel.invite_someone_outside_this_network",
            "Invite someone outside this network…")) }
        return
    }
    val reported = review.reported
    var address by remember(review) { mutableStateOf(reported?.externalAddresses.orEmpty()
        .firstOrNull { text -> LanSeedTracker.ipv4(text)?.let(LanSeedTracker::isPublic) == true }.orEmpty()) }
    var trackerPort by remember(review) { mutableStateOf(review.invitation.trackerPort.toString()) }
    var seedPort by remember(review) { mutableStateOf((reported?.mappings.orEmpty()
        .firstNotNullOfOrNull { mapping -> mapping.externalPort.takeIf { mapping.protocol.equals("TCP", true) } } ?: review.seedPort).toString()) }
    Text(tr("create.lan_seed_tracker_panel.this_works_only_if_your_internet_connection",
        "This works only if your internet connection has its own public IPv4 address and you forward two ports on your router " +
        "yourself. Chunks does not change your router. The link is new, uses unencrypted HTTP and stops after 15 minutes. Chunks says " +
        "that it works from outside only after a peer on the internet has used it."))
    val parsed = LanSeedTracker.ipv4(address)?.takeIf(LanSeedTracker::isPublic)
    fun port(text: String) = text.toIntOrNull()?.takeIf { it in 1..65535 }
    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
    OutlinedTextField(address, { address = it.take(15) }, enabled = enabled, singleLine = true,
        isError = address.isNotEmpty() && parsed == null, keyboardOptions = numbers.copy(keyboardType = KeyboardType.Decimal),
        label = { Text(tr("create.lan_seed_tracker_panel.your_public_ipv4_address", "Your public IPv4 address")) }, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(trackerPort, { trackerPort = it.take(5) }, enabled = enabled, singleLine = true,
        isError = port(trackerPort) == null, keyboardOptions = numbers,
        label = { Text(tr("create.lan_seed_tracker_panel.tracker_port_on_your_router", "Tracker port on your router")) }, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(seedPort, { seedPort = it.take(5) }, enabled = enabled, singleLine = true,
        isError = port(seedPort) == null, keyboardOptions = numbers,
        label = { Text(tr("create.lan_seed_tracker_panel.seed_port_on_your_router", "Seed port on your router")) }, modifier = Modifier.fillMaxWidth())
    val ready = if (parsed == null) null else port(trackerPort)?.let { tracker -> port(seedPort)?.takeIf { it != tracker }
        ?.let { LanSeedTracker.Outside(parsed, tracker, it) } }
    OutlinedButton(onClick = { ready?.let(use) }, enabled = enabled && ready != null, modifier = button) {
        Text(tr("create.lan_seed_tracker_panel.make_an_invitation_for_outside", "Make an invitation for outside"))
    }
}

// A review can expire before the running listener. Display each actual deadline separately.
@Composable
private fun TrackerTimeRemaining(review: TrackerReview, tracker: LanSeedTracker?): Boolean {
    fun reviewTime() = (review.preparedAt + LanSeedTracker.LIFETIME_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    var reviewMs by remember(review) { mutableStateOf(reviewTime()) }
    var listenerMs by remember(tracker) { mutableStateOf(tracker?.remainingMillis() ?: 0L) }
    LaunchedEffect(review, tracker) {
        do {
            reviewMs = reviewTime()
            listenerMs = tracker?.remainingMillis() ?: 0L
            delay(1000)
        } while (reviewMs > 0 || listenerMs > 0)
    }
    if (tracker != null) Text(tr("create.lan_seed_tracker_panel.tracker_time_remaining",
        "Tracker time remaining · {trackerClock}",
        trackerClock(listenerMs)))
    if (reviewMs > 0) Text(tr("create.lan_seed_tracker_panel.invitation_sharing_window",
        "Invitation sharing window · {trackerClock}",
        trackerClock(reviewMs)))
    else Text(if (tracker == null) tr("create.lan_seed_tracker_panel.review_expired_discard_this_invitation_and_review",
        "Review expired. Discard this invitation and review a new one.")
        else tr("create.lan_seed_tracker_panel.sharing_window_closed_existing_invitations_can_still",
            "Sharing window closed. Existing invitations can still reach the running tracker."))
    return reviewMs > 0
}

internal fun trackerClock(millis: Long): String {
    val seconds = (millis.coerceIn(0L, LanSeedTracker.LIFETIME_MS) + 999L) / 1000L
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

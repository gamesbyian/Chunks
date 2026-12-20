package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.File
import java.net.URI
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Client-wide settings edit journeys shared by real-daemon interop tests; disposable daemons only.

/**
 * Disposable loopback daemons only: change one client-wide field, verify it with every other
 * field as reviewed, then restore the original observation exactly.
 */
internal suspend fun bandwidthEditJourney(client: TorrentClient, stage: (String) -> Unit) {
    val editor = ClientBandwidthEditor(client)
    val original = requireNotNull(client.nativeBandwidth())
    val step = original.nativeStepBytes ?: 1024L
    val requested = (original.upload.bytesPerSecond / step + 37) * step
    val changed = editor.apply(original, BandwidthField.UPLOAD, BandwidthTarget.Limit(requested))
    assertTrue("upload edit: $changed", changed is BandwidthEditOutcome.Verified)
    var current = (changed as BandwidthEditOutcome.Verified).observed
    assertEquals(NativeBandwidth.Limit(true, requested), current.upload.copy(unlimitedWireValue = null))
    val stale = editor.apply(original, BandwidthField.DOWNLOAD, BandwidthTarget.Limit(step))
    assertEquals(BandwidthEditOutcome.ChangedSinceReview(current), stale)
    original.alternate?.let { alternate ->
        val alt = (alternate.downloadBytesPerSecond / step + 11) * step
        val edited = editor.apply(current, BandwidthField.ALTERNATE_DOWNLOAD, BandwidthTarget.Limit(alt))
        assertTrue("alternate edit: $edited", edited is BandwidthEditOutcome.Verified)
        current = (edited as BandwidthEditOutcome.Verified).observed
        val back = editor.apply(current, BandwidthField.ALTERNATE_DOWNLOAD,
            BandwidthTarget.Limit(alternate.downloadBytesPerSecond))
        current = (back as? BandwidthEditOutcome.Verified)?.observed ?: error("alternate restore: $back")
    }
    // Restore the saved value first, then the original enabled state.
    if (original.upload.bytesPerSecond > 0) {
        val saved = editor.apply(current, BandwidthField.UPLOAD, BandwidthTarget.Limit(original.upload.bytesPerSecond))
        current = (saved as? BandwidthEditOutcome.Verified)?.observed ?: error("upload restore: $saved")
    }
    if (!original.upload.enabled) {
        val off = editor.apply(current, BandwidthField.UPLOAD, BandwidthTarget.Unlimited)
        current = (off as? BandwidthEditOutcome.Verified)?.observed ?: error("unlimited restore: $off")
    }
    assertEquals(original, requireNotNull(client.nativeBandwidth()))
    stage("bandwidth_edit=verified_one_field_writes_and_exact_restore")
}

/** Disposable loopback daemons only: flip each network switch and peer limit once, then restore exactly. */
internal suspend fun networkEditJourney(client: TorrentClient, stage: (String) -> Unit) {
    val reviewed: NativeNetwork = requireNotNull(client.nativeNetwork())
    val original = reviewed
    val editor = ClientNetworkEditor(client)
    suspend fun set(current: NativeNetwork, field: NetworkField, target: NetworkTarget): NativeNetwork =
        when (val outcome = editor.apply(current, field, target)) {
            is SettingEditOutcome.Verified -> outcome.observed
            else -> error("$field $target: $outcome")
        }
    var current = reviewed
    for (field in NetworkField.entries) {
        ClientNetworkEditor.switchOf(current, field)?.let { on ->
            current = set(current, field, NetworkTarget.Switch(!on))
            current = set(current, field, NetworkTarget.Switch(on))
        }
        ClientNetworkEditor.limitOf(current, field)?.let { limit ->
            current = set(current, field, NetworkTarget.Count(if (field == NetworkField.ATTEMPTS_PER_SECOND) (if (limit.count == 17L) 20L else 17L) else limit.count.coerceAtLeast(1) + 11))
            if (current.unlimitedPeersExpressible && limit.limited && field != NetworkField.ATTEMPTS_PER_SECOND) current = set(current, field, NetworkTarget.Unlimited)
            current = set(current, field, if (limit.limited) NetworkTarget.Count(limit.count) else NetworkTarget.Unlimited)
        }
    }
    reviewed.seedPeerLimit?.let { saved ->
        val newCount = maxOf(151L, requireNotNull(reviewed.seedPeerMinimum))
        if (newCount != saved) {
            current = set(current, NetworkField.SEED_PEERS, NetworkTarget.Count(newCount))
            current = set(current, NetworkField.SEED_PEERS, if (saved == -1L) NetworkTarget.Inherit else NetworkTarget.Count(saved))
        }
    }
    val stale = editor.apply(reviewed.copy(pex = !requireNotNull(reviewed.pex)), NetworkField.PEX, NetworkTarget.Switch(true))
    assertTrue("stale review refused: $stale", stale is SettingEditOutcome.ChangedSinceReview)
    assertEquals(reviewed, requireNotNull(client.nativeNetwork()))
    stage("network_edit=verified_switches_and_peer_limits_with_exact_restore")
}

/**
 * Disposable loopback daemons only (O042): each connection preset, then Go back, as sequences of single verified
 * edits; the daemon must end exactly as reviewed. Proves the preset values are representable on this daemon.
 */
internal suspend fun connectionPresetJourney(client: TorrentClient, stage: (String) -> Unit) {
    val original: NativeNetwork = requireNotNull(client.nativeNetwork())
    if (!ClientConnectionPreset.available(original)) return stage("connection_preset=not_offered_no_limits")
    val runner = ClientConnectionPresetRunner(ClientNetworkEditor(client))
    val applied = mutableListOf<String>()
    for (preset in ClientConnectionPreset.entries) {
        val before = requireNotNull(client.nativeNetwork())
        val changes = preset.changes(before)
        val run = runner.run(before, changes)
        assertNull("$preset stopped: $run", run.stoppedAt)
        val after = requireNotNull(client.nativeNetwork())
        assertTrue("$preset reads back exactly", preset.changes(after).isEmpty())
        assertEquals("$preset leaves everything else", before, after.copy(peersGlobal = before.peersGlobal,
            peersPerTorrent = before.peersPerTorrent, uploadSlotsGlobal = before.uploadSlotsGlobal,
            uploadSlotsPerTorrent = before.uploadSlotsPerTorrent))
        val back = runner.run(after, ClientConnectionPreset.reversal(before, after))
        assertNull("$preset go back stopped: $back", back.stoppedAt)
        assertEquals("$preset go back restores exactly", before, requireNotNull(client.nativeNetwork()))
        applied += "${preset.name.lowercase()}:${run.applied.size}"
    }
    assertEquals(original, requireNotNull(client.nativeNetwork()))
    stage("connection_preset=verified_${applied.joinToString("_")}_each_with_exact_go_back")
}

/**
 * Disposable loopback daemons only (O070): change each disk/cache field the daemon reports as
 * editable by one write, verify it with every other field as reviewed, then restore it exactly.
 * Fields the engine ignores must be refused with nothing written.
 */
internal suspend fun diskCacheEditJourney(client: TorrentClient, stage: (String) -> Unit) {
    val original = requireNotNull(client.nativeDiskCache()) { "daemon reported no disk/cache settings" }
    val editor = ClientDiskCacheEditor(client)
    suspend fun set(current: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget): NativeDiskCache =
        when (val outcome = editor.apply(current, field, target)) {
            is SettingEditOutcome.Verified -> outcome.observed
            else -> error("$field $target: $outcome")
        }
    var current = original
    val edited = mutableListOf<DiskCacheField>()
    for (field in DiskCacheField.entries) {
        val value = current.values[field] ?: continue
        if (!ClientDiskCacheEditor.editable(current, field)) {
            val refused = editor.apply(current, field, DiskCacheTarget.Value(ClientDiskCacheEditor.bounds(field).first))
            assertTrue("$field ignored by the engine must be refused: $refused", refused is SettingEditOutcome.Refused)
            continue
        }
        val step = if (field.size && field != DiskCacheField.DISK_QUEUE) 1024L else 1L
        val bounds = ClientDiskCacheEditor.bounds(field)
        // Probe below the current value first, staying near values the daemon already holds.
        val probe = if (value == NativeDiskCache.AUTO) 64 * 1024L
            else ((value / step - 3) * step).takeIf { it in bounds && it != value } ?: ((value / step + 3) * step)
        current = set(current, field, DiskCacheTarget.Value(probe))
        current = set(current, field, if (value == NativeDiskCache.AUTO) DiskCacheTarget.Auto else DiskCacheTarget.Value(value))
        edited += field
    }
    assertEquals(original, requireNotNull(client.nativeDiskCache()))
    stage("disk_cache_edit=verified_${edited.joinToString("+") { it.name.lowercase() }.ifEmpty { "none_editable" }}_exact_restore")
}

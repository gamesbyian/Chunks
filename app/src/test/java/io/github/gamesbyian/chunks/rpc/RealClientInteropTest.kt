package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Full mutation journey against ONE real Transmission, qBittorrent or Deluge
 * daemon through the shared [ClientOperations] workflow.
 *
 * Each backend's test is skipped unless CHUNKS_INTEROP_<BACKEND>_URL and
 * _PASS are set (local daemons from tools/interop/start_local_clients.sh,
 * or the owner's disposable development Seedhost clients via a manual
 * workflow). Optional: _USER, _DAEMON_ID (Deluge), _PAYLOAD_DIR.
 * Each run builds a unique random payload torrent so its hash cannot collide
 * with any existing job. When CHUNKS_INTEROP_PAYLOAD_DIR is a directory the
 * daemon itself can read, the payload is written there first: then the
 * client's own recheck must hash-verify every piece (real piece evidence)
 * and Remove + data is independently confirmed on the filesystem.
 *
 * Never prints endpoints, credentials, paths or torrent names.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RealClientInteropTest {
    private lateinit var kind: RemoteBackendKind

    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()

    private fun stage(text: String) = println("CHUNKS_INTEROP: " + kind.name + " " + text)

    private fun client(password: String = env("PASS")): TorrentClient {
        val credentials = RemoteCredentials(env("URL"), env("USER"), password)
        return when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            RemoteBackendKind.DELUGE -> {
                val daemon = env("DAEMON_ID").ifBlank {
                    val ids = runBlocking { DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds() }
                    require(ids.size == 1) { "Select one exact Deluge daemon (found ${ids.size})" }
                    ids.single()
                }
                DelugeClient(credentials, daemon)
            }
            RemoteBackendKind.BIGLYBT, RemoteBackendKind.ARIA2 -> error("Inventory-only client")
            RemoteBackendKind.RTORRENT -> RTorrentClientAdapter(RTorrentRemote(credentials))
        }
    }

    private class Fixture(val result: TorrentMetainfoBuilder.Result, val name: String, val files: Map<String, ByteArray>)

    private fun fixture(privateTorrent: Boolean = false): Fixture {
        val random = SecureRandom()
        val name = "chunks-interop-" + System.currentTimeMillis().toString(36) +
            "-" + Integer.toHexString(random.nextInt())
        val files = linkedMapOf(
            "a.bin" to ByteArray(96 * 1024).also(random::nextBytes),
            "b.bin" to ByteArray(80 * 1024 + 123).also(random::nextBytes)
        )
        val result = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            name = name,
            entries = files.map { (file, bytes) ->
                TorrentMetainfoBuilder.Entry(listOf(file), bytes.size.toLong()) { bytes.inputStream() }
            },
            // A dead loopback tracker: rTorrent with DHT off silently drops a
            // trackerless .torrent (load.raw_verbose still answers 0).
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")),
            private = privateTorrent,
            pieceLength = 16 * 1024
        ))
        return Fixture(result, name, files)
    }

    /** Same name and payload paths, different info dictionary: another job over the very same files. */
    private fun twin(of: Fixture): TorrentMetainfoBuilder.Result = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
        name = of.name,
        entries = of.files.map { (file, bytes) ->
            TorrentMetainfoBuilder.Entry(listOf(file), bytes.size.toLong()) { bytes.inputStream() }
        },
        trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")),
        pieceLength = 32 * 1024
    ))

    private fun assertVerified(label: String, outcome: ClientOperationOutcome) {
        assertTrue("$label: $outcome", outcome is ClientOperationOutcome.Verified)
        stage("$label=verified")
    }



    /**
     * Disposable loopback daemons only: change each client-wide queue limit once, check a stale
     * review is refused, then restore the original observation exactly. rTorrent has no queue.
     */
    private suspend fun queueEditJourney(client: TorrentClient) {
        val original = client.nativeQueue()
        if (kind == RemoteBackendKind.RTORRENT) {
            assertEquals(null, original)
            return
        }
        requireNotNull(original)
        val editor = ClientQueueEditor(client)
        suspend fun set(current: NativeQueue, field: QueueField, target: QueueTarget): NativeQueue {
            suspend fun activityRead(): QueueLimitActivity? = when (client) {
                is QBittorrentClient -> requireNotNull(client.queueLimitActivity())
                is DelugeClient -> requireNotNull(client.queueLimitActivity())
                else -> null
            }
            val activity = activityRead()
            if (activity != null) requireNotNull(activity.preview(field, target, current))
            val outcome = editor.apply(current, field, target) {
                if (activityRead() != activity) "Queue roster changed" else null
            }
            return when (outcome) {
                is SettingEditOutcome.Verified -> outcome.observed
                is SettingEditOutcome.Unchanged -> outcome.observed // already so: nothing was sent
                else -> error("$field $target: $outcome")
            }
        }
        var current = set(original, QueueField.DOWNLOADS, QueueTarget.Slots(original.downloads.slots.coerceAtLeast(1) + 2))
        assertEquals(SettingEditOutcome.ChangedSinceReview(current),
            editor.apply(original, QueueField.SEEDS, QueueTarget.Unlimited))
        current = set(current, QueueField.SEEDS, QueueTarget.Unlimited)
        if (original.total != null) current = set(current, QueueField.TOTAL, QueueTarget.Slots(original.total.slots.coerceAtLeast(0) + 4))
        // qBittorrent 4.4+ exposes its checking limit; the others have none and must refuse it unsent.
        assertEquals(kind == RemoteBackendKind.QBITTORRENT, original.checking != null)
        if (original.checking == null) assertTrue(editor.apply(current, QueueField.CHECKING, QueueTarget.Slots(2))
            is SettingEditOutcome.Refused)
        original.checking?.takeIf { it.limited }?.let { checking -> // -1 cannot be written back
            current = set(current, QueueField.CHECKING, QueueTarget.Slots(checking.slots.coerceAtLeast(1) + 1))
            assertTrue(editor.apply(current, QueueField.CHECKING, QueueTarget.Unlimited) is SettingEditOutcome.Refused)
        }
        original.exemptSlow?.let { on ->
            original.stalledMinutes?.let { minutes ->
                current = set(current, QueueField.STALLED_MINUTES, QueueTarget.Minutes(if (minutes == 47L) 30 else 47))
                current = set(current, QueueField.STALLED_MINUTES, QueueTarget.Minutes(minutes))
            }
            current = set(current, QueueField.EXEMPT_SLOW, QueueTarget.Switch(!on))
            current = set(current, QueueField.EXEMPT_SLOW, QueueTarget.Switch(on))
        }
        original.queueing?.let { on ->
            current = set(current, QueueField.QUEUEING, QueueTarget.Switch(!on))
            current = set(current, QueueField.QUEUEING, QueueTarget.Switch(on))
        }
        // Restore each field: the saved value first, then its original limited state.
        for (field in QueueField.entries) {
            val before = ClientQueueEditor.limitOf(original, field) ?: continue
            if (field == QueueField.CHECKING && !before.limited) continue // never changed above
            if (before.slots >= 1 || (before.slots == 0L && before.limited))
                current = set(current, field, QueueTarget.Slots(before.slots))
            if (!before.limited) current = set(current, field, QueueTarget.Unlimited)
        }
        assertEquals(original, requireNotNull(client.nativeQueue()))
        stage("queue_edit=verified_one_field_writes_and_exact_restore")
    }

    /** Use only the fresh disposable Transmission daemon's synthetic jobs and restore its limits. */
    private suspend fun transmissionQueueActivityJourney(client: TransmissionClient, seedRoot: File? = null) {
        assertTrue("Queue activity fixture requires an empty disposable client", client.torrents().isEmpty())
        val original = requireNotNull(client.nativeQueue())
        val editor = ClientQueueEditor(client)
        val fixtures = List(3) { fixture(privateTorrent = true) }
        val hashes = fixtures.map { it.result.infoHashV1 }
        val field = if (seedRoot == null) QueueField.DOWNLOADS else QueueField.SEEDS
        val limit = if (seedRoot == null) original.downloads else original.seeds
        val running = if (seedRoot == null) ClientRunState.DOWNLOADING else ClientRunState.SEEDING

        suspend fun addStopped(item: Fixture) {
            if (seedRoot != null) {
                val top = File(seedRoot, item.name)
                assertTrue(top.mkdir())
                item.files.forEach { (name, bytes) -> File(top, name).writeBytes(bytes) }
            }
            client.add(ClientAddRequest(ClientAddSource.TorrentFile(item.result.torrent),
                directory = seedRoot?.absolutePath, startNow = false))
            if (seedRoot != null) withTimeout(30_000) {
                while (true) {
                    val job = client.torrent(item.result.infoHashV1)
                    if (job?.runState == ClientRunState.STOPPED && job.completedBytes == item.result.totalBytes) break
                    delay(150)
                }
            }
        }

        suspend fun observe(hash: String, state: ClientRunState) = withTimeout(15_000) {
            while (client.torrent(hash)?.runState != state) delay(150)
        }

        suspend fun slots(current: NativeQueue, target: QueueTarget): NativeQueue =
            when (val result = editor.apply(current, field, target)) {
                is SettingEditOutcome.Verified -> result.observed
                is SettingEditOutcome.Unchanged -> result.observed
                else -> error("Disposable Transmission did not apply the reviewed queue limit")
            }

        try {
            val reviewed = slots(original, QueueTarget.Slots(1))
            for ((index, fixture) in fixtures.take(2).withIndex()) {
                addStopped(fixture)
                client.setStarted(hashes[index], true)
                observe(hashes[index], if (index == 0) running else ClientRunState.QUEUED)
            }

            val target = QueueTarget.Slots(2)
            val activity = requireNotNull(client.queueLimitActivity())
            val lines = requireNotNull(activity.preview(field, target, reviewed))
            assertTrue(lines.any { it.endsWith(" · " + fixtures[1].name) })
            assertFalse(lines.any { it.endsWith(" · " + fixtures[0].name) })

            client.setStarted(hashes[1], false)
            observe(hashes[1], ClientRunState.STOPPED)
            val changed = "the waiting or active jobs changed since this review"
            assertEquals(SettingEditOutcome.Refused(changed), editor.apply(reviewed, field, target) {
                changed.takeIf { client.queueLimitActivity() != activity }
            })
            assertEquals(reviewed, client.nativeQueue())

            client.setStarted(hashes[1], true)
            observe(hashes[1], ClientRunState.QUEUED)
            val refreshed = requireNotNull(client.queueLimitActivity())
            val expanded = editor.apply(reviewed, field, target) {
                changed.takeIf { client.queueLimitActivity() != refreshed }
            }
            assertTrue("The changed limit must be read back", expanded is SettingEditOutcome.Verified)
            observe(hashes[1], running)
            assertEquals(running, client.torrent(hashes[0])?.runState)
            stage("queue_activity=real_waiting_job_stale_review_refused_then_slot_readback_and_start")

            val last = fixtures.last()
            val id = hashes.last()
            addStopped(last)
            observe(id, ClientRunState.STOPPED)
            val first = requireNotNull(client.reviewAdmission(id))
            assertEquals(seedRoot != null, first.target.seed)
            assertTrue(first.canWait && first.canForce)
            assertEquals(hashes.take(2), first.active.map { it.hash })
            val two = requireNotNull(client.nativeQueue())
            val three = slots(two, QueueTarget.Slots(3))
            var writes = 0
            suspend fun step(review: RemoteAdmission, mode: RemoteAdmission.Mode, held: Set<String> = emptySet(),
                done: Set<String> = emptySet(), remove: Set<String> = emptySet()) =
                kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { writes++ }) {
                    client.applyAdmissionStep(review, mode, held, done, remove)
                }
            assertTrue(step(first, RemoteAdmission.Mode.WAIT) is ClientOperationOutcome.Refused)
            assertEquals(0, writes)
            assertEquals(two, slots(three, QueueTarget.Slots(2)))
            for (mode in listOf(RemoteAdmission.Mode.WAIT, RemoteAdmission.Mode.FORCE)) {
                val plan = requireNotNull(client.reviewAdmission(id))
                assertTrue(step(plan, mode) is ClientOperationOutcome.Verified)
                observe(id, if (mode == RemoteAdmission.Mode.WAIT) ClientRunState.QUEUED else running)
                client.setStarted(id, false)
                observe(id, ClientRunState.STOPPED)
            }
            val plan = requireNotNull(client.reviewAdmission(id))
            val held = hashes.take(2).toSet()
            val remove = if (plan.stopOnly) {
                assertTrue(step(plan, RemoteAdmission.Mode.MAKE_ROOM, held, remove = setOf(hashes[1]))
                    is ClientOperationOutcome.Refused)
                emptySet()
            } else setOf(hashes[1])
            for (index in hashes.indices) {
                val outcome = step(plan, RemoteAdmission.Mode.MAKE_ROOM, held, hashes.take(index).toSet(), remove)
                assertTrue(outcome is ClientOperationOutcome.Verified && outcome.hash == hashes[index])
            }
            assertEquals(5, writes)
            observe(hashes[0], ClientRunState.STOPPED)
            if (plan.stopOnly) observe(hashes[1], ClientRunState.STOPPED)
            else assertEquals(null, client.torrent(hashes[1]))
            observe(id, running)
            if (seedRoot != null) {
                for (job in fixtures) for ((name, bytes) in job.files)
                    assertTrue(bytes.contentEquals(File(File(seedRoot, job.name), name).readBytes()))
                if (plan.stopOnly) stage("transmission_seed_admission=verified_queue_override_stop_start_removal_refused_payload_kept")
                else stage("transmission_seed_admission=verified_queue_override_mixed_stop_unregister_start_payload_kept")
            } else if (plan.stopOnly) stage("transmission_admission=stale_refused_queued_override_stop_start_removal_refused")
            else stage("transmission_admission=stale_refused_queued_override_mixed_stop_unregister_start")
        } finally {
            try {
                for (hash in hashes) {
                    if (client.torrent(hash) != null) client.remove(hash, deleteData = false)
                }
            } finally {
                var current = requireNotNull(client.nativeQueue())
                if (limit.slots > 0) current = slots(current, QueueTarget.Slots(limit.slots))
                if (!limit.limited) slots(current, QueueTarget.Unlimited)
                assertEquals(original, client.nativeQueue())
            }
        }
    }

    /**
     * Disposable loopback daemons only, before any fixture is added: set each client-wide seeding
     * limit once, check a stale review is refused, then restore the original exactly.
     */
    private suspend fun seedingLimitEditJourney(client: TorrentClient) {
        val original = client.nativeSeedingLimits()
        if (kind == RemoteBackendKind.RTORRENT) {
            assertEquals(null, original)
            return
        }
        requireNotNull(original)
        assertFalse("Disposable fixture must not remove at a limit", original.action.removes)
        val editor = ClientSeedingLimitEditor(client)
        suspend fun set(current: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget): NativeSeedingLimits =
            when (val outcome = editor.apply(current, field, target)) {
                is SettingEditOutcome.Verified -> outcome.observed
                is SettingEditOutcome.Unchanged -> outcome.observed
                else -> error("$field $target: $outcome")
            }
        var current = set(original, SeedingLimitField.RATIO, SeedingLimitTarget.Ratio(java.math.BigDecimal("1.75")))
        assertEquals(0, requireNotNull(current.ratio).value.compareTo(java.math.BigDecimal("1.75")))
        assertEquals(SettingEditOutcome.ChangedSinceReview(current),
            editor.apply(original, SeedingLimitField.RATIO, SeedingLimitTarget.Off))
        for (field in listOf(SeedingLimitField.SEEDING_TIME, SeedingLimitField.IDLE_TIME)) {
            if (!ClientSeedingLimitEditor.present(current, field)) continue
            current = set(current, field, SeedingLimitTarget.Minutes(97))
        }
        // Restore: a saved value first (where the client keeps one while off), then the switch.
        original.ratio?.let { ratio ->
            if (ratio.value.signum() > 0) current = set(current, SeedingLimitField.RATIO, SeedingLimitTarget.Ratio(ratio.value))
            if (!ratio.enabled) current = set(current, SeedingLimitField.RATIO, SeedingLimitTarget.Off)
        }
        for ((field, minutes) in listOf(SeedingLimitField.SEEDING_TIME to original.seedingMinutes,
                SeedingLimitField.IDLE_TIME to original.idleMinutes)) {
            minutes ?: continue
            if (minutes.minutes > 0) current = set(current, field, SeedingLimitTarget.Minutes(minutes.minutes))
            if (!minutes.enabled) current = set(current, field, SeedingLimitTarget.Off)
        }
        assertEquals(original, requireNotNull(client.nativeSeedingLimits()))
        stage("seeding_limit_edit=verified_one_field_writes_and_exact_restore")
    }



    /** Disposable loopback daemons only: flip each download-default switch both ways and restore exactly. */
    private suspend fun downloadsEditJourney(client: TorrentClient) {
        val original = client.nativeDownloads()
        if (kind == RemoteBackendKind.RTORRENT) {
            assertEquals(null, original)
            return
        }
        val reviewed: NativeDownloads = requireNotNull(original)
        val editor = ClientDownloadsEditor(client)
        var current = reviewed
        for (field in DownloadsField.entries) {
            val on = ClientDownloadsEditor.valueOf(current, field) ?: continue
            for (target in listOf(!on, on)) {
                val outcome = editor.apply(current, field, target)
                current = (outcome as? SettingEditOutcome.Verified)?.observed ?: error("$field $target: $outcome")
            }
        }
        val stale = editor.apply(reviewed.copy(addPaused = !requireNotNull(reviewed.addPaused)),
            DownloadsField.ADD_PAUSED, true)
        assertTrue("stale review refused: $stale", stale is SettingEditOutcome.ChangedSinceReview)
        assertEquals(reviewed, requireNotNull(client.nativeDownloads()))
        stage("downloads_edit=verified_switches_with_exact_restore")
    }

    /** Disposable loopback daemons only: flip the speed-schedule switch both ways and restore exactly. */
    private suspend fun scheduleEditJourney(client: TorrentClient) {
        val original = client.nativeSchedule()
        if (kind == RemoteBackendKind.RTORRENT || kind == RemoteBackendKind.DELUGE) {
            assertEquals(null, original)
            return
        }
        val reviewed: NativeSchedule = requireNotNull(original)
        val editor = ClientScheduleEditor(client)
        var current = reviewed
        suspend fun set(field: ScheduleField, target: ScheduleTarget) {
            val outcome = editor.apply(current, field, target)
            current = (outcome as? SettingEditOutcome.Verified)?.observed ?: error("schedule $field $target: $outcome")
        }
        set(ScheduleField.ENABLED, ScheduleTarget.Switch(!reviewed.enabled))
        set(ScheduleField.ENABLED, ScheduleTarget.Switch(reviewed.enabled))
        set(ScheduleField.START, ScheduleTarget.Minute((reviewed.fromMinute + 30) % 1440))
        set(ScheduleField.END, ScheduleTarget.Minute((reviewed.toMinute + 45) % 1440))
        val otherDays = if (kind == RemoteBackendKind.QBITTORRENT) NativeSchedule.Days.Weekends
            else NativeSchedule.Days.Specific(listOf(1, 3))
        set(ScheduleField.DAYS, ScheduleTarget.Days(otherDays))
        set(ScheduleField.START, ScheduleTarget.Minute(reviewed.fromMinute))
        set(ScheduleField.END, ScheduleTarget.Minute(reviewed.toMinute))
        set(ScheduleField.DAYS, ScheduleTarget.Days(reviewed.days))
        val stale = editor.apply(reviewed.copy(fromMinute = (reviewed.fromMinute + 1) % 1440), true)
        assertTrue("stale review refused: $stale", stale is SettingEditOutcome.ChangedSinceReview)
        assertEquals(reviewed, requireNotNull(client.nativeSchedule()))
        stage("schedule_edit=verified_switch_window_and_days_with_exact_restore")
    }

    /**
     * O037, disposable loopback daemons only: the daemon itself switches to its alternative limits inside a reviewed
     * window and back outside it, as its own speed mode reports, then the schedule is restored exactly. The daemons
     * run on this machine, so "now" is read in this JVM's time zone. Windows are chosen at least an hour from now.
     */
    private suspend fun scheduleEffectJourney(client: TorrentClient) {
        if (kind != RemoteBackendKind.TRANSMISSION && kind != RemoteBackendKind.QBITTORRENT) return
        val reviewed = requireNotNull(client.nativeSchedule())
        suspend fun alternateOn() = requireNotNull(requireNotNull(client.nativeBandwidth()).alternate).enabled
        val modeEditor = ClientSpeedModeEditor(client)
        suspend fun switchMode(on: Boolean): SettingEditOutcome<NativeBandwidth> =
            modeEditor.apply(requireNotNull(client.nativeBandwidth()), on)
        // The exact mode switch, both ways: an exact set, so a repeat is Unchanged rather than a flip.
        val originalMode = alternateOn()
        assertTrue(switchMode(!originalMode) is SettingEditOutcome.Verified)
        assertEquals(!originalMode, alternateOn())
        assertTrue(switchMode(!originalMode) is SettingEditOutcome.Unchanged)
        assertTrue(switchMode(false).let { it is SettingEditOutcome.Verified || it is SettingEditOutcome.Unchanged })
        assertFalse(alternateOn())
        stage("speed_mode=verified_exact_switch_both_ways_repeat_unchanged")
        val editor = ClientScheduleEditor(client)
        var current = reviewed
        suspend fun set(field: ScheduleField, target: ScheduleTarget) {
            val outcome = editor.apply(current, field, target)
            current = when (outcome) {
                is SettingEditOutcome.Verified -> outcome.observed
                is SettingEditOutcome.Unchanged -> outcome.observed
                else -> error("schedule $field $target: $outcome")
            }
        }
        suspend fun awaitMode(on: Boolean, what: String): Long {
            val started = System.nanoTime()
            val deadline = started + 120_000_000_000L
            while (alternateOn() != on) {
                check(System.nanoTime() < deadline) { "the daemon did not switch alternative limits ${if (on) "on" else "off"} $what " +
                    "(zone ${java.time.ZoneId.systemDefault()}, schedule ${client.nativeSchedule()})" }
                kotlinx.coroutines.delay(1_000)
            }
            return (System.nanoTime() - started) / 1_000_000_000L
        }
        // Windows are relative to the daemon's local time now and may wrap past midnight (start later than end),
        // which both daemons treat as an overnight window; the journey never waits for a time of day.
        val now = java.time.LocalTime.now(java.time.ZoneId.systemDefault()).let { it.hour * 60 + it.minute }
        fun at(offset: Int) = Math.floorMod(now + offset, 1440)
        val wraps = at(-60) > at(60) || at(60) > at(120)
        // Inside: an hour either side of now, every day.
        set(ScheduleField.DAYS, ScheduleTarget.Days(NativeSchedule.Days.EveryDay))
        set(ScheduleField.START, ScheduleTarget.Minute(at(-60)))
        set(ScheduleField.END, ScheduleTarget.Minute(at(60)))
        set(ScheduleField.ENABLED, ScheduleTarget.Switch(true))
        val onSeconds = awaitMode(true, "inside the window")
        // Outside: a window that starts an hour from now. The end moves first, so no step makes start equal end.
        set(ScheduleField.END, ScheduleTarget.Minute(at(120)))
        set(ScheduleField.START, ScheduleTarget.Minute(at(60)))
        val offSeconds = awaitMode(false, "outside the window")
        // Restore the reviewed schedule exactly; the daemon stays on its normal limits.
        set(ScheduleField.ENABLED, ScheduleTarget.Switch(reviewed.enabled))
        set(ScheduleField.START, ScheduleTarget.Minute(reviewed.fromMinute))
        set(ScheduleField.END, ScheduleTarget.Minute(reviewed.toMinute))
        set(ScheduleField.DAYS, ScheduleTarget.Days(reviewed.days))
        assertEquals(reviewed, requireNotNull(client.nativeSchedule()))
        // The mode the journey found, restored exactly through the same reviewed switch.
        if (originalMode) assertTrue(switchMode(true) is SettingEditOutcome.Verified)
        assertEquals(originalMode, alternateOn())
        stage("schedule_effect=daemon_switched_on_inside_window_after_${onSeconds}s_and_off_outside_after_${offSeconds}s" +
            "${if (wraps) "_across_midnight" else ""}_exact_restore")
    }

    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)
    @Test fun rtorrent() = journey(RemoteBackendKind.RTORRENT)

    private fun journey(backend: RemoteBackendKind) = runBlocking {
        kind = backend
        assumeTrue("Only with an explicitly configured real client",
            env("URL").isNotBlank() && env("PASS").isNotBlank())
        val start = System.nanoTime()
        val client = client()
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 500)
        val session = ops.session()
        stage("session version_present=${session.version.isNotBlank()} capabilities=" +
            session.capabilities.map { it.name }.sorted().joinToString(","))
        val before = client.torrents().map { it.hash }.toSet()
        stage("inventory_before=${before.size}")

        val fx = fixture()
        val hash = fx.result.infoHashV1
        assertFalse(hash in before)
        val payloadRoot = env("PAYLOAD_DIR").takeIf { it.isNotBlank() }?.let(::File)
            ?.takeIf { it.isDirectory }
        val disposableLoopback = payloadRoot != null && URI(env("URL")).host == "127.0.0.1"
        if (disposableLoopback && kind == RemoteBackendKind.QBITTORRENT) {
            val bandwidth = requireNotNull(client.effectiveBandwidth())
            val expected = env("EFFECTIVE_BANDWIDTH")
            if (expected.isNotEmpty()) {
                assertEquals(expected, listOf(bandwidth.alternateMode, bandwidth.downloadBytesPerSecond,
                    bandwidth.uploadBytesPerSecond).joinToString(","))
            }
            stage("effective_bandwidth=observed_from_corroborated_transfer_accessors")
            // Configured rates come from app/preferences and must agree with the active mode.
            val configured = requireNotNull(client.nativeBandwidth())
            val alternate = requireNotNull(configured.alternate)
            assertEquals(bandwidth.alternateMode, alternate.enabled)
            assertEquals(1024L, configured.nativeStepBytes)
            assertEquals(listOf(bandwidth.downloadBytesPerSecond, bandwidth.uploadBytesPerSecond),
                if (bandwidth.alternateMode) listOf(alternate.downloadBytesPerSecond, alternate.uploadBytesPerSecond)
                else listOf(configured.download.bytesPerSecond, configured.upload.bytesPerSecond))
            val expectedConfigured = env("NATIVE_BANDWIDTH")
            if (expectedConfigured.isNotEmpty()) {
                assertEquals(expectedConfigured, listOf(configured.download.bytesPerSecond,
                    configured.upload.bytesPerSecond, alternate.enabled, alternate.downloadBytesPerSecond,
                    alternate.uploadBytesPerSecond).joinToString(","))
            }
            stage("native_bandwidth=observed_from_preferences_corroborated_by_active_mode")
        }
        if (disposableLoopback && kind == RemoteBackendKind.TRANSMISSION) {
            val bandwidth = requireNotNull((client as TransmissionClient).authenticatedNativeBandwidth())
            assertTrue(bandwidth.nativeStepBytes in setOf(1000L, 1024L))
            val expected = env("NATIVE_BANDWIDTH")
            val alternate = requireNotNull(bandwidth.alternate)
            if (expected.isNotEmpty()) {
                assertEquals(expected, listOf(bandwidth.download.enabled, bandwidth.download.bytesPerSecond,
                    bandwidth.upload.enabled, bandwidth.upload.bytesPerSecond, alternate.enabled,
                    alternate.downloadBytesPerSecond, alternate.uploadBytesPerSecond
                ).joinToString(","))
            }
            stage("native_bandwidth=observed_from_session")
        }
        if (disposableLoopback && kind == RemoteBackendKind.RTORRENT) {
            val bandwidth = requireNotNull(client.nativeBandwidth())
            assertEquals(1024L, bandwidth.nativeStepBytes)
            assertEquals(null, bandwidth.alternate)
            val expected = env("NATIVE_BANDWIDTH")
            if (expected.isNotEmpty()) {
                assertEquals(expected, listOf(bandwidth.download.bytesPerSecond, bandwidth.upload.bytesPerSecond)
                    .joinToString(","))
            }
            stage("native_bandwidth=observed_from_global_throttles")
        }
        if (disposableLoopback) bandwidthEditJourney(client, ::stage)
        if (disposableLoopback) queueEditJourney(client)
        if (disposableLoopback && client is TransmissionClient) {
            transmissionQueueActivityJourney(client)
            transmissionQueueActivityJourney(client, requireNotNull(payloadRoot))
        }
        if (disposableLoopback) seedingLimitEditJourney(client)
        if (disposableLoopback) networkEditJourney(client, ::stage)
        if (disposableLoopback) connectionPresetJourney(client, ::stage)
        if (disposableLoopback) diskCacheEditJourney(client, ::stage)
        if (disposableLoopback) downloadsEditJourney(client)
        if (disposableLoopback) scheduleEditJourney(client)
        if (disposableLoopback) scheduleEffectJourney(client)
        val directory: String = if (payloadRoot != null) {
            val dir = File(payloadRoot, "chunks-interop-" + hash.take(12)).apply { mkdirs() }
            val top = File(dir, fx.name).apply { mkdirs() }
            fx.files.forEach { (file, bytes) -> File(top, file).writeBytes(bytes) }
            dir.absolutePath
        } else {
            val base = requireNotNull(session.defaultDownloadDirectory) { "Client reported no default folder" }
            base.trimEnd('/') + "/chunks-interop-" + hash.take(12)
        }

        // 1. Add the .torrent STOPPED at an exact directory.
        val add = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(fx.result.torrent), directory, startNow = false))
        assertVerified("add_torrent_stopped", add)
        assertEquals(ClientRunState.STOPPED, (add as ClientOperationOutcome.Verified).observed!!.runState)

        if (disposableLoopback && client is DelugeClient) {
            val activity = requireNotNull(client.queueLimitActivity())
            val lines = requireNotNull(activity.preview(QueueField.DOWNLOADS, QueueTarget.Slots(1),
                requireNotNull(client.nativeQueue())))
            assertTrue("Stopped Deluge fixture is present in the settings review",
                lines.any { it.startsWith("Paused · ") && it.endsWith(fx.name) })
        }

        // 1b. The app's own Connect path (browser-style URL normalization,
        //     single-daemon adoption, authenticated complete read) sees it.
        if (kind != RemoteBackendKind.RTORRENT) {
            val connected = io.github.gamesbyian.chunks.RemoteProtocolConnect.connect(
                kind, env("URL"), env("USER"), env("PASS"), env("DAEMON_ID"))
            assertEquals(kind, connected.read.backend)
            assertTrue(connected.read.snapshot.canClaimCompleteLiveInventory)
            assertTrue(connected.read.snapshot.transfers.any { it.key.infoHash == hash })
            stage("app_connect=verified_inventory_contains_fixture")
            if (disposableLoopback) {
                assertEquals("Public transfer can be copied", hash, client.transferSource(hash)?.infoHash)
                val publicFacts = requireNotNull(client.seedingFacts(hash))
                assertEquals(false, publicFacts.isPrivate)
                assertTrue(publicFacts.publicTrackerUrls.orEmpty().contains("http://127.0.0.1:1/announce"))
                stage("public_job_source_and_tracker=verified")
            }
        }

        // 2. Duplicate Add is refused without a second registration.
        val dup = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(fx.result.torrent), directory, false))
        assertTrue("duplicate: $dup", dup is ClientOperationOutcome.Refused)
        stage("duplicate_add=refused")

        // 3. Files in metainfo order.
        val files = client.files(hash)
        assertEquals(listOf("a.bin", "b.bin"), files.sortedBy { it.index }.map { it.path.substringAfterLast('/') })
        assertEquals(fx.files.values.map { it.size.toLong() }, files.sortedBy { it.index }.map { it.sizeBytes })
        stage("files=2")
        if (disposableLoopback) {
            assertEquals(files, client.searchFiles(hash, maxFiles = 2))
            try {
                client.searchFiles(hash, maxFiles = 1)
                fail("The real two-file roster must exceed a one-file search budget")
            } catch (_: FileSearchLimitReached) {
                stage("file_search_roster=verified_over_limit_refused")
            }
        }

        // 4. Priorities: skip one, raise the other, then restore.
        assertVerified("priorities_set", ops.setFilePriorities(hash,
            mapOf(files[0].index to ClientFilePriority.SKIP, files[1].index to ClientFilePriority.HIGH)))
        assertVerified("priorities_restore", ops.setFilePriorities(hash,
            files.associate { it.index to ClientFilePriority.NORMAL }))

        // 5. Start, and with real payload, the client's own hash check
        //    must verify every piece and reach seeding.
        assertVerified("start", ops.setStarted(hash, true))
        if (payloadRoot != null) {
            val recheck = ops.recheck(hash)
            assertTrue("Expected a recheck acknowledgment: $recheck",
                recheck is ClientOperationOutcome.Pending && recheck.observed?.hash == hash)
            stage("recheck_requested=acknowledged")
            var seeded: ClientTorrent? = null
            for (i in 0 until 120) {
                val t = client.torrent(hash)
                if (t != null && t.runState == ClientRunState.SEEDING && t.completedBytes == fx.result.totalBytes) {
                    seeded = t; break
                }
                delay(500)
            }
            assertNotNull("Client never verified all pieces", seeded)
            stage("pieces_verified=${fx.result.pieceCount} seeding=true")
        }

        // 6. Stop.
        assertVerified("stop", ops.setStarted(hash, false))

        // 7. Move storage (real file relocation) where the client supports it.
        var finalDir = directory
        if (payloadRoot != null && ClientCapability.SET_LOCATION in session.capabilities) {
            val moved = File(payloadRoot, "chunks-interop-moved-" + hash.take(12)).apply { mkdirs() }
            val relocation = ops.setLocation(hash, moved.absolutePath, moveData = true)
            assertTrue("The client must report the destination independently of the payload: $relocation",
                relocation is ClientOperationOutcome.Pending &&
                    ClientHashes.sameDirectory(relocation.observed?.downloadDirectory, moved.absolutePath))
            stage("set_location_move=reported_folder")
            var arrived = false
            for (i in 0 until 60) {
                if (fx.files.all { (name, expected) ->
                        val newPath = File(moved, fx.name + "/" + name)
                        val oldPath = File(directory, fx.name + "/" + name)
                        Files.notExists(oldPath.toPath(), NOFOLLOW_LINKS) &&
                            newPath.isFile && newPath.length() == expected.size.toLong() &&
                            newPath.readBytes().contentEquals(expected)
                    }) {
                    arrived = true
                    break
                }
                delay(500)
            }
            assertTrue("Destination bytes and old payload path absence must both be verified", arrived)
            stage("payload_moved=independently_observed")
            finalDir = moved.absolutePath
        }

        // 8. Magnet Add (stopped) of a second unique identity, session remove only.
        val magnetFx = fixture()
        val magnet = requireNotNull(magnetFx.result.magnet)
        assertVerified("add_magnet_stopped",
            ops.add(ClientAddRequest(ClientAddSource.Magnet(magnet), directory, startNow = false)))
        assertVerified("remove_magnet_session_only", ops.remove(magnetFx.result.infoHashV1, deleteData = false))

        // 9. Remove + data for the exact disposable fixture only; where the
        //    client cannot delete data, session Remove must leave files intact.
        if (ClientCapability.REMOVE_WITH_DATA !in session.capabilities) {
            val refused = ops.remove(hash, deleteData = true)
            assertTrue("unsupported Remove + data: $refused", refused is ClientOperationOutcome.Refused)
            assertVerified("remove_session_only", ops.remove(hash, deleteData = false))
            if (payloadRoot != null) {
                assertTrue("Session Remove must keep payload files",
                    fx.files.keys.all { File(finalDir, fx.name + "/" + it).isFile })
                stage("payload_kept=independently_observed")
            }
        } else {
        val reviewedFolder = requireNotNull(client.torrent(hash)?.downloadDirectory)
        if (payloadRoot != null && kind != RemoteBackendKind.RTORRENT) {
            // A cross-seeded sibling over the same files: the daemon would delete them for either job.
            val sibling = twin(fx)
            val siblingHash = sibling.infoHashV1
            assertFalse(siblingHash == hash)
            assertVerified("shared_payload_sibling_add_stopped", ops.add(ClientAddRequest(
                ClientAddSource.TorrentFile(sibling.torrent), reviewedFolder, startNow = false)))
            try {
                val shared = ops.removeReviewedPayload(hash, reviewedFolder)
                assertTrue("A payload another job lists must refuse data removal: $shared",
                    shared is ClientOperationOutcome.Refused && shared.reason == ClientPayloadOverlap.SHARED)
                assertEquals("Both jobs remain after the refusal", hash, client.torrent(hash)?.hash)
                assertEquals(siblingHash, client.torrent(siblingHash)?.hash)
                assertTrue("The shared payload's exact bytes are untouched",
                    fx.files.all { (name, bytes) ->
                        val file = File(finalDir, fx.name + "/" + name)
                        file.isFile && file.readBytes().contentEquals(bytes)
                    })
                stage("remove_with_shared_payload=refused_before_dispatch")
            } finally {
                assertVerified("shared_payload_sibling_remove_session_only", ops.remove(siblingHash, deleteData = false))
            }
        }
        val stale = ops.removeReviewedPayload(hash, reviewedFolder.trimEnd('/') + "/chunks-unreviewed-folder")
        assertTrue("Stale reviewed folder must refuse data removal: $stale", stale is ClientOperationOutcome.Refused)
        assertEquals("The reviewed job remains after the refusal", hash, client.torrent(hash)?.hash)
        if (payloadRoot != null) {
            assertTrue("Stale folder refusal preserves the actual payload",
                fx.files.keys.all { File(finalDir, fx.name + "/" + it).isFile })
        }
        stage("remove_with_stale_folder=refused")
        // Keep a real disjoint sibling at the same root during the positive
        // deletion, not only the shared-file refusal. Never add this extra
        // fixture on protected live endpoints.
        val disjoint = if (disposableLoopback && kind != RemoteBackendKind.RTORRENT) fixture() else null
        if (disjoint != null) {
            assertFalse(disjoint.result.infoHashV1 in before)
            assertFalse(disjoint.name == fx.name)
            val top = File(finalDir, disjoint.name)
            assertTrue("Exclusive disjoint fixture directory", top.mkdir())
            disjoint.files.forEach { (name, bytes) ->
                val file = File(top, name)
                assertTrue("Exclusive disjoint fixture file", file.createNewFile())
                file.writeBytes(bytes)
            }
        }
        try {
            if (disjoint != null) {
                assertVerified("disjoint_sibling_add_stopped", ops.add(ClientAddRequest(
                    ClientAddSource.TorrentFile(disjoint.result.torrent), reviewedFolder, startNow = false)))
                val observed = requireNotNull(client.torrent(disjoint.result.infoHashV1))
                assertTrue("Sibling really shares the reviewed root",
                    ClientHashes.sameDirectory(observed.downloadDirectory, reviewedFolder))
            }
            val removal = ops.removeReviewedPayload(hash, reviewedFolder)
            assertTrue("Remote ACK and job absence cannot certify payload deletion: $removal",
                removal is ClientOperationOutcome.Pending && removal.registrationAbsent)
            assertEquals("The exact job is independently absent", null, client.torrent(hash))
            stage("remove_with_data=registration_absent_payload_unverified")
            if (payloadRoot != null) {
                var gone = false
                for (i in 0 until 60) {
                    if (fx.files.keys.none { File(finalDir, fx.name + "/" + it).exists() }) { gone = true; break }
                    delay(500)
                }
                assertTrue("Payload still present after Remove + data", gone)
                stage("payload_deleted=independently_observed")
            }
            if (disjoint != null) {
                assertEquals("Disjoint registration survives", disjoint.result.infoHashV1,
                    client.torrent(disjoint.result.infoHashV1)?.hash)
                assertTrue("Disjoint sibling's exact payload bytes survive",
                    disjoint.files.all { (name, bytes) ->
                        val file = File(finalDir, disjoint.name + "/" + name)
                        file.isFile && file.readBytes().contentEquals(bytes)
                    })
                stage("disjoint_sibling=registration_and_bytes_preserved")
            }
        } finally {
            if (disjoint != null && client.torrent(disjoint.result.infoHashV1) != null) {
                assertVerified("disjoint_sibling_remove_session_only",
                    ops.remove(disjoint.result.infoHashV1, deleteData = false))
            }
        }
        }

        // 10. Negative controls: absent target and wrong password write nothing.
        val absent = ops.setStarted(hash, true)
        assertTrue("absent: $absent", absent is ClientOperationOutcome.Refused)
        stage("absent_target=refused")
        val bad = try { client("wrong-" + System.nanoTime()).session(); false } catch (_: ClientRefusedException) { true }
            catch (_: java.io.IOException) { true }
        assertTrue("Wrong password must not authenticate", bad)
        stage("wrong_password=refused")

        if (disposableLoopback && kind != RemoteBackendKind.RTORRENT) {
            val privateFixture = fixture(privateTorrent = true)
            val privateHash = privateFixture.result.infoHashV1
            assertVerified("private_add_stopped", ops.add(ClientAddRequest(
                ClientAddSource.TorrentFile(privateFixture.result.torrent), directory, startNow = false)))
            try {
                val facts = requireNotNull(client.seedingFacts(privateHash))
                assertEquals(true, facts.isPrivate)
                assertEquals(null, facts.publicTrackerUrls)
                val source = client.transferSource(privateHash)
                assertFalse("Private jobs must never export as magnets", source is ClientAddSource.Magnet)
                if (source != null) assertEquals(privateHash, source.infoHash)
                stage("private_job=tracker_rules_excluded source=" +
                    if (source is ClientAddSource.TorrentFile) "exact_metainfo" else "refused")
            } finally {
                assertVerified("private_remove_session_only", ops.remove(privateHash, deleteData = false))
            }
        }

        if (disposableLoopback && kind == RemoteBackendKind.QBITTORRENT) {
            // A magnet nobody has answered has no metadata, so qBittorrent cannot know its privacy.
            // Its Copy source may carry identity only: never the announce URL the job was given.
            val bare = ByteArray(20).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
            val announce = "http://127.0.0.1:1/announce"
            assertVerified("metadata_less_add_stopped", ops.add(ClientAddRequest(
                ClientAddSource.Magnet("magnet:?xt=urn:btih:$bare&dn=chunks-interop-bare&tr=" +
                    java.net.URLEncoder.encode(announce, "UTF-8")), directory, startNow = false)))
            try {
                val reported = requireNotNull(client.seedingFacts(bare)).isPrivate
                val source = client.transferSource(bare)
                // Whatever the daemon reports, a magnet leaves only with positive public evidence,
                // or as identity alone when privacy is unknown.
                if (source != null) assertEquals(bare, source.infoHash)
                val trackerFree = source is ClientAddSource.Magnet && !source.uri.contains("tr=")
                if (reported != false) assertTrue("Unknown or private: no announce URL may travel",
                    source == null || trackerFree)
                if (reported == null) assertTrue("Unknown privacy still copies identity", trackerFree)
                stage("metadata_less_job reported_private=$reported source=" +
                    (if (source == null) "refused" else if (trackerFree) "hash_only" else "full_public"))
            } finally {
                assertVerified("metadata_less_remove_session_only", ops.remove(bare, deleteData = false))
            }
        }

        // 11. No unrelated inventory changed.
        val after = client.torrents().map { it.hash }.toSet()
        assertEquals(before, after)
        stage("inventory_after_unchanged=true duration_ms=${(System.nanoTime() - start) / 1_000_000}")
    }

    private fun envOf(k: RemoteBackendKind, name: String) =
        System.getenv("CHUNKS_INTEROP_" + k.name + "_" + name).orEmpty()

    private fun clientOf(k: RemoteBackendKind): TorrentClient {
        val saved = if (this::kind.isInitialized) kind else null
        kind = k
        try { return client() } finally { if (saved != null) kind = saved }
    }

    /**
     * Job-only Move across real engines, as a ring over every locally
     * available client (Transmission → qBittorrent → Deluge → rTorrent → …).
     * The payload exists ONLY on the source; the target receives the job
     * (exported .torrent or the job's own magnet), downloads it from the
     * source over real BitTorrent via a loopback tracker, and must verify
     * every piece. The source is then retired session-only with its files
     * still on disk.
     */
    @Test fun crossClientJobMoveTransfersRealBytes() = runBlocking {
        val tracker = System.getenv("CHUNKS_INTEROP_TRACKER").orEmpty()
        val order = System.getenv("CHUNKS_INTEROP_RING").orEmpty().split(',').filter { it.isNotBlank() }
            .map { RemoteBackendKind.valueOf(it.trim()) }.ifEmpty {
                // Every engine is both source and target. On loopback neither
                // rTorrent nor Transmission dials the other, so rTorrent hands
                // to Deluge and Deluge to Transmission instead.
                listOf(RemoteBackendKind.TRANSMISSION, RemoteBackendKind.QBITTORRENT,
                    RemoteBackendKind.RTORRENT, RemoteBackendKind.DELUGE)
            }
        val ring = order.filter {
            envOf(it, "URL").isNotBlank() && envOf(it, "PAYLOAD_DIR").isNotBlank()
        }
        assumeTrue("Needs two local real clients and the loopback tracker", tracker.isNotBlank() && ring.size >= 2)
        val pairs = ring.indices.map { ring[it] to ring[(it + 1) % ring.size] }
        for ((from, to) in pairs) {
            kind = from
            val src = clientOf(from)
            val dst = clientOf(to)
            val srcOps = ClientOperations(src, 60, 500)
            val dstOps = ClientOperations(dst, 60, 500)
            val random = SecureRandom()
            val name = "chunks-move-" + from.name.lowercase() + "-" + to.name.lowercase() + "-" +
                java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
            val payload = ByteArray(200 * 1024 + 77).also(random::nextBytes)
            val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), payload.size.toLong()) { payload.inputStream() }),
                trackerTiers = listOf(listOf(tracker)), pieceLength = 16 * 1024))
            val hash = built.infoHashV1
            val srcDir = File(envOf(from, "PAYLOAD_DIR"), "move-src-" + hash.take(10)).apply { mkdirs() }
            File(srcDir, name).writeBytes(payload)
            val dstDir = File(envOf(to, "PAYLOAD_DIR"), "move-dst-" + hash.take(10)).apply { mkdirs() }
            val tag = from.name + "->" + to.name

            assertVerified("$tag source_add", srcOps.add(ClientAddRequest(
                ClientAddSource.TorrentFile(built.torrent), srcDir.absolutePath, startNow = true)))
            var seeding = false
            for (i in 0 until 120) {
                val t = src.torrent(hash)
                if (t?.runState == ClientRunState.SEEDING) { seeding = true; break }
                if (i == 10) srcOps.recheck(hash)
                delay(500)
            }
            assertTrue("$tag: source never verified its payload", seeding)

            val transfer = ClientJobTransfer(srcOps, src, dstOps, dst,
                sourceClientId = "interop-$tag-source", targetClientId = "interop-$tag-target")
            val copied = transfer.copy(hash, dstDir.absolutePath, startOnTarget = true)
            assertTrue("$tag copy: $copied", copied is ClientJobTransfer.CopyResult.Copied)
            println("CHUNKS_INTEROP: MOVE $tag job_copied=verified via=" +
                if ((copied as ClientJobTransfer.CopyResult.Copied).viaMetainfo) "metainfo" else "magnet")

            var received = false
            for (i in 0 until 240) {
                // Loopback discovery: some clients only learn of a new peer
                // on their next announce. Ask both sides periodically.
                if (i % 10 == 2) {
                    runCatching { src.reannounce(hash) }
                    runCatching { dst.reannounce(hash) }
                }
                val t = dst.torrent(hash)
                if (t != null && t.runState == ClientRunState.SEEDING && t.completedBytes == payload.size.toLong()) {
                    received = true; break
                }
                delay(500)
            }
            assertTrue("$tag: target never downloaded and verified the payload from the source", received)
            assertTrue("$tag: target bytes differ", File(dstDir, name).readBytes().contentEquals(payload))
            println("CHUNKS_INTEROP: MOVE $tag target_downloaded_from_source=true pieces=${built.pieceCount} bytes_identical=true")

            assertVerified("$tag retire_source_session_only", transfer.retireSource(hash, copied as ClientJobTransfer.CopyResult.Copied))
            assertTrue("$tag: source payload must remain", File(srcDir, name).isFile)
            println("CHUNKS_INTEROP: MOVE $tag source_files_kept=independently_observed")

            // Disposable cleanup of the exact fixture on the target only.
            val caps = dstOps.session().capabilities
            dstOps.remove(hash, deleteData = ClientCapability.REMOVE_WITH_DATA in caps)
        }
    }

    /**
     * The Copy's own adapters, session and grant are discarded, as after a process death.
     * A fresh review binds the exact source job as the real client reports it now. A different
     * source folder or an unsaved journal writes nothing, the request is recorded before the
     * one removal, and the target job is left alone.
     */
    @Test fun restoredMoveReviewRetiresOnlyTheExactRealSourceJob() = runBlocking {
        val ring = listOf(RemoteBackendKind.TRANSMISSION, RemoteBackendKind.QBITTORRENT,
            RemoteBackendKind.RTORRENT, RemoteBackendKind.DELUGE).filter {
            envOf(it, "URL").isNotBlank() && envOf(it, "PAYLOAD_DIR").isNotBlank()
        }
        assumeTrue("Needs two local real clients", ring.size >= 2)
        for (index in ring.indices) {
            val from = ring[index]
            val to = ring[(index + 1) % ring.size]
            kind = from
            val fx = fixture()
            val hash = fx.result.infoHashV1
            val tag = "$from->$to restored"
            fun operations(kind: RemoteBackendKind) = ClientOperations(clientOf(kind), 40, 500)
            operations(from).let { src ->
                val dst = operations(to)
                assertVerified("$tag source_add_stopped", src.add(ClientAddRequest(
                    ClientAddSource.TorrentFile(fx.result.torrent), null, startNow = false)))
                val transfer = ClientJobTransfer(src, src.client, dst, dst.client, "$tag-source", "$tag-target")
                val copied = transfer.copy(hash, targetDirectory = null, startOnTarget = false)
                assertTrue("$tag copy: $copied", copied is ClientJobTransfer.CopyResult.Copied)
            }
            val src = operations(from)
            val dst = operations(to)
            val restored = ClientJobTransfer(src, src.client, dst, dst.client, "$tag-source", "$tag-target")
            var journaled = 0
            val reviewed = requireNotNull(src.client.torrent(hash))
            val moved = reviewed.copy(downloadDirectory = reviewed.downloadDirectory + "-other")
            assertTrue(restored.retireReviewed(hash, moved, { journaled++; true }) { true } is ClientOperationOutcome.Refused)
            assertTrue(restored.retireReviewed(hash, reviewed, { journaled++; false }) { true } is ClientOperationOutcome.Refused)
            assertEquals("only the exact job reaches the journal", 1, journaled)
            assertNotNull(src.client.torrent(hash))
            assertVerified("$tag retire_source", restored.retireReviewed(hash, reviewed, { journaled++; true }) { true })
            assertEquals(2, journaled)
            assertEquals(null, src.client.torrent(hash))
            assertNotNull(dst.client.torrent(hash))
            assertVerified("$tag target_fixture_cleanup", dst.remove(hash, deleteData = false))
        }
    }

    /** One reviewed batch over several real clients: copies, then a separate finish, bystanders untouched. */
    @Test fun batchMovesOnlyTheSelectedRealJobs() = runBlocking {
        val clients = listOf(RemoteBackendKind.TRANSMISSION, RemoteBackendKind.QBITTORRENT,
            RemoteBackendKind.RTORRENT, RemoteBackendKind.DELUGE).filter {
            envOf(it, "URL").isNotBlank() && envOf(it, "PAYLOAD_DIR").isNotBlank()
        }
        assumeTrue("Needs three local real clients", clients.size >= 3)
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val receipts = io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner()
        fun operations(kind: RemoteBackendKind) = ClientOperations(clientOf(kind), 40, 500)
        val connections = clients.associate { client -> client.name to
            io.github.gamesbyian.chunks.ProtocolMoveTarget(client.name, client.name) { operations(client) } }
        val target = clients.last()
        val before = clients.associateWith { client -> clientOf(client).torrents().map { it.hash }.toSet() }
        val jobs = clients.dropLast(1).map { source ->
            kind = source
            val fx = fixture()
            assertVerified("$source batch_source", operations(source).add(ClientAddRequest(
                ClientAddSource.TorrentFile(fx.result.torrent), null, startNow = false)))
            io.github.gamesbyian.chunks.ClientBatchJob(io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(
                io.github.gamesbyian.chunks.model.EnvironmentId(source.name), fx.result.infoHashV1), "$source job", false)
        }
        val results = mutableListOf<io.github.gamesbyian.chunks.ClientBatchResult>()
        io.github.gamesbyian.chunks.copyClientJobs(context, receipts, jobs, connections,
            connections.getValue(target.name), start = false, current = { true }) { results += it }
        assertTrue("$results", results.size == jobs.size && results.all { it.done })
        jobs.forEach { assertNotNull(clientOf(RemoteBackendKind.valueOf(it.key.environment.value)).torrent(it.key.infoHash)) }
        val reviewed = io.github.gamesbyian.chunks.reviewClientMoves(io.github.gamesbyian.chunks.finishableClientMoves(
            io.github.gamesbyian.chunks.TransferMoveStore(context), connections))
        assertEquals(jobs.size, reviewed.size)
        results.clear()
        io.github.gamesbyian.chunks.finishClientMoves(context, receipts, reviewed, { true }) { results += it }
        assertTrue("$results", results.size == jobs.size && results.all { it.done })
        clients.dropLast(1).forEach { source ->
            assertEquals("$source keeps its other jobs", before[source], clientOf(source).torrents().map { it.hash }.toSet())
        }
        val moved = jobs.map { it.key.infoHash }.toSet()
        assertEquals(before.getValue(target) + moved, clientOf(target).torrents().map { it.hash }.toSet())
        moved.forEach { assertVerified("batch_target_fixture_cleanup", operations(target).remove(it, deleteData = false)) }
    }

    /**
     * Protected live variant (no payload on the server): a unique fixture job
     * is added STOPPED to CHUNKS_INTEROP_MOVE_FROM, copied job-only to
     * CHUNKS_INTEROP_MOVE_TO through ClientJobTransfer (verified stopped
     * registration), the source is retired session-only, and the fixture is
     * removed from the target. Only those exact hashes are touched; both
     * clients' unrelated inventories must be unchanged.
     */
    @Test fun liveCrossClientJobMoveRegistersExactJob() = runBlocking {
        val fromName = System.getenv("CHUNKS_INTEROP_MOVE_FROM").orEmpty()
        val toName = System.getenv("CHUNKS_INTEROP_MOVE_TO").orEmpty()
        assumeTrue("Only the protected manual Move workflow", fromName.isNotBlank() && toName.isNotBlank())
        val from = RemoteBackendKind.valueOf(fromName)
        val to = RemoteBackendKind.valueOf(toName)
        require(from != to) { "Choose two different clients" }
        kind = from
        val src = clientOf(from)
        val dst = clientOf(to)
        val srcOps = ClientOperations(src, 40, 500)
        val dstOps = ClientOperations(dst, 40, 500)
        val srcBefore = src.torrents().map { it.hash }.toSet()
        val dstBefore = dst.torrents().map { it.hash }.toSet()
        val fx = fixture()
        val hash = fx.result.infoHashV1
        val tag = "$from->$to"
        assertVerified("$tag source_add_stopped", srcOps.add(ClientAddRequest(
            ClientAddSource.TorrentFile(fx.result.torrent), null, startNow = false)))
        val transfer = ClientJobTransfer(srcOps, src, dstOps, dst,
            sourceClientId = "live-$tag-source", targetClientId = "live-$tag-target")
        val copied = transfer.copy(hash, targetDirectory = null, startOnTarget = false)
        assertTrue("$tag copy: $copied", copied is ClientJobTransfer.CopyResult.Copied)
        println("CHUNKS_INTEROP: MOVE $tag job_copied=verified via=" +
            if ((copied as ClientJobTransfer.CopyResult.Copied).viaMetainfo) "metainfo" else "magnet")
        assertEquals(ClientRunState.STOPPED, dst.torrent(hash)?.runState)
        assertVerified("$tag retire_source_session_only",
            transfer.retireSource(hash, copied as ClientJobTransfer.CopyResult.Copied))
        assertVerified("$tag target_fixture_cleanup", dstOps.remove(hash, deleteData = false))
        assertEquals(srcBefore, src.torrents().map { it.hash }.toSet())
        assertEquals(dstBefore, dst.torrents().map { it.hash }.toSet())
        println("CHUNKS_INTEROP: MOVE $tag inventories_unchanged=true")
    }
}

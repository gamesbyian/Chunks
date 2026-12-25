package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Every advanced setting that a real client reports is changed, read back and restored, with all others unchanged. */
class AdvancedSettingsInteropTest {
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()
    private fun login(kind: RemoteBackendKind) = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))

    private fun other(setting: AdvancedSetting, now: Any): Any = when (val shape = setting.shape) {
        AdvancedSetting.Switch -> now != true
        is AdvancedSetting.Number -> if (now == shape.range.first + 1) shape.range.first + 2 else shape.range.first + 1
        is AdvancedSetting.Choice -> shape.options.keys.first { it != now }
    }

    private suspend fun journey(kind: RemoteBackendKind, client: AdvancedSettingsClient, least: Int) {
        val editor = AdvancedSettingsEditor(client)
        val first = requireNotNull(editor.read())
        assertTrue("${first.values.keys}", first.values.size >= least)
        val problems = mutableListOf<String>()
        for (setting in client.advancedSettings.filter { it.key in first.values }) {
            val before = first.values.getValue(setting.key)
            val target = other(setting, before)
            try {
                val outcome = editor.apply(requireNotNull(editor.read()), setting, target)
                if (outcome !is SettingEditOutcome.Verified) problems += "${setting.key} to $target: $outcome"
            } finally { client.setAdvanced(setting, before) }
        }
        assertEquals(emptyList<String>(), problems)
        assertEquals(first, editor.read())
        val stale = first.copy(values = first.values + (client.advancedSettings.first().key to other(client.advancedSettings.first(),
            first.values.getValue(client.advancedSettings.first().key))))
        val last = client.advancedSettings.last { it.key in first.values }
        assertTrue(editor.apply(stale, last, other(last, first.values.getValue(last.key))) is SettingEditOutcome.ChangedSinceReview)
        println("CHUNKS_ADVANCED_SETTINGS: ${kind.name} changed=${first.values.size} table=${client.advancedSettings.size} restored=true")
    }

    @Test fun transmission(): Unit = runBlocking {
        val kind = RemoteBackendKind.TRANSMISSION
        assumeTrue(env(kind, "URL").isNotBlank())
        journey(kind, TransmissionClient(login(kind)), 2)
    }

    @Test fun qbittorrent(): Unit = runBlocking {
        val kind = RemoteBackendKind.QBITTORRENT
        assumeTrue(env(kind, "URL").isNotBlank())
        journey(kind, QBittorrentClient(login(kind)), 30)
    }

    @Test fun rtorrent(): Unit = runBlocking {
        val kind = RemoteBackendKind.RTORRENT
        assumeTrue(env(kind, "URL").isNotBlank())
        journey(kind, RTorrentClientAdapter(RTorrentRemote(login(kind))), 12)
    }

    @Test fun deluge(): Unit = runBlocking {
        val kind = RemoteBackendKind.DELUGE
        assumeTrue(env(kind, "URL").isNotBlank())
        journey(kind, DelugeClient(login(kind), env(kind, "DAEMON_ID").ifBlank {
            DelugeReadOnlyRpc(login(kind), "unselected").registeredDaemonIds().single() }), 10)
    }
}

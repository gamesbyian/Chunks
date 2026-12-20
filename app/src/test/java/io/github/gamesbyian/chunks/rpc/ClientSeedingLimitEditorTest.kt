package io.github.gamesbyian.chunks.rpc

import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Test

/** Seeding-limit edit rules. Native wire shapes and exact restore are covered by real-daemon interop. */
class ClientSeedingLimitEditorTest {
    private fun limits(action: SeedLimitAction) = NativeSeedingLimits(
        NativeSeedingLimits.Ratio(false, BigDecimal("-1")), NativeSeedingLimits.Minutes(false, -1),
        NativeSeedingLimits.Minutes(true, 30), action)

    @Test fun storedTransmissionLimitsWriteOnlyValuesAndRequireBothSwitchesUnchanged() = kotlinx.coroutines.runBlocking {
        val state = org.json.JSONObject("""{"seedRatioLimit":2,"seedRatioLimited":false,
            "idle-seeding-limit":30,"idle-seeding-limit-enabled":false}""")
        val writes = mutableListOf<String>()
        val client = TransmissionClient(RemoteCredentials("http://127.0.0.1:19091/transmission/rpc", "user", "fixture"),
            TransmissionReadOnlyRpc.Wire { request ->
                val body = org.json.JSONObject(request.body.decodeToString())
                when (body.getString("method")) {
                    "session-get" -> Unit
                    "session-set" -> {
                        val args = body.getJSONObject("arguments")
                        val key = args.keys().asSequence().single()
                        writes.add(key)
                        state.put(key, args.get(key))
                    }
                    else -> error("Unexpected call")
                }
                TransmissionReadOnlyRpc.Response(200, emptyMap(), """{"result":"success","arguments":$state}""")
            })
        val editor = ClientSeedingLimitEditor(client, 1, 0)
        val before = requireNotNull(client.nativeSeedingLimits())
        val ratio = SeedingLimitTarget.Ratio(BigDecimal("1.25"), keepOff = true)
        val idle = SeedingLimitTarget.Minutes(47, keepOff = true)
        assertTrue(editor.apply(before, SeedingLimitField.RATIO, ratio) is SettingEditOutcome.Verified)
        assertTrue(editor.apply(before, SeedingLimitField.IDLE_TIME, idle) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(editor.apply(requireNotNull(client.nativeSeedingLimits()), SeedingLimitField.IDLE_TIME, idle)
            is SettingEditOutcome.Verified)
        assertFalse(state.getBoolean("seedRatioLimited"))
        assertFalse(state.getBoolean("idle-seeding-limit-enabled"))
        state.put("idle-seeding-limit-enabled", true)
        val active = requireNotNull(client.nativeSeedingLimits())
        assertFalse(ClientSeedingLimitEditor.satisfies(active, SeedingLimitField.IDLE_TIME, idle))
        assertTrue(editor.apply(active, SeedingLimitField.IDLE_TIME, idle) is SettingEditOutcome.Refused)
        assertEquals(listOf("seedRatioLimit", "idle-seeding-limit"), writes)
    }

    @Test fun expiredQbittorrentSessionCannotRepeatTheWriteAfterCheckingTheAction() = kotlinx.coroutines.runBlocking {
        var logins = 0
        var writes = 0
        val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
            QBittorrentReadOnlyRpc.Wire { call ->
                when (call.url.path.substringAfter("/api/v2/")) {
                    "auth/login" -> {
                        logins++
                        QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                    }
                    "app/preferences" -> QBittorrentReadOnlyRpc.Response(200,
                        """{"max_ratio":-1,"max_ratio_act":0,"max_seeding_time":-1,"max_inactive_seeding_time":-1}""")
                    "app/setPreferences" -> {
                        writes++
                        QBittorrentReadOnlyRpc.Response(403, "")
                    }
                    else -> error("Unexpected call")
                }
            })
        val reviewed = requireNotNull(client.nativeSeedingLimits())
        val result = ClientSeedingLimitEditor(client).apply(reviewed, SeedingLimitField.RATIO,
            SeedingLimitTarget.Ratio(BigDecimal("1.75")))
        assertTrue(result is SettingEditOutcome.Refused)
        assertEquals(1, writes)
        assertEquals(1, logins)
    }

    @Test fun aClientThatRemovesAtALimitCanOnlyHaveLimitsTurnedOff() {
        for (action in listOf(SeedLimitAction.REMOVE_JOB, SeedLimitAction.REMOVE_JOB_AND_DATA, SeedLimitAction.UNKNOWN)) {
            val reviewed = limits(action)
            assertNotNull(ClientSeedingLimitEditor.representable(reviewed, SeedingLimitField.RATIO,
                SeedingLimitTarget.Ratio(BigDecimal("2"))))
            assertNotNull(ClientSeedingLimitEditor.representable(reviewed, SeedingLimitField.IDLE_TIME,
                SeedingLimitTarget.Minutes(10)))
            assertNull(ClientSeedingLimitEditor.representable(reviewed, SeedingLimitField.IDLE_TIME, SeedingLimitTarget.Off))
        }
        for (action in listOf(SeedLimitAction.STOP, SeedLimitAction.SUPER_SEED))
            assertNull(ClientSeedingLimitEditor.representable(limits(action), SeedingLimitField.RATIO,
                SeedingLimitTarget.Ratio(BigDecimal("1.25"))))
    }

    @Test fun ratioAndMinuteRangesAreStrict() {
        val reviewed = limits(SeedLimitAction.STOP)
        for (bad in listOf("0", "-1", "1.255", "1000.01"))
            assertNotNull(bad, ClientSeedingLimitEditor.representable(reviewed, SeedingLimitField.RATIO,
                SeedingLimitTarget.Ratio(BigDecimal(bad))))
        assertNotNull(ClientSeedingLimitEditor.representable(reviewed, SeedingLimitField.RATIO, SeedingLimitTarget.Minutes(5)))
        assertNotNull(ClientSeedingLimitEditor.representable(reviewed, SeedingLimitField.SEEDING_TIME, SeedingLimitTarget.Minutes(0)))
        assertNull(ClientSeedingLimitEditor.representable(reviewed, SeedingLimitField.SEEDING_TIME, SeedingLimitTarget.Minutes(60)))
        val transmission = reviewed.copy(seedingMinutes = null)
        assertNotNull(ClientSeedingLimitEditor.representable(transmission, SeedingLimitField.SEEDING_TIME, SeedingLimitTarget.Off))
    }

    @Test fun ratioReadbackComparesExactDecimalValueNotSpelling() {
        val observed = limits(SeedLimitAction.STOP).copy(ratio = NativeSeedingLimits.Ratio(true, BigDecimal("1.50")))
        assertTrue(ClientSeedingLimitEditor.satisfies(observed, SeedingLimitField.RATIO, SeedingLimitTarget.Ratio(BigDecimal("1.5"))))
        assertFalse(ClientSeedingLimitEditor.satisfies(observed, SeedingLimitField.RATIO, SeedingLimitTarget.Ratio(BigDecimal("1.51"))))
        assertFalse(ClientSeedingLimitEditor.satisfies(observed, SeedingLimitField.RATIO, SeedingLimitTarget.Off))
    }

    @Test fun aChangedActionIsNeverVerifiedAsUnchanged() {
        val reviewed = limits(SeedLimitAction.STOP)
        assertFalse(ClientSeedingLimitEditor.unchangedExcept(reviewed,
            reviewed.copy(action = SeedLimitAction.REMOVE_JOB_AND_DATA), SeedingLimitField.RATIO))
        assertTrue(ClientSeedingLimitEditor.unchangedExcept(reviewed,
            reviewed.copy(ratio = NativeSeedingLimits.Ratio(true, BigDecimal("2"))), SeedingLimitField.RATIO))
    }

    @Test fun simulateProjectsOnlyTheEditedFieldForPreview() {
        val reviewed = limits(SeedLimitAction.STOP)
        val ratio = ClientSeedingLimitEditor.simulate(reviewed, SeedingLimitField.RATIO, SeedingLimitTarget.Ratio(BigDecimal("1.5")))
        assertEquals(NativeSeedingLimits.Ratio(true, BigDecimal("1.5")), ratio.ratio)
        assertEquals(reviewed.copy(ratio = ratio.ratio), ratio)
        val idleOff = ClientSeedingLimitEditor.simulate(reviewed, SeedingLimitField.IDLE_TIME, SeedingLimitTarget.Off)
        assertEquals(NativeSeedingLimits.Minutes(false, 30), idleOff.idleMinutes)
        assertEquals(reviewed.copy(idleMinutes = idleOff.idleMinutes), idleOff)
        val time = ClientSeedingLimitEditor.simulate(reviewed, SeedingLimitField.SEEDING_TIME, SeedingLimitTarget.Minutes(90))
        assertEquals(NativeSeedingLimits.Minutes(true, 90), time.seedingMinutes)
    }
}

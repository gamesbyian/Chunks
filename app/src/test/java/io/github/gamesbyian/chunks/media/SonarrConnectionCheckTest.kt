package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.discovery.ServiceHttp
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SonarrConnectionCheckTest {
    private val address = "https://tv.example:8443/sonarr"
    private val fixtureValue = "0".repeat(32)

    @Test fun authenticatesTheSameBaseThenReturnsOnlyVersionAndHealthCounts() = runBlocking {
        val paths = mutableListOf<String>()
        val authenticated = mutableListOf<Boolean>()
        val client = SonarrConnectionCheck(ServiceHttp { uri, headers ->
            assertEquals(URI(address).rawAuthority, uri.rawAuthority)
            assertEquals("https", uri.scheme)
            assertEquals("application/json", headers["Accept"])
            paths += uri.rawPath
            authenticated += headers["X-Api-Key"] == fixtureValue
            when (paths.size) {
                1 -> 401 to byteArrayOf()
                2 -> response(200, """{"appName":"Sonarr","version":"4.0.20.3014","appData":"/private/path"}""")
                else -> response(200, """[{"type":"warning","message":"private fixture path"},
                    {"type":"error","message":"private fixture message"},{"type":"warning"}]""")
            }
        })
        val outcome = client.read(address, fixtureValue)
        assertEquals(SonarrCheckResult.Checked("4.0.20.3014", 0, 2, 1), outcome)
        assertEquals(listOf("/sonarr/api/v3/system/status", "/sonarr/api/v3/system/status", "/sonarr/api/v3/health"), paths)
        assertEquals(listOf(false, true, true), authenticated)
        assertFalse(outcome.toString().contains("private"))
    }

    @Test fun invalidAddressesAndUnprotectedOrRedirectingRoutesNeverReceiveTheKey() = runBlocking {
        var requests = 0
        val denied = SonarrConnectionCheck(ServiceHttp { _, _ ->
            requests++
            error("Address validation should precede any request")
        })
        assertEquals(SonarrCheckResult.Refused.ADDRESS, denied.read("http://tv.example", fixtureValue))
        assertEquals(SonarrCheckResult.Refused.ADDRESS, denied.read("$address?key=old", fixtureValue))
        assertEquals(SonarrCheckResult.Refused.KEY, denied.read(address, "bad value"))
        assertEquals(0, requests)

        for ((code, expected) in mapOf(200 to SonarrCheckResult.Refused.ANONYMOUS, 302 to SonarrCheckResult.Refused.REDIRECT)) {
            val client = SonarrConnectionCheck(ServiceHttp { _, headers ->
                requests++
                assertTrue("X-Api-Key" !in headers)
                code to byteArrayOf()
            })
            assertEquals(expected, client.read(address, fixtureValue))
        }
        assertEquals(2, requests)
    }

    @Test fun failedAuthenticationOrWrongServiceStopsBeforeHealth() = runBlocking {
        val replies = listOf(
            response(403, "{}") to SonarrCheckResult.Refused.AUTHORIZATION,
            response(200, """{"appName":"Radarr","version":"4.0.20.3014"}""") to SonarrCheckResult.Refused.RECEIPT
        )
        replies.forEach { (signed, expected) ->
            var requests = 0
            val client = SonarrConnectionCheck(ServiceHttp { uri, _ ->
                assertTrue(uri.path.endsWith("/system/status"))
                if (requests++ == 0) response(401, "") else signed
            })
            assertEquals(expected, client.read(address, fixtureValue))
            assertEquals(2, requests)
        }
    }

    private fun response(status: Int, body: String) = status to body.toByteArray()
}

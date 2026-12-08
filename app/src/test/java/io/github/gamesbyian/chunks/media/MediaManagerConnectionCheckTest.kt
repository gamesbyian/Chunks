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
class MediaManagerConnectionCheckTest {
    private val address = "https://tv.example:8443/sonarr"
    private val fixtureValue = "0".repeat(32)

    @Test fun authenticatesTheSameBaseThenReturnsOnlyVersionAndHealthCounts() = runBlocking {
        val paths = mutableListOf<String>()
        val authenticated = mutableListOf<Boolean>()
        val client = MediaManagerConnectionCheck(MediaManagerKind.SONARR, ServiceHttp { uri, headers ->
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
        assertEquals(MediaManagerCheckResult.Checked("4.0.20.3014", 0, 2, 1), outcome)
        assertEquals(listOf("/sonarr/api/v3/system/status", "/sonarr/api/v3/system/status", "/sonarr/api/v3/health"), paths)
        assertEquals(listOf(false, true, true), authenticated)
        assertFalse(outcome.toString().contains("private"))
    }

    @Test fun invalidAddressesAndUnprotectedOrRedirectingRoutesNeverReceiveTheKey() = runBlocking {
        var requests = 0
        val denied = MediaManagerConnectionCheck(MediaManagerKind.SONARR, ServiceHttp { _, _ ->
            requests++
            error("Address validation should precede any request")
        })
        assertEquals(MediaManagerCheckResult.Refused.ADDRESS, denied.read("http://tv.example", fixtureValue))
        assertEquals(MediaManagerCheckResult.Refused.ADDRESS, denied.read("$address?key=old", fixtureValue))
        assertEquals(MediaManagerCheckResult.Refused.KEY, denied.read(address, "bad value"))
        assertEquals(0, requests)

        for ((code, expected) in mapOf(200 to MediaManagerCheckResult.Refused.ANONYMOUS, 302 to MediaManagerCheckResult.Refused.REDIRECT)) {
            val client = MediaManagerConnectionCheck(MediaManagerKind.SONARR, ServiceHttp { _, headers ->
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
            response(403, "{}") to MediaManagerCheckResult.Refused.AUTHORIZATION,
            response(200, """{"appName":"Radarr","version":"4.0.20.3014"}""") to MediaManagerCheckResult.Refused.RECEIPT
        )
        replies.forEach { (signed, expected) ->
            var requests = 0
            val client = MediaManagerConnectionCheck(MediaManagerKind.SONARR, ServiceHttp { uri, _ ->
                assertTrue(uri.path.endsWith("/system/status"))
                if (requests++ == 0) response(401, "") else signed
            })
            assertEquals(expected, client.read(address, fixtureValue))
            assertEquals(2, requests)
        }
    }

    @Test fun radarrRequiresItsOwnProductAndVersionBeforeReadingTheSameBaseHealth() = runBlocking {
        val path = "/radarr/api/v3"
        for ((name, version) in listOf("Radarr" to "7.0.3.10918", "Sonarr" to "4.0.20.3014", "Radarr" to "6.0.1.10000")) {
            val requests = mutableListOf<String>()
            val client = MediaManagerConnectionCheck(MediaManagerKind.RADARR, ServiceHttp { uri, headers ->
                assertEquals("movies.example", uri.host)
                requests += uri.path
                when (requests.size) {
                    1 -> response(401, "")
                    2 -> response(200, """{"appName":"$name","version":"$version"}""")
                    else -> {
                        assertEquals(fixtureValue, headers["X-Api-Key"])
                        response(200, """[{"type":"notice"}]""")
                    }
                }
            })
            val result = client.read("https://movies.example/radarr", fixtureValue)
            val expectedRequests = listOf("$path/system/status", "$path/system/status")
            if (name == "Radarr" && version.startsWith("7.")) {
                assertEquals(MediaManagerCheckResult.Checked(version, 1, 0, 0), result)
                assertEquals(expectedRequests + "$path/health", requests)
            } else {
                assertEquals(MediaManagerCheckResult.Refused.RECEIPT, result)
                assertEquals(expectedRequests, requests)
            }
        }
    }

    private fun response(status: Int, body: String) = status to body.toByteArray()
}

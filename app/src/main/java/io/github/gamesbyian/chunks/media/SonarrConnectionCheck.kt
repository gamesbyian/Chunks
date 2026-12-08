package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.discovery.PinnedServiceHttp
import io.github.gamesbyian.chunks.discovery.ProwlarrClient
import io.github.gamesbyian.chunks.discovery.ServiceHttp
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal sealed interface SonarrCheckResult {
    data class Checked(val version: String, val notices: Int, val warnings: Int, val errors: Int) : SonarrCheckResult

    enum class Refused(val message: String) : SonarrCheckResult {
        ADDRESS("Enter Sonarr’s public HTTPS address, including its base path if configured."),
        KEY("Enter the API key from Sonarr’s General settings."),
        ANONYMOUS("Sonarr’s status must require authentication before Chunks can verify this connection."),
        AUTHORIZATION("Sonarr did not accept the API key for this check."),
        REDIRECT("The address returned a redirect. Enter Sonarr’s own HTTPS address and base path."),
        REACHABILITY("Chunks could not reach Sonarr over public HTTPS."),
        RECEIPT("Chunks could not confirm Sonarr v4 and its health response.")
    }
}

/** A user-triggered probe of two documented read endpoints on the same Sonarr v4 base. */
internal class SonarrConnectionCheck(private val http: ServiceHttp = PinnedServiceHttp()) {
    suspend fun read(address: String, apiKey: String): SonarrCheckResult {
        val base = ProwlarrClient.normalBase(address) ?: return SonarrCheckResult.Refused.ADDRESS
        val key = apiKey.trim().takeIf(API_KEY::matches) ?: return SonarrCheckResult.Refused.KEY
        val statusUri = URI("$base/api/v3/system/status")
        val publicHeaders = mapOf("Accept" to "application/json")
        val signedHeaders = publicHeaders + ("X-Api-Key" to key)
        return try {
            suspend fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
                currentCoroutineContext().ensureActive()
                return runInterruptible(Dispatchers.IO) { http.get(uri, headers) }
            }
            val anonymous = get(statusUri, publicHeaders).first
            when (anonymous) {
                401, 403 -> Unit
                in 300..399 -> return SonarrCheckResult.Refused.REDIRECT
                200 -> return SonarrCheckResult.Refused.ANONYMOUS
                else -> return SonarrCheckResult.Refused.RECEIPT
            }
            val (status, response) = get(statusUri, signedHeaders)
            if (status != 200) return failure(status)
            val identity = JSONObject(response.toString(Charsets.UTF_8))
            val version = (identity.opt("version") as? String)?.takeIf(VERSION::matches)
            if (identity.opt("appName") != "Sonarr" || version == null) return SonarrCheckResult.Refused.RECEIPT

            val (health, body) = get(URI("$base/api/v3/health"), signedHeaders)
            if (health != 200) return failure(health)
            val entries = JSONArray(body.toString(Charsets.UTF_8))
            if (entries.length() > 100) return SonarrCheckResult.Refused.RECEIPT
            val types = List(entries.length()) { entries.getJSONObject(it).getString("type") }
            if (types.any { it !in HEALTH_TYPES }) return SonarrCheckResult.Refused.RECEIPT
            SonarrCheckResult.Checked(version, types.count { it == "notice" }, types.count { it == "warning" },
                types.count { it == "error" })
        } catch (_: IOException) {
            SonarrCheckResult.Refused.REACHABILITY
        } catch (_: JSONException) {
            SonarrCheckResult.Refused.RECEIPT
        }
    }

    private fun failure(status: Int) = when (status) {
        401, 403 -> SonarrCheckResult.Refused.AUTHORIZATION
        in 300..399 -> SonarrCheckResult.Refused.REDIRECT
        else -> SonarrCheckResult.Refused.RECEIPT
    }

    private companion object {
        val API_KEY = Regex("[A-Fa-f0-9]{32}")
        val VERSION = Regex("4\\.[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,8}")
        val HEALTH_TYPES = setOf("notice", "warning", "error")
    }
}

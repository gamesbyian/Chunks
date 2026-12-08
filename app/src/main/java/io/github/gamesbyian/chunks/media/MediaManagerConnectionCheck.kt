package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.discovery.PinnedServiceHttp
import io.github.gamesbyian.chunks.discovery.ProwlarrClient
import io.github.gamesbyian.chunks.discovery.ServiceHttp
import java.io.IOException
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class MediaManagerKind(val title: String, val major: Int) {
    SONARR("Sonarr", 4),
    RADARR("Radarr", 7);

    private val version = Regex("$major\\.[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,8}")

    fun acceptsVersion(value: String): Boolean = version.matches(value)
}

internal sealed interface MediaManagerCheckResult {
    data class Checked(val version: String, val notices: Int, val warnings: Int, val errors: Int) : MediaManagerCheckResult

    enum class Refused(private val format: String) : MediaManagerCheckResult {
        ADDRESS("Enter %1\$s’s public HTTPS address, including its base path if configured."),
        KEY("Enter the API key from %1\$s’s General settings."),
        ANONYMOUS("%1\$s’s status must require authentication before Chunks can verify this connection."),
        AUTHORIZATION("%1\$s did not accept the API key for this check."),
        REDIRECT("The address returned a redirect. Enter %1\$s’s own HTTPS address and base path."),
        REACHABILITY("Chunks could not reach %1\$s over public HTTPS."),
        RECEIPT("Chunks could not confirm %1\$s v%2\$d and its health response.");

        fun message(kind: MediaManagerKind): String = String.format(Locale.ROOT, format, kind.title, kind.major)
    }
}

/** One foreground probe of two documented read endpoints on the exact selected manager. */
internal class MediaManagerConnectionCheck(private val kind: MediaManagerKind, private val http: ServiceHttp = PinnedServiceHttp()) {
    suspend fun read(address: String, apiKey: String): MediaManagerCheckResult {
        val base = ProwlarrClient.normalBase(address) ?: return MediaManagerCheckResult.Refused.ADDRESS
        val key = apiKey.trim().takeIf(API_KEY::matches) ?: return MediaManagerCheckResult.Refused.KEY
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
                in 300..399 -> return MediaManagerCheckResult.Refused.REDIRECT
                200 -> return MediaManagerCheckResult.Refused.ANONYMOUS
                else -> return MediaManagerCheckResult.Refused.RECEIPT
            }
            val (status, response) = get(statusUri, signedHeaders)
            if (status != 200) return failure(status)
            val identity = JSONObject(response.toString(Charsets.UTF_8))
            val version = (identity.opt("version") as? String)?.takeIf(kind::acceptsVersion)
            if (identity.opt("appName") != kind.title || version == null) return MediaManagerCheckResult.Refused.RECEIPT

            val (health, body) = get(URI("$base/api/v3/health"), signedHeaders)
            if (health != 200) return failure(health)
            val entries = JSONArray(body.toString(Charsets.UTF_8))
            if (entries.length() > 100) return MediaManagerCheckResult.Refused.RECEIPT
            val types = List(entries.length()) { entries.getJSONObject(it).getString("type") }
            if (types.any { it !in HEALTH_TYPES }) return MediaManagerCheckResult.Refused.RECEIPT
            MediaManagerCheckResult.Checked(version, types.count { it == "notice" }, types.count { it == "warning" },
                types.count { it == "error" })
        } catch (_: IOException) {
            MediaManagerCheckResult.Refused.REACHABILITY
        } catch (_: JSONException) {
            MediaManagerCheckResult.Refused.RECEIPT
        }
    }

    private fun failure(status: Int) = when (status) {
        401, 403 -> MediaManagerCheckResult.Refused.AUTHORIZATION
        in 300..399 -> MediaManagerCheckResult.Refused.REDIRECT
        else -> MediaManagerCheckResult.Refused.RECEIPT
    }

    private companion object {
        val API_KEY = Regex("[A-Fa-f0-9]{32}")
        val HEALTH_TYPES = setOf("notice", "warning", "error")
    }
}

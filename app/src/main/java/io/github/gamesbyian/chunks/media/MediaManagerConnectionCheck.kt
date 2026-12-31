package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.normalServiceBase
import io.github.gamesbyian.chunks.managerHttp
import io.github.gamesbyian.chunks.ServiceHttp
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactFileInteger
import io.github.gamesbyian.chunks.model.isBidiFormattingOrLineSeparator
import java.io.IOException
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class MediaManagerKind(val title: String, val major: Int, val scanCommand: String) {
    SONARR("Sonarr", 4, "DownloadedEpisodesScan"),
    RADARR("Radarr", 7, "DownloadedMoviesScan");

    private val version = Regex("$major\\.[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,8}")

    fun acceptsVersion(value: String): Boolean = version.matches(value)
}

internal sealed interface MediaManagerCheckResult {
    data class Checked(val version: String, val notices: Int, val warnings: Int, val errors: Int) : MediaManagerCheckResult
    data class LibraryFolders(val version: String, val rows: List<LibraryFolder>) : MediaManagerCheckResult

    data class LibraryFolder(val path: String, val accessible: Boolean?, val freeBytes: Long?) {
        override fun toString() = "Media manager folder (redacted)"
    }

    enum class Refused(private val format: String) : MediaManagerCheckResult {
        ADDRESS("Enter %1\$s’s HTTPS address, including its base path if configured."),
        KEY("Enter the API key from %1\$s’s General settings."),
        ANONYMOUS("%1\$s’s status must require authentication before Chunks can verify this connection."),
        AUTHORIZATION("%1\$s did not accept the API key for this check."),
        REDIRECT("The address returned a redirect. Enter %1\$s’s own HTTPS address and base path."),
        REACHABILITY("Chunks could not reach %1\$s over HTTPS."),
        RECEIPT("Chunks could not confirm %1\$s v%2\$d and its health response."),
        LIBRARY_RECEIPT("Chunks could not confirm %1\$s v%2\$d and its configured library folders.");

        fun message(kind: MediaManagerKind): String = String.format(Locale.ROOT, format, kind.title, kind.major)
    }
}

/** A foreground read of one explicitly selected response after rechecking the service and API key. */
internal class MediaManagerConnectionCheck(private val kind: MediaManagerKind, private val http: ServiceHttp = managerHttp(kind)) {
    suspend fun read(address: String, apiKey: String, current: () -> Boolean = { true }): MediaManagerCheckResult =
        read(address, apiKey, library = false, current = current)

    suspend fun readLibraryFolders(address: String, apiKey: String): MediaManagerCheckResult =
        read(address, apiKey, library = true) { true }

    private suspend fun read(address: String, apiKey: String, library: Boolean,
                             current: () -> Boolean): MediaManagerCheckResult {
        val base = normalServiceBase(address) ?: return MediaManagerCheckResult.Refused.ADDRESS
        val key = apiKey.trim().takeIf(API_KEY::matches) ?: return MediaManagerCheckResult.Refused.KEY
        val invalid = if (library) MediaManagerCheckResult.Refused.LIBRARY_RECEIPT else MediaManagerCheckResult.Refused.RECEIPT
        val statusUri = URI("$base/api/v3/system/status")
        val publicHeaders = mapOf("Accept" to "application/json")
        val signedHeaders = publicHeaders + ("X-Api-Key" to key)
        return try {
            suspend fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
                val operation = currentCoroutineContext()
                operation.ensureActive()
                return runInterruptible(Dispatchers.IO) {
                    http.get(uri, headers) { operation.isActive && current() }
                }.also { if (!current()) throw IOException("The manager review changed") }
            }
            val anonymous = get(statusUri, publicHeaders).first
            when (anonymous) {
                401, 403 -> Unit
                in 300..399 -> return MediaManagerCheckResult.Refused.REDIRECT
                200 -> return MediaManagerCheckResult.Refused.ANONYMOUS
                else -> return invalid
            }
            val (status, response) = get(statusUri, signedHeaders)
            if (status != 200) return failure(status, invalid)
            val identity = if (library) try { ExactRpcJson.objectBody(response.decodeToString(throwOnInvalidSequence = true)) }
                catch (_: IOException) { return invalid }
                else JSONObject(response.toString(Charsets.UTF_8))
            val version = (identity.opt("version") as? String)?.takeIf(kind::acceptsVersion)
            if (identity.opt("appName") != kind.title || version == null) return invalid

            val route = if (library) "rootfolder" else "health"
            val (statusCode, body) = get(URI("$base/api/v3/$route"), signedHeaders)
            if (statusCode != 200) return failure(statusCode, invalid)
            if (library) return readReportedFolders(version, body) ?: invalid
            val entries = JSONArray(body.toString(Charsets.UTF_8))
            if (entries.length() > 100) return MediaManagerCheckResult.Refused.RECEIPT
            var notices = 0
            var warnings = 0
            var errors = 0
            for (index in 0 until entries.length()) when (entries.getJSONObject(index).getString("type")) {
                "notice" -> notices++
                "warning" -> warnings++
                "error" -> errors++
                else -> return MediaManagerCheckResult.Refused.RECEIPT
            }
            MediaManagerCheckResult.Checked(version, notices, warnings, errors)
        } catch (_: IOException) {
            MediaManagerCheckResult.Refused.REACHABILITY
        } catch (_: JSONException) {
            invalid
        }
    }

    private fun readReportedFolders(version: String, body: ByteArray): MediaManagerCheckResult.LibraryFolders? {
        val entries = try { ExactRpcJson.arrayBody(body.decodeToString(throwOnInvalidSequence = true)) }
            catch (_: IOException) { return null }
        if (entries.length() > 100) return null
        val ids = HashSet<Long>()
        val paths = HashSet<String>()
        val rows = List(entries.length()) { index ->
            val row = entries.optJSONObject(index) ?: return null
            val id = row.exactFileInteger("id")?.takeIf { it > 0 } ?: return null
            val path = (row.opt("path") as? String)?.takeIf { raw ->
                raw.length in 1..4096 && (raw.startsWith('/') || WINDOWS_PATH.containsMatchIn(raw)) &&
                    raw.none { it.isISOControl() || it.isBidiFormattingOrLineSeparator() }
            } ?: return null
            if (!ids.add(id) || !paths.add(path)) return null
            val accessible = if (row.isNull("accessible")) null else row.opt("accessible") as? Boolean ?: return null
            val free = if (row.isNull("freeSpace")) null else row.exactFileInteger("freeSpace") ?: return null
            MediaManagerCheckResult.LibraryFolder(path, accessible, free?.takeIf { it >= 0 })
        }
        return MediaManagerCheckResult.LibraryFolders(version, rows)
    }

    private fun failure(status: Int, invalid: MediaManagerCheckResult.Refused) = when (status) {
        401, 403 -> MediaManagerCheckResult.Refused.AUTHORIZATION
        in 300..399 -> MediaManagerCheckResult.Refused.REDIRECT
        else -> invalid
    }

    private companion object {
        val API_KEY = Regex("[A-Fa-f0-9]{32}")
        val WINDOWS_PATH = Regex("^(?:[A-Za-z]:[/\\\\]|\\\\\\\\[^\\\\]+\\\\[^\\\\]+)")
    }
}

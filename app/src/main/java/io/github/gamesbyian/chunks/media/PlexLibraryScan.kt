package io.github.gamesbyian.chunks.media

import android.util.Xml
import io.github.gamesbyian.chunks.discovery.PinnedServiceHttp
import io.github.gamesbyian.chunks.discovery.ProwlarrClient
import io.github.gamesbyian.chunks.discovery.ServiceHttp
import java.io.IOException
import java.io.StringReader
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/** One reviewed Plex section scan. Authentication and the scope are independent of torrent clients. */
internal class PlexLibraryScan(
    private val receipts: MediaManagerImport.Receipts,
    private val http: ServiceHttp = PinnedServiceHttp()
) {
    data class Library(val key: Long, val uuid: String, val title: String, val type: String,
                       val scanning: Boolean?, val scannedAtSeconds: Long?)
    data class Snapshot(val endpoint: String, val serverId: String, val libraries: List<Library>) {
        override fun toString() = "Plex server (<private>)"
    }

    enum class RequestStatus {
        NOT_SENT, ALREADY_RECORDED, ACKNOWLEDGED, DELIVERY_UNCERTAIN
    }

    enum class ScanStatus {
        NO_REQUEST, BASELINE_UNAVAILABLE, SCAN_RUNNING, NEW_SCAN_REPORTED, WAITING_FOR_SCAN, CHECK_FAILED
    }

    suspend fun read(address: String, token: String, expectedServer: String? = null,
                     authorized: () -> Boolean = { true }): Snapshot? = runInterruptible(Dispatchers.IO) {
        val endpoint = endpoint(address) ?: return@runInterruptible null
        val headers = headers(token) ?: return@runInterruptible null
        snapshot(endpoint, headers, expectedServer, authorized)
    }

    suspend fun request(reviewed: Snapshot, library: Library, token: String, beforeDispatch: () -> Boolean = { true },
                        authorized: () -> Boolean): RequestStatus = runInterruptible(Dispatchers.IO) {
        val headers = headers(token) ?: return@runInterruptible RequestStatus.NOT_SENT
        val baseline = library.scannedAtSeconds ?: 0L
        if (!authorized() || library.scanning != false || library !in reviewed.libraries)
            return@runInterruptible RequestStatus.NOT_SENT
        val current = snapshot(reviewed.endpoint, headers, reviewed.serverId, authorized)
        if (current?.libraries?.singleOrNull { it.key == library.key } != library)
            return@runInterruptible RequestStatus.NOT_SENT
        val receipt = receiptKey(reviewed, library)
        val (previouslyRequested, previousObservation) = receipts.lookup(receipt)
        if (previouslyRequested && (previousObservation == null ||
                (!receipts.activityObserved(receipt) && (previousObservation == 0L || baseline <= previousObservation))))
            return@runInterruptible RequestStatus.ALREADY_RECORDED
        if (!authorized() || !beforeDispatch()) return@runInterruptible RequestStatus.NOT_SENT
        val claimed = if (previouslyRequested) receipts.claimAfterObserved(receipt, requireNotNull(previousObservation))
            else receipts.claim(receipt)
        if (!claimed) return@runInterruptible RequestStatus.NOT_SENT
        if (!authorized()) {
            receipts.releaseUnsent(receipt)
            return@runInterruptible RequestStatus.NOT_SENT
        }
        // The durable claim precedes Plex's state-changing GET. A lost response permits read-only checks.
        receipts.record(receipt, baseline)
        if (!authorized()) return@runInterruptible RequestStatus.NOT_SENT
        val status = try { http.get(URI("${reviewed.endpoint}/library/sections/${library.key}/refresh"), headers, authorized).first }
            catch (_: IOException) { return@runInterruptible RequestStatus.DELIVERY_UNCERTAIN }
        if (status in 200..299) RequestStatus.ACKNOWLEDGED else RequestStatus.DELIVERY_UNCERTAIN
    }

    suspend fun check(reviewed: Snapshot, library: Library, token: String,
                      authorized: () -> Boolean = { true }): ScanStatus = runInterruptible(Dispatchers.IO) {
        val (requested, baseline) = receipts.lookup(receiptKey(reviewed, library))
        if (!requested) return@runInterruptible ScanStatus.NO_REQUEST
        if (baseline == null) return@runInterruptible ScanStatus.BASELINE_UNAVAILABLE
        val headers = headers(token) ?: return@runInterruptible ScanStatus.CHECK_FAILED
        val current = snapshot(reviewed.endpoint, headers, reviewed.serverId, authorized)
            ?: return@runInterruptible ScanStatus.CHECK_FAILED
        val observed = current.libraries.singleOrNull { it.key == library.key && it.uuid == library.uuid }
            ?: return@runInterruptible ScanStatus.CHECK_FAILED
        when {
            observed.scanning == true -> {
                receipts.observeActivity(receiptKey(reviewed, library))
                ScanStatus.SCAN_RUNNING
            }
            observed.scanning == false && (receipts.activityObserved(receiptKey(reviewed, library)) ||
                (baseline > 0 && observed.scannedAtSeconds?.let { it > baseline } == true)) -> ScanStatus.NEW_SCAN_REPORTED
            else -> ScanStatus.WAITING_FOR_SCAN
        }
    }

    private fun snapshot(endpoint: String, headers: Map<String, String>, expectedServer: String?,
                         authorized: () -> Boolean): Snapshot? {
        return try {
            val identity = http.get(URI("$endpoint/identity"), headers, authorized)
            if (identity.first != 200) return null
            val server = xml(identity.second).attribute("machineIdentifier")?.takeIf(IDENTITY::matches) ?: return null
            if (expectedServer != null && server != expectedServer) return null
            val sections = http.get(URI("$endpoint/library/sections"), headers, authorized)
            if (sections.first != 200) return null
            val parser = xml(sections.second)
            val count = parser.attribute("size")?.toIntOrNull()?.takeIf { it in 0..MAX_LIBRARIES } ?: return null
            val libraries = ArrayList<Library>(count)
            var event = parser.next()
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.depth == 2) {
                    if (parser.name != "Directory" || libraries.size >= count) return null
                    val key = parser.attribute("key")?.toLongOrNull()?.takeIf { it > 0L } ?: return null
                    val uuid = parser.attribute("uuid")?.takeIf(IDENTITY::matches) ?: return null
                    val title = parser.attribute("title")?.takeIf { it.length in 1..160 && it.none(Char::isISOControl) } ?: return null
                    val type = parser.attribute("type")?.takeIf(IDENTITY::matches) ?: return null
                    val scanning = when (parser.attribute("refreshing")) {
                        "0", "false" -> false
                        "1", "true" -> true
                        else -> null
                    }
                    val time = parser.attribute("scannedAt")?.toLongOrNull()?.takeIf { it in 0..253402300799L }
                    libraries += Library(key, uuid, title, type, scanning, time)
                }
                event = parser.next()
            }
            if (!authorized() || libraries.size != count || libraries.distinctBy { it.key }.size != count ||
                libraries.distinctBy { it.uuid }.size != count) null else Snapshot(endpoint, server, libraries)
        } catch (_: IOException) {
            null
        } catch (_: XmlPullParserException) {
            null
        }
    }

    private fun xml(bytes: ByteArray): XmlPullParser {
        if (bytes.size !in 1..MAX_XML) throw IOException("Plex response is outside the size limit")
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        if (text.contains("<!DOCTYPE", ignoreCase = true)) throw IOException("Plex response declares a document type")
        return Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            setInput(StringReader(text))
            if (nextTag() != XmlPullParser.START_TAG || name != "MediaContainer" || depth != 1)
                throw IOException("Plex response has an unexpected root")
        }
    }

    private fun XmlPullParser.attribute(name: String): String? = getAttributeValue(null, name)

    private fun receiptKey(snapshot: Snapshot, library: Library) =
        "plex-library-scan\u0000${snapshot.endpoint}\u0000${snapshot.serverId}\u0000${library.key}\u0000${library.uuid}"

    companion object {
        private val IDENTITY = Regex("[A-Za-z0-9_.-]{1,128}")
        private val TOKEN = Regex("[A-Za-z0-9_-]{4,128}")
        private val PATH = Regex("(?:/[A-Za-z0-9._~-]+)*")
        private const val MAX_XML = 512 * 1024
        private const val MAX_LIBRARIES = 75

        fun endpoint(address: String): String? = address.takeIf { it.length <= 2048 }
            ?.let { ProwlarrClient.normalBase(it) }?.takeIf { PATH.matches(URI(it).rawPath.orEmpty()) }

        fun validToken(value: String) = TOKEN.matches(value.trim())

        fun validServerId(value: String) = IDENTITY.matches(value)

        private fun headers(value: String): Map<String, String>? = value.trim().takeIf(::validToken)?.let { token ->
            mapOf("X-Plex-Token" to token, "Accept" to "application/xml", "Cache-Control" to "no-store")
        }
    }
}

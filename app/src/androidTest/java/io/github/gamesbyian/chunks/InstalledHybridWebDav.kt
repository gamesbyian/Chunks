package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Only the last hop is replaced. A separate host process observes the real WebDAV object and request count. */
internal fun installedDav(context: Context, restarting: Boolean, mirror: Boolean = false, batch: Boolean = false, quotaReports: Iterator<Long>? = null): Pair<WebDavDelivery.ReviewedPlace, List<String>> {
    val key = File(context.dataDir, "dav-fixture").readText().trim()
    val host = if (mirror) "mirror.interop.example" else "dav.interop.example"
    val folder = if (batch) "batch" else if (mirror) "mirror" else "collection"
    val place = requireNotNull(WebDavPlace.review("https://$host/$folder/",
        if (mirror) "receiver" else "fixture", if (mirror) "second-$key" else key))
    val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).proxy(Proxy.NO_PROXY).callTimeout(10, TimeUnit.SECONDS).build()
    val verbs = mutableListOf<String>()
    var lastTag: String? = null
    val transport = object : TorrentLinkTransport {
        private fun send(uri: URI, method: String, headers: Map<String, String>, bytes: ByteArray? = null): TorrentLinkHop {
            check(uri.host == host && uri.scheme == "https" && uri.rawQuery == null)
            check(if (method == "PROPFIND") uri.rawPath == "/$folder/"
                else uri.rawPath.matches(Regex("/$folder/copy-[a-f0-9]{32}[.]bin")))
            check(headers["Authorization"] == place.authorization)
            val request = Request.Builder().url("http://127.0.0.1:20896" + uri.rawPath)
            headers.forEach { (k, v) -> request.header(k, v) }
            verbs += method
            val response = http.newCall(request.method(method, bytes?.toRequestBody()).build()).execute()
            if ("Range" in headers) {
                check(lastTag != null && headers["If-Match"] == lastTag)
                check(method == "GET" && response.code == 206)
                check(response.header("Content-Range")?.startsWith(headers.getValue("Range").replace("=", " ")) == true)
            }
            if (method == "GET") lastTag = response.header("ETag")
            if (method == "PUT" && !batch) {
                response.use { check(it.code == 201) }
                throw IOException("Lost the committed fixture response")
            }
            return object : TorrentLinkHop {
                override val status = response.code
                override val contentLength = response.body.contentLength()
                override fun header(name: String) = response.header(name)
                override fun body() = response.body.byteStream()
                override fun close() = response.close()
            }
        }

        override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Unsigned request")
        override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>) =
            send(uri, "GET", headers)
        override fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                         authorization: String, current: () -> Boolean): TorrentLinkHop {
            check(current() && addresses == listOf(pin))
            return send(uri, "PROPFIND", mapOf("Authorization" to authorization, "Depth" to "0", "Content-Type" to "application/xml"),
                """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>""".encodeToByteArray())
        }
        // Quota is simulated independently of the actual WsgiDAV object writes and reads.
        override fun inspectDavQuota(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                     authorization: String, current: () -> Boolean): TorrentLinkHop {
            check(current() && addresses == listOf(pin) && authorization == place.authorization && uri == place.collection)
            val available = requireNotNull(quotaReports).next()
            val xml = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/collection/</D:href>
                <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype>
                <D:quota-available-bytes>$available</D:quota-available-bytes></D:prop>
                <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>""".encodeToByteArray()
            return object : TorrentLinkHop {
                override val status = 207
                override val contentLength = xml.size.toLong()
                override fun header(name: String): String? = null
                override fun body() = xml.inputStream()
                override fun close() = Unit
            }
        }
        override fun createDavObject(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                     authorization: String, bytes: ByteArray, progress: (Long) -> Unit, current: () -> Boolean): TorrentLinkHop {
            check(current() && !restarting && addresses == listOf(pin))
            return send(uri, "PUT", mapOf("Authorization" to authorization, "If-None-Match" to "*"), bytes)
        }
    }
    val delivery = WebDavDelivery({ listOf(pin) }, transport)
    val reviewed = delivery.inspect(place) { true }
    return reviewed to verbs
}

internal fun checkHybridWebDav(context: Context, source: LocalWebDavDelivery.Source, restarting: Boolean) {
    val (reviewed, verbs) = installedDav(context, restarting)
    val delivery = reviewed.owner
    val place = reviewed.place
    val journal = LocalWebDavReceiptJournal(context)
    val before = journal.findPending(source.scope, place.scope)
    check((before != null) == restarting)
    val outcome = LocalWebDavDelivery.send(context, source, delivery, reviewed, false, { true })
    check(outcome is LocalWebDavDelivery.Outcome.Held)
    if (!restarting) {
        check(verbs == listOf("PROPFIND", "PUT"))
        check(journal.findPending(source.scope, place.scope)?.name == outcome.name)
        check(journal.verified(source.scope, place.scope).isEmpty())
    } else {
        check(verbs == listOf("PROPFIND") && outcome.name == requireNotNull(before).name)
        check(LocalWebDavDelivery.checkPrior(context, source, delivery, reviewed, requireNotNull(before)) { false } is LocalWebDavDelivery.Outcome.Refused)
        check(verbs == listOf("PROPFIND"))
        val receipt = requireNotNull(before)
        check(LocalWebDavDelivery.checkPrior(context, source, delivery, reviewed, receipt.copy(name = "other.bin")) { true }
            is LocalWebDavDelivery.Outcome.Refused)
        check(verbs == listOf("PROPFIND"))
        val verified = LocalWebDavDelivery.checkPrior(context, source, delivery, reviewed, receipt) { true }
        check(verified is LocalWebDavDelivery.Outcome.Verified && verified.name == outcome.name)
        check(verbs == listOf("PROPFIND", "GET"))
        check(journal.findPending(source.scope, place.scope) == null)
        check(journal.verified(source.scope, place.scope).single().digest ==
            requireNotNull(LocalWebDavDelivery.read(source) { true }).sha256)
    }
}

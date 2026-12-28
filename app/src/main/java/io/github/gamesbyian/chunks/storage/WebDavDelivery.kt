package io.github.gamesbyian.chunks.storage

import android.util.Base64
import android.util.Xml
import io.github.gamesbyian.chunks.MAX_DAV_STREAM_BYTES
import io.github.gamesbyian.chunks.MAX_DAV_UPLOAD_BYTES
import io.github.gamesbyian.chunks.HomeServices
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.defaultTorrentLinkResolver
import io.github.gamesbyian.chunks.defaultTorrentLinkTransport
import java.io.RandomAccessFile
import java.io.File
import java.io.ByteArrayOutputStream
import io.github.gamesbyian.chunks.MappedTree
import io.github.gamesbyian.chunks.RemotePaths
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.URI
import java.text.Normalizer
import java.security.MessageDigest
import java.util.Locale
import org.xmlpull.v1.XmlPullParser

/** Exact, temporary credential and collection selection for an independent copy. */
internal class WebDavPlace private constructor(val collection: URI, val principal: String, internal val authorization: String) : ServerPlace {
    override fun toString() = "WebDAV place (private)"

    val scope: String = sha256((collection.host.lowercase(Locale.ROOT) + "\u0000" +
        (if (collection.port == -1) 443 else collection.port) + "\u0000" + collection.rawPath + "\u0000" + principal).toByteArray())

    /** The journal binds the exact account and wire path. Require one spelling for new relay
     * destinations without reassigning old readback receipts to another URI or account. */
    internal fun relayDestination(): Boolean {
        val path = collection.path
        return !collection.host.endsWith('.') && '\uFFFD' !in path &&
            collection.rawPath == URI(null, null, path, null).toASCIIString()
    }

    /** Account changes, escaped path characters and an explicit HTTPS default port do not create another folder. */
    internal fun sameFolder(other: WebDavPlace): Boolean =
        collection.host.trimEnd('.').equals(other.collection.host.trimEnd('.'), ignoreCase = true) &&
            (if (collection.port == -1) 443 else collection.port) ==
            (if (other.collection.port == -1) 443 else other.collection.port) &&
            collection.path == other.collection.path

    /**
     * Nextcloud and ownCloud keep the pieces of an unfinished upload in the account's own upload area, beside its
     * files at `remote.php/dav/files/ACCOUNT/`. Null for any other address.
     */
    internal fun uploadArea(): WebDavPlace? {
        val match = Regex("(/(?:[^/]+/)*?remote\\.php/dav/)files/([^/]+)/.*").matchEntire(collection.rawPath) ?: return null
        val (base, account) = match.destructured
        val port = if (collection.port == -1) "" else ":${collection.port}"
        return WebDavPlace(URI("https://${collection.host}$port${base}uploads/$account/"), principal, authorization)
    }

    fun objectUri(name: String): URI {
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,180}")) && name != "." && name != "..")
        return collection.resolve(name)
    }

    companion object {
        fun review(address: String, username: String, password: String): WebDavPlace? = runCatching {
            val uri = URI(address.trim())
            val path = uri.rawPath.orEmpty()
            require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.port != 0 &&
                uri.port <= 65535 && uri.rawQuery == null && uri.rawFragment == null && path.length in 1..1024 &&
                path.startsWith('/') && path.endsWith('/') && !path.contains("//") &&
                uri.path.split('/').none { it == "." || it == ".." || '\\' in it || it.any(Char::isISOControl) } &&
                !Regex("%2f|%5c", RegexOption.IGNORE_CASE).containsMatchIn(path) &&
                !Regex("%[0-9A-Fa-f]{2}").containsMatchIn(uri.path))
            require(username.length in 1..128 && ':' !in username && username.none(Char::isISOControl) &&
                password.length in 1..512 && password.none(Char::isISOControl))
            val authorization = "Basic " + Base64.encodeToString("$username:$password".toByteArray(), Base64.NO_WRAP)
            WebDavPlace(uri, username, authorization)
        }.getOrNull()
    }
}

internal class WebDavDelivery(
    private val resolve: (String) -> List<InetAddress> = defaultTorrentLinkResolver(WebTraffic.DELIVERY),
    private val transport: TorrentLinkTransport = defaultTorrentLinkTransport(WebTraffic.DELIVERY)
) {
    constructor(traffic: WebTraffic) : this(defaultTorrentLinkResolver(traffic), defaultTorrentLinkTransport(traffic)) {
        require(traffic == WebTraffic.DAV_RELAY || traffic == WebTraffic.DAV_ATOM || traffic == WebTraffic.DAV_QUOTA)
    }

    class ReviewedPlace internal constructor(internal val place: WebDavPlace, internal val owner: WebDavDelivery)

    fun inspect(place: WebDavPlace, current: () -> Boolean): ReviewedPlace {
        inspectProperties(place, false, current)
        return ReviewedPlace(place, this)
    }

    data class Quota(val used: Long?, val available: Long?)

    fun quota(place: WebDavPlace, current: () -> Boolean): Quota = inspectProperties(place, true, current)

    private fun inspectProperties(place: WebDavPlace, quota: Boolean, current: () -> Boolean): Quota {
        val pinned = addresses(place.collection, current)
        val hop = if (quota) transport.inspectDavQuota(place.collection, pinned, TIMEOUT, place.authorization, current)
            else transport.inspectDavCollection(place.collection, pinned, TIMEOUT, place.authorization, current)
        hop.use {
            if (it.status != 207 || it.contentLength > MAX_PROPFIND) throw IOException("WebDAV collection inspection was refused")
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(4 * 1024)
            it.body().use { body ->
                while (true) {
                    val count = body.read(buffer)
                    if (count == -1) break
                    if (!current() || count <= 0 || count > MAX_PROPFIND - bytes.size())
                        throw IOException("WebDAV collection inspection exceeded its bounds")
                    bytes.write(buffer, 0, count)
                }
            }
            return collectionProperties(place.collection, bytes.toByteArray())?.takeIf { current() }
                ?: throw IOException("The reviewed WebDAV collection could not be confirmed")
        }
    }

    /** A strong validator from a newly created object is required before independent readback. */
    fun create(review: ReviewedPlace, objectName: String, bytes: ByteArray,
               progress: (Long) -> Unit = {}, current: () -> Boolean): String? {
        require(review.owner === this && bytes.size in 1..MAX_DAV_UPLOAD_BYTES)
        val place = review.place
        val uri = place.objectUri(objectName)
        return transport.createDavObject(uri, addresses(uri, current), TIMEOUT, place.authorization, bytes, progress, current).use {
            if (it.status == 201 && current()) strongEtag(it.header("ETag")) else null
        }
    }

    /** The same conditional create for a file that is streamed instead of held. */
    fun create(review: ReviewedPlace, objectName: String, source: InputStream, size: Long,
               progress: (Long) -> Unit, current: () -> Boolean): String? {
        require(review.owner === this && size in 1..MAX_DAV_STREAM_BYTES)
        val place = review.place
        val uri = place.objectUri(objectName)
        return transport.createDavStream(uri, addresses(uri, current), TIMEOUT, place.authorization, size, source,
            progress, current = current).use { if (it.status == 201 && current()) strongEtag(it.header("ETag")) else null }
    }

    /** The server refused the account. */
    class SignInRefused : IOException("The server refused the sign-in.")

    enum class Entry { FILE, FOLDER }

    /** 403 is about this request, not the password: asking to sign in again could never settle it. */
    private fun refuse(status: Int) {
        if (status == 401) throw SignInRefused()
        if (status == 403) throw SftpFolderDelivery.Conflict("The account may not read or write there.")
    }

    /** What is at [path] below the reviewed folder, or null when the server says nothing is. */
    fun entry(place: WebDavPlace, path: List<String>, current: () -> Boolean): Entry? = look(place, path, current)?.entry

    /** The size the server reports for the file at [path], or null when it is not a file with a known size. */
    fun size(place: WebDavPlace, path: List<String>, current: () -> Boolean): Long? =
        look(place, path, current)?.takeIf { it.entry == Entry.FILE }?.size

    private class Described(val entry: Entry, val size: Long?)

    private fun look(place: WebDavPlace, path: List<String>, current: () -> Boolean): Described? {
        val uri = below(place, path, false)
        return command(place, uri, "PROPFIND", mapOf("Depth" to "0"), current).use { response ->
            when (response.status) {
                404 -> null
                // Some servers answer a folder named without its slash with a redirect to the folder.
                301 -> Described(Entry.FOLDER, null)
                207 -> described(uri, response.body().use { body -> body.readNBytesBounded(MAX_PROPFIND) })
                    ?: throw IOException("The server's description of what is there could not be read.")
                else -> throw IOException("The server did not say what is there (${response.status}).")
            }
        }
    }

    class Unlisted(val status: Int) : IOException("The server did not list the folder ($status).")
    class Listed(val name: String, val folder: Boolean, val size: Long?)
    class Listing(val rows: List<Listed>, val seen: Int, val truncated: Boolean)

    /** The names directly inside one folder below the reviewed one. Nothing else the server names is followed. */
    fun list(place: WebDavPlace, path: List<String>, rowLimit: Int, current: () -> Boolean): Listing {
        require(rowLimit > 0)
        val uri = below(place, path, true)
        return command(place, uri, "PROPFIND", mapOf("Depth" to "1"), current).use { response ->
            if (response.status != 207) throw Unlisted(response.status)
            children(uri, response.body().use { it.readNBytesBounded(MAX_LISTING) }, rowLimit)
        }
    }

    /** Exactly [length] bytes from [offset] of the file at [path]. */
    fun read(place: WebDavPlace, path: List<String>, offset: Long, length: Long, current: () -> Boolean): InputStream {
        require(offset >= 0 && length >= 0 && path.isNotEmpty())
        if (length == 0L) return ByteArray(0).inputStream()
        val last = Math.addExact(offset, length - 1)
        val uri = below(place, path, false)
        val headers = mapOf("Authorization" to place.authorization, "Accept-Encoding" to "identity",
            "Range" to "bytes=$offset-$last")
        val pinned = addresses(uri, current)
        // The range is streamed to its reader, so a slow link gets the long reply deadline at any size.
        val response = transport.getSignedLarge(uri, pinned, TIMEOUT, headers, current)
        try {
            refuse(response.status)
            return rangedBody(response, offset, length, current)
        } catch (failure: Exception) {
            response.close()
            throw failure
        }
    }

    private fun children(uri: URI, xml: ByteArray, rowLimit: Int): Listing {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(xml.inputStream(), null)
        }
        val path = mutableListOf<String>()
        val property = listOf("multistatus", "response", "propstat")
        val text = StringBuilder()
        var href = ""
        var collection = false
        var size: Long? = null
        var pendingCollection = false
        var pendingSize: Long? = null
        var ok = false
        var seen = 0
        val rows = ArrayList<Listed>()
        fun plain(value: String) = Normalizer.normalize(value.trimEnd('/'), Normalizer.Form.NFC)
        val own = plain(uri.path)
        while (true) {
            when (parser.next()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.START_TAG -> {
                    path += if (parser.namespace == "DAV:") parser.name else ""
                    text.clear()
                    if (path == property.take(2)) { href = ""; collection = false; size = null }
                    if (path == property) { ok = false; pendingCollection = false; pendingSize = null }
                    if (path == property + listOf("prop", "resourcetype", "collection")) pendingCollection = true
                }
                XmlPullParser.TEXT -> text.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> {
                    if (path == property.take(2) + "href") href = text.toString().trim()
                    if (path == property + listOf("prop", "getcontentlength"))
                        pendingSize = text.toString().trim().toLongOrNull()?.takeIf { it >= 0 }
                    if (path == property + "status") ok = Regex("HTTP/[0-9.]+ 200(?: .*)?").matches(text.toString().trim())
                    if (path == property && ok) {
                        collection = collection || pendingCollection
                        size = size ?: pendingSize
                    }
                    if (path == property.take(2)) {
                        val named = runCatching { uri.resolve(href) }.getOrNull()
                        val full = named?.path?.trimEnd('/')
                        if (full != null && plain(full) != own) {
                            if (++seen > rowLimit) return Listing(rows, rowLimit, true)
                            val name = full.substringAfterLast('/')
                            if (plain(full.substringBeforeLast('/')) == own && RemotePaths.safeSegment(name) &&
                                !named.rawPath.contains("%2f", ignoreCase = true))
                                rows += Listed(name, collection, size.takeUnless { collection })
                        }
                    }
                    path.removeAt(path.lastIndex)
                    text.clear()
                }
            }
        }
        return Listing(rows, seen, false)
    }

    /** True only when this request made the folder. */
    fun makeFolder(place: WebDavPlace, path: List<String>, current: () -> Boolean): Boolean =
        command(place, below(place, path, true), "MKCOL", emptyMap(), current).use { it.status == 201 }

    /** Moves a file without replacing one. False when the server did not confirm it. */
    fun move(place: WebDavPlace, from: List<String>, to: List<String>, current: () -> Boolean): Boolean =
        command(place, below(place, from, false), "MOVE",
            mapOf("Destination" to below(place, to, false).toASCIIString(), "Overwrite" to "F"), current)
            .use { it.status == 201 || it.status == 204 }

    /** Whether [area] holds the caller's private [folder]. An area the server refuses to show holds nothing of ours. */
    fun holdsPieces(area: WebDavPlace, folder: String, current: () -> Boolean): Boolean =
        plain(area, below(area, listOf(folder), true), "PROPFIND", mapOf("Depth" to "0"), TIMEOUT, current).let { status ->
            if (status == 207) true else if (refused(status) || status in 300..399) false
            else throw IOException("The server did not say what is there ($status).")
        }

    /** Makes the private folder in [area] that collects the pieces of the caller's file at [path]. Returns the status. */
    fun openPieces(area: WebDavPlace, folder: String, place: WebDavPlace, path: List<String>, current: () -> Boolean): Int =
        plain(area, below(area, listOf(folder), true), "MKCOL",
            mapOf("Destination" to below(place, path, false).toASCIIString()), TIMEOUT, current)

    /** The status alone: about this one address, a 403 does not say that the account may not write anywhere. */
    private fun plain(area: WebDavPlace, uri: URI, method: String, headers: Map<String, String>, timeout: Int,
                      current: () -> Boolean): Int =
        transport.davCommand(uri, addresses(uri, current), timeout, area.authorization, method, headers, current).use {
            if (it.status == 401) throw SignInRefused()
            it.status
        }

    /** Sends one piece under a new name. Returns the status. */
    fun putPiece(area: WebDavPlace, folder: String, piece: String, place: WebDavPlace, path: List<String>, source: InputStream,
                 length: Long, total: Long, progress: (Long) -> Unit, current: () -> Boolean): Int {
        val uri = below(area, listOf(folder, piece), false)
        return transport.createDavStream(uri, addresses(uri, current), TIMEOUT, area.authorization, length, source, progress,
            headers = mapOf("Destination" to below(place, path, false).toASCIIString(), "OC-Total-Length" to "$total"),
            current = current).use {
            if (it.status == 401) throw SignInRefused()
            it.status
        }
    }

    /**
     * Asks the server to join the pieces into [path], only if nothing has that name and they add up to [total].
     * Returns its status: joining a large file can outlast the answer, so an error does not say it failed.
     */
    fun joinPieces(area: WebDavPlace, folder: String, place: WebDavPlace, path: List<String>, total: Long,
                   current: () -> Boolean): Int =
        plain(area, below(area, listOf(folder, ".file"), false), "MOVE",
            mapOf("Destination" to below(place, path, false).toASCIIString(), "Overwrite" to "F",
                "OC-Total-Length" to "$total"), JOIN_TIMEOUT, current)

    enum class Removal { REMOVED, CHANGED, UNCONFIRMED }

    /**
     * Deletes [objectName] only while it still holds exactly the [size] bytes with digest [expected]. The delete names the
     * version that was just read, is sent once, and counts only when the server then says that nothing is there.
     */
    fun removeExact(review: ReviewedPlace, objectName: String, size: Long, expected: String, current: () -> Boolean): Removal {
        var version: String? = null
        val before = checkBody(review, objectName, size, expected, null, {}, current, null, version = { version = it })
        val tag = version
        if (before != Readback.MATCH || tag == null || !current()) return Removal.CHANGED
        val place = review.place
        val status = command(place, place.objectUri(objectName), "DELETE", mapOf("If-Match" to tag), current).use { it.status }
        if (status == 412) return Removal.CHANGED
        val gone = entry(place, listOf(objectName), current) == null
        return if (gone) Removal.REMOVED else Removal.UNCONFIRMED
    }

    /** For the caller's own unfinished upload only. */
    fun delete(place: WebDavPlace, path: List<String>, current: () -> Boolean): Boolean =
        command(place, below(place, path, false), "DELETE", emptyMap(), current).use { it.status in setOf(200, 204) }

    /** Creates [path] only if nothing has that name. */
    fun put(place: WebDavPlace, path: List<String>, source: InputStream, size: Long, progress: (Long) -> Unit,
            current: () -> Boolean): Boolean {
        require(size in 0..MAX_DAV_STREAM_BYTES)
        val uri = below(place, path, false)
        return transport.createDavStream(uri, addresses(uri, current), TIMEOUT, place.authorization, size, source,
            progress, current = current).use {
            refuse(it.status)
            it.status == 201
        }
    }

    /**
     * Writes [length] bytes of [source] into the caller's own file from [start]. False when the server refuses a
     * partial upload. Some servers could ignore the range and replace the file, so the caller must read its size.
     */
    fun append(place: WebDavPlace, path: List<String>, source: InputStream, start: Long, length: Long, total: Long,
               progress: (Long) -> Unit, current: () -> Boolean): Boolean {
        val uri = below(place, path, false)
        return transport.createDavStream(uri, addresses(uri, current), TIMEOUT, place.authorization, length, source,
            progress, io.github.gamesbyian.chunks.DavRange(start, total), current = current).use {
            // 403 can be a proxy refusing only the range. A whole upload shows whether the account may write.
            if (it.status == 401) throw SignInRefused()
            when (it.status) {
                200, 201, 204 -> true
                in 400..499, 501 -> false
                else -> throw IOException("The server did not accept the upload (${it.status}).")
            }
        }
    }

    /** SHA-256 of the file now at [path], or null when it does not hold exactly [size] bytes. */
    fun digest(place: WebDavPlace, path: List<String>, size: Long, current: () -> Boolean): String? {
        val uri = below(place, path, false)
        val headers = mapOf("Authorization" to place.authorization, "Accept-Encoding" to "identity")
        transport.getSignedLarge(uri, addresses(uri, current), TIMEOUT, headers, current).use { response ->
            refuse(response.status)
            if (response.status != 200) throw IOException("The server did not return the file (${response.status}).")
            if (response.contentLength >= 0 && response.contentLength != size) return null
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            response.body().use { stream ->
                while (true) {
                    if (!current()) throw IOException("Delivery paused")
                    val count = stream.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > size) return null
                    digest.update(buffer, 0, count)
                }
            }
            return if (total == size) digest.digest().hex() else null
        }
    }

    private fun command(place: WebDavPlace, uri: URI, method: String, headers: Map<String, String>,
                        current: () -> Boolean): io.github.gamesbyian.chunks.TorrentLinkHop {
        val response = transport.davCommand(uri, addresses(uri, current), TIMEOUT, place.authorization, method,
            headers, current)
        try { refuse(response.status) } catch (refused: Exception) {
            response.close()
            throw refused
        }
        return response
    }

    /**
     * Exactly the named segments below the reviewed folder, each percent-encoded as one segment. Every byte outside
     * the unreserved set is escaped here, so a name is never normalised or read as URL syntax.
     */
    private fun below(place: WebDavPlace, path: List<String>, folder: Boolean): URI {
        if (path.any { it.isEmpty() || it == "." || it == ".." || '/' in it || '\\' in it || it.any(Char::isISOControl) })
            throw SftpFolderDelivery.Conflict("A file or folder name cannot be used on a WebDAV server.")
        val encoded = path.joinToString("/", transform = ::encodedSegment)
        return URI(place.collection.toASCIIString() + encoded + if (folder && path.isNotEmpty()) "/" else "")
    }

    /**
     * What a Depth 0 answer says is at [uri], or null when that cannot be told. Servers spell the same address
     * differently (hex case, extra escapes, entities), so the decoded paths are compared.
     */
    private fun described(uri: URI, xml: ByteArray): Described? = runCatching {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(xml.inputStream(), null)
        }
        val path = mutableListOf<String>()
        val property = listOf("multistatus", "response", "propstat")
        val text = StringBuilder()
        val hrefs = mutableListOf<String>()
        var responses = 0
        var typed = false
        var collection = false
        var pendingType = false
        var pendingCollection = false
        var pendingSize: Long? = null
        var size: Long? = null
        var ok = false
        while (true) {
            when (parser.next()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.START_TAG -> {
                    path += if (parser.namespace == "DAV:") parser.name else ""
                    text.clear()
                    if (path == property.take(2)) responses++
                    if (path == property) { ok = false; pendingType = false; pendingCollection = false; pendingSize = null }
                    if (path == property + listOf("prop", "resourcetype")) pendingType = true
                    if (path == property + listOf("prop", "resourcetype", "collection")) pendingCollection = true
                }
                XmlPullParser.TEXT -> text.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> {
                    if (path == property.take(2) + "href") hrefs += text.toString().trim()
                    if (path == property + "status") ok = Regex("HTTP/[0-9.]+ 200(?: .*)?").matches(text.toString().trim())
                    if (path == property + listOf("prop", "getcontentlength"))
                        pendingSize = text.toString().trim().toLongOrNull()?.takeIf { it >= 0 }
                    if (path == property && ok) {
                        typed = typed || pendingType
                        collection = collection || pendingCollection
                        size = size ?: pendingSize
                    }
                    path.removeAt(path.lastIndex)
                    text.clear()
                }
            }
        }
        fun plain(value: String) = Normalizer.normalize(value.trimEnd('/'), Normalizer.Form.NFC)
        val actual = uri.resolve(hrefs.single())
        if (responses != 1 || !typed || plain(actual.path) != plain(uri.path)) null
        else if (collection) Described(Entry.FOLDER, null) else Described(Entry.FILE, size)
    }.getOrNull()

    private fun InputStream.readNBytesBounded(limit: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(4 * 1024)
        while (true) {
            val count = read(buffer)
            if (count < 0) return bytes.toByteArray()
            if (count == 0 || count > limit - bytes.size()) throw IOException("The server's answer is too large.")
            bytes.write(buffer, 0, count)
        }
    }

    // A restored intent can be inspected after a lost PUT response. It still needs a strong
    // validator and a complete content match at the exact preallocated object name.
    fun verify(review: ReviewedPlace, objectName: String, size: Long, expected: String, etag: String?,
               progress: (Long) -> Unit = {}, current: () -> Boolean): Boolean {
        return readback(review, objectName, size, expected, etag, progress, current) == Readback.MATCH
    }

    enum class Readback(val description: String) {
        MATCH("Verified against receipt"),
        VERSION("Server did not confirm the saved version"),
        LENGTH("Reported size differs from receipt"),
        DIGEST("SHA-256 differs from receipt"),
        NOT_FOUND("Server reported not found or gone. Access may be restricted"),
        DENIED("Server refused access"),
        NOT_CHECKED("Not checked after an earlier refusal"),
        UNKNOWN("Could not verify")
    }

    fun readback(review: ReviewedPlace, objectName: String, size: Long, expected: String, etag: String?,
                 progress: (Long) -> Unit = {}, current: () -> Boolean): Readback {
        return checkBody(review, objectName, size, expected, etag, progress, current, null)
    }

    /** The same verified read into [sink]. Only [Readback.MATCH] says what was written there may be used. */
    /**
     * Fills [into] with the object. Bytes already there are kept and only the rest is requested; a server that
     * sends the whole object instead starts the file again. Only the digest of the complete file can match.
     */
    fun download(review: ReviewedPlace, objectName: String, size: Long, expected: String, etag: String?,
                 into: File, progress: (Long) -> Unit, current: () -> Boolean): Readback =
        checkBody(review, objectName, size, expected, etag, progress, current, null,
            prefix = into.length().takeIf { it < size } ?: 0L, file = into)

    fun retrieve(review: ReviewedPlace, objectName: String, size: Long, expected: String, etag: String?,
                 current: () -> Boolean): ByteArray? {
        require(size in 1..MAX_DAV_UPLOAD_BYTES.toLong())
        val bytes = ByteArray(size.toInt())
        val result = checkBody(review, objectName, size, expected, etag, {}, current, bytes)
        return bytes.takeIf { result == Readback.MATCH && current() }
    }

    internal fun resume(review: ReviewedPlace, objectName: String, expected: String, etag: String?,
                        bytes: ByteArray, prefix: Int, version: (String) -> Unit,
                        checkpoint: (Long) -> Unit, current: () -> Boolean): Boolean {
        require(prefix in bytes.indices && (prefix == 0 || etag != null))
        return checkBody(review, objectName, bytes.size.toLong(), expected, etag, checkpoint, current, bytes,
            prefix.toLong(), version) == Readback.MATCH && current()
    }

    private fun checkBody(review: ReviewedPlace, objectName: String, size: Long, expected: String, etag: String?,
                          progress: (Long) -> Unit, current: () -> Boolean, capture: ByteArray?, prefix: Long = 0,
                          version: (String) -> Unit = {}, file: File? = null): Readback {
        // Only a read that hashes and keeps nothing may be larger than what fits in memory.
        val limit = if (capture == null) MAX_DAV_STREAM_BYTES else MAX_DAV_UPLOAD_BYTES.toLong()
        require(review.owner === this && size in 1..limit && (etag == null || strongEtag(etag) != null))
        val place = review.place
        val uri = place.objectUri(objectName)
        val headers = buildMap {
            put("Authorization", place.authorization)
            put("Accept-Encoding", "identity")
            if (etag != null) put("If-Match", etag)
            if (prefix > 0) put("Range", "bytes=$prefix-")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        // Kept bytes are hashed before the request, so a long rehash never leaves a reply waiting.
        if (file != null && prefix > 0) file.inputStream().use { kept ->
            val block = ByteArray(64 * 1024)
            var left = prefix
            while (left > 0) {
                if (!current()) return Readback.UNKNOWN
                val count = kept.read(block, 0, minOf(left, block.size.toLong()).toInt())
                if (count <= 0) return Readback.UNKNOWN
                digest.update(block, 0, count)
                left -= count
            }
        }
        val pinned = addresses(uri, current)
        val hop = if (size > MAX_DAV_UPLOAD_BYTES) transport.getSignedLarge(uri, pinned, TIMEOUT, headers, current)
            else transport.getSigned(uri, pinned, TIMEOUT, headers, current)
        hop.use { response ->
            if (!current()) return Readback.UNKNOWN
            when (response.status) {
                401, 403 -> return Readback.DENIED
                404, 410 -> return Readback.NOT_FOUND
                412 -> return if (etag != null) Readback.VERSION else Readback.UNKNOWN
                // A server that cannot serve this range would refuse it every time: give up what was kept.
                400, 416, 501 -> return if (file != null && prefix > 0) Readback.LENGTH else Readback.UNKNOWN
                200 -> if (response.header("Content-Range") != null) return Readback.UNKNOWN
                206 -> if (prefix == 0L || response.header("Content-Range") != "bytes $prefix-${size - 1}/$size")
                    return if (file != null && prefix > 0) Readback.LENGTH else Readback.UNKNOWN
                else -> return Readback.UNKNOWN
            }
            val observed = strongEtag(response.header("ETag")) ?: return Readback.UNKNOWN
            if (etag != null && observed != etag) return Readback.VERSION
            // A server ignoring Range may return a complete 200. Hash that body from byte zero.
            val offset = if (response.status == 206) prefix else 0L
            if (response.contentLength >= 0 && response.contentLength != size - offset) return Readback.LENGTH
            if (offset == 0L) digest.reset()
            version(observed)
            if (offset > 0 && capture != null) digest.update(capture, 0, offset.toInt())
            val buffer = ByteArray(if (capture == null) 64 * 1024 else 8192)
            val sink = file?.let { RandomAccessFile(it, "rw") }
            sink.use {
            response.body().use { stream ->
                if (sink != null) {
                    sink.setLength(offset)
                    sink.seek(offset)
                }
                var remaining = size - offset
                while (remaining > 0) {
                    if (!current()) return Readback.UNKNOWN
                    val count = stream.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (count <= 0) return Readback.UNKNOWN
                    capture?.let { buffer.copyInto(it, (size - remaining).toInt(), 0, count) }
                    digest.update(buffer, 0, count)
                    sink?.write(buffer, 0, count)
                    remaining -= count
                    progress(size - remaining)
                }
                val end = stream.read()
                return when {
                    !current() -> Readback.UNKNOWN
                    end != -1 -> Readback.LENGTH
                    digest.digest().hex() != expected -> Readback.DIGEST
                    else -> Readback.MATCH
                }
            }
            }
        }
    }

    private fun addresses(uri: URI, current: () -> Boolean): List<InetAddress> {
        if (!current()) throw IOException("Delivery review expired")
        val pinned = resolve(uri.host)
        if (!current() || pinned.isEmpty() || !HomeServices.admits(uri, pinned, HomeServices.Use.WEBDAV))
            throw IOException("The WebDAV destination is unavailable")
        return pinned
    }

    companion object {
        private const val TIMEOUT = 20_000
        private const val JOIN_TIMEOUT = 180_000
        private const val MAX_PROPFIND = 64 * 1024
        private const val MAX_LISTING = 4 * 1024 * 1024

        /** The server's own no, which asking again would not change, unlike a busy, locked or failing server. */
        internal fun refused(status: Int) = status in 400..499 && status !in setOf(408, 423, 425, 429) || status == 501

        internal fun strongEtag(value: String?): String? = value?.takeIf {
            it.length in 3..128 && it.first() == '"' && it.last() == '"' &&
                it.substring(1, it.length - 1).all { char -> char in '!'..'~' && char != '"' }
        }

        internal fun matchesCollection(uri: URI, xml: ByteArray): Boolean = collectionProperties(uri, xml) != null

        internal fun collectionProperties(uri: URI, xml: ByteArray): Quota? = runCatching {
            val used = "quota-used-bytes"
            val available = "quota-available-bytes"
            val values = mutableMapOf<String, Long?>()
            val pending = mutableMapOf<String, Long?>()
            fun record(target: MutableMap<String, Long?>, name: String, value: Long?) {
                target[name] = if (name in target) null else value
            }
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                setInput(xml.inputStream(), null)
            }
            val path = mutableListOf<String>()
            val response = listOf("multistatus", "response")
            val property = response + "propstat"
            val text = StringBuilder()
            var href: URI? = null
            var count = 0
            var collection = false
            var collectionProperty = false
            var propertyOk = false
            while (true) {
                when (parser.nextToken()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> return@runCatching null
                    XmlPullParser.START_TAG -> {
                        if (path == property + listOf("prop", used) || path == property + listOf("prop", available))
                            pending[path.last()] = null
                        path += if (parser.namespace == "DAV:") parser.name else ""
                        text.clear()
                        if (path == response) count++
                        if (path == property) { pending.clear(); propertyOk = false; collectionProperty = false }
                        if (path == property + listOf("prop", "resourcetype", "collection")) collectionProperty = true
                    }
                    XmlPullParser.TEXT, XmlPullParser.CDSECT -> text.append(parser.text.orEmpty())
                    XmlPullParser.END_TAG -> {
                        when (path.toList()) {
                            response + "href" -> {
                                if (href != null) return@runCatching null
                                href = uri.resolve(text.toString().trim())
                            }
                            property + "status" -> propertyOk = Regex("HTTP/[0-9.]+ 200(?: .*)?").matches(text.toString().trim())
                            property + listOf("prop", used), property + listOf("prop", available) -> {
                                val digits = text.toString().trim()
                                record(pending, path.last(), digits.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull())
                            }
                            property -> if (propertyOk) {
                                if (collectionProperty) collection = true
                                pending.forEach { (name, value) -> record(values, name, value) }
                            }
                        }
                        path.removeAt(path.lastIndex)
                        text.clear()
                    }
                }
            }
            if (count == 1 && collection && href?.let { matchingCollection(uri, it) } == true)
                Quota(values[used], values[available]) else null
        }.getOrNull()

        private fun matchingCollection(expected: URI, actual: URI): Boolean =
            actual.scheme == expected.scheme && actual.host.equals(expected.host, ignoreCase = true) &&
                (if (actual.port == -1) 443 else actual.port) == (if (expected.port == -1) 443 else expected.port) &&
                actual.rawUserInfo == null && actual.rawQuery == null && actual.rawFragment == null &&
                actual.rawPath?.trimEnd('/') == expected.rawPath.trimEnd('/')
    }
}

/** One name as one URL segment. Every byte outside the unreserved set is escaped, so a name is never read as URL syntax. */
internal fun encodedSegment(name: String) = name.toByteArray(Charsets.UTF_8).joinToString("") {
    val char = (it.toInt() and 0xff).toChar()
    if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") char.toString()
    else "%%%02X".format(it.toInt() and 0xff)
}

/** The answer to a request for exactly [length] bytes from [offset], closed with its connection. */
internal fun rangedBody(response: io.github.gamesbyian.chunks.TorrentLinkHop, offset: Long, length: Long, current: () -> Boolean): InputStream {
    val exact = response.status == 206 &&
        response.header("Content-Range")?.startsWith("bytes $offset-${offset + length - 1}/") == true
    // A server ignoring Range answers from the start, which only serves a read from the start.
    if (!exact && response.status == 200 && offset > 0) throw MappedTree.NonSeekable()
    if (!exact && response.status != 200) throw IOException("The server did not return the file (${response.status}).")
    val body = response.body()
    return object : InputStream() {
        private var left = length
        private var open = true
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }
        override fun read(target: ByteArray, at: Int, count: Int): Int {
            if (count == 0) return 0
            if (left == 0L) return -1
            if (!current()) throw IOException("The sign-in ended")
            val read = body.read(target, at, minOf(count.toLong(), left).toInt())
            if (read > 0) left -= read
            return read
        }
        override fun close() {
            if (!open) return
            open = false
            try { runCatching { body.close() } } finally { response.close() }
        }
    }
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

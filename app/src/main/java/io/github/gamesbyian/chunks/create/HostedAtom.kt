package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkAddressPolicy
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.defaultTorrentLinkResolver
import io.github.gamesbyian.chunks.defaultTorrentLinkTransport
import io.github.gamesbyian.chunks.discovery.FeedParse
import io.github.gamesbyian.chunks.discovery.FeedParser
import io.github.gamesbyian.chunks.storage.sha256
import java.io.ByteArrayOutputStream
import java.net.InetAddress

/** Anonymous readback only. Never send the local feed, its digest or saved sign-ins. */
internal class HostedAtom(
    private val resolve: (String) -> List<InetAddress> = defaultTorrentLinkResolver(WebTraffic.DELIVERY),
    private val transport: TorrentLinkTransport = defaultTorrentLinkTransport(WebTraffic.DELIVERY)
) {
    sealed interface Check {
        data object Exact : Check
        data object Unconfirmed : Check
        data object Different : Check
        data class Changes(val missing: Int, val additional: Int, val revised: Int) : Check
    }

    fun inspect(address: String, expected: ByteArray, current: () -> Boolean): Check {
        if (expected.isEmpty() || !current()) return Check.Unconfirmed
        val actual = download(address, current) ?: return Check.Unconfirmed
        if (!current()) return Check.Unconfirmed
        val result = if (actual.contentEquals(expected)) Check.Exact else changes(expected, actual)
        return if (current()) result else Check.Unconfirmed
    }

    /** Compare only individually readable listings. A parsed match never authorizes link sharing. */
    internal fun changes(expected: ByteArray, actual: ByteArray): Check {
        fun facts(bytes: ByteArray): Map<String, Pair<String, Long?>>? {
            val xml = try { bytes.decodeToString(throwOnInvalidSequence = true) }
                catch (_: java.nio.charset.CharacterCodingException) { return null }
            if (!xml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<feed xmlns=\"http://www.w3.org/2005/Atom\">") ||
                "<!" in xml || '\u0000' in xml) return null
            val feed = FeedParser.parse(bytes) as? FeedParse.Parsed ?: return null
            if (feed.truncated || feed.entries.isEmpty()) return null
            val entries = feed.entries.associate {
                val topic = it.magnetIdentity ?: return null
                topic to (it.title to it.publishedAtMillis)
            }
            return entries.takeIf { it.size == feed.entries.size }
        }
        val local = facts(expected) ?: return Check.Different
        val remote = facts(actual) ?: return Check.Different
        return Check.Changes((local.keys - remote.keys).size, (remote.keys - local.keys).size,
            local.keys.count { it in remote && local[it] != remote[it] })
    }

    /** Recipient preview only. A hosted JSON file or a generic Atom feed is not a Chunks snapshot. */
    fun receive(address: String, current: () -> Boolean): PublicShareManifest.CollectionPreview? {
        val bytes = download(address, current, PublicShareManifest.MAX_INPUT) ?: return null
        if (!current() || bytes.size > PublicShareManifest.MAX_INPUT) return null
        val xml = bytes.decodeToString(throwOnInvalidSequence = true)
        if (!xml.startsWith("<?xml")) return null
        return PublicShareManifest.previews(xml)?.takeIf { current() }
    }

    private fun download(address: String, current: () -> Boolean, limit: Int = 512 * 1024): ByteArray? {
        if (!current()) return null
        val uri = publicAtomAddress(address) ?: return null
        if (!current()) return null
        val pins = resolve(uri.host)
        if (pins.isEmpty() || !pins.all(TorrentLinkAddressPolicy::allowed) || !current()) return null
        val headers = mapOf("Accept" to PublicShareAtom.MIME, "Accept-Encoding" to "identity",
            "Cache-Control" to "no-cache")
        transport.getSigned(uri, pins, 10_000, headers, current).use { response ->
            if (response.status != 200 || !current() || response.contentLength > limit) return null
            response.body().use { input ->
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                while (current()) {
                    val count = input.read(buffer)
                    if (count == -1) {
                        if (response.contentLength >= 0 && response.contentLength != out.size().toLong()) return null
                        val bytes = out.toByteArray()
                        // A different, well-formed export still cannot replace this immutable snapshot.
                        val digest = snapshotDigest(address)
                        if (digest != null && sha256(bytes) != digest) return null
                        return bytes
                    }
                    if (count <= 0 || count > limit - out.size()) return null
                    out.write(buffer, 0, count)
                }
                return null
            }
        }
    }
}

/** Syntax only. DNS and public address checks stay behind explicit fetch consent. */
internal fun publicAtomAddress(address: String): java.net.URI? {
    val uri = (TorrentLinkCheck.inspect(address) as? TorrentLinkCheck.Fetchable)?.uri ?: return null
    return uri.takeIf {
        it.toASCIIString() == address && it.rawQuery == null && it.rawFragment == null &&
            it.rawPath.matches(Regex("(/[A-Za-z0-9_~-][A-Za-z0-9_.~-]*)+"))
    }
}

private val snapshotName = Regex("chunks-([a-f0-9]{64})[.]atom", RegexOption.IGNORE_CASE)

internal fun snapshotDigest(address: String): String? =
    snapshotName.matchEntire(address.substringAfterLast('/'))?.groupValues?.get(1)?.lowercase()

/** Only a separately supplied public folder and an immutable snapshot filename are inputs. */
internal fun publicSnapshotAddress(folder: String, filename: String): String? {
    if (!snapshotName.matches(filename) || filename != filename.lowercase() || folder.length !in 1..4096) return null
    val address = folder.removeSuffix("/") + "/" + filename
    return publicAtomAddress(address)?.toASCIIString()
}

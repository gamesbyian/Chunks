package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkAddressPolicy
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.defaultTorrentLinkResolver
import io.github.gamesbyian.chunks.defaultTorrentLinkTransport
import io.github.gamesbyian.chunks.storage.sha256
import java.io.ByteArrayOutputStream
import java.net.InetAddress

/** Anonymous readback only. Never send the local feed, its digest or saved sign-ins. */
internal class HostedAtom(
    private val resolve: (String) -> List<InetAddress> = defaultTorrentLinkResolver(WebTraffic.HOSTED_ATOM),
    private val transport: TorrentLinkTransport = defaultTorrentLinkTransport(WebTraffic.HOSTED_ATOM)
) {
    data class Listing(val position: Int, val title: String, val description: String, val date: java.time.Instant) {
        override fun toString() = "Listing($position)"
    }

    data class Difference(val selected: Listing?, val published: Listing?) {
        fun chronology(): String? {
            if (selected == null || published == null || selected == published) return null
            return when {
                selected.date < published.date -> "Public timestamp is later"
                selected.date > published.date -> "Public timestamp is earlier"
                selected.copy(position = published.position) == published -> null
                else -> "Text differs at the same timestamp"
            }
        }
    }

    sealed interface Check {
        data object Exact : Check
        data object Unconfirmed : Check
        data object Different : Check
        data class Changes(val missing: Set<String>, val additional: Set<String>,
                           val revised: Map<String, List<String>>,
                           val details: Map<String, Difference>) : Check {
            override fun toString() = "Changes(${missing.size}, ${additional.size}, ${revised.size})"
        }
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
        fun facts(bytes: ByteArray) = try {
            PublicShareManifest.atomEntries(bytes.decodeToString(throwOnInvalidSequence = true))
                .mapIndexed { i, it -> it.shareId to Listing(i + 1, it.title, it.description, it.reviewedAt) }.toMap()
        } catch (_: Exception) { null }
        val local = facts(expected) ?: return Check.Different
        val remote = facts(actual) ?: return Check.Different
        val revised = linkedMapOf<String, List<String>>()
        for ((id, selected) in local) {
            val published = remote[id] ?: continue
            if (selected.copy(position = published.position) == published) continue
            revised[id] = buildList {
                if (selected.title != published.title) add("title")
                if (selected.description != published.description) add("description")
                if (selected.date != published.date) add("date")
            }
        }
        val details = (local.keys + remote.keys).filter { local[it] != remote[it] }
            .associateWith { Difference(local[it], remote[it]) }
        return Check.Changes(local.keys - remote.keys, remote.keys - local.keys, revised, details)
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

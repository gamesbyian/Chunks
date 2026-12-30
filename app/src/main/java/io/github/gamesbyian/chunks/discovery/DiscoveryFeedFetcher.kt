package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.DownloadSignIn
import io.github.gamesbyian.chunks.HomeServices
import io.github.gamesbyian.chunks.TorrentLinkAddressPolicy
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkResult
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.TorrentLinkTransportRefusal
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.defaultTorrentLinkResolver
import io.github.gamesbyian.chunks.defaultTorrentLinkTransport
import io.github.gamesbyian.chunks.create.snapshotDigest
import io.github.gamesbyian.chunks.storage.sha256
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException

sealed class FeedFetch {
    data class Fetched(val parse: FeedParse.Parsed, val fetchedAtMillis: Long) : FeedFetch()
    data class Refused(val message: String) : FeedFetch()
    /** Discovery was turned off (or re-armed) before the result could be used; nothing is shown. */
    object Stopped : FeedFetch()
}

/**
 * One manual, read-only refresh of one subscribed RSS/Atom feed (D-DISCOVERY-20261029).
 *
 * The [DiscoveryGate] ticket is checked before resolving, before every hop and again
 * after the body is read, so turning Discovery off stops a refresh at its next step and
 * a late reply is discarded. It reuses the Add link policy: HTTPS only on every hop,
 * per-hop DNS answers pinned and refused for this device or private networks. An
 * explicitly saved feed sign-in stays on its HTTPS origin. Messages never contain the
 * feed address or its query (which may hold a passkey).
 */
class DiscoveryFeedFetcher internal constructor(
    private val gate: DiscoveryGate,
    private val resolve: (String) -> List<InetAddress>,
    private val transport: TorrentLinkTransport,
    private val clock: () -> Long,
    private val maxRedirects: Int = 5,
    private val timeoutMs: Int = 15_000,
    private val indexers: DiscoveryFeedFetcher? = null
) {
    constructor(gate: DiscoveryGate) : this(gate, defaultTorrentLinkResolver(WebTraffic.DISCOVERY),
        defaultTorrentLinkTransport(WebTraffic.DISCOVERY, HomeServices.Use.SOURCES), System::currentTimeMillis,
        indexers = DiscoveryFeedFetcher(gate, defaultTorrentLinkResolver(WebTraffic.INDEXERS),
            defaultTorrentLinkTransport(WebTraffic.INDEXERS, HomeServices.Use.SOURCES), System::currentTimeMillis))

    fun refresh(feedUrl: String): FeedFetch {
        val ticket = gate.begin() ?: return FeedFetch.Stopped
        return refresh(feedUrl, ticket)
    }

    internal fun refresh(
        feedUrl: String, ticket: DiscoveryGate.Ticket, source: FeedSubscription? = null,
        active: () -> Boolean = { true }
    ): FeedFetch {
        // Use the saved source kind for the entire redirect chain, never an untrusted URL parameter.
        if (source?.kind == FeedSubscription.Kind.TORZNAB && indexers != null)
            return indexers.refresh(feedUrl, ticket, source, active)
        fun current() = active() && gate.stillAllowed(ticket)
        if (!current()) return FeedFetch.Stopped
        val start = when (val check = TorrentLinkCheck.inspect(feedUrl)) {
            is TorrentLinkCheck.Fetchable -> check.uri
            is TorrentLinkCheck.Problem -> return FeedFetch.Refused(feedProblem(check.message))
            TorrentLinkCheck.NotALink -> return FeedFetch.Refused(NOT_HTTPS)
        }
        val signIn = source?.signIn
        if ((source?.requiresSignIn == true && signIn == null) ||
            (signIn != null && signIn.origin != DownloadSignIn.origin(start)))
            return FeedFetch.Refused(SIGN_IN_REQUIRED)
        val headers = signIn?.let { mapOf(it.header()) }.orEmpty()
        fun expired() = signIn?.expiresAt?.let { clock() >= it } == true
        var uri: URI = start
        var expectedSnapshot: String? = null
        // F06.08: an address with a query may carry a passkey or an indexer key, and a server's redirect often
        // keeps the query. Such a source is followed only within its own origin, never to another site.
        val keyed = start.rawQuery != null || signIn != null
        val origin = origin(start)
        repeat(maxRedirects + 1) {
            if (!current()) return FeedFetch.Stopped
            if (expired()) return FeedFetch.Refused(SIGN_IN_EXPIRED)
            if (!uri.scheme.equals("https", ignoreCase = true)) return FeedFetch.Refused(DOWNGRADE)
            val hop = when (val check = TorrentLinkCheck.inspect(uri.toString())) {
                is TorrentLinkCheck.Fetchable -> check
                is TorrentLinkCheck.Problem -> return FeedFetch.Refused(
                    if (check.message == TorrentLinkCheck.PLAIN_HTTP) DOWNGRADE else feedProblem(check.message))
                TorrentLinkCheck.NotALink -> return FeedFetch.Refused(UNEXPECTED)
            }
            // A redirect may introduce a Chunks snapshot but cannot remove or replace its digest.
            val digest = snapshotDigest(hop.uri.path.orEmpty())
            if (digest != null) {
                if (expectedSnapshot != null && digest != expectedSnapshot) return FeedFetch.Refused(SNAPSHOT_CHANGED)
                expectedSnapshot = digest
            }
            val host = hop.uri.host ?: return FeedFetch.Refused(UNEXPECTED)
            val addresses = try { resolve(host) } catch (_: UnknownHostException) {
                return FeedFetch.Refused(NO_HOST)
            } catch (_: SecurityException) { return FeedFetch.Refused(OFFLINE) }
            if (addresses.isEmpty()) return FeedFetch.Refused(NO_HOST)
            if (!(if (origin(uri) == origin) HomeServices.admits(uri, addresses, HomeServices.Use.SOURCES)
                else addresses.all(TorrentLinkAddressPolicy::allowed))) return FeedFetch.Refused(LOCAL_NETWORK)
            if (!current()) return FeedFetch.Stopped
            if (expired()) return FeedFetch.Refused(SIGN_IN_EXPIRED)
            try {
                transport.getSigned(uri, addresses, timeoutMs, headers) { current() && !expired() }.use { response ->
                    when (response.status) {
                        in 300..399 -> {
                            val location = response.header("Location") ?: return FeedFetch.Refused(UNEXPECTED)
                            uri = try { uri.resolve(location.trim()) } catch (_: Exception) {
                                return FeedFetch.Refused(UNEXPECTED)
                            }
                            if (keyed && origin(uri) != origin) return FeedFetch.Refused(CROSS_SITE)
                            return@use
                        }
                        401, 403 -> return FeedFetch.Refused(if (signIn == null) REFUSED else SIGN_IN_REFUSED)
                        404, 410 -> return FeedFetch.Refused(NOT_FOUND)
                        429, in 500..599 -> return FeedFetch.Refused(BUSY)
                        200 -> {
                            val bytes = read(response) ?: return FeedFetch.Refused(FeedParser.TOO_LARGE)
                            if (!current()) return FeedFetch.Stopped
                            if (expectedSnapshot != null && sha256(bytes) != expectedSnapshot)
                                return FeedFetch.Refused(SNAPSHOT_CHANGED)
                            return when (val parsed = FeedParser.parse(bytes)) {
                                is FeedParse.Parsed -> FeedFetch.Fetched(parsed, clock())
                                is FeedParse.Refused -> FeedFetch.Refused(parsed.message)
                            }
                        }
                        else -> return FeedFetch.Refused(UNEXPECTED)
                    }
                }
            } catch (refused: TorrentLinkTransportRefusal) {
                if (!current()) return FeedFetch.Stopped
                if (expired()) return FeedFetch.Refused(SIGN_IN_EXPIRED)
                return FeedFetch.Refused(when (refused.reason) {
                    TorrentLinkResult.LOCAL_NETWORK -> LOCAL_NETWORK
                    TorrentLinkResult.PROXY -> PROXY
                    else -> UNEXPECTED
                })
            } catch (_: SocketTimeoutException) { return FeedFetch.Refused(TIMEOUT)
            } catch (_: java.io.InterruptedIOException) { return FeedFetch.Refused(TIMEOUT)
            } catch (_: UnknownHostException) { return FeedFetch.Refused(NO_HOST)
            } catch (_: IOException) { return FeedFetch.Refused(OFFLINE) }
        }
        return FeedFetch.Refused(TOO_MANY_REDIRECTS)
    }

    private fun origin(u: URI): String? {
        val scheme = u.scheme?.lowercase(java.util.Locale.ROOT) ?: return null
        val host = u.host?.lowercase(java.util.Locale.ROOT) ?: return null
        val port = if (u.port >= 0) u.port else if (scheme == "https") 443 else if (scheme == "http") 80 else -1
        return "$scheme://$host:$port"
    }

    /** Null when the reply exceeds the feed bound. */
    private fun read(response: TorrentLinkHop): ByteArray? {
        if (response.contentLength > FeedParser.MAX_BYTES) return null
        val out = java.io.ByteArrayOutputStream()
        response.body().use { input ->
            val buffer = ByteArray(16 * 1024)
            var emptyReads = 0
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0) { if (++emptyReads > 16) throw IOException("no progress"); continue }
                emptyReads = 0
                if (out.size() + n > FeedParser.MAX_BYTES) return null
                out.write(buffer, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun feedProblem(message: String) = when (message) {
        TorrentLinkCheck.PLAIN_HTTP -> NOT_HTTPS
        TorrentLinkCheck.CREDENTIALS -> CREDENTIALS
        else -> UNSUPPORTED
    }

    companion object {
        internal fun watch(gate: DiscoveryGate) = DiscoveryFeedFetcher(gate,
            defaultTorrentLinkResolver(WebTraffic.WATCH_FEEDS),
            defaultTorrentLinkTransport(WebTraffic.WATCH_FEEDS, HomeServices.Use.SOURCES),
            System::currentTimeMillis, indexers = DiscoveryFeedFetcher(gate,
                defaultTorrentLinkResolver(WebTraffic.WATCH_INDEXERS),
                defaultTorrentLinkTransport(WebTraffic.WATCH_INDEXERS, HomeServices.Use.SOURCES),
                System::currentTimeMillis))

        internal fun intake(gate: DiscoveryGate) = DiscoveryFeedFetcher(gate,
            defaultTorrentLinkResolver(WebTraffic.INTAKE_FEEDS),
            defaultTorrentLinkTransport(WebTraffic.INTAKE_FEEDS, HomeServices.Use.SOURCES),
            System::currentTimeMillis)

        const val SNAPSHOT_CHANGED = "The feed does not match the Chunks snapshot link. Ask the publisher for a current link."
        const val NOT_HTTPS = "Chunks reads feeds over HTTPS only. Use the feed's https:// address."
        const val CREDENTIALS = "This feed address contains a username or password. Chunks does not send those."
        const val UNSUPPORTED = "This feed address cannot be used. Check that it is a complete https:// address."
        const val CROSS_SITE = "This source redirected to a different site. Chunks stopped to keep its address and sign-in private."
        const val DOWNGRADE = "The feed redirected to an insecure http:// address, so Chunks stopped."
        const val LOCAL_NETWORK = "This source is on a private network or this device. Allow a private address where you add sources, or use a public HTTPS address."
        const val PROXY = "Chunks cannot verify the destination behind this network proxy, so the feed was not read."
        const val NO_HOST = "The feed's site could not be found. Check the address or your connection."
        const val TIMEOUT = "The feed's site did not answer in time. You can try again."
        const val OFFLINE = "The feed could not be read. Check your connection and try again."
        const val TOO_MANY_REDIRECTS = "The feed redirected too many times."
        const val REFUSED = "The site refused this feed. Its key may have expired or been revoked."
        const val SIGN_IN_REQUIRED = "This feed requires its own sign-in. Save a sign-in for this source before reading it."
        const val SIGN_IN_EXPIRED = "This feed’s saved sign-in expired. Replace it before reading this source."
        const val SIGN_IN_REFUSED = "The feed refused this sign-in. Check its permission or replace it for this source."
        const val NOT_FOUND = "The site says this feed no longer exists."
        const val BUSY = "The feed's site is busy or limiting requests. Try again later."
        const val UNEXPECTED = "The feed's site returned an unexpected response."
    }
}

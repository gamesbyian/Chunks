package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.DownloadSignIn
import io.github.gamesbyian.chunks.HomeServices
import io.github.gamesbyian.chunks.IncompletePinnedBody
import io.github.gamesbyian.chunks.TorrentLinkAddressPolicy
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.TorrentLinkResult
import io.github.gamesbyian.chunks.TorrentLinkRoute
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.TorrentLinkTransportRefusal
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.create.snapshotDigest
import io.github.gamesbyian.chunks.defaultTorrentLinkRoute
import io.github.gamesbyian.chunks.requireCompleteBody
import io.github.gamesbyian.chunks.storage.sha256
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import io.github.gamesbyian.chunks.l10n.tr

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
class DiscoveryFeedFetcher private constructor(
    private val gate: DiscoveryGate,
    private val feed: TorrentLinkRoute,
    private val indexers: TorrentLinkRoute? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxRedirects: Int = 5,
    private val timeoutMs: Int = 15_000
) {
    internal constructor(
        gate: DiscoveryGate, resolve: (String) -> List<InetAddress>, transport: TorrentLinkTransport,
        clock: () -> Long, maxRedirects: Int = 5, timeoutMs: Int = 15_000
    ) : this(gate, TorrentLinkRoute(resolve, transport), clock = clock,
        maxRedirects = maxRedirects, timeoutMs = timeoutMs)

    constructor(gate: DiscoveryGate) : this(gate, feedRoute(WebTraffic.DISCOVERY), feedRoute(WebTraffic.INDEXERS))

    fun refresh(feedUrl: String): FeedFetch {
        val ticket = gate.begin() ?: return FeedFetch.Stopped
        return refresh(feedUrl, ticket)
    }

    internal fun refresh(
        feedUrl: String, ticket: DiscoveryGate.Ticket, source: FeedSubscription? = null,
        verifyBeforeRequest: (() -> Boolean)? = null,
        active: () -> Boolean = { true }
    ): FeedFetch {
        // Use the saved source kind for the entire redirect chain, never an untrusted URL parameter.
        val route = if (source?.kind == FeedSubscription.Kind.TORZNAB) indexers ?: feed else feed
        fun current() = active() && gate.stillAllowed(ticket)
        if (!current()) return FeedFetch.Stopped
        val start = when (val check = TorrentLinkCheck.inspect(feedUrl)) {
            is TorrentLinkCheck.Fetchable -> check.uri
            is TorrentLinkCheck.Problem -> return FeedFetch.Refused(feedProblem(check.kind))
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
                    if (check.kind == TorrentLinkCheck.Problem.Kind.PLAIN_HTTP) DOWNGRADE else feedProblem(check.kind))
                TorrentLinkCheck.NotALink -> return FeedFetch.Refused(UNEXPECTED)
            }
            // A redirect may introduce a Chunks snapshot but cannot remove or replace its digest.
            val digest = snapshotDigest(hop.uri.path.orEmpty())
            if (digest != null) {
                if (expectedSnapshot != null && digest != expectedSnapshot) return FeedFetch.Refused(SNAPSHOT_CHANGED)
                expectedSnapshot = digest
            }
            val host = hop.uri.host ?: return FeedFetch.Refused(UNEXPECTED)
            val addresses = try { route.resolve(host) } catch (_: UnknownHostException) {
                return FeedFetch.Refused(NO_HOST)
            } catch (_: SecurityException) { return FeedFetch.Refused(OFFLINE) }
            if (addresses.isEmpty()) return FeedFetch.Refused(NO_HOST)
            if (!(if (origin(uri) == origin) HomeServices.admits(uri, addresses, HomeServices.Use.SOURCES)
                else addresses.all(TorrentLinkAddressPolicy::allowed))) return FeedFetch.Refused(LOCAL_NETWORK)
            if (!current()) return FeedFetch.Stopped
            if (verifyBeforeRequest != null && (!verifyBeforeRequest() || !current())) return FeedFetch.Stopped
            if (expired()) return FeedFetch.Refused(SIGN_IN_EXPIRED)
            try {
                route.transport.getSigned(uri, addresses, timeoutMs, headers) { current() && !expired() }.use { response ->
                    if (!current()) return FeedFetch.Stopped
                    if (expired()) return FeedFetch.Refused(SIGN_IN_EXPIRED)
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
                            val bytes = response.requireCompleteBody(FeedParser.MAX_BYTES) { current() && !expired() }
                            if (expectedSnapshot != null && sha256(bytes) != expectedSnapshot)
                                return FeedFetch.Refused(SNAPSHOT_CHANGED)
                            val parsed = FeedParser.parse(bytes)
                            if (!current()) return FeedFetch.Stopped
                            if (expired()) return FeedFetch.Refused(SIGN_IN_EXPIRED)
                            return when (parsed) {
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
                return FeedFetch.Refused(when (refused.kind) {
                    TorrentLinkTransportRefusal.Kind.LOCAL_NETWORK -> LOCAL_NETWORK
                    TorrentLinkTransportRefusal.Kind.PROXY -> PROXY
                    TorrentLinkTransportRefusal.Kind.OTHER -> UNEXPECTED
                })
            } catch (failure: IOException) {
                if (!current()) return FeedFetch.Stopped
                if (expired()) return FeedFetch.Refused(SIGN_IN_EXPIRED)
                return FeedFetch.Refused(when (failure) {
                    is IncompletePinnedBody -> if (failure.exceedsLimit) FeedParser.TOO_LARGE else UNEXPECTED
                    is java.io.InterruptedIOException -> TIMEOUT
                    is UnknownHostException -> NO_HOST
                    else -> OFFLINE
                })
            }
        }
        return FeedFetch.Refused(TOO_MANY_REDIRECTS)
    }

    private fun origin(u: URI): String? {
        val scheme = u.scheme?.lowercase(java.util.Locale.ROOT) ?: return null
        val host = u.host?.lowercase(java.util.Locale.ROOT) ?: return null
        val port = if (u.port >= 0) u.port else if (scheme == "https") 443 else if (scheme == "http") 80 else -1
        return "$scheme://$host:$port"
    }

    private fun feedProblem(kind: TorrentLinkCheck.Problem.Kind) = when (kind) {
        TorrentLinkCheck.Problem.Kind.PLAIN_HTTP -> NOT_HTTPS
        TorrentLinkCheck.Problem.Kind.CREDENTIALS -> CREDENTIALS
        TorrentLinkCheck.Problem.Kind.OTHER -> UNSUPPORTED
    }

    companion object {
        private fun feedRoute(traffic: WebTraffic) = defaultTorrentLinkRoute(traffic, HomeServices.Use.SOURCES)

        internal fun watch(gate: DiscoveryGate) = DiscoveryFeedFetcher(gate, feedRoute(WebTraffic.WATCH_FEEDS),
            feedRoute(WebTraffic.WATCH_INDEXERS))

        internal fun intake(gate: DiscoveryGate) = DiscoveryFeedFetcher(gate, feedRoute(WebTraffic.INTAKE_FEEDS))

        val SNAPSHOT_CHANGED: String get() = tr("discovery.discovery_feed_fetcher.the_feed_does_not_match_the_chunks",
            "The feed does not match the Chunks snapshot link. Ask the publisher for a current link.")
        val NOT_HTTPS: String get() = tr("discovery.discovery_feed_fetcher.chunks_reads_feeds_over_https_only_use",
            "Chunks reads feeds over HTTPS only. Use the feed's https:// address.")
        val CREDENTIALS: String get() = tr("discovery.discovery_feed_fetcher.this_feed_address_contains_a_username_or",
            "This feed address contains a username or password. Chunks does not send those.")
        val UNSUPPORTED: String get() = tr("discovery.discovery_feed_fetcher.this_feed_address_cannot_be_used_check",
            "This feed address cannot be used. Check that it is a complete https:// address.")
        val CROSS_SITE: String get() = tr("discovery.discovery_feed_fetcher.this_source_redirected_to_a_different_site",
            "This source redirected to a different site. Chunks stopped to keep its address and sign-in private.")
        val DOWNGRADE: String get() = tr("discovery.discovery_feed_fetcher.the_feed_redirected_to_an_insecure_http",
            "The feed redirected to an insecure http:// address, so Chunks stopped.")
        val LOCAL_NETWORK: String get() = tr("discovery.discovery_feed_fetcher.this_source_is_on_a_private_network",
            "This source is on a private network or this device. Allow a private address where you add sources, or use a public HTTPS " +
            "address.")
        val PROXY: String get() = tr("discovery.discovery_feed_fetcher.chunks_cannot_verify_the_destination_behind_this",
            "Chunks cannot verify the destination behind this network proxy, so the feed was not read.")
        val NO_HOST: String get() = tr("discovery.discovery_feed_fetcher.the_feeds_site_could_not_be_found",
            "The feed's site could not be found. Check the address or your connection.")
        val TIMEOUT: String get() = tr("discovery.discovery_feed_fetcher.the_feeds_site_did_not_answer_in",
            "The feed's site did not answer in time. You can try again.")
        val OFFLINE: String get() = tr("discovery.discovery_feed_fetcher.the_feed_could_not_be_read_check",
            "The feed could not be read. Check your connection and try again.")
        val TOO_MANY_REDIRECTS: String get() = tr("discovery.discovery_feed_fetcher.the_feed_redirected_too_many_times",
            "The feed redirected too many times.")
        val REFUSED: String get() = tr("discovery.discovery_feed_fetcher.the_site_refused_this_feed_its_key",
            "The site refused this feed. Its key may have expired or been revoked.")
        val SIGN_IN_REQUIRED: String get() = tr("discovery.discovery_feed_fetcher.this_feed_requires_its_own_sign_in",
            "This feed requires its own sign-in. Save a sign-in for this source before reading it.")
        val SIGN_IN_EXPIRED: String get() = tr("discovery.discovery_feed_fetcher.this_feeds_saved_sign_in_expired_replace",
            "This feed’s saved sign-in expired. Replace it before reading this source.")
        val SIGN_IN_REFUSED: String get() = tr("discovery.discovery_feed_fetcher.the_feed_refused_this_sign_in_check",
            "The feed refused this sign-in. Check its permission or replace it for this source.")
        val NOT_FOUND: String get() = tr("discovery.discovery_feed_fetcher.the_site_says_this_feed_no_longer",
            "The site says this feed no longer exists.")
        val BUSY: String get() = tr("discovery.discovery_feed_fetcher.the_feeds_site_is_busy_or_limiting",
            "The feed's site is busy or limiting requests. Try again later.")
        val UNEXPECTED: String get() = tr("discovery.discovery_feed_fetcher.the_feeds_site_returned_an_unexpected_response",
            "The feed's site returned an unexpected response.")
    }
}

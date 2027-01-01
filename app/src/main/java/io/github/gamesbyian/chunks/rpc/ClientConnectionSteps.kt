package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.joinedWithAnd
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O082/F08.12: the way to one client's address, one step at a time: its name, its port, its certificate and what its
 * web server answers. It takes the same saved proxy and certificate rules as every real request and never sends a
 * login, so it says where a connection stops without risking anything. Later steps are not tried after a failure.
 */
internal object ClientConnectionSteps {
    enum class Step(private val labelMessage: Message) { NAME(message("rpc.client_connection_steps.find_the_address", "Find the address")), PORT(message("rpc.client_connection_steps.reach_the_port",
        "Reach the port")), SECURE(message("rpc.client_connection_steps.secure_connection",
        "Secure connection")), ANSWER(message("rpc.client_connection_steps.web_server_answer",
        "Web server answer"));
        val label: String get() = labelMessage.text }
    enum class Outcome { PASSED, FAILED, NOT_NEEDED, NOT_TRIED }
    data class Result(val step: Step, val outcome: Outcome, val detail: String, val millis: Long = 0)

    private const val MAX_ADDRESSES = 6
    private const val TIMEOUT_MS = 5_000

    /** The address as every client uses it, or null: one https server, or plain http on this device. */
    fun target(typed: String): URI? {
        val text = typed.trim().let { if ("://" in it) it else "https://$it" }
        val uri = try { URI(text) } catch (_: Exception) { return null }
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
        if (uri.rawUserInfo != null || uri.port != -1 && uri.port !in 1..65535) return null
        val secure = uri.scheme.equals("https", true)
        if (!secure && !(uri.scheme.equals("http", true) && host.lowercase() in listOf("127.0.0.1", "localhost", "[::1]"))) return null
        val port = if (uri.port == -1) (if (secure) 443 else 80) else uri.port
        return URI((if (secure) "https" else "http") + "://${host.lowercase()}:$port${uri.rawPath.orEmpty().ifEmpty { "/" }}")
    }

    /** Reports each step to the caller after its bounded, read-only network work. */
    suspend fun run(target: URI, name: String,
                    lookup: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
                    report: (Result) -> Unit) {
        val secure = target.scheme == "https"
        val account = if (secure) ClientAccount.of(target.toString(), name) else null
        val saved = runInterruptible(Dispatchers.IO) { account?.let { ClientTrusts.routes.lookup(it.origin) } }
        val route = when (saved) {
            null, ClientRouteLookup.None -> null
            is ClientRouteLookup.Saved -> saved.route
            ClientRouteLookup.Unreadable -> {
                report(Result(Step.NAME, Outcome.FAILED, tr("rpc.client_connection_steps.the_saved_proxy_for_this_client_cannot",
                    "The saved proxy for this client cannot be read, so Chunks does not connect. Remove it or save a new one under " +
                    "Proxy for this client.")))
                return skip(Step.NAME, report)
            }
        }
        val whom = if (route == null) tr("rpc.client_connection_steps.server", "server") else tr("rpc.client_connection_steps.proxy", "proxy")
        val host = route?.host ?: target.host
        val port = route?.port ?: target.port
        var addresses = emptyList<InetAddress>()
        suspend fun step(step: Step, work: suspend () -> Pair<Boolean, String>): Boolean {
            val began = System.nanoTime()
            val (passed, detail) = try { work() } catch (failure: IOException) { false to explain(step, failure, route) }
                catch (_: SecurityException) { false to tr("rpc.client_connection_steps.this_device_did_not_allow_the_connection",
                    "This device did not allow the connection.") }
            report(Result(step, if (passed) Outcome.PASSED else Outcome.FAILED, detail, (System.nanoTime() - began) / 1_000_000))
            if (!passed) skip(step, report)
            return passed
        }
        if (!step(Step.NAME) {
                addresses = runInterruptible(Dispatchers.IO) { lookup(host).distinct() }
                if (addresses.isEmpty()) false to tr("rpc.client_connection_steps.no_address_was_found_for_the",
                    "No address was found for the {whom}.",
                    whom)
                else true to if (host.startsWith("[") || host.all { it.isDigit() || it == '.' }) tr("rpc.client_connection_steps.the_is_given_as_a_number_so",
                    "The {whom} is given as a number, so no lookup is needed.",
                    whom)
                    else tr("rpc.client_connection_steps.the_has", "The {whom} has {families}.", whom, families(addresses))
            }) return
        if (!step(Step.PORT) {
                val tried = addresses.take(MAX_ADDRESSES)
                val failures = coroutineScope {
                    tried.map { address ->
                        async {
                            try {
                                withDirectSocket(address, port, TIMEOUT_MS) { true }
                                    ?: throw SocketTimeoutException(tr("rpc.client_connection_steps.connection_probe_timed_out",
                                        "Connection probe timed out"))
                                null
                            } catch (refused: IOException) {
                                refused
                            }
                        }
                    }.awaitAll()
                }
                val answered = tried.filterIndexed { index, _ -> failures[index] == null }
                if (answered.isEmpty()) throw failures.lastOrNull() ?: IOException(tr("rpc.client_connection_steps.no_address",
                    "No address"))
                true to tr("rpc.client_connection_steps.the_accepts_connections_on_port",
                    "The {whom} accepts connections on port {port}.{detail}",
                    whom, port, if (answered.size == tried.size) "" else
                    tr("rpc.client_connection_steps.only_of_addresses_answered_a_connection_that",
                        " Only {answeredCount} of {triedCount} addresses answered ({families}). A connection that tries another one " +
                        "first can be slow or fail.",
                        answered.size, tried.size, families(answered)))
            }) return
        if (account == null) report(Result(Step.SECURE, Outcome.NOT_NEEDED, tr("rpc.client_connection_steps.this_is_a_plain_connection_inside_this",
            "This is a plain connection inside this device.")))
        else if (!step(Step.SECURE) {
                val seen = runInterruptible(Dispatchers.IO) { ClientTrusts.greet(account) }
                true to tr("rpc.client_connection_steps.the_certificate_is_accepted_it_is_for",
                    "The certificate is accepted. It is for {subject} and valid until {getDateInstanceFormat}.",
                    seen.subject, java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(seen.until)))
            }) return
        step(Step.ANSWER) { answered(status(target, name)) }
    }

    private fun skip(after: Step, report: (Result) -> Unit) =
        Step.entries.filter { it > after }.forEach { report(Result(it, Outcome.NOT_TRIED, tr("rpc.client_connection_steps.not_tried_because_an_earlier_step_failed",
            "Not tried, because an earlier step failed."))) }

    private fun families(addresses: List<InetAddress>): String {
        val six = addresses.count { it is Inet6Address }
        val four = addresses.size - six
        val counts = joinedWithAnd(listOfNotNull("$four IPv4".takeIf { four > 0 }, "$six IPv6".takeIf { six > 0 }))
        return tr("rpc.client_connection_steps.addresses", "{counts} {number, plural, one {address} other {addresses}}",
            counts, addresses.size)
    }

    /** One request without a login. A redirect is reported, never followed. */
    private suspend fun status(target: URI, name: String): Int =
        ClientRpcHttp.exchange(target, name, "GET", null, null, emptyMap(),
            timeoutMs = TIMEOUT_MS.toLong(), readTimeoutMs = 2L * TIMEOUT_MS) { it.code }

    private fun answered(status: Int): Pair<Boolean, String> = when (status) {
        -1 -> false to tr("rpc.client_connection_steps.something_answered_but_it_is_not_a",
            "Something answered, but it is not a web server. Check the port.")
        HttpURLConnection.HTTP_UNAUTHORIZED -> true to tr("rpc.client_connection_steps.it_asks_for_a_login_nothing_on",
            "It asks for a login. Nothing on the way there is wrong, so check the username and password next.")
        HttpURLConnection.HTTP_FORBIDDEN -> true to tr("rpc.client_connection_steps.it_answers_but_refuses_requests_without_a",
            "It answers, but refuses requests without a login or from this address (403). If the login is right, check the client's " +
            "allowed addresses or host names.")
        HttpURLConnection.HTTP_NOT_FOUND -> false to tr("rpc.client_connection_steps.it_answers_but_has_nothing_at_this",
            "It answers, but has nothing at this path (404). Check the path after the host name.")
        in 300..399 -> false to tr("rpc.client_connection_steps.it_sends_visitors_to_another_address_chunks",
            "It sends visitors to another address ({status}). Chunks does not follow that. Enter the final address, often the same " +
            "one with or without a slash at the end.",
            status)
        502, 503, 504 -> false to tr("rpc.client_connection_steps.a_web_server_answers_but_the_client",
            "A web server answers, but the client behind it does not ({status}). Check that the client is running.",
            status)
        in 500..599 -> false to tr("rpc.client_connection_steps.it_reports_an_error_of_its_own",
            "It reports an error of its own ({status}). Check its log.",
            status)
        else -> true to tr("rpc.client_connection_steps.it_answers", "It answers ({status}).", status)
    }

    private fun explain(step: Step, failure: IOException, route: ClientRoute?): String {
        val stage = TransportFailure.stageOf(failure)
        val through = if (route != null && step > Step.PORT) tr("rpc.client_connection_steps.the_proxy_may_also_have_refused_this",
            " The proxy may also have refused this client's address or its sign-in.") else ""
        return stage.explanation + through
    }
}

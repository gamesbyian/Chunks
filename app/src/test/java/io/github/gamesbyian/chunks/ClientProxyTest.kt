package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.rpc.ClientAccount
import io.github.gamesbyian.chunks.rpc.ClientConnectionSteps
import io.github.gamesbyian.chunks.rpc.ClientRoute
import io.github.gamesbyian.chunks.rpc.ClientRouteLookup
import io.github.gamesbyian.chunks.rpc.ClientRouteSource
import io.github.gamesbyian.chunks.rpc.ClientTrust
import io.github.gamesbyian.chunks.rpc.ClientTrustLookup
import io.github.gamesbyian.chunks.rpc.ClientTrustSource
import io.github.gamesbyian.chunks.rpc.ClientTrusts
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.ProxySignIn
import io.github.gamesbyian.chunks.rpc.ProxySignInLookup
import io.github.gamesbyian.chunks.rpc.ProxySignInSource
import io.github.gamesbyian.chunks.rpc.ProxySignIns
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.TransportFailure
import java.io.IOException
import java.net.Authenticator
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Collections
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O072: a remote client's requests go through the proxy saved for its server, and never around it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w480dp-h1800dp")
class ClientProxyTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    /** A throwaway certificate for 127.0.0.1 made for this test; its key protects nothing. */
    private val keys = KeyStore.getInstance("PKCS12").apply { load(Base64.getDecoder().decode(KEYS).inputStream(), "changeit".toCharArray()) }
    private val trust = ClientTrust.pinned(listOf(ClientTrust.certificateDigest(keys.getCertificate("s") as X509Certificate)))
    private val asked = Collections.synchronizedList(mutableListOf<String>())

    /** Answers every request with 404 and keeps its first line. */
    private fun <T> serving(status: String = "404 Not Found", use: (Int) -> T): T {
        val tls = SSLContext.getInstance("TLS").apply { init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, "changeit".toCharArray()) }.keyManagers, null, null) }
        val server = tls.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) { while (true) { val client = try { server.accept() } catch (_: IOException) { break }
            thread(isDaemon = true) { client.use { try {
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) { val next = it.getInputStream().read(); if (next < 0) return@use; head.append(next.toChar()) }
                asked += head.toString()
                it.getOutputStream().apply { write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); flush() }
            } catch (_: IOException) { } } } } }
        return try { use(server.localPort) } finally { server.close() }
    }

    @Test fun aServerWithAProxyIsReachedOnlyThroughIt() {
        val source = ClientTrusts.source; val routes = ClientTrusts.routes
        try {
            for (socks in listOf(false, true)) TunnelProxy(socks).use { proxy -> serving { port ->
                val account = requireNotNull(ClientAccount.of("https://127.0.0.1:$port/x", "user"))
                ClientTrusts.source = ClientTrustSource { ClientTrustLookup.Saved(trust) }
                val route = requireNotNull(ClientRoute.parse("${if (socks) "socks5" else "http"}://127.0.0.1:${proxy.port}"))
                fun ask() = runBlocking { runCatching {
                    TransmissionClient(RemoteCredentials("https://127.0.0.1:$port/transmission/rpc", "user", "secret-pw")).torrents() } }

                asked.clear()
                assertEquals("CN=proxied-server", ClientTrusts.check(account, route))
                assertTrue("a check sends no request", asked.isEmpty())
                assertEquals(listOf(port), proxy.targets.toList())

                ClientTrusts.routes = ClientRouteSource { if (it == account.origin) ClientRouteLookup.Saved(route) else ClientRouteLookup.None }
                ask()
                assertTrue("the request arrived", asked.isNotEmpty())
                assertTrue("through the proxy", proxy.targets.size > 1 && proxy.targets.all { it == port })
                assertTrue("without the login", proxy.heard.none { "authorization" in it.lowercase() || "secret" in it || "transmission" in it })

                // Neither a refusing, a missing nor an unreadable proxy falls back to a direct connection.
                TunnelProxy(socks, refuse = true).use { closed ->
                    asked.clear()
                    val blocked = route.copy(port = closed.port)
                    ClientTrusts.routes = ClientRouteSource { ClientRouteLookup.Saved(blocked) }
                    assertTrue(ask().isFailure)
                    assertTrue("the refusing proxy was asked", closed.targets.isNotEmpty())
                    closed.close()
                    assertTrue(ask().isFailure)
                    ClientTrusts.routes = ClientRouteSource { ClientRouteLookup.Unreadable }
                    assertTrue(ask().isFailure)
                    assertTrue("$asked", asked.isEmpty())
                }
            } }
        } finally {
            ClientTrusts.source = source
            ClientTrusts.routes = routes
        }
    }

    /** The platform's own stack asks for the sign-in, so this also proves that nothing but the proxy receives it.
     *  Desktop Java refuses Basic for tunnels by default, so the HTTP half runs installed. */
    @Test fun aProxySignInReachesOnlyThatProxy() {
        val source = ClientTrusts.source; val signIns = ProxySignIns.source
        Authenticator.setDefault(ProxySignIns.authenticator)
        try {
            ClientTrusts.source = ClientTrustSource { ClientTrustLookup.Saved(trust) }
            for (socks in listOf(true)) TunnelProxy(socks, login = "gate:pa ss:wörd").use { proxy -> serving { port ->
                val account = requireNotNull(ClientAccount.of("https://127.0.0.1:$port/x", "user"))
                val route = requireNotNull(ClientRoute.parse("${if (socks) "socks5" else "http"}://127.0.0.1:${proxy.port}"))
                fun saved(password: String) = ProxySignInSource {
                    if (it == route.text) ProxySignInLookup.Saved(requireNotNull(ProxySignIn.of("gate", password))) else ProxySignInLookup.None }

                ProxySignIns.source = ProxySignInSource { ProxySignInLookup.None }
                assertTrue(runCatching { ClientTrusts.check(account, route) }.isFailure)
                assertTrue("nothing was offered", proxy.logins.none { "gate" in it })
                ProxySignIns.source = ProxySignInSource { ProxySignInLookup.Unreadable }
                assertTrue(runCatching { ClientTrusts.check(account, route) }.isFailure)
                proxy.logins.clear()

                ProxySignIns.source = saved("wrong")
                assertTrue(runCatching { ClientTrusts.check(account, route) }.isFailure)
                assertTrue("a refused password is not repeated without end", proxy.logins.size in 1..8)
                assertTrue(proxy.targets.isEmpty())

                ProxySignIns.source = saved("pa ss:wörd")
                assertEquals("CN=proxied-server", ClientTrusts.check(account, route))
                assertEquals("gate:pa ss:wörd", proxy.logins.last())
                assertTrue("the server heard nothing", asked.none { "proxy-auth" in it.lowercase() })

                // A login prompt from a server, or from another proxy, is never answered.
                assertEquals(null, ProxySignIns.answer(false, false, "127.0.0.1", InetAddress.getByName("127.0.0.1"), proxy.port))
                assertEquals(null, ProxySignIns.answer(!socks, socks, "127.0.0.1", InetAddress.getByName("127.0.0.1"), proxy.port))
                assertEquals(null, ProxySignIns.answer(socks, !socks, "127.0.0.1", InetAddress.getByName("127.0.0.1"), port))
            } }
        } finally {
            Authenticator.setDefault(null)
            ClientTrusts.source = source
            ProxySignIns.source = signIns
        }
    }

    @Test fun delugeUsesTheExactSavedProxyAndCertificateForItsCancellablePost() {
        val source = ClientTrusts.source
        val routes = ClientTrusts.routes
        val signIns = ProxySignIns.source
        Authenticator.setDefault(ProxySignIns.authenticator)
        try {
            for (socks in listOf(false, true)) TunnelProxy(socks, login = "gate:pa ss:wörd").use { proxy ->
                serving("503 Service Unavailable") { port ->
                    val endpoint = java.net.URI("https://127.0.0.1:$port/remote/json")
                    val account = requireNotNull(ClientAccount.of(endpoint.toString(), ""))
                    val route = ClientRoute(socks, "127.0.0.1", proxy.port)
                    ClientTrusts.routes = ClientRouteSource {
                        if (it == account.origin) ClientRouteLookup.Saved(route) else ClientRouteLookup.None
                    }
                    ClientTrusts.source = ClientTrustSource {
                        if (it == account) ClientTrustLookup.Saved(trust) else ClientTrustLookup.Unreadable
                    }
                    ProxySignIns.source = ProxySignInSource {
                        if (it == route.text) ProxySignInLookup.Saved(requireNotNull(ProxySignIn.of("gate", "pa ss:wörd")))
                        else ProxySignInLookup.None
                    }
                    fun ask() = runBlocking {
                        DelugeReadOnlyRpc.HttpWire.exchange(DelugeReadOnlyRpc.Request(endpoint, "{}".toByteArray(), "_session_id=fixture"))
                    }
                    asked.clear()
                    assertEquals(503, ask().status)
                    val serverRequest = asked.single()
                    assertTrue(serverRequest.startsWith("POST /remote/json HTTP/1.1"))
                    assertTrue(serverRequest.contains("Cookie: _session_id=fixture", ignoreCase = true))
                    assertTrue(!serverRequest.contains("Proxy-Authorization", ignoreCase = true))
                    assertEquals(listOf(port), proxy.targets.toList())
                    assertEquals("gate:pa ss:wörd", proxy.logins.last())

                    val wrongTrust = ClientTrust.pinned(listOf("a".repeat(64)))
                    ClientTrusts.source = ClientTrustSource { ClientTrustLookup.Saved(wrongTrust) }
                    assertEquals(TransportFailure.Stage.TLS_CHANGED,
                        TransportFailure.stageOf(requireNotNull(runCatching { ask() }.exceptionOrNull())))
                    assertEquals(listOf(serverRequest), asked.toList())
                    val tunnels = proxy.targets.toList()
                    ClientTrusts.routes = ClientRouteSource { ClientRouteLookup.Unreadable }
                    assertTrue(runCatching { ask() }.isFailure)
                    assertEquals(tunnels, proxy.targets.toList())
                    assertEquals(listOf(serverRequest), asked.toList())
                }
            }
        } finally {
            Authenticator.setDefault(null)
            ClientTrusts.source = source
            ClientTrusts.routes = routes
            ProxySignIns.source = signIns
        }
    }

    /** O082: each step on the way to a client is told apart, through the same proxy and certificate rules, without a login. */
    @Test fun theStepThatStopsAConnectionIsNamed() {
        val source = ClientTrusts.source; val routes = ClientTrusts.routes
        fun steps(address: String) = kotlinx.coroutines.runBlocking {
            buildList {
                ClientConnectionSteps.run(requireNotNull(ClientConnectionSteps.target(address)), "user") { add(it) }
            }
        }
        fun List<ClientConnectionSteps.Result>.outcomes() = joinToString("") { it.outcome.name.first().toString() + it.outcome.name.last() }
        try {
            ClientTrusts.source = ClientTrustSource { ClientTrustLookup.Saved(trust) }
            serving("401 Unauthorized") { port ->
                val passed = steps("127.0.0.1:$port/transmission/rpc")
                assertEquals("$passed", "PDPDPDPD", passed.outcomes())
                assertTrue(passed[2].detail.contains("CN=proxied-server"))
                assertTrue(passed[3].detail.contains("asks for a login"))
                assertTrue("the exact path", asked.single().startsWith("GET /transmission/rpc HTTP"))
                assertTrue("no login", asked.none { "authorization" in it.lowercase() || "user" in it.lowercase().substringBefore("user-agent") })

                // The certificate the device does not know stops there, and nothing is asked of the server.
                asked.clear()
                ClientTrusts.source = ClientTrustSource { ClientTrustLookup.None }
                val untrusted = steps("127.0.0.1:$port")
                assertEquals("PDPDFDND", untrusted.outcomes())
                assertTrue(untrusted[2].detail.contains("not trusted"))
                ClientTrusts.source = ClientTrustSource { ClientTrustLookup.Saved(ClientTrust.pinned(listOf("a".repeat(64)))) }
                assertTrue(steps("127.0.0.1:$port")[2].detail.contains("not the one you saved"))
                assertTrue(asked.isEmpty())

                // With a saved proxy only the proxy is contacted, and an unreadable one stops everything.
                ClientTrusts.source = ClientTrustSource { ClientTrustLookup.Saved(trust) }
                TunnelProxy(false).use { proxy ->
                    ClientTrusts.routes = ClientRouteSource { ClientRouteLookup.Saved(requireNotNull(ClientRoute.parse("http://127.0.0.1:${proxy.port}"))) }
                    val through = steps("127.0.0.1:$port")
                    assertEquals("PDPDPDPD", through.outcomes())
                    assertTrue(through[1].detail.contains("The proxy accepts connections on port ${proxy.port}"))
                    assertEquals(setOf(port), proxy.targets.toSet())
                }
                ClientTrusts.routes = ClientRouteSource { ClientRouteLookup.Unreadable }
                assertEquals("FDNDNDND", steps("127.0.0.1:$port").outcomes())
                ClientTrusts.routes = routes
            }
            for ((status, words) in listOf("404 Not Found" to "nothing at this path", "301 Moved" to "another address", "502 Bad Gateway" to "client behind it"))
                serving(status) { port -> steps("127.0.0.1:$port").last().let {
                    assertEquals(ClientConnectionSteps.Outcome.FAILED, it.outcome); assertTrue(it.detail, words in it.detail) } }
            val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val refused = steps("127.0.0.1:$closed")
            assertEquals("PDFDNDND", refused.outcomes())
            assertTrue(refused[1].detail.contains("did not accept the connection on that port"))
            val lost = mutableListOf<ClientConnectionSteps.Result>()
            kotlinx.coroutines.runBlocking {
                ClientConnectionSteps.run(requireNotNull(ClientConnectionSteps.target("box.test")), "",
                    { throw java.net.UnknownHostException() }) { lost += it }
            }
            assertEquals("FDNDNDND", lost.outcomes())
        } finally {
            ClientTrusts.source = source
            ClientTrusts.routes = routes
        }
        for (bad in listOf("", "http://box.test", "https://me:pw@box.test", "ftp://box.test", "https://box.test:0", "https://box.test:99999"))
            assertNull(bad, ClientConnectionSteps.target(bad))
        assertEquals("https://box.test:443/x", ClientConnectionSteps.target("Box.test/x?key=1").toString())
        assertEquals("http://127.0.0.1:9091/", ClientConnectionSteps.target("http://127.0.0.1:9091").toString())
    }

    @Test fun theFormListsEachStepAndCanStop() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val retired = java.util.concurrent.atomic.AtomicBoolean()
        rule.setContent { ConnectionStepsSection("box.test", "", true) { _, _, report ->
            report(ClientConnectionSteps.Result(ClientConnectionSteps.Step.NAME, ClientConnectionSteps.Outcome.PASSED, "Found it.", 12))
            try {
                gate.await()
                report(ClientConnectionSteps.Result(ClientConnectionSteps.Step.PORT, ClientConnectionSteps.Outcome.FAILED, "No."))
            } finally {
                retired.set(true)
            }
        } }
        fun shown(text: String) = rule.waitUntil(10_000) { rule.onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("$CONNECTION_STEPS_TAG.start").performClick()
        shown("Find the address: OK · 12 ms")
        rule.onNodeWithTag("$CONNECTION_STEPS_TAG.stop").performClick()
        shown("No login was sent. Connect checks the login.")
        rule.runOnIdle { assertTrue("Stop retires the held query before it gets a reply", retired.get()) }
        gate.complete(Unit)
        rule.onNodeWithTag("$CONNECTION_STEPS_TAG.start").performClick()
        shown("Reach the port: Failed")
    }

    @Test fun onlyPlainProxyAddressesAreAccepted() {
        assertEquals(ClientRoute(false, "10.0.0.2", 3128), ClientRoute.parse(" HTTP://10.0.0.2:3128/ "))
        assertEquals(ClientRoute(true, "gate.lan", 1080), ClientRoute.parse("socks5://Gate.lan:1080"))
        for (bad in listOf("", "10.0.0.2:3128", "http://10.0.0.2", "https://10.0.0.2:3128", "socks4://a:1", "http://me:pw@a:1",
            "http://a:0", "http://a:70000", "http://a:1/x", "http://a:1/?q", "http://a:1/#f")) assertNull(bad, ClientRoute.parse(bad))
        for (route in listOf(ClientRoute(false, "10.0.0.2", 3128), ClientRoute(true, "[::1]", 1080)))
            assertEquals(route, ClientRoute.parse(route.text))
    }

    @Test fun aSavedSignInIsSealedForOneProxyAndADamagedOneIsReported() {
        val keys = object : SealingKeys {
            private val secret = javax.crypto.spec.SecretKeySpec(ByteArray(32) { (it * 7 + 13).toByte() }, "AES")
            override fun encryptionKey() = secret
            override fun decryptionKey() = secret
            override fun erase() = Unit
        }
        val store = ProxySignInStore(context, keys)
        val prefs = context.getSharedPreferences("chunks_proxy_sign_ins_v1", 0)
        val proxy = "http://10.0.0.2:3128"; val other = "socks5://10.0.0.2:3128"
        rule.setContent { ProxySignInSection(listOf(proxy), true, store) }
        // Shown once the saved sign-ins have been read.
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("$proxy needs a sign-in")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("$proxy needs a sign-in").performClick()
        rule.onNodeWithTag("$PROXY_SIGN_IN_TAG.user").performTextInput("gate")
        rule.onNodeWithTag("$PROXY_SIGN_IN_TAG.password").performTextInput("s3cret pw")
        rule.onNodeWithTag("$PROXY_SIGN_IN_TAG.save").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("Signs in to $proxy as gate.")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(ProxySignIn.of("gate", "s3cret pw"), (store.lookup(proxy) as ProxySignInLookup.Saved).signIn)
        assertEquals(ProxySignInLookup.None, store.lookup(other))
        assertTrue(prefs.all.toString().let { "gate" !in it && "s3cret" !in it })

        // Moved to another proxy, the same record no longer opens.
        prefs.edit().putString(other, prefs.getString(proxy, null)).commit()
        assertEquals(ProxySignInLookup.Unreadable, store.lookup(other))
        assertTrue(store.remove(other))
        rule.onNodeWithText("Remove the saved sign-in for $proxy").performClick()
        rule.waitUntil(5_000) { store.lookup(proxy) == ProxySignInLookup.None }
        for ((user, password) in listOf("" to "x", "a:b" to "x", "a" to "", "a\nb" to "x", "a" to "é".repeat(128)))
            assertNull(ProxySignIn.of(user, password))
    }

    @Test fun anUnconfirmedRemovalKeepsProxyAndCertificateChecksClosed() {
        val values = context.getSharedPreferences("proxy-uncertain-test", 0)
        var refuseReceipt = false
        fun preferences(backing: android.content.SharedPreferences): android.content.SharedPreferences =
            object : android.content.SharedPreferences by backing {
                override fun edit(): android.content.SharedPreferences.Editor {
                    val edit = backing.edit()
                    return object : android.content.SharedPreferences.Editor by edit {
                        override fun commit(): Boolean = edit.commit() && !refuseReceipt
                    }
                }
            }
        val routes = preferences(values)
        val choices = preferences(context.getSharedPreferences("certificate-uncertain-test", 0))
        val owner = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                if (name == "chunks_client_proxies_v1") routes else choices
        }
        val store = ClientProxyStore(owner)
        val samePreferences = ClientProxyStore(owner)
        val account = requireNotNull(ClientAccount.of("https://box.test:9091/x", "user"))
        val route = requireNotNull(ClientRoute.parse("socks5://127.0.0.1:1080"))
        assertTrue(store.save(account.origin, route))
        val certificates = PrivateCertificateStore(owner)
        assertTrue(certificates.save(account, trust))
        refuseReceipt = true
        assertEquals(false, store.remove(account.origin))
        assertEquals(false, values.contains(account.origin))
        assertEquals(ClientRouteLookup.Unreadable, samePreferences.lookup(account.origin))
        assertTrue(samePreferences.covers("box.test"))
        assertTrue(samePreferences.origins().contains(account.origin))
        assertEquals(ClientRouteLookup.None, samePreferences.lookup("https://other.test:9091"))
        assertEquals(false, certificates.remove(account))
        assertEquals(ClientTrustLookup.Unreadable, PrivateCertificateStore(owner).lookup(account))
        assertEquals(listOf(account), certificates.accounts())

        refuseReceipt = false
        assertTrue(samePreferences.remove(account.origin))
        assertEquals(ClientRouteLookup.None, store.lookup(account.origin))
        assertEquals(false, store.covers("box.test"))
        assertTrue(certificates.remove(account))
        assertEquals(ClientTrustLookup.None, certificates.lookup(account))
    }

    @Test fun theFormSavesACheckedProxyForThisServerOnlyAndADamagedRecordIsNotIgnored() {
        val store = ClientProxyStore.shared(context)
        val account = requireNotNull(ClientAccount.of("https://box.test:9091/x", "user"))
        rule.setContent { ClientProxyForm(account, true) { _, _ -> "CN=box.test" } }
        rule.onNodeWithTag("$CLIENT_PROXY_TAG.address").performTextInput("socks5://10.0.0.2:1080")
        rule.onNodeWithTag("$CLIENT_PROXY_TAG.check").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag("$CLIENT_PROXY_TAG.accept")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("checking saves nothing", ClientRouteLookup.None, store.lookup(account.origin))
        rule.onNodeWithTag("$CLIENT_PROXY_TAG.accept").performClick()
        val expected = ClientRouteLookup.Saved(ClientRoute(true, "10.0.0.2", 1080))
        rule.waitUntil(5_000) { store.lookup("https://box.test:9091") == expected }
        assertEquals(ClientRouteLookup.None, store.lookup("https://box.test:443"))
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("Connects only through socks5://10.0.0.2:1080."))
            .fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithText("Remove the proxy and connect directly to box.test:9091").performClick()
        rule.waitUntil(5_000) { store.lookup(account.origin) == ClientRouteLookup.None }

        // The shared store can outlive one test's application, so damage a record behind a store of this one.
        val own = ClientProxyStore(context)
        context.getSharedPreferences("chunks_client_proxies_v1", 0).edit().putString(account.origin, "socks5://").commit()
        assertEquals(ClientRouteLookup.Unreadable, own.lookup(account.origin))
        assertEquals(listOf(account.origin), own.origins())
        assertTrue("another port of the same server", own.covers("BOX.test") && !own.covers("other.test"))
        context.getSharedPreferences("chunks_client_proxies_v1", 0).edit().putString("https://[2001:db8::1]:443", "x").commit()
        assertTrue(own.covers("2001:db8::1") && own.covers("[2001:db8::1]") && own.remove("https://[2001:db8::1]:443"))
        assertTrue(own.remove(account.origin))
    }
}

/** A minimal proxy that only tunnels, recording each requested target and everything it was sent before the tunnel. */
private class TunnelProxy(private val socks: Boolean, private val refuse: Boolean = false, private val login: String? = null) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    val targets: MutableList<Int> = Collections.synchronizedList(mutableListOf<Int>())
    val heard: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
    /** Each name:password this proxy was given. */
    val logins: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

    init { thread(isDaemon = true) { while (true) { val client = try { server.accept() } catch (_: IOException) { break }
        thread(isDaemon = true) { client.use { try { serve(it) } catch (_: IOException) { } } } } } }

    private fun serve(client: Socket) {
        val input = client.getInputStream(); val output = client.getOutputStream()
        fun read() = input.read().also { if (it < 0) throw IOException("closed") }
        val target = if (socks) {
            check(read() == 5); val methods = List(read()) { read() }
            if (login == null) output.write(byteArrayOf(5, 0))
            else {
                if (2 !in methods) { output.write(byteArrayOf(5, -1)); return }
                output.write(byteArrayOf(5, 2)); check(read() == 1)
                fun part() = String(ByteArray(read()) { read().toByte() })
                val given = part() + ":" + part()
                logins += given
                output.write(byteArrayOf(1, if (given == login) 0 else 1))
                if (given != login) return
            }
            check(read() == 5 && read() == 1); read()
            when (read()) { 1 -> repeat(4) { read() }; 3 -> repeat(read()) { read() }; else -> repeat(16) { read() } }
            read() * 256 + read()
        } else {
            fun head() = StringBuilder().apply { while (!endsWith("\r\n\r\n")) append(read().toChar()) }.toString().also { heard += it }
            var head = head()
            while (login != null) {
                val given = Regex("Proxy-Authorization: Basic (\\S+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)
                    ?.let { String(Base64.getDecoder().decode(it)) }
                if (given != null) logins += given
                if (given == login) break
                output.write("HTTP/1.1 407 Sign in\r\nProxy-Authenticate: Basic realm=\"gate\"\r\nContent-Length: 0\r\n\r\n".toByteArray())
                output.flush()
                head = head()
            }
            head.toString().substringBefore(" HTTP/").substringAfterLast(':').toInt()
        }
        targets += target
        output.write(if (socks) byteArrayOf(5, if (refuse) 2 else 0, 0, 1, 0, 0, 0, 0, 0, 0)
            else "HTTP/1.1 ${if (refuse) "403 Forbidden" else "200 OK"}\r\n\r\n".toByteArray())
        output.flush()
        if (refuse) return
        Socket("127.0.0.1", target).use { onward ->
            val back = thread(isDaemon = true) { try { onward.getInputStream().copyTo(output) } catch (_: IOException) { }; client.close() }
            try { input.copyTo(onward.getOutputStream()) } catch (_: IOException) { }
            onward.close(); back.join(2_000)
        }
    }
    override fun close() = server.close()
}

private const val KEYS =
    "MIIDXgIBAzCCAxcGCSqGSIb3DQEHAaCCAwgEggMEMIIDADCB1QYJKoZIhvcNAQcBoIHHBIHEMIHBMIG+BgsqhkiG9w0BDAoBAqB3MHUwKQYKKo" +
    "ZIhvcNAQwBAzAbBBTINpZuAL7OlgTje6Irt16sEPVjVwIDAMNQBEhrp97N+IHTFE23vantahI99Tk95H1jKHV5ju7yy2RmwJz4e4VJic5g51lq" +
    "hs6fIprEBdCtQm5z3OnA54bPhSagmImTFOXeNHoxNjARBgkqhkiG9w0BCRQxBB4CAHMwIQYJKoZIhvcNAQkVMRQEElRpbWUgMTc5ODA2MDY2Mj" +
    "k2MzCCAiQGCSqGSIb3DQEHBqCCAhUwggIRAgEAMIICCgYJKoZIhvcNAQcBMCkGCiqGSIb3DQEMAQYwGwQUZr9qCj4Y8QL0pv9e0+D9TRXR2nUC" +
    "AwDDUICCAdCG8XdZIBqCuvdWY1XuSWDm75Smv1PKH4YshuY25Q4SIl6DUM4LWNbUVo96cR0cje0fx21bUaU+U8dfHb9E4efCrG8xJBS63BjWDn" +
    "54sS0cmJXD58vmzwj67yfb5jgy2gWGY/lsJnyZ1/E6cX6qaYzYn9pK3bMq3ru2v9UdbBQnGThu7SLioC84SlDPJJtQ4sERkamB4Vomq1p2s7FZ" +
    "stKNmzSltf3y64AUxVxx0imwsck+/KpVRrELVfI8QNEjBEZmgnKSAfXrihgFdV3AYwbqUbNw8LGx2usbBg1wuWSZtfIh4YyfhyHd8johZOqGX/" +
    "IQ6FOIGCKAcavhVEoHTkE4w5CdTvEWWCp1apkAFAk37emHgwnkSuxmKkcvjPA7Nd2x89eabYMgRLatGq6BZmyL9A/GCFk/w3fAVgJZM/M89kWR" +
    "irUW56dinIe5i7HQleF4gYMb4JM8HZ2SL41/4EVt57OuKNowXnQt43hDKHai/gdci/PY90naNn9sKDfYKj3w+SjtcdqUpcvZe/QD1JtnuJxXV3" +
    "94+rHPOddAJAWNQldmVbaSHPSodQV4l62GnlyFoGmLBPewlVjhybicLEnZKmITK/R9PfxfU5nqsSyUjzA+MCEwCQYFKw4DAhoFAAQUt4QM8NCv" +
    "wvsZZuZcSWywlbgIsfsEFMh4JMkX51JwpcQPYfPeYXZfSeJXAgMBhqA="

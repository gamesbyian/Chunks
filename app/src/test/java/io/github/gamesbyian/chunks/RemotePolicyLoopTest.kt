package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The extracted rTorrent policy loop without Compose (#2134, invariant control
 * `policy-loop-ignores-owner-currency`): a tick acts only while its owner is current, and a
 * credential change revokes it. Loopback gateway only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemotePolicyLoopTest {
    private val requests = CopyOnWriteArrayList<String>()

    @Volatile private var replyGate: CountDownLatch? = null

    private fun withRemote(block: (RTorrentRemote) -> Unit) {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        http.createContext("/RPC2") { exchange ->
            val xml = exchange.requestBody.bufferedReader().use { it.readText() }
            requests += Regex("<methodName>([^<]+)</methodName>").find(xml)?.groupValues?.get(1).orEmpty()
            if (replyGate?.await(15, TimeUnit.SECONDS) == false) return@createContext
            val reply = ("<methodResponse><params><param><value><array><data></data></array></value></param>" +
                "</params></methodResponse>").toByteArray()
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        http.start()
        try {
            block(RTorrentRemote(RemoteCredentials("http://127.0.0.1:${http.address.port}/RPC2", "", "")))
        } finally { http.stop(0) }
    }

    private class Host(
        private val remote: RTorrentRemote,
        /** Called on every ownership check; may change credentials as a side effect. */
        private val onCheck: (Int) -> Unit
    ) : RemotePolicyHost {
        var checks = 0
        override val currentServer get() = remote
        override val currentAliasScope get() = remote.addAccountScope()
        override val isLoading = false
        override var isStale = false
        override val currentTransfers: List<RemoteTransfer> = emptyList()
        override val connectInFlight = false
        override val mutationGate = RemoteMutationReadbackGate()
        override fun mayRun(): Boolean { onCheck(++checks); return true }
        override fun requestReadback() {}
        override fun refresh() {}
    }

    private fun runLoopFor(host: Host, remote: RTorrentRemote, millis: Long) {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(RemoteSeeding.EnforcementSwitch(context).set(requireNotNull(RemoteSeeding.environmentOf(remote)), true))
        val scope = requireNotNull(RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(remote.addAccountScope()))
        runBlocking {
            withTimeoutOrNull(millis) {
                runRemotePolicyLoop(context, host, remote, remote.addAccountScope(), scope, tickMillis = 40)
            }
        }
    }

    @Test fun anEnabledRuleTalksToTheServerWhileTheOwnerStaysCurrent() = withRemote { remote ->
        runLoopFor(Host(remote) { }, remote, 1_500)
        assertTrue("positive control: ticks read the inventory: $requests", requests.isNotEmpty())
    }

    @Test fun anUnreachableServerIsNotedEveryTickAndHoldsBackNothing() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val closed = java.net.ServerSocket(0).use { it.localPort }
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:$closed/RPC2", "", ""))
        val host = Host(remote) { }
        runLoopFor(host, remote, 1_500)
        val noted = BackgroundFaults.log(context).read().single()
        assertEquals(BackgroundFaults.Step.CLIENT_SEEDING, noted.step)
        assertEquals(BackgroundFaults.Kind.NETWORK, noted.kind)
        assertTrue("$noted", noted.count >= 2)
        assertTrue(host.mutationGate.canStart)
    }

    @Test fun aStallWatchReadsOnlyForASavedClientAndReleasesTheGate() = withRemote { remote ->
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val id = requireNotNull(RTorrentStallClient.idOf(remote))
        assertTrue(RemoteStallStore(context).arm(RemoteStallWatch(id, id, "b3".repeat(20), RemoteStallAction.ANNOUNCE), 0))
        val scope = requireNotNull(RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(remote.addAccountScope()))
        for (saved in listOf(false, true)) {
            val host = Host(remote) { }
            runBlocking { withTimeoutOrNull(1_000) {
                runRemotePolicyLoop(context, host, remote, remote.addAccountScope(), scope, tickMillis = 40) { saved }
            } }
            assertEquals(saved, requests.isNotEmpty())
            if (!saved) assertTrue(host.mutationGate.canStart)
            assertTrue(requests.none { it.startsWith("d.tracker") || it == "d.stop" })
        }
    }

    @Test fun aSavedLateCopyIsUsedOnlyForThisSavedAccountAndReleasesTheGate() = withRemote { remote ->
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val id = requireNotNull(RTorrentStallClient.idOf(remote))
        val store = LateRouteGrantStore(context)
        fun grant(target: String, hash: String) = LateRouteGrants.grant(hash.repeat(20), "/downloads", 1_000, target, target, "/media", 0, "gone")
        assertTrue(store.add(grant(id, "c1")))
        assertTrue(store.add(grant("another-account", "c2")))
        val scope = requireNotNull(RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(remote.addAccountScope()))
        for (saved in listOf(false, true)) {
            val host = Host(remote) { }
            runBlocking { withTimeoutOrNull(1_000) {
                runRemotePolicyLoop(context, host, remote, remote.addAccountScope(), scope, tickMillis = 40) { saved }
            } }
            // Its rule no longer exists, so the permission ends without a request.
            assertEquals(if (saved) LateRouteGrant.State.ENDED else LateRouteGrant.State.WAITING,
                store.read()?.single { it.targetId == id }?.state)
            assertEquals(LateRouteGrant.State.WAITING, store.read()?.single { it.targetId != id }?.state)
            assertTrue(host.mutationGate.canStart)
            assertEquals(emptyList<String>(), requests.toList())
        }
    }

    @Test fun aCredentialChangeBetweenTheChecksRevokesEveryTick() = withRemote { remote ->
        // The 2nd check of each tick is the owner-currency test; a Connect/Forget/lock-style
        // generation bump lands right before it, so no tick may ever act.
        val host = Host(remote) { n -> if (n % 2 == 0) RemoteCredentialLock.invalidate() }
        runLoopFor(host, remote, 1_500)
        assertTrue("the loop did run its ownership checks: ${host.checks}", host.checks >= 4)
        assertEquals("a revoked owner sends no RPC", emptyList<String>(), requests.toList())
    }

    @Test fun cancellingAnInFlightReadSettlesBeforeTheServerReplyAndDoesNotSendAgain() = withRemote { remote ->
        val held = CountDownLatch(1)
        replyGate = held
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(RemoteSeeding.EnforcementSwitch(context).set(requireNotNull(RemoteSeeding.environmentOf(remote)), true))
        val scope = requireNotNull(RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(remote.addAccountScope()))
        val host = Host(remote) { }
        try {
            runBlocking {
                val loop = launch(kotlinx.coroutines.Dispatchers.Default) {
                    runRemotePolicyLoop(context, host, remote, remote.addAccountScope(), scope, tickMillis = 40)
                }
                withTimeout(5_000) { while (requests.isEmpty()) delay(5) }
                val sentAtCancel = requests.toList()
                withTimeout(5_000) { loop.cancelAndJoin() }
                assertEquals("the read settles while the server is still holding its reply", 1L, held.count)
                assertEquals("no RPC after cancellation", sentAtCancel, requests.toList())
            }
        } finally {
            held.countDown()
        }
    }
}

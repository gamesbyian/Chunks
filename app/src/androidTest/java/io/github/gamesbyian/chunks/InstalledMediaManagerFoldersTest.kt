package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledMediaManagerFoldersTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun readsOnlyTheExactNativeLibraryFolderAndCopiesItsReportedFacts() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksMediaManagerCheck") == "authorized")
        val manager = requireNotNull(args.getString("chunksMediaManagerKind"))
        val version = when (manager) {
            "Sonarr" -> "4.0.20.3014"
            "Radarr" -> "7.0.3.10918"
            else -> error("Unknown test media manager")
        }
        val fixtureKey = requireNotNull(args.getString("chunksMediaManagerFixtureValue"))
        val observedRequests = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val statusPath = "/api/v3/system/status"
        val rootPath = "/api/v3/rootfolder"
        val app = rule.activity.applicationContext
        val device = UiDevice.getInstance(instrumentation)
        val profiles = RememberedRemoteProtocolProfiles(app)
        val before = profiles.list().map { it.id }
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) =
                getSigned(uri, addresses, timeoutMs, emptyMap())

            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>): TorrentLinkHop {
                check(uri.scheme == "https" && uri.host == "192.0.2.1" && uri.rawQuery == null)
                check(addresses.single().hostAddress == "192.0.2.1" && uri.rawPath in setOf(statusPath, rootPath))
                observedRequests += uri.rawPath to ("X-Api-Key" in headers)
                val connection = URL("http://127.0.0.1:19098${uri.rawPath}").openConnection() as HttpURLConnection
                connection.instanceFollowRedirects = false
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                headers.forEach(connection::setRequestProperty)
                return object : TorrentLinkHop {
                    override val status = connection.responseCode
                    override val contentLength = connection.contentLengthLong
                    override fun header(name: String): String? = connection.getHeaderField(name)
                    override fun body(): InputStream = if (status >= 400) {
                        connection.errorStream ?: byteArrayOf().inputStream()
                    } else connection.inputStream
                    override fun close() = connection.disconnect()
                }
            }
        }
        DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(transport) { host ->
            listOf(InetAddress.getByName(host))
        }
        try {
            fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            fun set(label: String, content: String) = LazyComposeActions.replaceText(rule, hasText(label), content)
            fun await(label: String) = rule.waitUntil(35_000) { rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
            press("Check a $manager connection")
            set("$manager HTTPS address", "https://192.0.2.1")
            set("$manager API key", "0".repeat(32))
            press("Read configured library folders")
            await("$manager did not accept the API key for this check.")
            assertEquals(listOf(statusPath to false, statusPath to true), observedRequests.toList())
            set("$manager API key", fixtureKey)
            press("Read configured library folders")
            val shown = hasText("$manager $version library folders", substring = true)
            rule.waitUntil(35_000) { rule.onAllNodes(shown).fetchSemanticsNodes().size == 1 }
            val report = rule.onNode(shown).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            assertTrue("/chunks-library/Library Café" in report.lines())
            assertTrue("Folders 1–1 of 1" in report.lines())
            assertTrue("The service reports access." in report.lines())
            val available = report.lines().single { it.startsWith("Free space reported · ") }
                .removePrefix("Free space reported · ").removeSuffix(" bytes").toLong()
            assertTrue(available > 0)
            assertTrue("unchanged.txt" !in report)
            rule.waitUntil(15_000) {
                if (device.currentPackageName != app.packageName && listOf(
                        "Pixel Launcher isn't responding", "Messages isn't responding"
                    ).any { device.findObject(By.text(it)) != null }) {
                    device.findObject(By.text("Wait"))?.click()
                }
                device.currentPackageName == app.packageName
            }
            rule.onNodeWithText("Copy displayed library folders").performScrollTo().performClick()
            val clipboard = app.getSystemService(ClipboardManager::class.java)
            rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == report }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            assertEquals(listOf(statusPath to false, statusPath to true, statusPath to false, statusPath to true,
                rootPath to true), observedRequests.toList())
            press("Close")
            rule.waitUntil(12_000) { rule.onAllNodes(hasText("Copy displayed library folders")).fetchSemanticsNodes().isEmpty() }
            assertEquals(before, profiles.list().map { it.id })
        } finally {
            DebugTorrentLinkTransportOverride.fixture = null
        }
    }
}

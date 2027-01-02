package io.github.gamesbyian.chunks

import android.app.KeyguardManager
import android.app.Application
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
import io.github.gamesbyian.chunks.PortableSetup.Entry
import io.github.gamesbyian.chunks.PortableSetup.Parsed
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.privacy.SensitiveActionConfirmation
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** AY3c: what a person can put into a settings file about their sign-ins, and what a file with sign-ins does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h5000dp")
class PortableSignInsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val app get() = rule.activity.applicationContext as Application
    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)
    private val copied get() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    private val box = "https://box.example/"
    private val ids = listOf("a", "b", "c").map { it.repeat(64) }
    private val saved = mapOf(ids[0] to RemoteCredentials("${box}qb/", "alice", "alice-secret"),
        ids[1] to RemoteCredentials("${box}qb/", "bob", "bob-secret"), ids[2] to RemoteCredentials("${box}jsonrpc", "", "aria-secret"))
    private val entries = listOf(Entry(RemoteBackendKind.QBITTORRENT, "Home", "${box}qb/"), Entry(RemoteBackendKind.QBITTORRENT, "Work", "${box}qb/"),
        Entry(RemoteBackendKind.ARIA2, "Aria", "${box}jsonrpc"))
    private val secrets = saved.values.map { it.password }
    private val signIns = PortableSignIns(saved::get)
    private var allowed = true
    private var confirmations = 0

    @Before fun confirmWithoutAScreen() {
        SetupCompletion.forget()
        shadowOf(rule.activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        SensitiveActionConfirmation.prompt = { _, _, _, finished -> confirmations++; finished(allowed) }
        clipboard.clearPrimaryClip()
    }

    @After fun restore() { SensitiveActionConfirmation.prompt = SensitiveActionConfirmation::askAndroid }

    private fun row(client: String, label: String, path: String, more: String = "") =
        """{"client":"$client","label":"$label","address":"$box$path"$more}"""
    private fun setup(vararg rows: String) = """{"format":"chunks-setup","version":1,"profiles":[${rows.joinToString(",")}]}"""
    private fun parsed(vararg rows: String) = PortableSetup.parse(setup(*rows))
    private fun tag(name: String) = rule.onNodeWithTag(name).performScrollTo()
    private fun press(text: String) = rule.onNodeWithText(text).performScrollTo().performClick()
    private fun screen() = rule.onRoot().printToString(Int.MAX_VALUE)
    private fun wait(text: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun showSetup(use: (Entry, PortableSignIn?) -> Unit = { _, _ -> }) = rule.setContent { ChunksTheme {
        Column(Modifier.verticalScroll(rememberScrollState())) { PortableSetupPanel(entries, true, savedIds = ids, signIns = signIns, onUse = use) } } }

    /** The document as this export should write it, built apart from the code that writes it. */
    private fun expected(vararg rows: Triple<Int, String?, String?>) = JSONObject(setup(*rows.map { (at, name, secret) ->
        val entry = entries[at]
        JSONObject().put("client", entry.client.name.lowercase()).put("label", entry.label).put("address", entry.address)
            .apply { name?.let { put("username", it) }; secret?.let { put(if (entry.client == RemoteBackendKind.ARIA2) "rpcSecret" else "password", it) } }.toString()
    }.toTypedArray())).toString(2)

    @Test fun namesGoAlongUnlessLeftOutAndSecretsOnlyWhenAskedFor() {
        showSetup()
        tag("chunks.connections.portable_setup.export").performClick()
        tag("portable.sign_ins.names").assertIsOn()
        tag("portable.sign_ins.secrets").assertIsOff()
        for (name in listOf("Home", "Work", "Aria")) tag("portable.sign_ins.secret.$name").assertIsOff()
        tag("chunks.connections.portable_setup.copy").performClick()
        assertEquals(expected(Triple(0, "alice", null), Triple(1, "bob", null), Triple(2, null, null)), copied)
        assertEquals("a file without secrets needs no confirmation", 0, confirmations)

        tag("portable.sign_ins.name.Work").performClick()
        tag("portable.sign_ins.secret.Home").performClick()
        clipboard.clearPrimaryClip()
        tag("chunks.connections.portable_setup.copy").performClick()
        press2("Cancel")
        assertNull("a cancelled warning writes nothing", clipboard.primaryClip)
        allowed = false
        tag("chunks.connections.portable_setup.copy").performClick()
        press2("Include them")
        assertNull("Android's refusal writes nothing", clipboard.primaryClip)
        allowed = true
        tag("chunks.connections.portable_setup.copy").performClick()
        press2("Include them")
        assertEquals(expected(Triple(0, "alice", "alice-secret"), Triple(1, null, null), Triple(2, null, null)), copied)
        assertTrue(clipboard.primaryClipDescription!!.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        assertTrue("no secret is ever on the screen", secrets.none { it in screen() })

        // The next export starts afresh.
        tag("chunks.connections.portable_setup.export").performClick()
        tag("chunks.connections.portable_setup.export").performClick()
        tag("portable.sign_ins.name.Work").assertIsOn()
        tag("portable.sign_ins.secret.Home").assertIsOff()
        tag("portable.sign_ins.names").performClick()
        tag("portable.sign_ins.secrets").performClick()
        tag("chunks.connections.portable_setup.copy").performClick()
        press2("Include them")
        assertEquals(expected(Triple(0, null, "alice-secret"), Triple(1, null, "bob-secret"), Triple(2, null, "aria-secret")), copied)
    }

    private fun press2(text: String) { rule.onNodeWithText(text).performClick(); rule.waitForIdle() }

    @Test fun aSharedFileHasOnlyTheChosenClientAndItsCopyDoesNotStay() {
        showSetup()
        tag("chunks.connections.portable_setup.export").performClick()
        tag("chunks.connections.portable_setup.include.0").performClick()
        tag("chunks.connections.portable_setup.include.2").performClick()
        tag("portable.sign_ins.secret.Work").performClick()
        tag("chunks.connections.portable_setup.share_file").performClick()
        press2("Include them")
        wait("Opened sharing for the selected setup file. Saving depends on the receiving app.")
        val file = OwnedDiagnosticExportProvider.folder(app).listFiles()!!.single()
        assertTrue(file.name, file.name.startsWith("chunks-setup-with-passwords-"))
        assertEquals(expected(Triple(1, "bob", "bob-secret")), file.readText())
        val uri = io.github.gamesbyian.chunks.storage.PrivateShareFiles.uri(OwnedDiagnosticExportProvider.authority(app), file.name)
        val provider = org.robolectric.Robolectric.setupContentProvider(OwnedDiagnosticExportProvider::class.java)
        val jobs = app.getSystemService(android.app.job.JobScheduler::class.java)
        val planned = requireNotNull(jobs.getPendingJob(SharedSignInCopies.JOB_ID))
        assertEquals(60 * 60_000L, planned.minLatencyMillis)
        assertTrue("A reboot does not lose it", planned.isPersisted)
        // A receiving app that is slow, but inside the hour, still gets the whole file.
        assertTrue(file.setLastModified(System.currentTimeMillis() - 55 * 60_000L))
        SharedSignInCopies.retire(app)
        assertFalse(SharedSignInCopies.expired(file))
        assertFalse("made while an older copy was being deleted", SharedSignInCopies.expired(file, file.lastModified() - 1_000))
        assertTrue("a clock set far back", SharedSignInCopies.expired(file, file.lastModified() - 60 * 60_000L))
        assertTrue("the receiving app still needs it", file.exists())
        // After that it cannot be opened, even if Android has not run the deletion yet.
        assertTrue(file.setLastModified(System.currentTimeMillis() - 61 * 60_000L))
        assertTrue(runCatching { provider.getType(uri) }.exceptionOrNull() is java.io.FileNotFoundException)
        assertFalse(file.exists())
        file.writeText("{}")
        File(file.parentFile, "chunks-setup-other.json").writeText("{}")
        SharedSignInCopies.retire(app, now = System.currentTimeMillis() + 3 * 60 * 60_000L)
        assertEquals(listOf("chunks-setup-other.json"), file.parentFile!!.list()!!.toList())
        // A long-lived process also retires an old copy when it prepares the next export.
        val old = File(file.parentFile, "chunks-setup-with-passwords-0.json").apply { writeText("{}") }
        assertTrue(old.setLastModified(System.currentTimeMillis() - 3 * 60 * 60_000L))
        OwnedDiagnosticExportProvider.prepare(app, "chunks-setup.json", "{}".toByteArray()).close()
        assertTrue("an old secret copy stayed", !old.exists())
    }

    @Test fun theSettingsFileShowsMasksAndWritesOnlyTheChosenSecret() {
        val clients = entries.zip(ids) { entry, id -> SavedClientName(id, entry.client, entry.label, entry.address) }
        rule.setContent { ChunksTheme { CompositionLocalProvider(LocalPortableClients provides PortableClients(clients, emptyList(), signIns)) {
            Column(Modifier.verticalScroll(rememberScrollState())) { PortableSettingsFilePanel() } } } }
        press("Export a settings file")
        for (part in listOf("PREFERENCES", "SEEDING", "ROUTING", "TEMPLATES")) tag("$SETTINGS_FILE_TAG.$part").performClick()
        tag("portable.sign_ins.secret.Aria").performClick()
        press("Review settings file")
        wait("Share settings file")
        assertTrue("\"rpcSecret\": \"${PortableSignIn.MASK}\"" in screen())
        press("Copy settings")
        press2("Include them")
        val setup = PortableSettingsFile.parse(copied!!)!!.setup!!
        assertEquals(entries, setup.entries)
        assertEquals(listOf(PortableSignIn("alice"), PortableSignIn("bob"), PortableSignIn(null, "aria-secret")), entries.map(setup::signIn))
        assertTrue(secrets.none { it in screen() })
        press("Cancel export"); press("Export a settings file")
        tag("portable.sign_ins.secret.Aria").assertIsOff()
    }

    @Test fun aReviewedSecretThatChangedOrIsGoneIsNotWritten() {
        val plan = PortableSetup.savedExportPlan(entries, ids)
        val text = plan.document(signIns = mapOf(entries[0] to PortableSignIn("alice", PortableSignIn.MASK)))
        assertNull(PortableSignIns { null }.fill(JSONObject(text.toString()), listOf(ids[0], null, null)))
        assertNull("a mask is needed where a secret goes", signIns.fill(JSONObject(text.toString()), listOf(null, ids[1], null)))
        assertNull(signIns.fill(JSONObject(text.toString()), listOf(ids[0])))
        assertFalse(listOf(signIns, PortableSignIn("alice", "alice-secret"), PortableSettingsFile.Export("alice-secret", emptyList()))
            .any { "alice" in it.toString() })
    }

    @Test fun aFileMayHoldTheSignInsOfItsOwnClientsAndNothingElse() {
        val file = parsed(row("qbittorrent", "Home", "qb/", ""","username":"alice","password":"p w\"é""""), row("aria2", "Aria", "jsonrpc", ""","rpcSecret":"r""""),
            row("deluge", "Old", "json")) as Parsed.Ok
        assertEquals(listOf(PortableSignIn("alice", "p w\"é"), PortableSignIn(null, "r"), null), file.entries.map(file::signIn))
        assertFalse("p w" in file.toString())
        for (bad in listOf(""","apiKey":"x"""", ""","cookie":"x"""", ""","rpcSecret":"x"""", ""","daemon":"x"""", ""","password":5""", ""","password":""""",
            ""","password":null""", ""","username":" alice"""", ""","username":"a\nb"""", ""","password":"${"x".repeat(4097)}"""", ""","password":"a","password":"b""""))
            assertTrue(bad, parsed(row("qbittorrent", "Home", "qb/", bad)) is Parsed.Refused)
        assertTrue(parsed(row("aria2", "Aria", "jsonrpc", ""","password":"x"""")) is Parsed.Refused)
        assertTrue(parsed(row("deluge", "Old", "json", ""","username":"x"""")) is Parsed.Refused)
        assertNull("one bad client refuses the whole settings file", PortableSettingsFile.parse(
            """{"format":"chunks-settings-file","version":1,"parts":{"clients":${setup(row("qbittorrent", "Home", "qb/", ""","token":"x""""))}}}"""))
        // An address that hides something is not used, with or without a sign-in beside it.
        for (address in listOf("https://alice:pw@box.example/", "https://box.example/?key=1", "http://box.example/")) {
            val hostile = PortableSetup.parse(setup("""{"client":"qbittorrent","label":"Home","address":"$address","username":"alice","password":"pw"}""")) as Parsed.Ok
            assertEquals(Parsed.Ok(emptyList(), 1), hostile)
        }
    }

    @Test fun twoAccountsAtOneAddressStayTwoClients() {
        val file = parsed(row("qbittorrent", "Home", "qb/", ""","username":"alice","password":"a""""), row("qbittorrent", "Home", "qb/", ""","username":"bob","password":"b""""),
            row("qbittorrent", "Home", "qb/", ""","username":"bob","password":"b"""")) as Parsed.Ok
        assertEquals(listOf("Home", "Home (1)"), file.entries.map { it.label })
        assertEquals(listOf("a", "b"), file.entries.map { file.signIn(it)?.secret })
        assertEquals(1, file.skipped)
    }

    private class Server(val accept: (PortableSetup.Entry, String, String) -> Boolean) : SetupSignIn {
        val asked = mutableListOf<List<String>>()
        override suspend fun verify(entry: PortableSetup.Entry, username: String, secret: String, daemon: String): SetupSignIn.Result {
            asked += listOf(entry.address, username, secret)
            return if (accept(entry, username, secret)) SetupSignIn.Result.Saved(null) else SetupSignIn.Result.Failed("Sign-in rejected")
        }
    }

    private fun importing(server: Server, onComplete: (() -> Unit)? = null, use: (Entry, PortableSignIn?) -> Unit = { _, _ -> }, text: String) {
        rule.setContent { ChunksTheme { CompositionLocalProvider(LocalSetupSignIn provides server) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PortableSetupPanel(emptyList(), true, onComplete = onComplete, onUse = use)
                SetupCompletionScreen(server, true, emptyList(), use) {}
            } } } }
        tag("chunks.connections.portable_setup.import").performClick()
        tag("chunks.connections.portable_setup.text").performTextInput(text)
        tag("chunks.connections.portable_setup.review").performClick()
    }

    @Test fun aCompleteFileIsCheckedInPlaceAndOnlyOnRequest() {
        val server = Server { _, _, _ -> true }
        importing(server, onComplete = { error("no other screen is needed") }, text = setup(
            row("qbittorrent", "Home", "qb/", ""","username":"alice","password":"alice-secret""""), row("aria2", "Aria", "jsonrpc", ""","rpcSecret":"aria-secret"""")))
        rule.onNodeWithText("Username in the file: alice\nPassword in the file, hidden here").assertExists()
        rule.onNodeWithText("This file holds passwords or secrets as readable text.", substring = true).assertExists()
        assertTrue(secrets.none { it in screen() })
        rule.runOnIdle { assertTrue("reading a file contacts nobody", server.asked.isEmpty()); assertTrue(SetupCompletion.items.isEmpty()) }
        press("Check and save 2 clients")
        wait("2 clients are ready. The sign-ins work and are saved, encrypted, on this device.")
        assertEquals(listOf(listOf("${box}qb/", "alice", "alice-secret"), listOf("${box}jsonrpc", "", "aria-secret")), server.asked)
        assertTrue(SetupCompletion.items.isEmpty())
    }

    @Test fun onlyWhatIsMissingOrRefusedIsAskedFor() {
        val server = Server { _, name, secret -> name to secret == "alice" to "right" || name to secret == "bob" to "b" }
        importing(server, onComplete = {}, text = setup(row("qbittorrent", "Home", "qb/", ""","username":"alice","password":"wrong""""),
            row("qbittorrent", "Work", "qb/", ""","username":"bob""""), row("aria2", "Aria", "jsonrpc")))
        press("Set these up in Connections")
        assertTrue(server.asked.isEmpty())
        rule.onNodeWithTag("setup.completion.Home.username").assertDoesNotExist()
        rule.onNodeWithTag("setup.completion.Home.secret").assertDoesNotExist()
        rule.onNodeWithTag("setup.completion.Work.username").assertDoesNotExist()
        rule.onNodeWithText("Password from the file").assertExists()
        assertFalse("the list on the device never has a secret", app.getSharedPreferences("setup-completion", 0).all.toString().let { "wrong" in it || "alice" in it })
        tag("setup.completion.Work.secret").performTextInput("b")
        tag("setup.completion.all").performClick()
        rule.waitUntil(10_000) { server.asked.size == 2 }
        rule.waitForIdle()
        assertEquals(setOf(listOf("${box}qb/", "alice", "wrong"), listOf("${box}qb/", "bob", "b")), server.asked.toSet())
        assertEquals(listOf(false, true, false), SetupCompletion.items.map { it.done })
        // The refused one can now be corrected, and a corrected name never gets the other account's password.
        tag("setup.completion.Home.username").performTextReplacement("carol")
        rule.onNodeWithText("Password from the file").assertDoesNotExist()
        tag("setup.completion.Home.username").performTextReplacement("alice")
        tag("setup.completion.Home.secret").performTextInput("right")
        tag("setup.completion.Home.check").performClick()
        rule.waitUntil(10_000) { SetupCompletion.waiting == 1 }
        tag("setup.completion.later").performClick()
        assertNull(SetupCompletion.signIn(entries[0]))
    }

    @Test fun aLockOrRestartForgetsTheFilesSignInButNotTheList() {
        val entry = entries[0]
        assertTrue(SetupCompletion.add(app, listOf(entry), emptyList(), mapOf(entry to PortableSignIn("alice", "alice-secret"))))
        assertEquals("alice-secret", SetupCompletion.signIn(entry)?.secret)
        io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.session.run {
            configure("sign-ins-test", io.github.gamesbyian.chunks.privacy.TransferLockMode.EVERY_ENTRY, true)
            lockNow("sign-ins-test")
        }
        assertNull(SetupCompletion.signIn(entry))
        assertEquals(listOf(entry), SetupCompletion.items.map { it.entry })
        SetupCompletion.add(app, listOf(entry), emptyList(), mapOf(entry to PortableSignIn("alice", "alice-secret")))
        SetupCompletion.forget(); SetupCompletion.load(app)
        assertNull(SetupCompletion.signIn(entry))
        assertEquals(1, SetupCompletion.waiting)
        SetupCompletion.clear(app)
    }

    @Test fun theOrdinaryFormStartsWithTheFilesSignInToo() {
        var used: Pair<Entry, PortableSignIn?>? = null
        importing(Server { _, _, _ -> error("nothing is checked") }, use = { entry, signIn -> used = entry to signIn }, text = setup(
            row("qbittorrent", "Home", "qb/", ""","username":"alice","password":"alice-secret"""")))
        press("Set up Home…")
        rule.runOnIdle { assertEquals(entries[0] to PortableSignIn("alice", "alice-secret"), used) }
        val draft = SecretDraft().apply { useSupplied("alice-secret") }
        assertTrue(draft.supplied && draft.saved && draft.typed.isEmpty())
        draft.moved()
        assertTrue(draft.isEmpty && !draft.supplied)
    }
}

package io.github.gamesbyian.chunks

import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.storage.sha256
import java.io.ByteArrayOutputStream
import java.io.File
import org.json.JSONObject
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F04.12 Options: provenance is shown, using and removing are explicit, and a damaged copy is never applied. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class LocalPeerBlocklistOptionsTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val tag = "chunks.options.peer_blocklist"

    private class Port(val store: LocalBlocklistStore, val chosen: String = "") : LocalBlocklistPort {
        var uses = 0; var removes = 0
        override fun status() = store.status()
        override fun review(uri: Uri) = LocalPeerBlocklists.review("chosen.dat", chosen.byteInputStream(), 1_700_000_000_000)
        override fun use(review: LocalPeerBlocklists.Review.Ready): LocalPeerBlocklists.Result {
            uses++; return LocalPeerBlocklists.use(null, store, review)
        }
        override fun remove(): LocalPeerBlocklists.Result { removes++; return LocalPeerBlocklists.remove(null, store) }
    }

    private fun waitForPhase(phase: String, condition: () -> Boolean) {
        try {
            rule.waitUntil(5_000, condition)
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("CHUNKS_SAFE_DIAG blocklist.phase=$phase", timeout)
        }
    }

    private fun waitText(text: String, phase: String) = waitForPhase(phase) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun chooseFile() {
        val ready = hasTestTag(tag) and isEnabled()
        // The label is already visible while initial storage readback still disables the action.
        waitForPhase("initial-readback") { rule.onAllNodes(ready).fetchSemanticsNodes().size == 1 }
        rule.onNode(ready).performClick()
    }

    private fun ready(text: String) =
        LocalPeerBlocklists.review("level1.p2p", text.byteInputStream(), 1_700_000_000_000) as LocalPeerBlocklists.Review.Ready

    @Test fun theStoreKeepsProvenanceAndNeverAppliesADamagedCopy() {
        val store = LocalBlocklistStore(context)
        store.clear()
        assertNull(store.read())
        assertEquals(LocalBlocklistStatus.Empty, store.status())
        val review = ready("Org:1.2.3.0-1.2.3.255\n4.4.4.4\n")
        assertEquals(LocalPeerBlocklists.Result.SavedNotConfirmed, LocalPeerBlocklists.use(null, store, review))
        val (list, provenance) = store.read()!!
        assertEquals(2, list.rangeCount)
        assertEquals("level1.p2p", provenance.name)
        assertEquals(64, provenance.sourceSha256.length)
        assertEquals(LocalBlocklistStatus.Saved(provenance), store.status())
        // Change a syntactically valid range byte and independently keep the original checksum.
        val stored = File(context.filesDir, "peer_blocklist_v2.bin")
        stored.writeBytes(stored.readBytes().also { it[it.size - 33] = (it[it.size - 33] + 1).toByte() })
        assertNull("a changed copy is not read back", store.read())
        assertEquals(LocalBlocklistStatus.Damaged, store.status())
        assertTrue(store.clear())
        assertEquals(LocalBlocklistStatus.Empty, store.status())
    }

    @Test fun oldRangeFileLoadsUntilANewRecordCommitsAndNeverReappearsAfterClear() {
        val file = File(context.filesDir, "peer_blocklist_v2.bin")
        val old = File(context.filesDir, "peer_blocklist_v1.bin")
        val prefs = context.getSharedPreferences("chunks_local_peer_blocklist_v1", 0)
        val previous = ready("1.2.3.4\n")
        val ranges = ByteArrayOutputStream().also(previous.list::write).toByteArray()
        fun writeLegacy() {
            old.writeBytes(ranges)
            with(previous.provenance) {
                assertTrue(prefs.edit().putString("meta", JSONObject()
                    .put("stored_sha256", sha256(ranges)).put("name", name).put("source_sha256", sourceSha256)
                    .put("imported_at", importedAtMillis).put("ranges", this.ranges)
                    .put("v4_addresses", v4Addresses).put("lines", lines).put("skipped", skippedLines)
                    .put("allow", allowEntries).put("covers_private", coversPrivate).toString()).commit())
            }
        }
        assertTrue(!file.exists() || file.delete())
        writeLegacy()
        val store = LocalBlocklistStore(context)
        assertEquals(previous.provenance, store.read()?.second)
        assertTrue(store.read()?.first?.covers("1.2.3.4") == true)
        val replacement = ready("5.6.7.8\n")
        assertTrue(store.save(replacement.list, replacement.provenance))
        assertEquals(replacement.provenance, LocalBlocklistStore(context).read()?.second)
        val staging = File(context.filesDir, "peer_blocklist_v2.bin.new")
        assertTrue(staging.mkdir())
        File(staging, "busy").writeText("fixture")
        try {
            assertFalse(store.save(previous.list, previous.provenance))
            assertEquals(replacement.provenance, LocalBlocklistStore(context).read()?.second)
        } finally {
            staging.deleteRecursively()
        }
        assertTrue(store.clear())
        writeLegacy()
        assertEquals(LocalBlocklistStatus.Empty, LocalBlocklistStore(context).status())
        assertTrue(prefs.edit().clear().commit())
        old.delete()
    }

    @Test fun showsTheListInUseAndRemovesItOnlyWhenAsked() {
        val store = LocalBlocklistStore(context).also { it.clear() }
        LocalPeerBlocklists.use(null, store, ready("Org:1.2.3.0-1.2.3.255\n"))
        val port = Port(store)
        rule.setContent { ChunksTheme { LocalPeerBlocklistOptions({ port }) } }
        waitText("Using level1.p2p: 1 ranges, about 256 IPv4 addresses", "existing-list")
        val savedDigest = requireNotNull(store.read()).second.sourceSha256
        rule.onNodeWithText("SHA-256 ${savedDigest.take(16)}…", substring = true).assertExists()
        rule.onNodeWithTag(tag).assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Replace with another file…").assertExists()
        assertEquals("nothing changes until asked", 0, port.removes)
        rule.onNodeWithTag("$tag.remove").assertHeightIsAtLeast(48.dp).performClick()
        waitText("The blocklist was forgotten, but the engine did not confirm it", "remove-receipt")
        assertEquals(1, port.removes)
        assertNull(store.read())
        waitText("Choose a blocklist file…", "removed-list")
        assertEquals(0, rule.onAllNodesWithTag("$tag.current").fetchSemanticsNodes().size)
    }

    @Test fun aChosenFileIsSummarisedAndUsedOnlyAfterItsOwnConfirmation() {
        val store = LocalBlocklistStore(context).also { it.clear() }
        val port = Port(store, chosen = "010.000.000.000 - 010.000.000.255 , 000 , LAN\n1.2.3.4\nnot an entry\n" +
            (1..200).joinToString("\n") { "Org $it:5.6.$it.0-5.6.$it.255" })
        rule.setContent { ChunksTheme { LocalPeerBlocklistOptions({ port }, chooseForTest = { Uri.parse("content://fixture/list") }) } }
        chooseFile()
        waitText("Use chosen.dat?", "file-review")
        rule.onNodeWithText("1 lines were not entries and are ignored", substring = true).assertExists()
        rule.onNodeWithTag("$tag.private").assertExists()
        assertEquals("choosing a file changes nothing", 0, port.uses)
        assertNull(store.read())
        rule.onNodeWithTag("$tag.use").assertHeightIsAtLeast(48.dp).performClick()
        waitText("chosen.dat was saved, but the engine did not confirm it", "save-receipt")
        assertEquals(1, port.uses)
        assertEquals("200 adjacent ranges merge into one", 3, store.read()!!.first.rangeCount)
        waitText("Using chosen.dat", "saved-list")
    }

    @Test fun aRefusedFileChangesNothing() {
        val store = LocalBlocklistStore(context).also { it.clear() }
        val port = Port(store, chosen = "0.0.0.0-255.255.255.255\n")
        rule.setContent { ChunksTheme { LocalPeerBlocklistOptions({ port }, chooseForTest = { Uri.parse("content://fixture/list") }) } }
        chooseFile()
        waitText("looks like a mistake. Nothing was changed.", "refused-file")
        assertEquals(0, rule.onAllNodesWithTag("$tag.use").fetchSemanticsNodes().size)
        assertNull(store.read())
    }

    @Test fun copyKeepsTheSavedAndReviewedFileDigestsSeparateWithoutApplyingEither() {
        val store = LocalBlocklistStore(context).also { it.clear() }
        val savedText = "Org:1.2.3.0-1.2.3.255\n"
        val reviewedText = "10.0.0.0-10.0.0.255\n"
        LocalPeerBlocklists.use(null, store, ready(savedText))
        val port = Port(store, chosen = reviewedText)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        fun expectCopy(label: String, text: String) {
            rule.onNodeWithText(label).assertHeightIsAtLeast(48.dp).performClick()
            rule.runOnIdle {
                assertEquals(digest(text), clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            }
        }
        rule.setContent { ChunksTheme { LocalPeerBlocklistOptions({ port }, chooseForTest = { Uri.parse("content://fixture/list") }) } }
        chooseFile()
        waitText("Copy reviewed blocklist SHA-256", "reviewed-copy")
        expectCopy("Copy reviewed blocklist SHA-256", reviewedText)
        expectCopy("Copy saved blocklist SHA-256", savedText)
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Copy reviewed blocklist SHA-256").assertDoesNotExist()
        assertEquals(0, port.uses)
        assertEquals(0, port.removes)
        assertEquals(digest(savedText), store.read()?.second?.sourceSha256)
    }
}

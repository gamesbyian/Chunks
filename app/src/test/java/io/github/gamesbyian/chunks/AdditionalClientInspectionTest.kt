package io.github.gamesbyian.chunks

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TransportFailure
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdditionalClientInspectionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun searchFindsALaterInventoryPageAndRetainsExactReportedHashForCopy() {
        val rows = (1..13).map { index ->
            ClientInventoryReview.Row("Transfer $index", "Hash", index.toString(16).padStart(40, '0'),
                310L, activity = "Reported progress $index.5%")
        }
        val inventory = ClientInventoryReview("Fixture", rows)
        rule.setContent {
            ChunksTheme {
                AdditionalClientInspectionDialog(load = { _, _ -> error("No new connection") },
                    initial = inventory, connectedNotice = "Connected fixture", close = {})
            }
        }
        rule.onNodeWithText("Copy reported hash for Transfer 13").assertDoesNotExist()
        rule.onNodeWithText("Find by name or reported hash").performScrollTo().performTextInput("0000D")
        rule.onNodeWithText("Reported progress 13.5%").assertExists()
        rule.onNodeWithText("Copy reported hash for Transfer 13").performScrollTo().performClick()
        rule.runOnIdle {
            val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
            assertEquals(rows.last().reportedHash, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        rule.onNodeWithText("Clear inventory search").performScrollTo().performClick()
        rule.onNodeWithText("Copy reported hash for Transfer 13").assertDoesNotExist()
    }

    @Test fun pathAndWantedFiltersResetThePageAndCopyOnlyVisibleFileFacts() {
        val files = (1..6).map { index ->
            ClientInventoryReview.FileFact("Pack/$index.bin", 100, if (index == 6) 20L else 100L,
                index != 5, io.github.gamesbyian.chunks.rpc.ClientFilePriority.HIGH)
        }
        rule.setContent {
            ChunksTheme {
                AdditionalClientInspection { _, _ ->
                    ClientInventoryReview("Fixture", listOf(ClientInventoryReview.Row(
                        "Pack", "Reported hash", "a".repeat(40), 600L, readFiles = { files })))
                }
            }
        }
        rule.onNodeWithText("Inspect an additional client").performClick()
        rule.onNodeWithText("HTTPS RPC address").performScrollTo().performTextInput("https://example.invalid/transmission/rpc")
        rule.onNodeWithText("WebUI username").performScrollTo().performTextInput("fixture")
        rule.onNodeWithText("WebUI password").performScrollTo().performTextInput("disposable-secret")
        rule.onNodeWithText("Read inventory").performClick()
        awaitText("Read files for Pack")
        rule.onNodeWithText("Read files for Pack").performScrollTo().performClick()
        awaitText("Next files")
        rule.onNodeWithText("Next files").performScrollTo().performClick()
        rule.onNodeWithText("Search reported paths").performScrollTo().performTextInput("PACK/6")
        rule.onNodeWithText("Skipped").performScrollTo().performClick()
        rule.onNodeWithText("No matching files").assertExists()
        rule.onNodeWithText("Copy displayed file facts").assertDoesNotExist()
        rule.onNodeWithText("Incomplete wanted").performScrollTo().performClick()
        rule.onNodeWithText("Copy displayed file facts").performScrollTo().performClick()
        rule.runOnIdle {
            val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
            assertEquals("Pack/6.bin\n20 of 100 bytes reported · Wanted · High priority",
                clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }

    @Test fun selectingAClientDoesNotReadAndExplicitInspectionCopiesTheCurrentReportedHash() {
        val calls = mutableListOf<Pair<InspectableRemoteClient, RemoteCredentials>>()
        val hash = "a".repeat(40)
        rule.setContent {
            ChunksTheme {
                AdditionalClientInspection { client, credentials ->
                    calls += client to credentials
                    ClientInventoryReview("aria2 1.37.0",
                        listOf(ClientInventoryReview.Row("Café fixture", "Reported BitTorrent info hash", hash, null)),
                        otherJobs = 1)
                }
            }
        }
        rule.onNodeWithText("Inspect an additional client").performClick()
        rule.onNodeWithText("aria2").performScrollTo().performClick()
        rule.onNodeWithText("HTTPS RPC address").performScrollTo().performTextInput("https://example.invalid/jsonrpc")
        rule.onNodeWithText("RPC secret token").performScrollTo().performTextInput("disposable-secret")
        assertTrue(calls.isEmpty())
        rule.onNodeWithText("Read inventory").performClick()
        awaitText("aria2 1.37.0")
        assertEquals(listOf(InspectableRemoteClient.ARIA2 to RemoteCredentials(
            "https://example.invalid/jsonrpc", "", "disposable-secret")), calls)
        rule.onNodeWithText("Copy reported hash for Café fixture").performScrollTo().performClick()
        rule.runOnIdle {
            val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
            assertEquals(hash, clipboard.primaryClip?.getItemAt(0)?.text)
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
        rule.onNodeWithText("Close inspection").performClick()
        rule.onNodeWithText("aria2 1.37.0").assertDoesNotExist()
    }

    @Test fun loginErrorsKeepRawServerDetailsOutsideTheReview() {
        rule.setContent {
            ChunksTheme {
                AdditionalClientInspection { _, _ -> throw UnknownHostException("Private synthetic internal server text") }
            }
        }
        rule.onNodeWithText("Inspect an additional client").performClick()
        rule.onNodeWithText("HTTPS RPC address").performScrollTo().performTextInput("https://example.invalid/transmission/rpc")
        rule.onNodeWithText("WebUI username").performScrollTo().performTextInput("fixture")
        rule.onNodeWithText("WebUI password").performScrollTo().performTextInput("disposable-secret")
        rule.onNodeWithText("Read inventory").performClick()
        val message = "Could not confirm this client. Check the HTTPS address, credentials and supported version."
        val stage = TransportFailure.Stage.DNS.explanation
        awaitText(message)
        awaitText(stage)
        rule.onNodeWithText("Private synthetic internal server text").assertDoesNotExist()
        rule.onNodeWithText("Copy client inspection error").performScrollTo().performClick()
        rule.runOnIdle {
            val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
            assertEquals("BiglyBT\n$message\n$stage", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
        rule.onNodeWithText("WebUI password").performScrollTo().performTextInput("different-fixture-token")
        rule.onNodeWithText("Copy client inspection error").assertDoesNotExist()
    }

    private fun awaitText(text: String) {
        rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
}

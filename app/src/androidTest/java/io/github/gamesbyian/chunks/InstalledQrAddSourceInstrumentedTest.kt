package io.github.gamesbyian.chunks

import android.graphics.Bitmap
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledQrAddSourceInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun realPngRequiresConfirmationAndCannotReplaceANewerDraft() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = File(FixtureDocumentsProvider.baseDir(context), "chunks-qr-add-witness.png")
        val link = "https://downloads.example.test/fixture.torrent?key=Ab%2Bc"
        val draft = mutableStateOf("magnet:?xt=urn:btih:" + "a".repeat(40))
        val initialDraft = draft.value
        val newerDraft = "magnet:?xt=urn:btih:" + "b".repeat(40)
        val uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context), "root/${image.name}")
        val launched = AtomicInteger()
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                    options: ActivityOptionsCompat?
                ) {
                    assertEquals("image/*", input)
                    launched.incrementAndGet()
                    dispatchResult(requestCode, uri)
                }
            }
        }
        try {
            image.parentFile?.mkdirs()
            val edge = 320
            val qr = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, edge, edge)
            val pixels = IntArray(edge * edge) { if (qr.get(it % edge, it / edge)) 0xff000000.toInt() else -1 }
            val bitmap = Bitmap.createBitmap(pixels, edge, edge, Bitmap.Config.ARGB_8888)
            try {
                image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }

            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                        UniversalAddSourceSection(
                            text = draft.value,
                            onTextChange = { draft.value = it },
                            enabled = true,
                            onOpenTorrent = { error("Document picker was not selected") },
                            onFetchLink = { error("QR intake must not fetch the link") },
                            onNothingToPaste = { error("Clipboard was not selected") },
                            captureQrSource = {
                                val expected = draft.value
                                val stillCurrent = { draft.value == expected }
                                stillCurrent
                            },
                            modifier = Modifier.verticalScroll(rememberScrollState())
                        )
                    }
                }
            }

            decodeImage()
            compose.runOnIdle { assertEquals(initialDraft, draft.value) }
            compose.runOnIdle { draft.value = newerDraft }
            compose.onNodeWithText("Use link in Add").performClick()
            compose.runOnIdle { assertEquals(newerDraft, draft.value) }
            compose.onNodeWithText("Use link in Add").assertDoesNotExist()
            assertEquals(1, launched.get())

            LazyComposeActions.activateOnce(compose, hasText("Choose image"), scrollToTarget = false)
            assertEquals(2, launched.get())
            waitForDecodedImage()
            compose.onNodeWithText("Use link in Add").performClick()
            compose.runOnIdle { assertEquals(link, draft.value) }
        } finally {
            image.delete()
        }
    }

    private fun decodeImage() {
        compose.onNodeWithTag(ChunksSemantics.ADD_QR).performClick()
        compose.onNodeWithText("Choose image").performClick()
        waitForDecodedImage()
    }

    private fun waitForDecodedImage() {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("Use link in Add").fetchSemanticsNodes().size == 1
        }
    }
}

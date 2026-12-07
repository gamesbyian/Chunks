package io.github.gamesbyian.chunks

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class LocalRenamedFileReviewInstrumentedTest {
    @get:Rule val rule = createComposeRule()

    @Test fun selectedRenamedFileIsCheckedAgainstItsStoppedJobWithoutRelinking() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "renamed-job-").toFile()
        val base = FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
        val chosen = Files.createTempDirectory(base.toPath(), "renamed-candidate-").toFile()
        val source = File(work, "original.bin")
        val bytes = Random(63).nextBytes(99_113)
        source.writeBytes(bytes)
        val definition = TorrentBuilder().path(source).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val selected = File(chosen, "renamed.bin")
        val corrupt = File(chosen, "different.bin")
        val changedBytes = bytes.copyOf().apply { this[lastIndex] = this[lastIndex].inc() }
        corrupt.writeBytes(changedBytes)
        val request = AtomicInteger(-1)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                         input: I, options: ActivityOptionsCompat?) {
                val intent = contract.createIntent(context, input)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                request.set(requestCode)
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        fun uri(file: File): Uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context),
            "root/${file.relativeTo(base).invariantSeparatorsPath}")
        // Exercise the Compose action and the real DocumentsProvider through an
        // injected ACTION_OPEN_DOCUMENT result without driving the system picker.
        fun pick(document: Uri, beforeResult: () -> Unit = {}) {
            rule.onNodeWithText("Check a renamed file…").performClick()
            rule.waitUntil(20_000) { request.get() != -1 }
            rule.runOnIdle {
                beforeResult()
                registry.dispatchResult(request.getAndSet(-1), Activity.RESULT_OK, Intent().setData(document))
            }
        }
        fun waitFor(result: LocalRenamedFileCheck.Result) = rule.waitUntil(20_000) {
            rule.onAllNodesWithText(result.message).fetchSemanticsNodes().isNotEmpty()
        }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val job = (engine.addStopped(definition, work) as LocalAddResult.AddedStopped).status
            assertTrue(source.renameTo(selected))
            val port = AtomicReference<LocalDetailsPort?>(EngineLocalDetailsPort(engine))
            fun grants() = context.contentResolver.persistedUriPermissions
                .map { Triple(it.uri, it.isReadPermission, it.isWritePermission) }.toSet()
            val originalGrants = grants()
            fun assertSameRegistration() {
                assertEquals(originalGrants, grants())
                assertEquals(listOf(job.infoHash), engine.completeIdentityInventory())
                val after = requireNotNull(engine.status(job.infoHash))
                assertTrue(after.stopped)
                assertEquals(job.savePath, after.savePath)
                assertEquals(job.nativeReviewToken, after.nativeReviewToken)
                assertEquals(listOf(source.name), engine.files(job.infoHash)?.map { it.path })
                assertFalse(source.exists())
            }
            rule.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    ChunksTheme { Column { LocalRenamedFileReview(job.infoHash, engine = port::get) } }
                }
            }
            val selectedUri = uri(selected)
            pick(selectedUri)
            waitFor(LocalRenamedFileCheck.Result.MATCH)
            pick(uri(corrupt))
            waitFor(LocalRenamedFileCheck.Result.MISMATCH)
            val removed = File(work, "removed-provider-fixture.bin")
            pick(selectedUri) { assertTrue(selected.renameTo(removed)) }
            waitFor(LocalRenamedFileCheck.Result.UNAVAILABLE)
            assertSameRegistration()
            assertFalse(selected.exists())

            pick(uri(corrupt)) { port.set(null) }
            waitFor(LocalRenamedFileCheck.Result.CHANGED)

            assertSameRegistration()
            assertFalse(selected.exists())
            assertArrayEquals(bytes, removed.readBytes())
            assertArrayEquals(changedBytes, corrupt.readBytes())
        } finally {
            engine.close()
            work.deleteRecursively()
            chosen.deleteRecursively()
        }
    }
}

package io.github.gamesbyian.chunks

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalInstalledAddProcessDeathTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val journey get() = InstalledUniversalAddJourney(rule)
    // No peers, trackers or metadata are supplied to this unique fixture.
    private val hash = "6c6f63616c2d6164642d70726f636573732d6c6f"
    private val magnet = "magnet:?xt=urn:btih:$hash&dn=Chunks%20unresolved%20Add%20fixture"

    private fun requireDisposableRunner() {
        assumeTrue("Opt-in installed process-death workflow only",
            InstrumentationRegistry.getArguments().getString("chunks_local_add_death") == "authorized")
        if (Build.VERSION.SDK_INT >= 33)
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test fun killAfterRealLocalRegistrationWhileStartIsUnverified() {
        requireDisposableRunner()
        val appPlace = LocalDownloadPlaces.choices(context).single { it.place.kind == LocalPlaceKind.APP_STORAGE }
        assertTrue(appPlace.verified)
        assertTrue(LocalDownloadPlaces.remember(context, appPlace))
        ActivityScenario.launch(MainActivity::class.java).use {
            journey.activate(ChunksSemantics.FOOTER_ADD)
            LazyComposeActions.replaceText(rule, hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD), magnet)
            journey.chooseStartPreference(ToggleableState.On)
            lateinit var owner: LocalAddAttemptOwner
            it.onActivity { activity ->
                owner = androidx.lifecycle.ViewModelProvider(activity)[LocalAddAttemptOwner::class.java]
            }
            rule.runOnIdle {
                assertTrue("Explicit fixture magnet reached the retained source owner",
                    owner.sourceDraft.value == magnet)
                assertEquals(UniversalAddRouteTarget.Local, owner.addDestination.value)
                assertTrue("No previous Local Add ticket", owner.session.attemptedTicket == null)
            }
            try {
                journey.submit()
            } catch (failure: AssertionError) {
                val matches = rule.onAllNodes(hasTestTag(ChunksSemantics.ADD_SUBMIT)).fetchSemanticsNodes()
                val node = matches.singleOrNull()
                val description = node?.config?.getOrElseNullable(
                    androidx.compose.ui.semantics.SemanticsProperties.StateDescription) { null }
                // The description is fixed by the Local Add readiness predicate.
                // Never retain raw source or path text.
                val diagnostic = description?.takeIf { it in setOf(
                    "Unavailable: A local operation is in progress.",
                    "Unavailable: Waiting for source review.",
                    "Unavailable: Waiting for a fresh confirmed local transfer list.",
                    "Unavailable: Waiting for local settings to settle.",
                    "Unavailable: Choose a verified local download location.",
                    "Unavailable: Review a valid magnet.",
                    "Unavailable: Review the display name.",
                    "Unavailable: Finish the previous Add before adding another."
                ) } ?: "unclassified"
                val state = rule.runOnIdle {
                    "sourceMatches=${owner.sourceDraft.value == magnet} " +
                        "queuedDelivery=${owner.incomingDelivery != null} " +
                        "reading=${owner.readingSharedDocument.value != null} " +
                        "reviewedDocument=${owner.reviewedTorrent.value != null} " +
                        "ticket=${owner.session.attemptedTicket != null}"
                }
                // #2108: which owner withheld the first confirmed inventory?
                // A probe that cannot take the engine holder's lock within 2 s
                // means a long native start/read holds it; never waits longer.
                // Both probes take a monitor: bound them on a daemon thread and
                // never let a probe failure replace the primary assertion.
                val probes = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
                    Thread(task, "chunks-2108-probe").apply { isDaemon = true }
                }
                fun probe(what: () -> String): String = try {
                    probes.submit<String> { what() }.get(2, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: java.util.concurrent.TimeoutException) { "lockBusy" }
                catch (other: Exception) { "unreadable(${other.javaClass.simpleName})" }
                val engineProbe = probe { if (LocalEngineHolder.current() == null) "absent" else "running" }
                val mutationLock = probe { LocalMutationFence.revision.blocksMutations().toString() }
                val observation = probe { localInventoryObservationDiagnostic() }
                probes.shutdownNow()
                throw AssertionError("Local submit unavailable: matches=${matches.size} reason=$diagnostic $state " +
                    "engine=$engineProbe mutationLock=$mutationLock $observation", failure)
            }
            journey.activate(ChunksSemantics.FOOTER_TRANSFERS)
            journey.awaitTransferReceipt("Start unverified")
            val job = requireNotNull(LocalEngineHolder.current()).list().single { it.infoHash.equals(hash, true) }
            assertFalse(job.metadataKnown)
            assertEquals(false, LocalUniversalAddAdapter.observedPayloadStarted(job))
            Log.i("ChunksLocalAddDeath", "exact-job-registered-start-unverified")
            Process.killProcess(Process.myPid())
        }
    }

    @Test fun freshProcessCanReviewOriginalMagnetWithoutReplayingIt() {
        requireDisposableRunner()
        // O205/#2712: the durable pending-magnet record restores the
        // already registered job stopped. Read it BEFORE delivering another
        // VIEW, so a replay caused by the review cannot satisfy this witness.
        val restored = LocalEngineHolder.get(context)
        val place = LocalDownloadPlaces.choices(context).single { it.place.kind == LocalPlaceKind.APP_STORAGE }
        assertTrue(place.verified)
        val initial = restored.list().filter { it.infoHash.equals(hash, true) }
        assertEquals("Exactly one durable pending registration before VIEW", 1, initial.size)
        val token = initial.single().nativeReviewToken
        assertTrue("Restored native registration has a current identity", token.isNotBlank())
        fun assertSameStoppedRegistration() {
            val jobs = restored.list().filter { it.infoHash.equals(hash, true) }
            assertEquals("No duplicate or missing pending registration", 1, jobs.size)
            val job = jobs.single()
            assertTrue("The review must not replace the restored native handle", job.nativeReviewToken == token)
            assertTrue("Restore does not resume an unverified Start", job.stopped)
            assertFalse(job.metadataKnown)
            assertEquals(false, LocalUniversalAddAdapter.observedPayloadStarted(job))
            assertEquals(0L, job.payloadDownloadedBytes)
            assertTrue("The exact originally reviewed Place is retained",
                java.io.File(job.savePath).canonicalFile == place.place.root.canonicalFile)
        }
        assertSameStoppedRegistration()
        Log.i("ChunksLocalAddDeath", "exact-pending-job-restored-stopped-before-review")
        val incoming = Intent(Intent.ACTION_VIEW, Uri.parse(magnet), context, MainActivity::class.java)
        ActivityScenario.launch<MainActivity>(incoming).use { scenario ->
            val field = hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD)
            rule.waitUntil(30_000) { rule.onAllNodes(field).fetchSemanticsNodes().size == 1 }
            val submit = hasTestTag(ChunksSemantics.ADD_SUBMIT)
            rule.waitUntil(30_000) {
                runCatching {
                    rule.onNode(submit).performScrollTo().assertIsEnabled()
                    true
                }.getOrDefault(false)
            }
            // A fresh review is available, with no previous ticket or result.
            assertFalse(journey.hasReceiptState("Start unverified"))
            assertFalse(journey.hasReceiptState("Verified"))
            scenario.onActivity { activity ->
                val owner = androidx.lifecycle.ViewModelProvider(activity)[LocalAddAttemptOwner::class.java]
                assertTrue("Incoming source is reviewed, not silently dispatched", owner.sourceDraft.value == magnet)
                assertTrue("No fresh Add ticket", owner.session.attemptedTicket == null)
            }
            assertSameStoppedRegistration()
            journey.activate(ChunksSemantics.FOOTER_TRANSFERS)
            rule.onNode(hasTestTag(ChunksSemantics.TRANSFERS_ADD_RECEIPT)).assertDoesNotExist()
            assertSameStoppedRegistration()
            Log.i("ChunksLocalAddDeath", "fresh-review-without-replayed-add")
        }
    }
}

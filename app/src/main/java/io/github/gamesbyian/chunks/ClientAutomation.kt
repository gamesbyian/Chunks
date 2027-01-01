package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacySession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * What one remote client's saved automation does in one pass, in one order for every client and for both the open app
 * and a background check. A step is left out where the client or the person's consent does not allow it. Each keeps its
 * own records and decides its own next try, so a step that fails holds back none of the later ones.
 *
 * Ending a timed limit comes before anything that waits for another server: a slow media manager must not prolong it.
 */
internal class ClientAutomation(
    /** O027: feed intake. */
    private val feeds: (suspend () -> Unit)? = null,
    /** O040/O043/O075: phone rules, and the end of timed limits and timed peer bans. */
    private val limits: (suspend () -> Unit)? = null,
    /** O035/O044: a consented Stop for a stalled download. */
    private val stalls: (suspend () -> Unit)? = null,
    /** O153: one saved permission per magnet, for one stopped job copy. A claimed one is never used again. */
    private val routes: (suspend () -> Unit)? = null,
    /** O093: completion handoff to a media manager. */
    private val handoff: (suspend () -> Unit)? = null,
    /** O116: copies of finished transfers to a folder on this device. */
    private val copies: (suspend () -> Unit)? = null
) {
    suspend fun run(context: Context) {
        for ((step, work) in listOf(
            BackgroundFaults.Step.CLIENT_FEEDS to feeds, BackgroundFaults.Step.CLIENT_LIMITS to limits,
            BackgroundFaults.Step.CLIENT_STALL to stalls, BackgroundFaults.Step.CLIENT_ROUTES to routes,
            BackgroundFaults.Step.CLIENT_HANDOFF to handoff, BackgroundFaults.Step.CLIENT_COPIES to copies
        )) if (work != null) attempt(context, step, work)
    }

    companion object {
        /**
         * One step that may fail without ending the work around it. Its failure is noted, never retried here.
         * Cancellation of that surrounding work still ends it; a time limit inside the step is only a failure.
         */
        suspend fun attempt(context: Context, step: BackgroundFaults.Step, work: suspend () -> Unit) {
            try {
                work()
            } catch (late: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                BackgroundFaults.note(context, step, late)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                BackgroundFaults.note(context, step, failure)
            }
        }
    }
}

/**
 * The authority one pass of a foreground policy loop starts with: this sign-in generation, this privacy state and an
 * unlocked [scope]. Any change to them ends it for good. The loop adds its own test of the exact client.
 */
internal class PolicyAuthority(private val scope: String, private val signedIn: () -> Boolean) {
    private val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    private val policy = TransferPrivacyPolicyStore.revision
    private val session: TransferPrivacySession = TransferPrivacyRuntime.session

    /** Reads the saved locks. Call off the main thread. */
    fun load(store: TransferPrivacyPolicyStore): Boolean = store.loadInto(session, scope)

    fun current(): Boolean = signedIn() && lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
        policy == TransferPrivacyPolicyStore.revision && session.mayAct(scope)

    /** Whether this device's own transfers, the source of a saved copy permission, are unlocked too. */
    fun localAllowed(store: TransferPrivacyPolicyStore): Boolean =
        store.loadInto(session, TransferCollectionStore.LOCAL_ENGINE_SCOPE) && session.mayAct(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
}

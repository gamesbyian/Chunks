package io.github.gamesbyian.chunks.model

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import io.github.gamesbyian.chunks.routing.RoutingCondition
import io.github.gamesbyian.chunks.routing.RoutingEvidenceField
import io.github.gamesbyian.chunks.routing.RoutingFallback
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Persistence and offline plan only. No authentication, network, engine,
 * provider artwork, Add/Move, or payload mutation is permitted by this API.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SmartRoutingPolicyStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val preferences get() = app.getSharedPreferences(
        "chunks-smart-routing-policy", Context.MODE_PRIVATE)
    private val local = SmartRoutingPreview.Destination("local", true, true, true)
    private val aliceId = EnvironmentSnapshots.serverId("https://host.invalid/RPC2", "alice").value
    private val spacedAliceId = EnvironmentSnapshots.serverId("https://host.invalid/RPC2", " alice ").value
    private val alice get() = SmartRoutingPreview.Destination(aliceId, true, true, true)
    private val inaccessible get() = SmartRoutingPreview.Destination(spacedAliceId, false, true, true)
    private val episode = SmartRoutingPreview.Evidence("A series", listOf("Show.S02E04.mkv"))

    private fun rule(id: String, target: String, priority: Int = 50) =
        SmartRoutingPreview.Rule(id, priority, SmartRoutingPreview.Kind.TV, 90, target)

    @Before fun clearOnlyRoutingPolicyFixture() {
        assertTrue(preferences.edit().clear().commit())
    }

    @Test fun aFailedCommitCannotActivateATentativeRoutingRevision() {
        val backing = preferences
        var confirmed = false
        val tentative = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val editor = backing.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean = editor.commit() && confirmed
                }
            }
        }
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = tentative
        }
        val proposed = SmartRoutingPolicyStore.Policy(enabled = true, rules = listOf(rule("one", aliceId)))
        val store = SmartRoutingPolicyStore(context)
        val initial = store.read()
        assertEquals(SmartRoutingPolicyStore.Save.STORAGE_FAILED, store.save(0, proposed))
        assertTrue(backing.all.values.single().toString().contains("\"revision\":1"))
        val reopened = SmartRoutingPolicyStore(context)
        assertEquals(initial, reopened.read())
        assertEquals(SmartRoutingPolicyStore.Save.STALE_REVISION, reopened.save(1, proposed))
        confirmed = true
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, reopened.save(0, proposed))
        assertEquals(SmartRoutingPolicyStore.Read.Ready(1, proposed), store.read())
    }

    @Test fun savesCannotExceedTheReadablePolicySize() {
        val store = SmartRoutingPolicyStore(app)
        val conditions = List(16) { RoutingCondition.NameContains("a".repeat(256)) }
        val oversized = SmartRoutingPolicyStore.Policy(enabled = true,
            rules = List(80) { rule("large-$it", aliceId).copy(conditions = conditions) })
        assertEquals(SmartRoutingPolicyStore.Save.INVALID, store.save(0, oversized))
        assertTrue(preferences.all.isEmpty())
        assertEquals(SmartRoutingPolicyStore.Read.Ready(0, SmartRoutingPolicyStore.Policy()), store.read())
    }

    @Test fun leaveExistingJobsAloneSurvivesRestartWithoutDisablingAdd() {
        val policy = SmartRoutingPolicyStore.Policy(enabled = true, autoSelect = true, leaveInPlace = true,
            rules = listOf(rule("episodes", aliceId)))
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, SmartRoutingPolicyStore(app).save(0L, policy))
        val restored = (SmartRoutingPolicyStore(app).read() as SmartRoutingPolicyStore.Read.Ready).policy
        assertEquals(policy, restored)
        val target = SmartRoutingPreview.Destination(aliceId, true, true, true, "Studio")
        fun suggest(p: SmartRoutingPolicyStore.Policy) = SmartRoutingAddSuggestion.moveSuggestion(p, episode.title,
            false, "local", listOf(target), episode.fileNames)
        assertNull(suggest(restored))
        assertEquals(aliceId, suggest(restored.copy(leaveInPlace = false))?.environmentId)
    }

    @Test fun absentPolicyIsDisabledAndNeverChoosesAClientAutomatically() {
        val store = SmartRoutingPolicyStore(app)
        assertEquals(SmartRoutingPolicyStore.Read.Ready(
            0L, SmartRoutingPolicyStore.Policy()), store.read())
        val result = store.preview(episode, listOf(local, alice))
        assertEquals(SmartRoutingPreview.Outcome.ASK, result.outcome)
        assertNull(result.destination?.environmentId)
        assertEquals("smart-routing-disabled", result.reason)
        assertEquals(SmartRoutingPreview.Outcome.PROPOSED,
            store.preview(episode, listOf(local), explicitEnvironmentId = "local").outcome)
        assertTrue(preferences.all.isEmpty())
    }

    @Test fun enabledRulesSurviveRecreationAndPreserveExactHashedAccount() {
        val first = SmartRoutingPolicyStore(app)
        val policy = SmartRoutingPolicyStore.Policy(enabled = true,
            rules = listOf(rule("tv", aliceId)))
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, first.save(0L, policy))
        val reopened = SmartRoutingPolicyStore(app)
        assertEquals(SmartRoutingPolicyStore.Read.Ready(1L, policy), reopened.read())
        val chosen = reopened.preview(episode, listOf(local, alice))
        assertEquals(SmartRoutingPreview.Outcome.PROPOSED, chosen.outcome)
        assertEquals(aliceId, chosen.destination?.environmentId)
        assertEquals("tv", chosen.ruleId)
        val stored = preferences.all.values.single().toString()
        assertFalse(stored.contains("https://host.invalid"))
        assertFalse(stored.contains("alice"))
        assertTrue(stored.contains(aliceId))
    }

    @Test fun stableSavedOrderDefinesEqualPriorityWinnerAfterExplicitReordering() {
        val store = SmartRoutingPolicyStore(app)
        val first = rule("zzz", aliceId)
        val second = rule("aaa", "local")
        val policy = SmartRoutingPolicyStore.Policy(enabled = true,
            rules = listOf(first, second))
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(0L, policy))
        assertEquals(aliceId, store.preview(episode, listOf(alice, local))
            .destination?.environmentId)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(1L,
            policy.copy(rules = listOf(second, first))))
        assertEquals("local", SmartRoutingPolicyStore(app)
            .preview(episode, listOf(alice, local)).destination?.environmentId)
    }

    @Test fun changedSavedRevisionCannotSilentlyOverwriteOtherEditors() {
        val first = SmartRoutingPolicyStore(app)
        val second = SmartRoutingPolicyStore(app)
        val alicePolicy = SmartRoutingPolicyStore.Policy(true,
            rules = listOf(rule("a", aliceId)))
        val localPolicy = SmartRoutingPolicyStore.Policy(true,
            rules = listOf(rule("local", "local")))
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, first.save(0L, alicePolicy))
        assertEquals(SmartRoutingPolicyStore.Save.STALE_REVISION,
            second.save(0L, localPolicy))
        val review = first.read()
        assertEquals(SmartRoutingPolicyStore.Read.Ready(1L, alicePolicy), review)
        org.junit.Assert.assertSame(review, first.read())
        assertEquals(SmartRoutingPolicyStore.Save.SAVED,
            second.save(1L, localPolicy))
        assertEquals(SmartRoutingPolicyStore.Read.Ready(2L, localPolicy), first.read())
    }

    @Test fun unavailableAccountDoesNotFallBackToUnrelatedClient() {
        val store = SmartRoutingPolicyStore(app)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(0L,
            SmartRoutingPolicyStore.Policy(true,
                rules = listOf(rule("exact", spacedAliceId),
                    rule("lower", "local", priority = 1)))))
        val automatic = store.preview(episode, listOf(alice, inaccessible, local))
        assertEquals(SmartRoutingPreview.Outcome.TARGET_UNAVAILABLE, automatic.outcome)
        assertEquals("exact", automatic.ruleId)
        assertNull(automatic.destination?.environmentId)
        assertEquals(SmartRoutingPreview.Outcome.EXPLICIT_TARGET_UNAVAILABLE,
            store.preview(episode, listOf(alice, inaccessible, local),
                explicitEnvironmentId = spacedAliceId).outcome)
        assertNotEquals(aliceId, spacedAliceId)
    }

    @Test fun malformedOrFuturePolicyIsQuarantinedWithoutRewritingIt() {
        val badCases = listOf(
            "{oops",
            """{"schema":99,"revision":10,"enabled":true,"fallback":"ASK","rules":[]}""",
            """{"schema":1,"revision":0,"enabled":true,"fallback":"AUTO_UNKNOWN","rules":[]}""",
            """{"schema":1,"revision":0,"enabled":true,"fallback":"ASK","rules":[{"id":"a","priority":1,"kind":"TV","minimumConfidence":90,"targetEnvironmentId":"https://private.example/RPC2"}]}"""
        )
        for (raw in badCases) {
            assertTrue(preferences.edit().putString("routing-policy-v1", raw).commit())
            val store = SmartRoutingPolicyStore(app)
            assertSame(SmartRoutingPolicyStore.Read.Unavailable, store.read())
            assertEquals(SmartRoutingPolicyStore.Save.UNAVAILABLE,
                store.save(0L, SmartRoutingPolicyStore.Policy(true)))
            assertEquals(raw, preferences.getString("routing-policy-v1", null))
            assertEquals(SmartRoutingPreview.Outcome.ASK,
                store.preview(episode, listOf(local)).outcome)
        }
        // Do not erase a value written by a future or incompatible version.
        assertSame(SmartRoutingPolicyStore.Read.Unavailable,
            SmartRoutingPolicyStore(app).read())
    }

    @Test fun legacyPolicyMigratesWithNewConditionsAndExactFallback() {
        assertTrue(preferences.edit().putString("routing-policy-v1", """{"schema":1,"revision":1,"enabled":true,
            "fallback":"ASK","rules":[{"id":"episode","priority":1,"kind":"TV","minimumConfidence":90,
            "targetEnvironmentId":"$aliceId"}]}""").commit())
        val store = SmartRoutingPolicyStore(app)
        val prior = store.read() as SmartRoutingPolicyStore.Read.Ready
        assertEquals(aliceId, store.preview(episode, listOf(alice, local)).destination?.environmentId)
        val rule = SmartRoutingPreview.Rule("sample", 2, null, 60, aliceId, listOf(
            RoutingCondition.Extension("iso"), RoutingCondition.Folder("Images"),
            RoutingCondition.TrackerHost("tracker.example"), RoutingCondition.MinimumBytes(1024)))
        val next = prior.policy.copy(rules = listOf(rule) + prior.policy.rules,
            fallback = RoutingFallback.Target(EnvironmentId("local")))
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(prior.revision, next))
        val reopened = SmartRoutingPolicyStore(app)
        assertEquals(next, (reopened.read() as SmartRoutingPolicyStore.Read.Ready).policy)
        val image = SmartRoutingPreview.Evidence("Image", listOf("Images/sample.iso"), setOf("tracker.example"), 2048)
        assertEquals(aliceId, reopened.preview(image, listOf(alice, local)).destination?.environmentId)
        assertEquals(SmartRoutingPreview.Outcome.TARGET_UNAVAILABLE,
            reopened.preview(image, listOf(alice.copy(placeKnown = false), local)).outcome)
        assertEquals("local", reopened.preview(image.copy(sizeBytes = null), listOf(alice, local)).destination?.environmentId)
        val unknown = SmartRoutingPreview.decide(image.copy(trackerHosts = null), listOf(rule), listOf(alice, local))
        assertEquals(SmartRoutingPreview.Outcome.ASK, unknown.outcome)
        assertEquals(setOf(RoutingEvidenceField.TRACKERS), unknown.missingEvidence)
    }

    @Test fun anUnnamedValidatedMagnetCanUseTheFallbackButAnEmptyDraftCannot() {
        val policy = SmartRoutingPolicyStore.Policy(enabled = true, fallback = RoutingFallback.Target(EnvironmentId(aliceId)))
        val target = SmartRoutingPreview.Destination(aliceId, true, true, true, "Exact client")
        assertEquals(SmartRoutingAddSuggestion.Result.NoSource,
            SmartRoutingAddSuggestion.evaluate(policy, null, emptyList(), listOf(target)))
        val result = SmartRoutingAddSuggestion.evaluate(policy, null, emptyList(), listOf(target), sourcePresent = true)
            as SmartRoutingAddSuggestion.Result.Suggested
        assertEquals(aliceId, result.suggestion.environmentId)
        assertEquals("saved fallback", result.suggestion.basis)
    }

    @Test fun invalidIdsDuplicatesAndUnboundedRulesNeverReachPreferences() {
        val store = SmartRoutingPolicyStore(app)
        assertEquals(SmartRoutingPolicyStore.Save.INVALID, store.save(0L,
            SmartRoutingPolicyStore.Policy(true,
                rules = listOf(rule("duplicate", "local"), rule("duplicate", aliceId)))))
        assertEquals(SmartRoutingPolicyStore.Save.INVALID, store.save(0L,
            SmartRoutingPolicyStore.Policy(true,
                rules = listOf(rule("unsafe", "https://host.invalid/RPC2")))))
        assertEquals(SmartRoutingPolicyStore.Save.INVALID, store.save(0L,
            SmartRoutingPolicyStore.Policy(true,
                rules = listOf(rule("name with spaces", "local")))))
        assertEquals(SmartRoutingPolicyStore.Save.INVALID, store.save(0L,
            SmartRoutingPolicyStore.Policy(true,
                rules = List(501) { rule("r$it", "local") })))
        assertEquals(SmartRoutingPolicyStore.Read.Ready(
            0L, SmartRoutingPolicyStore.Policy()), store.read())
        assertTrue(preferences.all.isEmpty())
    }

    @Test fun wrongPreferenceTypeCannotSilentlyRestoreDefaultOrAuthorizeRouting() {
        assertTrue(preferences.edit().putInt("routing-policy-v1", 9).commit())
        val store = SmartRoutingPolicyStore(app)
        assertSame(SmartRoutingPolicyStore.Read.Unavailable, store.read())
        assertEquals(SmartRoutingPolicyStore.Save.UNAVAILABLE,
            store.save(0L, SmartRoutingPolicyStore.Policy()))
        assertEquals(9, preferences.getInt("routing-policy-v1", -1))
        assertEquals(SmartRoutingPreview.Outcome.ASK,
            store.preview(episode, listOf(local)).outcome)
    }

    @Test fun preselectOptInRoundTripsAndOlderPoliciesReadAsOff() {
        val store = SmartRoutingPolicyStore(app)
        val on = SmartRoutingPolicyStore.Policy(enabled = true, rules = listOf(rule("tv", aliceId)), autoSelect = true)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(0L, on))
        assertEquals(SmartRoutingPolicyStore.Read.Ready(1L, on), SmartRoutingPolicyStore(app).read())
        // A policy saved before the opt-in existed has no field: it means off, not corruption.
        val legacy = org.json.JSONObject(preferences.all.values.single().toString()).apply { remove("autoSelect") }
        assertTrue(preferences.edit().putString("routing-policy-v1", legacy.toString()).commit())
        assertEquals(false, (SmartRoutingPolicyStore(app).read() as SmartRoutingPolicyStore.Read.Ready).policy.autoSelect)
        // A present non-Boolean value is corruption, never a guessed default.
        assertTrue(preferences.edit().putString("routing-policy-v1", legacy.put("autoSelect", "yes").toString()).commit())
        assertEquals(SmartRoutingPolicyStore.Read.Unavailable, SmartRoutingPolicyStore(app).read())
    }

    @Test fun preselectionIsOptInOncePerSourceAndNeverOverThePersonsChoice() {
        val policy = SmartRoutingPolicyStore.Policy(enabled = true, rules = listOf(rule("tv", aliceId)), autoSelect = true)
        val suggestion = SmartRoutingAddSuggestion.Suggestion(aliceId, "Seedbox", "tv", SmartRoutingPreview.Kind.TV, 95)
        fun ask(p: SmartRoutingPolicyStore.Policy? = policy, applied: String? = null, chose: String? = null,
                selected: Boolean = false, busy: Boolean = false, s: SmartRoutingAddSuggestion.Suggestion? = suggestion) =
            SmartRoutingAddSuggestion.shouldPreselect(p, s, "hash-1", applied, chose, selected, busy)
        assertTrue(ask())
        assertFalse("opt-in required", ask(p = policy.copy(autoSelect = false)))
        assertFalse("routing off", ask(p = policy.copy(enabled = false)))
        assertFalse("once per source", ask(applied = "hash-1"))
        assertTrue("a new source may be pre-selected", ask(applied = "hash-0"))
        assertFalse("the person's own choice wins", ask(chose = "hash-1"))
        assertFalse("already selected", ask(selected = true))
        assertFalse("never during an Add", ask(busy = true))
        assertFalse("nothing confident to apply", ask(s = null))
    }

    @Test fun privacyAndLeftOutWordsAreSavedAndUnknownIsNeverAssumed() {
        val rule = SmartRoutingPreview.Rule("private", 2, null, 60, aliceId, listOf(
            RoutingCondition.PrivateTorrent(true), RoutingCondition.NameExcludes("Sample")))
        val store = SmartRoutingPolicyStore(app)
        val prior = store.read() as SmartRoutingPolicyStore.Read.Ready
        val next = prior.policy.copy(rules = listOf(rule))
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(prior.revision, next))
        assertEquals(next, (SmartRoutingPolicyStore(app).read() as SmartRoutingPolicyStore.Read.Ready).policy)

        fun decide(e: SmartRoutingPreview.Evidence, r: SmartRoutingPreview.Rule = rule) = SmartRoutingPreview.decide(e, listOf(r), listOf(alice, local))
        val known = SmartRoutingPreview.Evidence("Album", privateTorrent = true)
        assertEquals(aliceId, decide(known).destination?.environmentId)
        assertNull(decide(known.copy(privateTorrent = false)).ruleId)
        assertNull(decide(known.copy(title = "Album SAMPLE disc")).ruleId)
        assertEquals(setOf(RoutingEvidenceField.PRIVACY), decide(known.copy(privateTorrent = null)).missingEvidence)
        val public = rule.copy(conditions = listOf(RoutingCondition.PrivateTorrent(false)))
        assertEquals("a magnet is not taken as public", setOf(RoutingEvidenceField.PRIVACY), decide(known.copy(privateTorrent = null), public).missingEvidence)
        assertEquals("a magnet without a name", setOf(RoutingEvidenceField.NAME), decide(known.copy(title = "")).missingEvidence)
    }

    @Test fun severalValuesAreTypedSavedAndReadBackExactly() {
        fun parsed(type: SmartRoutingConditionInput, text: String) = type.parse(text)
        val names = requireNotNull(parsed(SmartRoutingConditionInput.NAME_ANY, " 2160p, 1080P,,1080p "))
        assertEquals(RoutingCondition.AnyOf(listOf(RoutingCondition.NameContains("2160p"), RoutingCondition.NameContains("1080p"))), names)
        val types = requireNotNull(parsed(SmartRoutingConditionInput.EXTENSION_ANY, ".MKV, mp4"))
        val hosts = requireNotNull(parsed(SmartRoutingConditionInput.TRACKER_ANY, "one.example, Two.example"))
        assertNull("one value is the plain condition", parsed(SmartRoutingConditionInput.NAME_ANY, "2160p"))
        assertNull(parsed(SmartRoutingConditionInput.EXTENSION_ANY, "mkv, not a type"))
        assertNull(parsed(SmartRoutingConditionInput.NAME_ANY, (1..17).joinToString(",") { "w$it" }))
        assertEquals("a comma in the older condition keeps its meaning", RoutingCondition.NameContains("a, b"),
            parsed(SmartRoutingConditionInput.NAME_CONTAINS, "a, b"))
        val files = RoutingCondition.MinimumFiles(2)
        val rule = SmartRoutingPreview.Rule("any", 2, SmartRoutingPreview.Kind.TV, 90, aliceId, listOf(names, types, files))
        val traced = rule.copy(id = "hosts", priority = 1, conditions = listOf(hosts, RoutingCondition.MaximumFiles(9)))
        val store = SmartRoutingPolicyStore(app)
        val prior = store.read() as SmartRoutingPolicyStore.Read.Ready
        val next = prior.policy.copy(enabled = true, rules = listOf(rule, traced))
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(prior.revision, next))
        val read = SmartRoutingPolicyStore(app).read() as SmartRoutingPolicyStore.Read.Ready
        assertEquals(next, read.policy)
        assertEquals("a late copy never sees trackers", listOf(rule),
            io.github.gamesbyian.chunks.rpc.LateRoute.eligible(read, aliceId))
    }
}

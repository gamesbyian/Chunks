package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalCompletionTemplatesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = LocalCompletionTemplates
    private val file get() = File(context.noBackupFilesDir, "completion-templates.bin")
    private val rule = Rule("Secret file name", true, true, false, Rule.Match.NONE, 100, true)

    @Test fun portableImportAddsOnlyMissingUnrestrictedTemplatesInOneCommit() {
        val bound = rule.copy(name = Rule.SUGGESTED_NAME)
        val key = LocalCompletionWatches.Key("a".repeat(40), "session", null, "/private/example")
        val selection = LocalCompletionTemplates.Selection(key, 42, listOf(1))
        val saved = requireNotNull(store.saveSelection(context, emptyList(), bound, selection))
        val other = Rule.DEFAULT.copy(requireWifi = true)
        val revision = store.revision.value
        assertEquals(LocalCompletionTemplates.ImportResult(2, 2),
            store.addPortable(context, listOf(bound, other, bound)))
        assertEquals(revision + 1, store.revision.value)
        val after = requireNotNull(store.read(context))
        assertEquals(saved.single(), after.first())
        assertEquals(listOf(bound, other), after.drop(1).map { it.rule })
        assertTrue(after.drop(1).all { it.selection == null })
        assertEquals(LocalCompletionTemplates.ImportResult(0, 0), store.addPortable(context, listOf(bound, other)))
        assertEquals(revision + 1, store.revision.value)
    }

    @Test fun utcWindowSurvivesMixedTemplatesAndRejectsMalformedImport() {
        val before = requireNotNull(store.save(context, emptyList(), rule))
        val original = file.readBytes()
        val timed = Rule(Rule.SUGGESTED_NAME, onError = true, hours = requireNotNull(CompletionHours.parse("21:30-06:00")),
            minimumSelectedMiB = 1, maximumSelectedMiB = 2)
        val both = requireNotNull(store.save(context, before, timed))
        assertEquals(both, store.read(context))
        val json = PortableCompletionTemplate.encode(timed)
        assertEquals(timed, PortableCompletionTemplate.decode(json))
        assertNull(PortableCompletionTemplate.decode(json.replace("21:30", "06:00")))
        assertNull(PortableCompletionTemplate.decode(json.replace("21:30", "30:00")))
        assertEquals(before, store.remove(context, both, both.last()))
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun selectedSizePersistsWithoutExportingSelectionOrChangingOlderTemplates() {
        val first = requireNotNull(store.save(context, emptyList(), rule))
        val original = file.readBytes()
        val sized = Rule(Rule.SUGGESTED_NAME, minimumSelectedMiB = 2048, onError = true)
        val key = LocalCompletionWatches.Key("a".repeat(40), "session", null, "/private/example")
        val files = LocalCompletionTemplates.Selection(key, 2147483648L, listOf(1))
        val both = requireNotNull(store.saveSelection(context, first, sized, files))
        assertEquals(both, store.read(context))
        assertTrue(both.last().accepts(files))
        val json = PortableCompletionTemplate.encode(both.last().rule)
        assertEquals(sized, PortableCompletionTemplate.decode(json))
        assertFalse(json.contains(requireNotNull(both.last().selection)))
        for (invalid in listOf("0", "-1", "1.5", "2147483648", "null")) {
            assertNull(PortableCompletionTemplate.decode(json.replace("2048", invalid)))
        }
        val bounded = sized.copy(maximumSelectedMiB = 4096)
        val before = file.readBytes()
        val extended = requireNotNull(store.saveSelection(context, both, bounded, files))
        assertEquals(extended, store.read(context))
        val portable = PortableCompletionTemplate.encode(bounded)
        assertEquals(bounded, PortableCompletionTemplate.decode(portable))
        assertNull(PortableCompletionTemplate.decode(portable.replace("4096", "2047")))
        assertNull(PortableCompletionTemplate.decode(portable.replace("4096", "null")))
        val upperOnly = bounded.copy(minimumSelectedMiB = null)
        assertEquals(upperOnly, PortableCompletionTemplate.decode(PortableCompletionTemplate.encode(upperOnly)))
        assertEquals(both, store.remove(context, extended, extended.last()))
        assertArrayEquals(before, file.readBytes())
        assertEquals(first, store.remove(context, both, both.last()))
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun reconstructsOnlyConditionsAndActionAndRejectsStaleDeleteEvenAfterRecreation() {
        val first = store.save(context, emptyList(), rule)!!
        assertEquals(rule.copy(name = Rule.SUGGESTED_NAME), store.read(context)!!.single().rule)
        assertFalse(file.readText().contains(rule.name))
        assertNull(store.save(context, first, rule.copy(name = "Another name")))
        assertNull(store.save(context, emptyList(), Rule.DEFAULT))
        assertEquals(emptyList<Any>(), store.remove(context, first, first.single()))
        val next = store.save(context, emptyList(), rule)!!
        assertNotEquals(first, next)
        assertNull(store.remove(context, first, first.single()))
        assertEquals(next, store.read(context))
    }

    @Test fun rejectsTruncationUnknownFlagsGroupsInvalidBatteryDuplicateAndTrailingDataWithoutOverwrite() {
        store.save(context, emptyList(), rule)!!
        val data = file.readBytes()
        val bad = (0 until data.size).map { data.copyOf(it) } + listOf(
            data + 0.toByte(), data.clone().apply { this[0] = 0 },
            data.clone().apply { this[4] = 13 }, data.clone().apply { this[21] = 3 },
            data.clone().apply { this[22] = 2 }, data.clone().apply { this[25] = 101 },
            data.clone().apply { this[26] = -1 },
            (data + data.copyOfRange(5, data.size)).apply { this[4] = 2 }
        )
        for (wire in bad) {
            file.writeBytes(wire)
            assertNull(store.read(context))
            assertNull(store.save(context, emptyList(), rule))
            assertArrayEquals(wire, file.readBytes())
        }
    }

    @Test fun keepsOldCompletionTemplatesDistinctFromAnErrorWatchWithIdenticalConditions() {
        val completion = rule.copy(offerHandoff = false)
        val original = store.save(context, emptyList(), completion)!!
        val legacy = file.readBytes()
        val error = completion.copy(onError = true)
        val mixed = store.save(context, original, error)!!
        assertEquals(listOf(false, true), store.read(context)!!.map { it.rule.onError })
        assertNull(store.edit(context, mixed, mixed.last(), completion.copy(requireWifi = true)))
        val bytes = file.readBytes()
        file.writeBytes(bytes.clone().apply { this[lastIndex - 1] = 1 })
        assertNull(store.read(context))
        file.writeBytes(bytes)
        assertEquals(original, store.remove(context, mixed, mixed.last()))
        assertArrayEquals(legacy, file.readBytes())
    }

    @Test fun editPreservesIdentityAndRejectsDuplicatesAndStaleVersions() {
        val first = store.save(context, emptyList(), rule)!!
        val saved = store.save(context, first, Rule.DEFAULT)!!
        assertNull(store.edit(context, saved, saved.first(), Rule.DEFAULT))
        val changed = store.edit(context, saved, saved.first(), rule.copy(minimumBatteryPercent = 51))!!
        assertEquals(saved.map { it.id }, changed.map { it.id })
        assertEquals(51, changed.first().rule.minimumBatteryPercent)
        assertEquals(saved.last(), changed.last())
        assertNull(store.edit(context, saved, saved.first(), rule.copy(requireWifi = true)))
        assertNull(store.edit(context, changed, saved.first(), rule.copy(requireWifi = true)))
        assertEquals(changed, store.read(context))
        assertFalse(file.readText().contains(rule.name))
    }

    @Test fun restrictedPreviewSurvivesRestartButNotChangesInLocationTopicsOrSelection() {
        val original = store.save(context, emptyList(), rule)!!
        val legacy = file.readBytes()
        val hash = "a".repeat(40)
        val identity = io.github.gamesbyian.chunks.model.TorrentIdentity(hash, "b".repeat(64))
        val key = LocalCompletionWatches.Key(hash, "session", identity, "/private/example")
        val files = listOf(0, 3)
        fun selection(job: LocalCompletionWatches.Key = key, indices: List<Int> = files, bytes: Long = 42L) =
            LocalCompletionTemplates.Selection(job, bytes, indices)
        val restricted = store.restrict(context, original, original.single(), selection())!!
        val saved = requireNotNull(store.read(context)).single()
        assertEquals(restricted.single(), saved)
        assertFalse(saved.accepts(null))
        assertTrue(saved.accepts(selection(key.copy(generation = "restarted"))))
        assertFalse(saved.accepts(selection(key.copy(place = "/other"))))
        assertFalse(saved.accepts(selection(key.copy(topics = identity.copy(v2 = "c".repeat(64))))))
        assertFalse(saved.accepts(selection(indices = listOf(0, 4))))
        assertFalse(saved.accepts(selection(bytes = 43)))
        assertFalse(file.readText().contains(key.place))
        assertFalse(file.readText().contains(hash))
        assertNull(store.restrict(context, original, original.single(), selection()))
        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOf(bytes.size - 1))
        assertNull(store.read(context))
        assertNull(store.restrict(context, restricted, saved, null))
        file.writeBytes(bytes)
        assertEquals(original, store.restrict(context, restricted, saved, null))
        assertArrayEquals(legacy, file.readBytes())
    }

    @Test fun separateSelectionsKeepTheirOwnRestrictionsAndSurviveOldFormatRoundTrip() {
        val key = LocalCompletionWatches.Key("a".repeat(40), "session", null, "/private/example")
        fun selection(index: Int) = LocalCompletionTemplates.Selection(key, 42, listOf(index))
        val first = requireNotNull(store.saveSelection(context, emptyList(), rule, selection(1)))
        val old = file.readBytes()
        val both = requireNotNull(store.saveSelection(context, first, rule, selection(2)))
        val reopened = requireNotNull(store.read(context))
        assertEquals(both, reopened)
        assertEquals(first.single(), reopened.single { it.accepts(selection(1)) })
        assertEquals(both.last(), reopened.single { it.accepts(selection(2)) })
        assertFalse(reopened.any { it.accepts(selection(3)) || it.accepts(null) })
        assertNull(store.saveSelection(context, both, rule, selection(2)))
        assertNull(store.saveSelection(context, first, rule, selection(3)))
        val generic = requireNotNull(store.restrict(context, both, both.last(), null))
        assertNull(store.restrict(context, generic, generic.first(), null))
        assertNull(store.restrict(context, generic, generic.last(), selection(1)))
        assertEquals(first, store.remove(context, generic, generic.last()))
        assertArrayEquals(old, file.readBytes())
    }

    @Test fun separateGeneralAndRestrictedCopiesPreserveTheEventAndOriginalFingerprint() {
        val key = LocalCompletionWatches.Key("a".repeat(40), "session", null, "/private/example")
        val selected = LocalCompletionTemplates.Selection(key, 42, listOf(1))
        val other = LocalCompletionTemplates.Selection(key, 42, listOf(2))
        val error = Rule.DEFAULT.copy(onError = true, requireCharging = true, maximumSelectedMiB = 32)
        val original = requireNotNull(store.saveSelection(context, emptyList(), error, selected))
        val first = original.single()
        val both = requireNotNull(store.copyForAnySelection(context, original, first))
        assertEquals(first, both.first())
        assertFalse(first.accepts(other))
        val general = both.last()
        assertTrue(general.accepts(null))
        assertTrue(general.accepts(other))
        assertFalse(first.id == general.id)
        assertEquals(first.rule, general.rule)
        assertEquals(both, store.read(context))
        assertNull(store.copyForAnySelection(context, both, first))
        assertNull(store.copyForAnySelection(context, both, general))
        assertNull(store.copyForAnySelection(context, original, first))
        assertNull(store.saveSelection(context, both, general.rule, selected))
        val all = requireNotNull(store.saveSelection(context, both, general.rule, other))
        assertEquals(both, all.take(2))
        assertTrue(all.last().accepts(other))
        assertFalse(all.last().accepts(selected))
        assertEquals(all, store.read(context))
        assertEquals(listOf(first, all.last()), store.remove(context, all, general))
        assertFalse(file.readText().contains("/private/example"))
    }

    @Test fun privacyAndCapacityFenceEveryChange() {
        var saved = store.read(context)!!
        repeat(store.LIMIT) {
            saved = store.save(context, saved, rule.copy(minimumBatteryPercent = it + 1,
                match = Rule.Match.entries[it % 3]))!!
        }
        assertNull(store.save(context, saved, rule))
        val policy = TransferPrivacyPolicyStore(context)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        assertTrue(policy.setMode(scope, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
        try {
            assertNull(store.read(context))
            assertNull(store.remove(context, saved, saved.first()))
        } finally {
            assertTrue(policy.setMode(scope, TransferLockMode.NEVER, authenticatedForChange = true))
        }
        assertEquals(saved, store.read(context))
    }
}

package io.github.gamesbyian.chunks.l10n

import io.github.gamesbyian.chunks.l10n.LanguagePack.Parsed
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguagePackTest {
    private val catalog = LanguageCatalog.parse(File("src/main/assets/${LanguageCatalog.ASSET}").readText())
    private val byEnglish = catalog.entries.entries.groupBy({ it.value.english }, { it.key })
    private fun id(english: String) = byEnglish.getValue(english).first()
    private fun pack(messages: String, language: String = "{}", extra: String = "") =
        LanguagePack.parse("""{"format":"chunks-language-pack","schema":1,"catalog":"en-old","language":$language$extra,"messages":{$messages}}""", catalog)
    private fun refused(parsed: Parsed) = parsed as Parsed.Refused
    private val cancel = "\"common.cancel\":\"Abbrechen\""

    @Test fun everyEnglishMessageIsAValidTranslationOfItself() {
        val problems = catalog.entries.mapNotNull { (id, entry) -> LanguagePack.problem(entry.english, entry)?.let { "$id: $it" } }
        assertEquals(emptyList<String>(), problems)
    }

    @Test fun aFilledTemplateIsAPackAndSurvivesExportAndImport() {
        val template = LanguageTemplate.document(catalog, setOf(LanguageTemplate.Part.EVERYDAY))
        assertTrue((LanguagePack.parse(template, catalog) as Parsed.Refused).problems.isEmpty()) // Nothing is translated yet.
        val filled = template.replace("\"common.cancel\": \"\"", "\"common.cancel\": \"Abbrechen\"")
            .replace("\"tag\": \"\", \"direction\": \"\"}", "\"tag\": \"de\", \"direction\": \"\"}")
        val first = (LanguagePack.parse(filled, catalog) as Parsed.Ok).pack
        assertEquals(mapOf("common.cancel" to "Abbrechen"), first.messages)
        val confirmed = first.copy(identity = LanguagePack.Identity("Deutsch", "de", null, false))
        assertEquals(confirmed, (LanguagePack.parse(confirmed.document(), catalog) as Parsed.Ok).pack)
        val custom = first.copy(identity = LanguagePack.Identity("Grymmish", null, LanguagePack.customId("Grymmish"), true))
        assertEquals(custom, (LanguagePack.parse(custom.document(), catalog) as Parsed.Ok).pack)
        assertNotEquals(LanguagePack.customId("Grymmish"), LanguagePack.customId("Grymmisch"))
    }

    @Test fun allTemplatePartsTogetherHoldEveryMessageOnce() {
        val parts = LanguageTemplate.Part.entries.map { LanguageTemplate.document(catalog, setOf(it)) }
        assertTrue(parts.all { it.toByteArray().size < LanguagePack.MAX_BYTES / 4 })
        assertEquals(catalog.entries.size, LanguageTemplate.Part.entries.indices.sumOf { part -> catalog.entries.values.count { it.part == part } })
    }

    @Test fun olderPartialAndNewerPacksWorkButHostileOnesDoNot() {
        val newer = (pack("$cancel,\"future.message\":\"{n} neu\"") as Parsed.Ok).pack
        assertEquals(1, newer.unknown); assertEquals(1, newer.coverage(catalog))
        for (language in listOf("null", "{\"tag\":\"\"}", "{\"name\":\"Zzz\"}")) assertTrue(pack(cancel, language) is Parsed.Ok)
        for (language in listOf("[]", "{\"tag\":\"not a tag\"}", "{\"name\":\"a\\u202Eb\"}", "{\"id\":\"../x\"}", "{\"direction\":\"up\"}", "{\"url\":\"x\"}"))
            assertTrue(language, pack(cancel, language) is Parsed.Refused)
        assertTrue(pack("$cancel,$cancel") is Parsed.Refused)
        assertTrue(pack(cancel, extra = ",\"script\":\"x\"") is Parsed.Refused)
        assertTrue(LanguagePack.parse("""{"format":"chunks-language-pack","schema":2,"messages":{$cancel}}""", catalog) is Parsed.Refused)
        assertTrue(LanguagePack.parse("not json", catalog) is Parsed.Refused)
        assertTrue(pack("\"future.message\":\"neu\"") is Parsed.Refused)
        assertEquals(1, refused(pack("\"common.cancel\":\"a\\u0007b\"")).problems.size)
        assertEquals(1, refused(pack("\"common.cancel\":5")).problems.size)
        assertEquals(1, refused(pack("\"common.cancel\":\"\\uD800\"")).problems.size)
    }

    @Test fun parametersKeepTheirNamesAndKinds() {
        val source = LanguageCatalog.Entry("{count, plural, one {# file} other {# files}} in {folder}", "x").also { it.parameterized = true }
        fun problem(text: String) = LanguagePack.problem(text, source)
        assertNull(problem("{folder}: {count, plural, one {# plik} few {# pliki} many {# plików} other {# pliku}}"))
        assertNull(problem("{folder}: {count}"))
        for (bad in listOf("{count, plural, one {# plik}} {folder}", "{count, plural, other {# x}}", "{count} {folder} {extra}", "{count} {folder",
            "{count, select, yes {a} other {b}} {folder}", "{count, plural, other {x}} {folder")) assertTrue(bad, problem(bad) != null)
        val polish = MessagePattern.parse("{folder}: {count, plural, one {# plik} few {# pliki} many {# plików} other {# pliku}}")
        val rules = object : MessageNumbers { override fun category(value: Number) = if (value.toInt() == 3) "few" else "many"; override fun format(value: Number) = "$value" }
        assertEquals("a {x}: 3 pliki", polish.format(arrayOf(3, "a {x}"), listOf("count", "folder"), rules))
    }

    @Test fun aTranslationCannotRepeatAValueWithoutLimit() {
        val source = LanguageCatalog.Entry("{name} was added", "x").also { it.parameterized = true }
        assertNull(LanguagePack.problem("{name} ".repeat(16), source))
        assertTrue(LanguagePack.problem("{name} ".repeat(17), source) != null)
        // Only one branch of a choice is ever shown, so plural forms do not add up.
        val forms = listOf("zero", "one", "two", "few", "many", "other").joinToString(" ") { "$it {# ${"{name} ".repeat(8)}}" }
        val counted = LanguageCatalog.Entry("{count, plural, other {# for {name}}}", "x").also { it.parameterized = true }
        assertNull(LanguagePack.problem("{count, plural, $forms}", counted))
    }

    private val rows = javaClass.getResource("/language/recognition.txt")!!.readText().trim().lines().map { it.split('|') }
    private fun messages(row: List<String>) = rows[0].drop(1).map(::id).zip(row.drop(1)).toMap()
    private fun identify(messages: Map<String, String>) = LanguageRecognition.identify(messages, catalog)
    private fun tag(result: LanguageRecognition.Result) = (result as? LanguageRecognition.Result.Likely)?.language?.tag

    @Test fun recognizesLanguagesFromTheirMessages() {
        assertTrue(rows.all { it.size == rows[0].size })
        val wrong = rows.drop(1).mapNotNull { row ->
            val expected = when (row[0]) { "pt-BR" -> "pt"; "eo-x" -> "eo"; else -> row[0] }
            val found = identify(messages(row)); if (tag(found) == expected) null else "${row[0]}: $found"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test fun recognizesPigLatinFromItsConstruction() {
        val english = rows[0].drop(1)
        val pig = english.map { text -> Regex("[A-Za-z']+").replace(text) { LanguageRecognition.pigForms(it.value.lowercase(Locale.ROOT).replace("'", "")).first() } }
        assertEquals("en-x-piglatin", tag(identify(english.map(::id).zip(pig).toMap())))
    }

    @Test fun abstainsFromShortMixedInventedAndUntranslatedPacks() {
        fun row(name: String) = messages(rows.single { it[0] == name })
        assertNull(tag(identify(row("de").entries.take(2).associate { it.key to it.value })))
        assertNull(tag(identify(row("en"))))
        assertNull(tag(identify(row("en").mapValues { (_, text) -> text.split(' ').joinToString(" ") { "grym${it.hashCode().toString(26).trim('-')}" } })))
        val mixed = row("ru").entries.zip(row("ja").entries).mapIndexed { i, (a, b) -> if (i % 2 == 0) a else b }.associate { it.key to it.value }
        assertNull(tag(identify(mixed)))
        // One borrowed word is not a language.
        assertNull(tag(identify(row("en").keys.associateWith { "Download" })))
    }

    @Test fun rightToLeftIsReadFromTheTagOrTheLetters() {
        assertTrue(LanguagePack.Identity(null, "ar", null, null).runsRightToLeft(emptyMap()))
        assertTrue(LanguagePack.Identity(null, "az-Arab", null, null).runsRightToLeft(emptyMap()))
        assertFalse(LanguagePack.Identity(null, "de", null, null).runsRightToLeft(emptyMap()))
        assertTrue(LanguagePack.Identity(null, null, "x-a", null).runsRightToLeft(messages(rows.single { it[0] == "he" })))
        assertFalse(LanguagePack.Identity(null, null, "x-a", null).runsRightToLeft(messages(rows.single { it[0] == "tlh" })))
    }
}

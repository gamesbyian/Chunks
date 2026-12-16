package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PortableCompletionTemplateTest {
    private val codec = PortableCompletionTemplate
    private val rule = Rule("Private name", true, false, true, Rule.Match.NONE, 85, true)

    @Test fun onlyInertChoicesSurviveTransfer() {
        for (variant in Rule.Match.entries.map { rule.copy(match = it) } + Rule.DEFAULT) {
            val text = codec.encode(variant)
            assertFalse(text.contains(variant.name))
            assertEquals(variant.copy(name = Rule.SUGGESTED_NAME), codec.decode(text))
        }
    }

    @Test fun errorEventSurvivesExportAndCannotRequestDelivery() {
        val error = rule.copy(onError = true, offerHandoff = false)
        val text = codec.encode(error)
        assertFalse(text.contains(error.name))
        assertEquals(error.copy(name = Rule.SUGGESTED_NAME), codec.decode(text))
        assertNull(codec.decode(JSONObject(text).put("offerDeliveryReview", true).toString()))
    }

    @Test fun rejectsUnexpectedAuthorityAmbiguousFieldsAndUnsupportedValues() {
        val valid = codec.encode(rule)
        for ((key, value) in listOf("enabled" to true, "url" to "https://example.org",
            "minimumBattery" to 101, "minimumBattery" to -1, "charging" to "true",
            "match" to "SOME", "format" to "v2")) {
            assertNull(codec.decode(JSONObject(valid).put(key, value).toString()))
        }
        assertNull(codec.decode(valid.replaceFirst("{", "{\"wifi\":false,")))
        assertNull(codec.decode(codec.encode(Rule.DEFAULT).replace("ALL", "NONE")))
        assertNull(codec.decode(valid + " ".repeat(codec.LIMIT)))
    }
}

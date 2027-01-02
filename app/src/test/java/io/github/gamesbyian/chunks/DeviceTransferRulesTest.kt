package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeviceTransferRulesTest {
    /** Android copies any place that a section does not exclude. */
    @Test fun nothingLeavesTheDeviceByBackupOrTransfer() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rules = context.resources.getXml(R.xml.data_extraction_rules)
        val excluded = mutableMapOf<String, MutableSet<String>>()
        var section = ""
        while (rules.next() != XmlPullParser.END_DOCUMENT) {
            if (rules.eventType != XmlPullParser.START_TAG) continue
            when (rules.name) {
                "data-extraction-rules" -> Unit
                "exclude" -> {
                    assertEquals(".", rules.getAttributeValue(null, "path"))
                    excluded.getValue(section) += rules.getAttributeValue(null, "domain")
                }
                else -> { section = rules.name; excluded[section] = mutableSetOf() }
            }
        }
        val everyPlace = setOf("root", "file", "database", "sharedpref", "external",
            "device_root", "device_file", "device_database", "device_sharedpref")
        assertEquals(mapOf("cloud-backup" to everyPlace, "device-transfer" to everyPlace), excluded)
    }
}

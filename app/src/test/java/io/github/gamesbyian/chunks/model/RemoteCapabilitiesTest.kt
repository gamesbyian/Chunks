package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteProbe
import org.junit.Assert.*
import org.junit.Test

class RemoteCapabilitiesTest {
    private val all = RemoteCapabilities.features.flatMap { it.methods }.toSet()

    @Test fun nativeSettingsRequireFamilyReadbackAndNeverGrantOperations() {
        val setters = setOf("protocol.pex.set", "network.max_open_files.set", "throttle.global_down.max_rate.set_kb")
        val methods = all + RemoteCapabilities.settingKeys + setters + "system.multicall"
        fun settings(version: String, listed: Set<String>?) = RemoteCapabilities.panel(RemoteProbe(version, listed))
            .filter { it.feature.operation == null }
        val checks = settings("0.9.8", methods)
        assertEquals(18, checks.size)
        for (direction in listOf("uploads", "downloads")) {
            val global = "throttle.max_$direction.global.set"
            assertEquals(listOf(global), checks.single { global in it.feature.methods }.missing)
            assertEquals(listOf("throttle.global_up.max_rate"), settings("0.16.17", methods + global - "throttle.global_up.max_rate")
                .single { global in it.feature.methods }.missing)
            val setter = "throttle.min_$direction.set"
            val maximum = "throttle.max_$direction"
            assertEquals(listOf(setter), checks.single { setter in it.feature.methods }.missing)
            assertEquals(listOf(maximum), settings("0.16.17", methods + setter - maximum)
                .single { setter in it.feature.methods }.missing)
        }
        for (setter in listOf("throttle.min_peers.normal.set", "throttle.min_peers.seed.set")) {
            assertEquals(listOf(setter), checks.single { setter in it.feature.methods }.missing)
            val withSetter = settings("0.9.8", methods + setter)
            assertEquals(RemoteCapabilities.Status.ADVERTISED, withSetter.single { setter in it.feature.methods }.status)
            val missing = settings("0.9.8", methods + setter - "throttle.max_peers.seed")
            assertEquals(listOf("throttle.max_peers.seed"), missing.single { setter in it.feature.methods }.missing)
        }
        assertEquals(listOf("throttle.max_peers.seed.set"),
            checks.single { "throttle.max_peers.seed.set" in it.feature.methods }.missing)
        assertEquals(listOf("throttle.max_downloads.set"),
            checks.single { "throttle.max_downloads.set" in it.feature.methods }.missing)
        assertTrue(checks.single { "throttle.max_uploads.set" in it.feature.methods }.missing == listOf("throttle.max_uploads.set"))
        assertEquals(6, checks.count { it.status == RemoteCapabilities.Status.ADVERTISED })
        assertTrue(checks.any { it.missing == listOf("throttle.global_up.max_rate.set_kb") })
        assertTrue(settings("0.9.8", null).all { it.status == RemoteCapabilities.Status.UNKNOWN })
        assertTrue(settings("0.9.8", methods - "system.multicall").all { "system.multicall" in it.missing })
        val partial = settings("0.9.8", methods - "network.port_range")
        assertTrue(partial.single { "protocol.pex.set" in it.feature.methods }.missing == listOf("network.port_range"))
        assertFalse(settings("0.16.0", methods).any { "network.max_open_files.set" in it.feature.methods })
        assertEquals(RemoteCapabilities.grade(RemoteProbe("0.9.8", all)),
            RemoteCapabilities.grade(RemoteProbe("0.9.8", methods)))
    }

    @Test fun everyFeatureAdvertisedWhenAllMethodsListed() {
        val graded = RemoteCapabilities.grade(RemoteProbe("0.9.8", all + "extra.method"))
        assertTrue(graded.all { it.status == RemoteCapabilities.Status.ADVERTISED })
        assertTrue(RemoteCapabilities.summary(RemoteProbe("0.9.8", all), graded).contains("advertises every method"))
    }

    @Test fun missingMethodsAreNamedPerFeature() {
        val graded = RemoteCapabilities.grade(RemoteProbe("0.9.8", all - "d.erase" - "d.bitfield"))
        val byLabel = graded.associateBy { it.feature.label }
        assertEquals(listOf("d.erase"), byLabel.getValue("Remove from remote session").missing)
        assertEquals(RemoteCapabilities.Status.MISSING, byLabel.getValue("Finish in Order").status)
        assertEquals(RemoteCapabilities.Status.ADVERTISED, byLabel.getValue("Transfer list").status)
    }


    @Test fun optionalDefaultDirectoryDoesNotDisqualifyExplicitDestinationAdd() {
        val graded = RemoteCapabilities.grade(RemoteProbe("0.16", all - "directory.default"))
            .associateBy { it.feature.label }
        assertEquals(RemoteCapabilities.Status.ADVERTISED,
            graded.getValue("Add magnet via XML-RPC").status)
        assertEquals(RemoteCapabilities.Status.ADVERTISED,
            graded.getValue("Add .torrent via XML-RPC").status)
        assertEquals(RemoteCapabilities.Status.MISSING,
            graded.getValue("Use remote default Add folder").status)
    }

    @Test fun addRoutesAreIndependentAndRequireExactSessionLookup() {
        val missingMagnet = RemoteCapabilities.grade(RemoteProbe("0.16", all - "load.verbose"))
            .associateBy { it.feature.label }
        assertEquals(RemoteCapabilities.Status.MISSING,
            missingMagnet.getValue("Add magnet via XML-RPC").status)
        assertEquals(RemoteCapabilities.Status.ADVERTISED,
            missingMagnet.getValue("Add .torrent via XML-RPC").status)
        val noExactLookup = RemoteCapabilities.grade(RemoteProbe("0.16", all - "d.name"))
            .associateBy { it.feature.label }
        assertEquals(RemoteCapabilities.Status.MISSING,
            noExactLookup.getValue("Add magnet via XML-RPC").status)
        assertEquals(RemoteCapabilities.Status.MISSING,
            noExactLookup.getValue("Add .torrent via XML-RPC").status)
    }

    @Test fun removeRequiresExactHashReadbackInAdditionToEraseMethod() {
        val graded = RemoteCapabilities.grade(RemoteProbe("0.16", all - "d.hash"))
            .associateBy { it.feature.label }
        assertEquals(RemoteCapabilities.Status.MISSING,
            graded.getValue("Remove from remote session").status)
        assertEquals(listOf("d.hash"), graded.getValue("Remove from remote session").missing)
    }

    @Test fun missingActivityGetterCannotAdvertiseVerifiableLifecycle() {
        val graded = RemoteCapabilities.grade(RemoteProbe("0.16", all - "d.is_active"))
            .associateBy { it.feature.label }
        assertEquals(RemoteCapabilities.Status.MISSING,
            graded.getValue("Start and stop").status)
        assertEquals(listOf("d.is_active"), graded.getValue("Start and stop").missing)
    }

    @Test fun trackerHealthAndFinishInOrderRequireExactIdentityMethod() {
        val missingHash = RemoteCapabilities.grade(RemoteProbe("0.16", all - "d.hash"))
            .associateBy { it.feature.label }
        assertEquals(listOf("d.hash"), missingHash.getValue("Tracker health").missing)
        assertEquals(listOf("d.hash"), missingHash.getValue("Finish in Order").missing)
    }

    @Test fun optionalBoundAddressDoesNotBlockLocalCopy() {
        val graded = RemoteCapabilities.grade(RemoteProbe("0.16",
            all - "network.bind_address")).associateBy { it.feature.label }
        assertEquals(RemoteCapabilities.Status.ADVERTISED,
            graded.getValue("Copy files to this device").status)
        val missingListener = RemoteCapabilities.grade(RemoteProbe("0.16",
            all - "network.listen.port")).associateBy { it.feature.label }
        assertEquals(RemoteCapabilities.Status.MISSING,
            missingListener.getValue("Copy files to this device").status)
    }

    @Test fun noIntrospectionMeansUnknownNotMissing() {
        val probe = RemoteProbe("0.9.6", null)
        val graded = RemoteCapabilities.grade(probe)
        assertTrue(graded.all { it.status == RemoteCapabilities.Status.UNKNOWN })
        assertTrue(RemoteCapabilities.summary(probe, graded).contains("cannot pre-check"))
    }
}

package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Authorization is bound to one actual authenticated route + principal, not a saved label. */
class UniversalAddDestinationPickerTest {
    @Test fun localAndGeneratedNamesCannotHideAnotherAccountAcrossClientKinds() {
        val accounts = listOf(
            UniversalAddSavedDestination("a".repeat(64), "Local"),
            UniversalAddSavedDestination("b".repeat(64), "LOCAL (1)"),
            UniversalAddSavedDestination("c".repeat(64), "aaaaa aaaaa · Local"))
        val (active, saved) = compactUniversalAddTargetLabels("Local", accounts)
        assertEquals("Local (2)", active)
        assertEquals("aaaaa aaaaa · Local (1)", saved.first().label)
        assertEquals(accounts.map { it.id }, saved.map { it.id })
        val other = listOfNotNull("Local", active) + saved.map { it.label }
        val clients = listOf(UniversalAddSavedDestination("d".repeat(64), "Local (2)"),
            UniversalAddSavedDestination("e".repeat(64), "ddddd ddddd · Local (2)"))
        val choices = protocolChoiceLabels(clients, other)
        val all = other + choices.map { it.label }
        assertEquals(all.size, all.map { it.lowercase() }.distinct().size)
        assertEquals(clients.map { it.id }, choices.map { it.id })
    }

    @Test fun protocolAliasesUseTheSameShortReferenceAsConnectionsWithoutChangingTargets() {
        val clients = listOf(UniversalAddSavedDestination("a".repeat(64), "Work"),
            UniversalAddSavedDestination("b".repeat(64), "work"),
            UniversalAddSavedDestination("c".repeat(64), "Local"),
            UniversalAddSavedDestination("d".repeat(64), "Home"))
        val choices = protocolChoiceLabels(clients, listOf("Local"))
        assertEquals(clients.map { it.id }, choices.map { it.id })
        assertEquals(listOf("aaaaa aaaaa · Work", "bbbbb bbbbb · work", "ccccc ccccc · Local", "Home"),
            choices.map { it.label })
        assertEquals(choices.reversed(), protocolChoiceLabels(clients.reversed(), listOf("Local")))
        val collision = clients.first().copy(id = "a".repeat(63) + "b")
        val aliases = protocolChoiceLabels(listOf(clients.first(), collision), emptyList())
        assertEquals(2, aliases.map { it.label }.distinct().size)
        assertEquals(null, protocolAccountReference("https://private.example/token"))
    }

    @Test fun onlyExactAuthenticatedAccountCanBeOfferedForRemoteAdd() {
        val authenticated = "https://seed.example/instances/2/RPC2\u0000alice"
        assertTrue(eligibleUniversalAddRemote(authenticated, authenticated))
        assertFalse(eligibleUniversalAddRemote(null, authenticated))
        assertFalse(eligibleUniversalAddRemote("", authenticated))
        assertFalse(eligibleUniversalAddRemote(authenticated, null))
        assertFalse(eligibleUniversalAddRemote(authenticated, ""))
        assertFalse(eligibleUniversalAddRemote(authenticated,
            "https://seed.example/instances/3/RPC2\u0000alice"))
        assertFalse(eligibleUniversalAddRemote(authenticated,
            "https://seed.example/instances/2/RPC2\u0000bob"))
    }
    @Test fun duplicateSavedNamesAreDisambiguatedWithoutChangingTheirIdentity() {
        val (active, saved) = compactUniversalAddTargetLabels("Wood", listOf(
            UniversalAddSavedDestination("server-2", "wood"),
            UniversalAddSavedDestination("server-3", "Other"),
            UniversalAddSavedDestination("server-4", "Wood")
        ))
        assertEquals("Wood (1)", active)
        assertEquals(listOf("wood (2)", "Other", "Wood (3)"), saved.map { it.label })
        assertEquals(listOf("server-2", "server-3", "server-4"), saved.map { it.id })
    }

    @Test fun missingCustomNameUsesShortGenericLabelWithoutExposingEndpoint() {
        val (active, saved) = compactUniversalAddTargetLabels("   ", listOf(
            UniversalAddSavedDestination("server-2", " "),
            UniversalAddSavedDestination("server-3", "Seedbox")
        ))
        assertEquals("rTorrent (1)", active)
        assertEquals(listOf("rTorrent (2)", "Seedbox"), saved.map { it.label })
        assertFalse(saved.any { it.label.contains("https:") })
        val (none, onlySaved) = compactUniversalAddTargetLabels(null,
            listOf(UniversalAddSavedDestination("remote-a", "Wood")))
        assertEquals(null, none)
        assertEquals("Wood", onlySaved.single().label)
    }

}

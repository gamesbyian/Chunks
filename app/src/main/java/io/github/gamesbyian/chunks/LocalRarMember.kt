package io.github.gamesbyian.chunks

import java.io.InputStream
import java.security.MessageDigest

/** Names and hashes are sensitive and live only for this review. No output path comes from a directory. */
internal class LocalRarMember(
    private val token: String,
    private val groupId: String,
    private val manifest: LocalArchiveOutputManifest.Manifest,
    private val index: Int
) {
    val member = manifest.members[index]
    val name = member.path.substringAfterLast('/')

    // The owned Downloads publisher disallows commas. Show this exact proposal before Save.
    val requestedName = name.replace(',', '_')

    // Only a whole, flat, one-file extraction can back an existing group cleanup receipt.
    val operationId = if (manifest.members.size == 1 && requestedName == member.path) groupId else
        MessageDigest.getInstance("SHA-256").digest(
            "rar-member-v1:$groupId:${member.path}:${member.size}:${member.sha256}".toByteArray()
        ).take(16).joinToString("") { "%02x".format(it.toInt() and 255) }

    fun sameSource(nativeToken: String, group: String) = nativeToken == token && group == groupId

    fun matches(nativeToken: String, group: String, current: LocalArchiveOutputManifest.Manifest) =
        sameSource(nativeToken, group) && current == manifest

    /** Called only on the independently verified, rewound stage. Hide all sibling bytes from the publisher. */
    fun open(bytes: InputStream, stopped: () -> Boolean): InputStream? {
        val stream = LocalArchiveMemberStream(bytes)
        val precedingBytes = manifest.members.subList(0, index).sumOf { it.size }
        if (!stream.discard(precedingBytes, stopped) || stopped()) return null
        return stream.member(member.size)
    }
}

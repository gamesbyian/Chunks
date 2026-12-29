package io.github.gamesbyian.chunks

import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class RecoveryMember(val relative: List<String>, val source: MappedTree.Node)

/** Give the existing piece verifier the torrent's names without changing any paths on the server. */
internal class RecoveryMemberTree(
    private val root: String,
    private val source: MappedTree,
    members: List<RecoveryMember>,
    name: String?
) : MappedTree {
    private val files = members.associate { member ->
        (listOfNotNull(name) + member.relative).joinToString("/") to member.source
    }
    private val directories = files.keys.flatMap { path ->
        val parts = path.split('/')
        (1 until parts.size).map { parts.take(it).joinToString("/") }
    }.toSet()

    override val listed get() = false
    override fun root() = MappedTree.Node("", root.substringAfterLast('/'), true, null, root, null)

    override fun exact(folder: MappedTree.Node, name: String, leaf: Boolean): MappedTree.Node? {
        val path = listOf(folder.id, name).filter(String::isNotEmpty).joinToString("/")
        if (leaf) return files[path]?.copy(id = path, name = name)
        return if (path in directories) MappedTree.Node(path, name, true, null, root, null) else null
    }

    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing =
        throw IOException("Recovery proof uses exact filenames")

    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream =
        source.open(files[file.id] ?: throw IOException("Unreviewed recovery member"), offset, length)
}

/** Only full assemblies can be certified for v1, which may share pieces across adjacent files. */
internal class RecoveryMemberChoices(layout: List<Pair<List<String>, Long>>, nodes: List<MappedTree.Node>) {
    private val bySize = nodes.groupBy { it.size }
    private val choices = layout.map { (path, size) -> path to bySize[size].orEmpty().sortedBy { it.id } }
    val missing = choices.filter { it.second.isEmpty() }.map { it.first.joinToString("/") }

    fun unambiguousMembers(): List<RecoveryMember> {
        val single = choices.mapNotNull { (path, candidates) -> candidates.singleOrNull()?.let { RecoveryMember(path, it) } }
        val counts = single.groupingBy { it.source.id }.eachCount()
        return single.filter { counts[it.source.id] == 1 }
    }

    fun within(limit: Int): Boolean {
        var count = 1
        for ((_, options) in choices) {
            if (options.isEmpty() || options.size > limit / count) return false
            count *= options.size
        }
        return true
    }

    suspend fun verified(verify: suspend (List<RecoveryMember>) -> Boolean): List<List<RecoveryMember>> {
        val matches = mutableListOf<List<RecoveryMember>>()
        val picked = mutableListOf<RecoveryMember>()
        val used = hashSetOf<String>()
        suspend fun visit(index: Int) {
            currentCoroutineContext().ensureActive()
            if (index == choices.size) {
                if (verify(picked)) matches += picked.toList()
                return
            }
            val (path, candidates) = choices[index]
            for (candidate in candidates) {
                if (!used.add(candidate.id)) continue
                picked += RecoveryMember(path, candidate)
                visit(index + 1)
                picked.removeAt(picked.lastIndex)
                used.remove(candidate.id)
            }
        }
        visit(0)
        return matches
    }
}

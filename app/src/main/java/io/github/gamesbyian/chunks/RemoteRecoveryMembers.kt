package io.github.gamesbyian.chunks

import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.RecoveryHints
import io.github.gamesbyian.chunks.model.RecoveryRanking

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
    private val directories = buildSet {
        for (file in files.keys) {
            var end = file.lastIndexOf('/')
            while (end >= 0) {
                add(file.substring(0, end))
                end = file.lastIndexOf('/', end - 1)
            }
        }
    }

    override val listed get() = false
    override fun root() = MappedTree.Node("", root.substringAfterLast('/'), true, null, root, null)

    override fun exact(folder: MappedTree.Node, name: String, leaf: Boolean): MappedTree.Node? {
        val path = if (folder.id.isEmpty()) name else if (name.isEmpty()) folder.id else "${folder.id}/$name"
        if (leaf) return files[path]?.copy(id = path, name = name)
        return if (path in directories) MappedTree.Node(path, name, true, null, root, null) else null
    }

    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing =
        throw IOException(tr("remote_recovery_members.recovery_proof_uses_exact_filenames", "Recovery proof uses exact filenames"))

    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream =
        source.open(files[file.id] ?: throw IOException(tr("remote_recovery_members.unreviewed_recovery_member",
            "Unreviewed recovery member")), offset, length)
}

/** Only full assemblies can be certified for v1, which may share pieces across adjacent files. */
internal class RecoveryMemberChoices(layout: List<Pair<List<String>, Long>>, nodes: List<MappedTree.Node>,
                                     ranking: RecoveryRanking = RecoveryRanking(RecoveryHints())) {
    /** Files of one expected length. An exact path or name still comes first; [score] orders the rest, then the path. */
    private class Candidates(val nodes: List<MappedTree.Node>, private val score: (String, MappedTree.Node) -> Int) {
        val rest = HashMap<String, List<MappedTree.Node>>()

        private val ordered by lazy(LazyThreadSafetyMode.NONE) { nodes.sortedBy { it.id } }
        private val byPathName by lazy(LazyThreadSafetyMode.NONE) { ordered.groupBy { it.id.substringAfterLast('/') } }
        private val byReportedName by lazy(LazyThreadSafetyMode.NONE) { ordered.groupBy { it.name } }

        fun ranked(path: List<String>): Sequence<MappedTree.Node> {
            if (nodes.size < 2) return nodes.asSequence()
            val name = path.last()
            val suffix = "/" + path.joinToString("/")
            return sequence {
                val wanted = path.joinToString("/")
                fun List<MappedTree.Node>.best() = if (size < 2) this else map { it to score(wanted, it) }.sortedByDescending { it.second }.map { it.first }
                val exactPaths = byPathName[name].orEmpty().filter { it.id.endsWith(suffix) }.best().asSequence()
                yieldAll(exactPaths.filter { it.name == name })
                yieldAll(exactPaths.filterNot { it.name == name })
                yieldAll(byReportedName[name].orEmpty().filterNot { it.id.endsWith(suffix) }.best())
                yieldAll(rest.getOrPut(wanted) { ordered.filterNot { it.name == name || it.id.endsWith(suffix) }.best() })
            }
        }
    }

    private data class Choice(val path: List<String>, val candidates: Candidates)

    private val fitting = layout.mapTo(HashSet()) { it.second }.let { lengths -> nodes.distinctBy { it.id }.filter { it.size in lengths } }
    private val files = ranking.Files(fitting.map(::file))
    /** Expected path and found file whose own bytes contradict each other. */
    private val disproved = HashSet<Pair<List<String>, String>>()

    private val choices: List<Choice> = run {
        val score = { wanted: String, node: MappedTree.Node -> files.score(wanted, file(node)) }
        val bySize = fitting.groupBy { it.size }.mapValues { Candidates(it.value, score) }
        val empty = Candidates(emptyList(), score)
        layout.map { (path, size) -> Choice(path, bySize[size] ?: empty) }
    }
    private fun file(node: MappedTree.Node) = RecoveryRanking.File(node.id, node.name, node.size ?: 0, node.modified)

    val missing = choices.mapNotNull { if (it.candidates.nodes.isEmpty()) it.path.joinToString("/") else null }

    fun unambiguousMembers(): List<RecoveryMember> {
        val single = choices.mapNotNull { choice ->
            choice.candidates.nodes.singleOrNull()?.let { RecoveryMember(choice.path, it) }
        }
        val counts = single.groupingBy { it.source.id }.eachCount()
        return single.filter { counts[it.source.id] == 1 }
    }

    private fun left(choice: Choice) = choice.candidates.nodes.count { (choice.path to it.id) !in disproved }

    /**
     * Before whole combinations: ask of single files whether their own bytes belong, so that one wrong file is not read
     * again inside every combination that has it. Files that could be few things come first, then the longest of them.
     * [check] is null when a file cannot be told apart by itself; it then waits for the combinations, as all did before.
     * A match only moves its neighbours forward. Two copies that both match both stay, and the result stays ambiguous.
     */
    suspend fun screen(check: suspend (RecoveryMember) -> Boolean?) {
        if (choices.all { it.candidates.nodes.size < 2 }) return
        var reads = 0
        for (choice in choices.sortedWith(compareBy<Choice> { it.candidates.nodes.size }.thenByDescending { it.candidates.nodes.firstOrNull()?.size ?: 0 })) {
            for (candidate in choice.candidates.ranked(choice.path)) {
                currentCoroutineContext().ensureActive()
                if (++reads > MAX_SCREENED) return
                when (check(RecoveryMember(choice.path, candidate))) {
                    null -> break
                    false -> disproved += choice.path to candidate.id
                    true -> { files.prove(candidate.id); choices.forEach { it.candidates.rest.clear() } }
                }
            }
            // No combination can be complete without it.
            if (left(choice) == 0) return
        }
    }

    private companion object { const val MAX_SCREENED = 512 }

    data class Search(val matches: List<List<RecoveryMember>>, val exhausted: Boolean)

    /** Search distinct assignments in the most constrained order while bounding work even if none exist. */
    suspend fun search(verify: suspend (List<RecoveryMember>) -> Boolean?): Search {
        val ordered = choices.sortedBy(::left)
        val matches = mutableListOf<List<RecoveryMember>>()
        val picked = mutableListOf<RecoveryMember>()
        val used = hashSetOf<String>()
        var completed = 0
        var steps = 0
        var exhausted = false
        suspend fun visit(index: Int) {
            currentCoroutineContext().ensureActive()
            if (matches.size >= 2 || exhausted) return
            if (index == ordered.size) {
                val result = if (++completed <= 64) verify(picked) else null
                if (result == null) exhausted = true
                if (result == true) matches += picked.toList()
                return
            }
            val choice = ordered[index]
            for (candidate in choice.candidates.ranked(choice.path)) {
                if (++steps > 20_000) {
                    exhausted = true
                    break
                }
                if ((choice.path to candidate.id) in disproved || !used.add(candidate.id)) continue
                picked += RecoveryMember(choice.path, candidate)
                visit(index + 1)
                picked.removeAt(picked.lastIndex)
                used.remove(candidate.id)
                if (matches.size >= 2 || exhausted) break
            }
        }
        visit(0)
        return Search(matches, exhausted)
    }
}

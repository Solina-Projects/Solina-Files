package ir.solina.files.core.archive

import ir.solina.files.R
import ir.solina.files.core.nativebridge.NativeGroups
import ir.solina.files.core.i18n.tr
import java.io.IOException

data class ArchiveEntry(
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val compressedSize: Long = -1,
    val time: Long = 0,
    val encrypted: Boolean = false,
    val stored: Boolean = false,
) {
    val name: String get() = path.substringAfterLast('/')
    val parent: String get() = path.substringBeforeLast('/', "")
}

class ArchiveTree(entries: List<ArchiveEntry>) {

    private val byPath: Map<String, ArchiveEntry>
    private val children: Map<String, List<ArchiveEntry>>

    init {
        val all = NativeArchiveTree.build(entries) ?: buildJvm(entries)
        byPath = all
        children = NativeGroups.group(all.values, { it.parent }, { it })
    }

    val size: Int get() = byPath.size

    fun list(dir: String): List<ArchiveEntry> = children[normalize(dir)].orEmpty()

    operator fun get(path: String): ArchiveEntry? = byPath[normalize(path)]

    fun isDirectory(path: String): Boolean = normalize(path).isEmpty() || byPath[normalize(path)]?.isDirectory == true

    fun files(path: String): List<ArchiveEntry> {
        val p = normalize(path)
        val prefix = "$p/"
        return byPath.values.filter { !it.isDirectory && (p.isEmpty() || it.path == p || it.path.startsWith(prefix)) }
    }

    fun sizeOf(path: String): Long = files(path).sumOf { it.size.coerceAtLeast(0) }

    internal fun buildJvm(entries: List<ArchiveEntry>): LinkedHashMap<String, ArchiveEntry> {
        val all = LinkedHashMap<String, ArchiveEntry>()
        val synthesized = HashSet<String>()
        for (e in entries) {
            val clean = normalize(e.path)
            if (clean.isEmpty()) continue
            val existing = all[clean]
            if (existing == null || clean in synthesized || (existing.isDirectory && !e.isDirectory)) {
                all[clean] = e.copy(path = clean)
                synthesized -= clean
            }
            var parent = clean.substringBeforeLast('/', "")
            while (parent.isNotEmpty() && parent !in all) {
                all[parent] = ArchiveEntry(parent, isDirectory = true, size = 0)
                synthesized += parent
                parent = parent.substringBeforeLast('/', "")
            }
        }
        return all
    }

    companion object {
        fun normalize(path: String): String =
            path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
    }
}

data class ArchiveSelection(val paths: Set<String>, val base: String = "") {
    private val clean = paths.map(ArchiveTree::normalize).filter { it.isNotEmpty() }.toHashSet()
    private val cleanBase = ArchiveTree.normalize(base)

    fun target(entryName: String): String? {
        val name = ArchiveTree.normalize(entryName)
        if (name.isEmpty()) return null
        // Walk only the entry's parents, even for thousands of selected items.
        var candidate = name
        while (candidate !in clean) {
            candidate = candidate.substringBeforeLast('/', "")
            if (candidate.isEmpty()) return null
        }
        if (cleanBase.isEmpty()) return name
        return if (name.startsWith("$cleanBase/")) name.removePrefix("$cleanBase/") else null
    }
}

class PasswordRequiredException(val archiveName: String) : IOException(tr(R.string.archive_password_required, archiveName))

class WrongPasswordException(val archiveName: String) : IOException(tr(R.string.archive_wrong_password))

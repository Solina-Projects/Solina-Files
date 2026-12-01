package ir.solina.files.core.compare

import java.io.File

/**
 * Batch B1: compare two folders recursively.
 *
 * Entries are compared by relative path. A file present on one side only is
 * ADDED/REMOVED; when both sides have it, different sizes mean CHANGED and
 * equal sizes are settled by SHA-256, so identical content is never reported
 * as changed. Directories themselves produce no rows — only files do.
 * Symlinked directories are visited once (by canonical path) so a symlink
 * loop cannot recurse forever.
 */
object FolderCompare {

    fun compare(left: File, right: File): List<ArchiveEntryDiff> {
        val a = filesByRelativePath(left)
        val b = filesByRelativePath(right)
        val names = (a.keys + b.keys).toSortedSet()
        return names.map { rel ->
            val l = a[rel]
            val r = b[rel]
            val diff = when {
                l == null -> EntryDiff.ADDED
                r == null -> EntryDiff.REMOVED
                l.length() != r.length() -> EntryDiff.CHANGED
                FileCompare.sha256(l) != FileCompare.sha256(r) -> EntryDiff.CHANGED
                else -> EntryDiff.SAME
            }
            ArchiveEntryDiff(rel, diff, l?.length() ?: -1, r?.length() ?: -1)
        }
    }

    private fun filesByRelativePath(root: File): Map<String, File> {
        val out = LinkedHashMap<String, File>()
        val seenDirs = HashSet<String>()
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val canonical = runCatching { dir.canonicalPath }.getOrNull() ?: dir.absolutePath
            if (!seenDirs.add(canonical)) continue
            val children = dir.listFiles() ?: continue
            for (child in children.sortedBy { it.name.lowercase() }) {
                if (child.isDirectory) {
                    stack.add(child)
                } else if (child.isFile) {
                    val rel = runCatching { child.relativeTo(root).path.replace(File.separatorChar, '/') }
                        .getOrNull() ?: child.name
                    out.putIfAbsent(rel, child)
                }
            }
        }
        return out
    }
}

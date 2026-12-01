package ir.solina.files.core.archive

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import java.io.File
import java.io.IOException

/**
 * Batch B1: split (multi-volume) archives.
 *
 * Supported layouts, all of which are just a byte-split of one archive, so
 * joining the parts in order restores the original file:
 * - `name.zip.001`, `name.zip.002`, … (also `.7z.001`, `.rar.001`)
 * - `name.z01`, `name.z02`, … + `name.zip` (split ZIP)
 * - `name.part1.rar`, `name.part2.rar`, … (split RAR)
 * - `name.r00`, `name.r01`, … + `name.rar` (old-style split RAR)
 *
 * The joined file is written next to the parts as `.solina-joined-<base>`
 * and reused while it is newer than every part and its size equals the sum
 * of the part sizes, so opening the same volume twice does not re-copy it.
 * Only local, readable files are joined; anything else is left untouched
 * and the caller falls back to the original path.
 */
object ArchiveVolumes {

    private val numberedSplit = Regex("""^(.*)\.(zip|7z|rar)\.(\d{3})$""", RegexOption.IGNORE_CASE)
    private val zipSplitPart = Regex("""^(.*)\.z(\d{2})$""", RegexOption.IGNORE_CASE)
    private val rarPartNumbered = Regex("""^(.*)\.part(\d+)\.rar$""", RegexOption.IGNORE_CASE)
    private val rarSplitPart = Regex("""^(.*)\.r(\d{2})$""", RegexOption.IGNORE_CASE)

    /** True for a file that looks like one part of a split archive. */
    fun isVolumePart(name: String): Boolean {
        val n = name.lowercase()
        return numberedSplit.matches(n) || zipSplitPart.matches(n) ||
            rarPartNumbered.matches(n) || rarSplitPart.matches(n)
    }

    /** True when [file] is a volume part, or the final `.zip`/`.rar` of a split set. */
    fun isVolume(file: File): Boolean {
        if (isVolumePart(file.name)) return true
        return findParts(file) != null
    }

    /**
     * If [file] is part of a split archive, return the joined single archive
     * (creating it first when needed). Otherwise return [file] unchanged.
     */
    fun resolveJoinedIfPart(file: File): File {
        val parts = findParts(file) ?: return file
        if (!file.canRead()) return file
        val base = baseName(file) ?: return file
        val parent = file.parentFile ?: return file
        val joined = File(parent, ".solina-joined-$base")
        val totalSize = parts.sumOf { it.length() }
        val newestPart = parts.maxOf { it.lastModified() }
        if (joined.isFile && joined.length() == totalSize && joined.lastModified() >= newestPart) {
            return joined
        }
        join(parts, joined)
        return joined
    }

    /** Ordered part files for the volume [file] belongs to, or null if it is not one. */
    fun findParts(file: File): List<File>? {
        val dir = file.parentFile ?: return null
        val name = file.name
        val lower = name.lowercase()
        val numbered = numberedSplit.matchEntire(lower)
        if (numbered != null) {
            val base = "${numbered.groupValues[1]}.${numbered.groupValues[2]}"
            return collectNumbered(dir, base, numbered.groupValues[2], 3) { n ->
                "$base.${n.toString().padStart(3, '0')}"
            }
        }
        val zipPart = zipSplitPart.matchEntire(lower)
        if (zipPart != null) {
            val stem = zipPart.groupValues[1]
            return collectSplitWithFinal(dir, stem, 1, { n -> "$stem.z${n.toString().padStart(2, '0')}" }, "$stem.zip")
        }
        val rarNumbered = rarPartNumbered.matchEntire(lower)
        if (rarNumbered != null) {
            val stem = rarNumbered.groupValues[1]
            return collectNumbered(dir, "$stem.rar", "rar", 1) { n -> "$stem.part$n.rar" }
        }
        val rarPart = rarSplitPart.matchEntire(lower)
        if (rarPart != null) {
            val stem = rarPart.groupValues[1]
            return collectSplitWithFinal(dir, stem, 0, { n -> "$stem.r${n.toString().padStart(2, '0')}" }, "$stem.rar")
        }
        // Final .zip / .rar of a split set: only a volume when its first part exists.
        if (lower.endsWith(".zip")) {
            val stem = name.dropLast(4)
            val first = File(dir, "$stem.z01")
            if (first.isFile) return collectSplitWithFinal(dir, stem, 1, { n -> "$stem.z${n.toString().padStart(2, '0')}" }, name)
        }
        if (lower.endsWith(".rar")) {
            val stem = name.dropLast(4)
            val first = File(dir, "$stem.r00")
            if (first.isFile) return collectSplitWithFinal(dir, stem, 0, { n -> "$stem.r${n.toString().padStart(2, '0')}" }, name)
            val firstNumbered = File(dir, "$stem.part1.rar")
            if (firstNumbered.isFile) return collectNumbered(dir, name, "rar", 1) { n -> "$stem.part$n.rar" }
        }
        return null
    }

    /** Base archive name (`archive.zip`) for a volume part, or null. */
    fun baseName(file: File): String? {
        val lower = file.name.lowercase()
        numberedSplit.matchEntire(lower)?.let { return "${it.groupValues[1]}.${it.groupValues[2]}" }
        zipSplitPart.matchEntire(lower)?.let { return "${it.groupValues[1]}.zip" }
        rarPartNumbered.matchEntire(lower)?.let { return "${it.groupValues[1]}.rar" }
        rarSplitPart.matchEntire(lower)?.let { return "${it.groupValues[1]}.rar" }
        if (lower.endsWith(".zip") || lower.endsWith(".rar")) return file.name
        return null
    }

    private fun collectNumbered(
        dir: File,
        base: String,
        @Suppress("UNUSED_PARAMETER") ext: String,
        start: Int,
        nameFor: (Int) -> String,
    ): List<File>? {
        val parts = ArrayList<File>()
        var n = start
        while (true) {
            val part = File(dir, nameFor(n))
            if (!part.isFile) break
            parts += part
            n++
            if (n > 9999) break
        }
        if (parts.isEmpty()) return null
        return parts
    }

    private fun collectSplitWithFinal(
        dir: File,
        @Suppress("UNUSED_PARAMETER") stem: String,
        start: Int,
        nameFor: (Int) -> String,
        finalName: String,
    ): List<File>? {
        val parts = ArrayList<File>()
        var n = start
        while (true) {
            val part = File(dir, nameFor(n))
            if (!part.isFile) break
            parts += part
            n++
            if (n > 9999) break
        }
        val final = File(dir, finalName)
        if (!final.isFile) return null
        // The final .zip/.rar is the last chunk; the numbered parts must exist before it.
        if (parts.isEmpty()) return null
        parts += final
        return parts
    }

    private fun join(parts: List<File>, dest: File) {
        val missing = parts.firstOrNull { !it.isFile }
        if (missing != null) throw IOException(tr(R.string.b1_volume_part_missing, missing.name))
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        try {
            tmp.outputStream().buffered().use { out ->
                val buf = ByteArray(1 shl 16)
                for (part in parts) {
                    part.inputStream().buffered().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            if (!tmp.renameTo(dest)) {
                dest.delete()
                if (!tmp.renameTo(dest)) throw IOException(tr(R.string.b1_volume_join_failed, dest.name))
            }
        } catch (e: IOException) {
            runCatching { tmp.delete() }
            throw e
        }
    }
}

package ir.solina.files.core.archive

import ir.solina.files.R
import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.i18n.tr
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

/** Raw byte splits and format-specific volumes are not interchangeable. */
object ArchiveVolumes {
    private val numbered = Regex("""^(.*)\.(zip|7z|rar)\.(\d{3})$""", RegexOption.IGNORE_CASE)
    private val rarNew = Regex("""^(.*)\.part(\d+)\.rar$""", RegexOption.IGNORE_CASE)
    private val rarOld = Regex("""^(.*)\.r(\d{2})$""", RegexOption.IGNORE_CASE)
    private val zipOld = Regex("""^(.*)\.z(\d{2})$""", RegexOption.IGNORE_CASE)

    fun isVolumePart(name: String) = listOf(numbered, rarNew, rarOld, zipOld).any { it.matches(name) }
    fun isVolume(file: File): Boolean {
        if (isVolumePart(file.name)) return true
        val stem = file.name.dropLast(4)
        val pattern = when {
            file.name.endsWith(".rar", true) -> rarOld
            file.name.endsWith(".zip", true) -> zipOld
            else -> return false
        }
        return file.parentFile?.listFiles()?.any { pattern.matchEntire(it.name)?.groupValues?.get(1)?.equals(stem, true) == true } == true
    }

    fun baseName(file: File): String? = baseName(file.name)
    fun baseName(name: String): String? {
        numbered.matchEntire(name)?.let { return "${it.groupValues[1]}.${it.groupValues[2]}" }
        rarNew.matchEntire(name)?.let { return "${it.groupValues[1]}.rar" }
        rarOld.matchEntire(name)?.let { return "${it.groupValues[1]}.rar" }
        zipOld.matchEntire(name)?.let { return "${it.groupValues[1]}.zip" }
        return null
    }

    class Resolved internal constructor(val file: File, val access: FileAccess, val originals: List<File>, private val temporary: File? = null, val splitZip: List<File> = emptyList()) : Closeable {
        private val stamps = originals.map { it.length() to it.lastModified() }
        fun check() {
            if (originals.map { it.length() to it.lastModified() } != stamps) throw IOException(tr(R.string.archive_unsafe_or_damaged))
        }
        override fun close() { temporary?.deleteRecursively() }
    }

    private fun missing(name: String): Nothing = throw IOException(tr(R.string.b1_volume_part_missing, name))

    fun resolve(file: File, access: FileAccess, job: Job? = null): Resolved {
        val raw = numbered.matchEntire(file.name)
        val modern = rarNew.matchEntire(file.name)
        val old = rarOld.matchEntire(file.name)
        val zip = zipOld.matchEntire(file.name)
        val base = baseName(file) ?: file.name
        val isRar = base.endsWith(".rar", true)
        val isZip = base.endsWith(".zip", true)
        if (raw == null && modern == null && old == null && zip == null && !isRar && !isZip)
            return Resolved(file, access, listOf(file))
        val siblings = file.parentFile?.listFiles().orEmpty()
        val native = if (access === LocalFileAccess && file.canRead()) NativeArchiveVolumes.plan(file, siblings) else null
        val (parts, diskZip) = if (native != null) {
            when (native.kind) {
                0 -> missing(base)
                1 -> return Resolved(file, access, listOf(file))
                else -> native.parts to (native.kind == 4)
            }
        } else legacyParts(file, access, siblings) ?: return Resolved(file, access, listOf(file))
        if (parts.isEmpty() || parts.any { !it.isFile || access.isSymlink(it) }) missing(base)
        if (raw == null && access === LocalFileAccess && parts.all { it.canRead() })
            return Resolved(if (diskZip) parts.last() else parts.first(), access, parts, splitZip = if (diskZip) parts else emptyList())
        val temp = File(System.getProperty("java.io.tmpdir"), "solina-volume-${java.util.UUID.randomUUID()}")
        if (!temp.mkdir()) throw IOException(tr(R.string.b1_volume_join_failed, base))
        val output = File(temp, if (raw != null) base else if (diskZip) parts.last().name else parts.first().name)
        val stamps = parts.map { it.length() to it.lastModified() }
        try {
            if (raw != null && access === LocalFileAccess &&
                NativeArchiveVolumes.join(parts, output, ArchiveWalk.MAX_TOTAL, { job?.ensureActive() })) {
                if (parts.map { it.length() to it.lastModified() } != stamps) throw IOException(tr(R.string.archive_unsafe_or_damaged))
                return Resolved(output, LocalFileAccess, parts, temp)
            }
            var total = 0L
            val buf = ByteArray(65536)
            for (p in parts) {
                val target = if (raw != null) output else File(temp, p.name)
                access.openInput(p).use { input ->
                    target.outputStream(raw != null && target.exists()).use { out ->
                        while (true) {
                            job?.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > ArchiveWalk.MAX_TOTAL) throw IOException(tr(R.string.archive_unpack_limit))
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            if (parts.map { it.length() to it.lastModified() } != stamps) throw IOException(tr(R.string.archive_unsafe_or_damaged))
            return Resolved(output, LocalFileAccess, parts, temp, if (diskZip) parts.map { File(temp, it.name) } else emptyList())
        } catch (e: Throwable) {
            temp.deleteRecursively()
            throw e
        }
    }

    private fun legacyParts(file: File, access: FileAccess, siblings: Array<out File>): Pair<List<File>, Boolean>? {
        val raw = numbered.matchEntire(file.name)
        val modern = rarNew.matchEntire(file.name)
        val base = baseName(file) ?: file.name
        val stem = base.dropLast(4)
        val isRar = base.endsWith(".rar", true)
        val isZip = base.endsWith(".zip", true)
        val pattern = when {
            raw != null -> numbered
            modern != null -> rarNew
            isRar -> rarOld
            isZip -> zipOld
            else -> return null
        }
        val matches = siblings.mapNotNull { f ->
            val m = pattern.matchEntire(f.name) ?: return@mapNotNull null
            val key = if (raw != null) "${m.groupValues[1]}.${m.groupValues[2]}" else m.groupValues[1]
            if (!key.equals(if (raw != null) base else stem, true)) return@mapNotNull null
            (m.groupValues.last().toIntOrNull() ?: missing(f.name)) to f
        }.sortedBy { it.first }
        if (matches.isEmpty() && !isVolumePart(file.name) && (!isRar || access === LocalFileAccess && file.canRead()))
            return null
        val start = if (pattern === rarOld) 0 else 1
        if (matches.size > 9999 || matches.withIndex().any { (i, p) -> p.first != start + i }) missing(base)
        if (matches.isEmpty() && isVolumePart(file.name)) missing(base)
        val diskZip = raw == null && isZip && matches.isNotEmpty()
        val parts = if (raw != null || modern != null) matches.map { it.second } else {
            val first = siblings.filter { it.name.equals(base, true) }.singleOrNull() ?: if (matches.isEmpty()) file else missing(base)
            if (diskZip) matches.map { it.second } + first else listOf(first) + matches.map { it.second }
        }
        return parts to diskZip
    }

    private fun File.outputStream(append: Boolean) = java.io.FileOutputStream(this, append)
}

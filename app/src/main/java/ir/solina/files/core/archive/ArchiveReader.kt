package ir.solina.files.core.archive

import ir.solina.files.R
import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.i18n.tr
import java.io.File

object ArchiveReader {

    private val zipSuffixes = listOf(".zip", ".jar", ".apk", ".apks", ".xapk", ".apkm", ".war", ".aar")
    private val tarballSuffixes = listOf(".tar.gz", ".tgz", ".tar.bz2", ".tbz2", ".tar.xz", ".txz", ".tar.zst", ".tar.zstd", ".tar.lz4", ".tar")
    private val singleSuffixes = listOf(".gz", ".bz2", ".xz", ".zst", ".zstd", ".lz4")

    // Audit item 20: listing a tarball fully decompresses it on every scan,
    // with no cache. Cache the parsed entry list per archive, keyed by
    // path + mtime + size, so re-opening the same archive is free. Bounded
    // LRU (8 archives); only password-less listings are cached, so a
    // password-protected archive is always re-read with its password.
    private data class ListCacheKey(val path: String, val modified: Long, val size: Long)

    private const val MAX_CACHED_LISTINGS = 8

    private val listCache = object : LinkedHashMap<ListCacheKey, List<ArchiveEntry>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ListCacheKey, List<ArchiveEntry>>): Boolean =
            size > MAX_CACHED_LISTINGS
    }

    fun isZip(name: String) = zipSuffixes.any { name.lowercase().endsWith(it) }

    fun supports(name: String): Boolean {
        val n = name.lowercase()
        // Batch B1: split archive volumes are opened by joining their parts first.
        return isZip(n) || n.endsWith(".7z") || RarArchive.isRar(n) || ArchiveVolumes.isVolumePart(n) ||
            tarballSuffixes.any { n.endsWith(it) } || singleSuffixes.any { n.endsWith(it) }
    }

    fun canUpdate(name: String) = isZip(name)

    fun list(file: File, password: CharArray? = null, access: FileAccess = LocalFileAccess): List<ArchiveEntry> {
        val cacheable = (password == null || password.isEmpty()) && !ArchiveVolumes.isVolume(file)
        val key = ListCacheKey(file.absolutePath, file.lastModified(), file.length())
        if (cacheable) synchronized(listCache) { listCache[key]?.let { return it } }
        val entries = ArchiveVolumes.resolve(file, access).use { volume ->
            val resolved = volume.file
            val name = resolved.name.lowercase()
            val result = when {
                isZip(name) -> ArchiveWalk.index(resolved, volume.access, false, splitZip = volume.splitZip)
                name.endsWith(".7z") || RarArchive.isRar(name) -> ArchiveWalk.extendedIndex(volume, password)
                tarballSuffixes.any { name.endsWith(it) } -> ArchiveWalk.index(resolved, volume.access, true)
                singleSuffixes.any { name.endsWith(it) } -> {
                    val suffix = singleSuffixes.first { name.endsWith(it) }
                    listOf(ArchiveEntry(resolved.name.dropLast(suffix.length).ifEmpty { "${resolved.name}.out" }, false, -1, resolved.length(), resolved.lastModified()))
                }
                else -> throw IllegalArgumentException(tr(R.string.archive_unsupported, resolved.name))
            }
            volume.check()
            result
        }
        if (cacheable && entries.size <= 5000 && entries.sumOf { it.path.length.toLong() } <= 500000) {
            synchronized(listCache) { listCache[key] = entries }
        }
        return entries
    }
}

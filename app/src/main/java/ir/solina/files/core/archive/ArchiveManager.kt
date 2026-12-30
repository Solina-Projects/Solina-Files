package ir.solina.files.core.archive

import ir.solina.files.R
import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.model.FileItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.apache.commons.compress.archivers.sevenz.SolinaAesDecoder
import java.io.File
import java.io.IOException

object ArchiveManager {

    init {
        SolinaAesDecoder.install()
    }

    private val tarballSuffixes = listOf(".tar.gz", ".tgz", ".tar.bz2", ".tbz2", ".tar.xz", ".txz", ".tar.zst", ".tar.zstd", ".tar.lz4", ".tar")
    private val zipSuffixes = listOf(".zip", ".jar", ".apk", ".apks", ".xapk", ".apkm", ".war", ".aar")
    private val singleSuffixes = listOf(".gz", ".bz2", ".xz", ".zst", ".zstd", ".lz4")

    fun isExtractable(name: String): Boolean {
        val n = name.lowercase()
        return zipSuffixes.any { n.endsWith(it) } ||
            n.endsWith(".7z") ||
            RarArchive.isRar(n) ||
            ArchiveVolumes.isVolumePart(n) ||
            tarballSuffixes.any { n.endsWith(it) } ||
            singleSuffixes.any { n.endsWith(it) }
    }

    fun extractionFolderName(archiveName: String): String {
        val n = ArchiveVolumes.baseName(archiveName) ?: archiveName
        if (RarArchive.isRar(n)) return RarArchive.baseName(n).ifEmpty { "archive" }
        val suffix = (tarballSuffixes + zipSuffixes + singleSuffixes + ".7z")
            .firstOrNull { n.lowercase().endsWith(it) }
        return if (suffix != null) n.dropLast(suffix.length).ifEmpty { "archive" } else "${n}_extracted"
    }

    fun extract(
        archivePath: String,
        destDir: String,
        from: FileAccess = LocalFileAccess,
        to: FileAccess = LocalFileAccess,
        password: CharArray? = null,
        selection: ArchiveSelection? = null,
    ): Flow<OpProgress> = flow {
        val dest = to.file(destDir)
        // Ancestors may be symlinks (Android cacheDir is under /data/user/0,
        // storage under /sdcard); only the destination itself must not be one.
        // Entry-level containment is enforced in ArchiveWalk.
        if (to.isSymlink(dest)) throw IOException(tr(R.string.archive_path_traversal, dest.name))
        val createdDest = !FsUtil.exists(dest, to)
        if (!dest.isDirectory && !dest.mkdirs()) throw IOException(tr(R.string.archive_cannot_create, dest.name))
        val pw = password?.takeIf { it.isNotEmpty() }
        val count = try {
            ArchiveVolumes.resolve(from.file(archivePath), from, currentCoroutineContext()[Job]).use { volume ->
                val name = volume.file.name.lowercase()
                val result = when {
                    name.endsWith(".7z") || RarArchive.isRar(name) -> runExtended(volume, dest, to, pw, selection)
                    zipSuffixes.any { name.endsWith(it) } -> unpack(volume, false, dest, to, pw, selection)
                    tarballSuffixes.any { name.endsWith(it) } -> unpack(volume, true, dest, to, pw, selection)
                    singleSuffixes.any { name.endsWith(it) } -> unpack(volume, false, dest, to, pw, selection, single = true)
                    else -> throw IllegalArgumentException(tr(R.string.archive_unsupported, volume.file.name))
                }
                volume.check()
                result
            }
        } catch (e: Throwable) {
            if (createdDest) runCatching { dest.delete() } // never delete successfully published files
            throw e
        }
        emit(OpProgress.Finished(count, emptyList(), created = listOf(dest.absolutePath)))
    }.flowOn(Dispatchers.IO)

    fun createZip(
        items: List<FileItem>,
        destZipPath: String,
        from: FileAccess = LocalFileAccess,
        to: FileAccess = LocalFileAccess,
    ): Flow<OpProgress> = ArchiveCreator.create(items, destZipPath, ArchiveOptions(ArchiveFormat.ZIP), from, to)

    private suspend fun FlowCollector<OpProgress>.unpack(
        volume: ArchiveVolumes.Resolved, tar: Boolean, dest: File, to: FileAccess,
        password: CharArray?, selection: ArchiveSelection?, single: Boolean = false,
    ): Int = coroutineScope {
        val events = Channel<OpProgress>(Channel.CONFLATED)
        val worker = async(Dispatchers.IO) {
            val job = coroutineContext[Job]
            try {
                if (single) ArchiveWalk.single(volume.file, volume.access, dest, to, selection, job) { events.trySend(it) }
                else ArchiveWalk.extract(volume.file, volume.access, tar, dest, to, password, selection, job, originals = volume.originals, splitZip = volume.splitZip) { events.trySend(it) }
            } finally { events.close() }
        }
        for (event in events) emit(event)
        worker.await()
    }

    private suspend fun FlowCollector<OpProgress>.runExtended(
        volume: ArchiveVolumes.Resolved, dest: File?, to: FileAccess, password: CharArray?, selection: ArchiveSelection?,
    ): Int = coroutineScope {
        val events = Channel<OpProgress>(Channel.CONFLATED)
        val worker = async(Dispatchers.IO) {
            try {
                ArchiveWalk.extended(volume, dest, to, password, selection, coroutineContext[Job]) { events.trySend(it) }
            } finally { events.close() }
        }
        for (event in events) emit(event)
        worker.await()
    }

    fun supportsTest(name: String): Boolean = isExtractable(name)

    /** Test without extracting or trusting the listing cache. */
    fun test(
        archivePath: String, from: FileAccess = LocalFileAccess, password: CharArray? = null,
    ): Flow<OpProgress> = flow {
        val count = ArchiveVolumes.resolve(from.file(archivePath), from, currentCoroutineContext()[Job]).use { volume ->
            val name = volume.file.name.lowercase()
            val pw = password?.takeIf { it.isNotEmpty() }
            val tar = tarballSuffixes.any { name.endsWith(it) }
            val single = !tar && singleSuffixes.any { name.endsWith(it) }
            val result = if (name.endsWith(".7z") || RarArchive.isRar(name)) {
                runExtended(volume, null, LocalFileAccess, pw, null)
            } else coroutineScope {
                if (!tar && !single && !zipSuffixes.any { name.endsWith(it) })
                    throw IOException(tr(R.string.archive_unsupported, volume.file.name))
                val events = Channel<OpProgress>(Channel.CONFLATED)
                val worker = async(Dispatchers.IO) {
                    try {
                        ArchiveWalk.verify(volume.file, volume.access, tar, single, pw, coroutineContext[Job], splitZip = volume.splitZip) { events.trySend(it) }
                    } finally { events.close() }
                }
                for (event in events) emit(event)
                worker.await()
            }
            volume.check()
            result
        }
        emit(OpProgress.Finished(count, emptyList()))
    }.flowOn(Dispatchers.IO)
}

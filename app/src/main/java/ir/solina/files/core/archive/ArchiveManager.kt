package ir.solina.files.core.archive

import ir.solina.files.R
import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.RarSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SolinaAesDecoder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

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
        val n = archiveName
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
        // Batch B1: a volume part is extracted through its joined single archive.
        val file = ArchiveVolumes.resolveJoinedIfPart(from.file(archivePath))
        val name = file.name.lowercase()
        val dest = to.file(destDir)
        val bounded = zipSuffixes.any { name.endsWith(it) } || tarballSuffixes.any { name.endsWith(it) } || singleSuffixes.any { name.endsWith(it) }
        if (bounded && (to.isSymlink(dest) || dest.canonicalPath != dest.absolutePath)) throw IOException(tr(R.string.archive_path_traversal, dest.name))
        val createdDest = !FsUtil.exists(dest, to)
        if (!dest.isDirectory && !dest.mkdirs()) throw IOException(tr(R.string.archive_cannot_create, dest.name))
        val out = Output(dest, to, selection)
        val pw = password?.takeIf { it.isNotEmpty() }
        val count = try {
            when {
                zipSuffixes.any { name.endsWith(it) } -> unpack(file, false, dest, from, to, pw, selection)
                name.endsWith(".7z") -> extractSevenZ(file, from, out, pw)
                RarArchive.isRar(name) -> extractRar(file, from, out, pw)
                tarballSuffixes.any { name.endsWith(it) } -> unpack(file, true, dest, from, to, pw, selection)
                singleSuffixes.any { name.endsWith(it) } -> unpack(file, false, dest, from, to, pw, selection, single = true)
                else -> throw IllegalArgumentException(tr(R.string.archive_unsupported, file.name))
            }
        } catch (e: Throwable) {
            val retryable = e is PasswordRequiredException || e is WrongPasswordException || e is CancellationException
            if (createdDest && retryable) runCatching { if (bounded) dest.delete() else FsUtil.deleteRecursively(dest, to) }
            throw if (e is DestinationException) IOException(e.message, e.cause) else e
        }
        emit(OpProgress.Finished(count, emptyList(), created = listOf(dest.absolutePath)))
    }.flowOn(Dispatchers.IO)

    fun createZip(
        items: List<FileItem>,
        destZipPath: String,
        from: FileAccess = LocalFileAccess,
        to: FileAccess = LocalFileAccess,
    ): Flow<OpProgress> = ArchiveCreator.create(items, destZipPath, ArchiveOptions(ArchiveFormat.ZIP), from, to)

    private class Output(dest: File, private val access: FileAccess, private val selection: ArchiveSelection? = null) {
        private val base: File = dest.canonicalFile
        private val basePath: String = base.path

        fun map(entryName: String): String? = if (selection == null) entryName else selection.target(entryName)

        fun child(entryName: String): File {
            val out = access.child(base, entryName)
            val canonical = out.canonicalPath
            if (canonical != basePath && !canonical.startsWith(basePath.trimEnd(File.separatorChar) + File.separator)) {
                throw SecurityException(tr(R.string.archive_path_traversal, entryName))
            }
            return out
        }

        fun dir(entryName: String) {
            val name = map(entryName) ?: return
            child(name).mkdirs()
        }

        inner class Opened(private val file: File, private val stream: OutputStream) {
            fun write(bytes: ByteArray, length: Int) {
                try {
                    stream.write(bytes, 0, length)
                } catch (e: IOException) {
                    throw DestinationException(e)
                }
            }

            fun close() = runCatching { stream.close() }

            fun discard() {
                close()
                runCatching { FsUtil.deleteRecursively(file, access) }
            }
        }

        fun openEntry(entryName: String): Opened? {
            val name = map(entryName) ?: return null
            val out = child(name)
            out.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
            val stream = try {
                access.openOutput(out)
            } catch (e: IOException) {
                throw DestinationException(e)
            }
            return Opened(out, stream)
        }

        fun write(entryName: String, input: InputStream) {
            val name = map(entryName) ?: return
            val out = child(name)
            out.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
            val stream = try {
                access.openOutput(out)
            } catch (e: IOException) {
                throw DestinationException(e)
            }
            stream.use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    try {
                        o.write(buf, 0, n)
                    } catch (e: IOException) {
                        throw DestinationException(e)
                    }
                }
            }
        }
    }

    private class DestinationException(cause: IOException) : IOException(cause.message, cause)

    private suspend fun FlowCollector<OpProgress>.unpack(
        file: File, tar: Boolean, dest: File, from: FileAccess, to: FileAccess,
        password: CharArray?, selection: ArchiveSelection?, single: Boolean = false,
    ): Int = coroutineScope {
        val events = Channel<OpProgress>(Channel.CONFLATED)
        val worker = async(Dispatchers.IO) {
            val job = coroutineContext[Job]
            try {
                if (single) ArchiveWalk.single(file, from, dest, to, selection, job) { events.trySend(it) }
                else ArchiveWalk.extract(file, from, tar, dest, to, password, selection, job) { events.trySend(it) }
            } finally { events.close() }
        }
        for (event in events) emit(event)
        worker.await()
    }

    private suspend fun FlowCollector<OpProgress>.extractRar(file: File, from: FileAccess, out: Output, password: CharArray?): Int {
        val readable = RarArchive.readable(file, from)
        try {
            val headers = RarArchive.list(readable.path, password, file.name)
            val pw = password?.let(::String)
            val encrypted = headers.any { it.encrypted }
            if (pw == null && encrypted) throw PasswordRequiredException(file.name)
            headers.filter { it.isDirectory }.forEach { out.dir(RarArchive.normalize(it.name)) }
            val total = headers.count { !it.isDirectory }
            return coroutineScope {
                val events = Channel<OpProgress>(Channel.CONFLATED)
                val worker = async(Dispatchers.IO) {
                    val job = coroutineContext[Job]
                    var done = 0
                    var current: Output.Opened? = null
                    val sink = object : RarSink {
                        override fun begin(name: String, size: Long, flags: Int): Boolean {
                            job?.ensureActive()
                            val entry = RarArchive.normalize(name)
                            current = out.openEntry(entry) ?: return false
                            events.trySend(OpProgress.Running(entry, done.toLong(), total.toLong(), done, total))
                            return true
                        }

                        override fun write(buffer: ByteArray, length: Int): Boolean {
                            job?.ensureActive()
                            current?.write(buffer, length)
                            return true
                        }

                        override fun end(ok: Boolean) {
                            val c = current ?: return
                            current = null
                            if (ok) {
                                c.close()
                                done++
                            } else {
                                c.discard()
                            }
                        }
                    }
                    try {
                        val code = NativeBridge.rarStream(readable.path, pw, sink)
                        if (code != 0) throw RarArchive.failure(code, file.name, pw != null, encrypted)
                        done
                    } finally {
                        current?.discard()
                        events.close()
                    }
                }
                for (e in events) emit(e)
                worker.await()
            }
        } finally {
            readable.cleanup()
        }
    }

    private suspend fun FlowCollector<OpProgress>.extractSevenZ(file: File, from: FileAccess, out: Output, password: CharArray?): Int =
        try {
            readSevenZ(file, from, out, password)
        } catch (e: org.apache.commons.compress.PasswordRequiredException) {
            throw PasswordRequiredException(file.name)
        } catch (e: IOException) {
            if (password != null && e !is DestinationException) throw WrongPasswordException(file.name)
            throw e
        } finally {
            SevenZKeys.clear()
        }

    private suspend fun FlowCollector<OpProgress>.readSevenZ(file: File, from: FileAccess, out: Output, password: CharArray?): Int =
        SevenZFile.builder().setSeekableByteChannel(from.openReadChannel(file)).apply { if (password != null) setPassword(password) }.get().use { sevenZ ->
            val current = object : InputStream() {
                override fun read(): Int = sevenZ.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = sevenZ.read(b, off, len)
            }
            var count = 0
            var entry = sevenZ.nextEntry
            while (entry != null) {
                currentCoroutineContext().ensureActive()
                emit(OpProgress.Running(entry.name, count.toLong(), -1, count, -1))
                if (entry.isDirectory) out.dir(entry.name) else out.write(entry.name, current)
                count++
                entry = sevenZ.nextEntry
            }
            count
        }

    fun supportsTest(name: String): Boolean {
        val n = name.lowercase()
        return zipSuffixes.any { n.endsWith(it) } ||
            tarballSuffixes.any { n.endsWith(it) } || singleSuffixes.any { n.endsWith(it) }
    }

    /** Test without extracting or trusting the listing cache. */
    fun test(
        archivePath: String, from: FileAccess = LocalFileAccess, password: CharArray? = null,
    ): Flow<OpProgress> = flow {
        val file = from.file(archivePath)
        if (ArchiveVolumes.isVolume(file)) throw IOException(tr(R.string.archive_unsupported, file.name))
        val name = file.name.lowercase()
        val tar = tarballSuffixes.any { name.endsWith(it) }
        val single = !tar && singleSuffixes.any { name.endsWith(it) }
        if (!tar && !single && !zipSuffixes.any { name.endsWith(it) }) {
            throw IOException(tr(R.string.archive_unsupported, file.name))
        }
        val count = coroutineScope {
            val events = Channel<OpProgress>(Channel.CONFLATED)
            val worker = async(Dispatchers.IO) {
                try {
                    ArchiveWalk.verify(file, from, tar, single, password?.takeIf { it.isNotEmpty() }, coroutineContext[Job]) { events.trySend(it) }
                } finally { events.close() }
            }
            for (event in events) emit(event)
            worker.await()
        }
        emit(OpProgress.Finished(count, emptyList()))
    }.flowOn(Dispatchers.IO)
}

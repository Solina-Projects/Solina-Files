package ir.solina.files.core.tools

import ir.solina.files.R
import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.FileOperations
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.NativeTooling
import ir.solina.files.core.rename.BatchRename
import ir.solina.files.core.rename.RenameInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import java.util.function.LongConsumer
import kotlin.math.roundToLong

sealed interface SplitMethod {
    data class BySize(val bytes: Long) : SplitMethod
    data class ByCount(val parts: Int) : SplitMethod
}

object FileSplitter {
    const val DEFAULT_PATTERN = "{P}{S}.{z001}"
    const val MAX_PARTS = 10_000

    private val numberToken = Regex("""\{z?\d{1,18}\}""", RegexOption.IGNORE_CASE)
    private val sizeText = Regex("""^\s*(\d+(?:\.\d+)?)\s*([kmgt]?)(?:i?b)?\s*$""", RegexOption.IGNORE_CASE)

    fun parseSize(text: String): Long? {
        val m = sizeText.matchEntire(text) ?: return null
        val value = m.groupValues[1].toDoubleOrNull() ?: return null
        val mult = when (m.groupValues[2].lowercase()) {
            "" -> 1L
            "k" -> 1L shl 10
            "m" -> 1L shl 20
            "g" -> 1L shl 30
            else -> 1L shl 40
        }
        val bytes = (value * mult).roundToLong()
        return bytes.takeIf { it > 0 }
    }

    fun partSize(total: Long, method: SplitMethod): Long = when (method) {
        is SplitMethod.BySize -> method.bytes
        is SplitMethod.ByCount -> if (method.parts <= 0 || total <= 0) 0 else (total - 1) / method.parts + 1
    }

    fun partCount(total: Long, partSize: Long): Int =
        if (total <= 0 || partSize <= 0) 0 else ((total - 1) / partSize + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    fun partNames(fileName: String, pattern: String, count: Int): Result<List<String>> {
        if (count !in 0..MAX_PARTS) return Result.failure(IllegalArgumentException(tr(R.string.files_split_too_many, count, MAX_PARTS)))
        if (!numberToken.containsMatchIn(pattern)) {
            return Result.failure(IllegalArgumentException(tr(R.string.files_split_need_number)))
        }
        val item = FileItem(fileName, fileName, isDirectory = false, size = 0, lastModified = 0, isHidden = false, canRead = true)
        val dates = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val names = (0 until count).map { i -> BatchRename.expand(pattern, item, i, count, RenameInfo.NONE, dates) { it } }
        names.firstNotNullOfOrNull { FileOperations.validateName(it) }?.let { return Result.failure(IllegalArgumentException(it)) }
        if (names.map { it.lowercase() }.toSet().size != names.size) {
            return Result.failure(IllegalArgumentException(tr(R.string.files_split_same_names)))
        }
        return Result.success(names)
    }

    fun mergedName(firstPart: String): String {
        val stripped = firstPart.replace(Regex("""\.\d+$"""), "")
        return if (stripped != firstPart && stripped.isNotEmpty()) stripped else "$firstPart.merged"
    }

    fun split(
        path: String,
        destDir: String,
        method: SplitMethod,
        pattern: String = DEFAULT_PATTERN,
        from: FileAccess = LocalFileAccess,
        to: FileAccess = from,
    ): Flow<OpProgress> = channelFlow {
        val src = from.file(path)
        val total = src.length()
        if (!src.isFile) throw IOException(tr(R.string.files_not_a_file, src.name))
        if (total <= 0) throw IOException(tr(R.string.files_split_empty))
        val size = partSize(total, method)
        if (size <= 0) throw IOException(tr(R.string.files_split_zero_size))
        val count = partCount(total, size)
        if (count < 2) throw IOException(tr(R.string.files_split_one_part))
        if (count > MAX_PARTS) throw IOException(tr(R.string.files_split_too_many, count, MAX_PARTS))
        val names = partNames(src.name, pattern, count).getOrElse { throw IOException(it.message) }

        val dest = to.file(destDir)
        val parts = names.map { to.child(dest, it) }
        parts.firstOrNull { FsUtil.exists(it, to) }?.let { throw IOException(tr(R.string.common_already_exists, it.name)) }

        val lengths = LongArray(count) { i -> if (i == count - 1) total - size * i else size }
        if (!nativeParts(listOf(src), parts, lengths, true, from, to)) {
            val modified = src.lastModified()
            stageOutputs(parts, to) { staged ->
                from.openInput(src).buffered(BUFFER).use { input ->
                    var done = 0L
                    staged.forEachIndexed { i, part ->
                        writeStage(to, part) { out ->
                            done = copyExactly(input, out, lengths[i], done, total, parts[i].name, i, count)
                        }
                    }
                    if (input.read() != -1 || src.length() != total || src.lastModified() != modified)
                        throw IOException(tr(R.string.files_split_changed, src.name))
                }
            }
        }
        send(OpProgress.Finished(count, emptyList(), created = parts.map { it.absolutePath }))
    }.flowOn(Dispatchers.IO)

    fun merge(
        parts: List<String>,
        outputPath: String,
        from: FileAccess = LocalFileAccess,
        to: FileAccess = from,
    ): Flow<OpProgress> = channelFlow {
        if (parts.size < 2) throw IOException(tr(R.string.files_merge_two_parts))
        val sources = parts.map { from.file(it) }
        sources.firstOrNull { !it.isFile }?.let { throw IOException(tr(R.string.files_not_a_file, it.name)) }
        val out = to.file(outputPath)
        if (FsUtil.exists(out, to)) throw IOException(tr(R.string.common_already_exists, out.name))
        if (sources.any { it.absolutePath == out.absolutePath }) throw IOException(tr(R.string.files_merge_output_is_part))
        val lengths = sources.map { it.length() }.toLongArray()
        val total = lengths.fold(0L) { sum, n ->
            if (n < 0 || n > Long.MAX_VALUE - sum) throw IOException(tr(R.string.files_split_changed, out.name))
            sum + n
        }
        if (!nativeParts(sources, listOf(out), lengths, false, from, to)) {
            val modified = sources.map { it.lastModified() }
            stageOutputs(listOf(out), to) { staged ->
                writeStage(to, staged.single()) { output ->
                    var done = 0L
                    sources.forEachIndexed { i, part ->
                        from.openInput(part).buffered(BUFFER).use { input ->
                            done = copyExactly(input, output, lengths[i], done, total, part.name, i, sources.size)
                            if (input.read() != -1) throw IOException(tr(R.string.files_split_changed, part.name))
                        }
                    }
                    sources.forEachIndexed { i, part ->
                        if (part.length() != lengths[i] || part.lastModified() != modified[i])
                            throw IOException(tr(R.string.files_split_changed, part.name))
                    }
                }
            }
        }
        send(OpProgress.Finished(1, emptyList(), created = listOf(out.absolutePath)))
    }.flowOn(Dispatchers.IO)

    private const val BUFFER = 64 * 1024

    private suspend fun ProducerScope<OpProgress>.copyExactly(
        input: InputStream,
        out: OutputStream,
        count: Long,
        doneBefore: Long,
        total: Long,
        name: String,
        index: Int,
        parts: Int,
    ): Long {
        val buf = ByteArray(BUFFER)
        var left = count
        var done = doneBefore
        var lastEmit = -1L
        while (left > 0) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) throw IOException(tr(R.string.files_unexpected_end, name))
            out.write(buf, 0, n)
            left -= n
            done += n
            if (lastEmit < 0 || done - lastEmit >= PROGRESS_STEP || left == 0L) {
                lastEmit = done
                send(OpProgress.Running(name, done, total, index, parts))
            }
        }
        return done
    }

    private const val PROGRESS_STEP = 4L * 1024 * 1024

    /** Native path owns every stage and never returns "fallback" after I/O. */
    private suspend fun ProducerScope<OpProgress>.nativeParts(
        inputs: List<File>, outputs: List<File>, lengths: LongArray, split: Boolean,
        from: FileAccess, to: FileAccess,
    ): Boolean {
        if (from !== LocalFileAccess || to !== LocalFileAccess || lengths.size > MAX_PARTS ||
            !NativeTooling.enabled || inputs.any { from.isSymlink(it) } || !NativeBridge.supportsFileParts()) return false
        val reportFiles = if (split) outputs else inputs
        val ends = LongArray(lengths.size)
        var total = 0L
        lengths.forEachIndexed { i, len -> total += len; ends[i] = total }
        var index = 0
        var lastEmit = -1L
        val context = currentCoroutineContext()
        val status = NativeBridge.runFileParts(
            inputs.map { it.absolutePath }.toTypedArray(), outputs.map { it.absolutePath }.toTypedArray(),
            lengths, split, ".solina-${UUID.randomUUID()}.parts", LongConsumer { done ->
                context.ensureActive()
                while (index < ends.lastIndex && done > ends[index]) index++
                if (lastEmit < 0 || done - lastEmit >= PROGRESS_STEP || done == total && lastEmit != total) {
                    lastEmit = done
                    trySend(OpProgress.Running(reportFiles[index].name, done, total, index, reportFiles.size))
                }
            },
        )
        if (status == 2) throw IOException(tr(R.string.files_parts_conflict))
        if (status != 0) throw IOException(tr(R.string.files_parts_failed))
        return true
    }

    /** Compatibility I/O for root and disabled-native configurations: stage
     * the entire group. Only temporary files owned by this operation are
     * removed on failure; never delete a published name. */
    private suspend fun stageOutputs(
        targets: List<File>, access: FileAccess, write: suspend (List<File>) -> Unit,
    ) {
        val parent = targets.first().parentFile ?: throw IOException(targets.first().path)
        val stage = access.child(parent, ".solina-${UUID.randomUUID()}.parts")
        if (!stage.mkdir()) throw IOException(stage.path)
        val files = ArrayList<File>(targets.size)
        try {
            for (i in targets.indices) {
                val part = access.child(stage, i.toString())
                if (!part.createNewFile()) throw IOException(part.path)
                files += part
            }
            write(files)
            currentCoroutineContext().ensureActive()
            targets.firstOrNull { FsUtil.exists(it, access) }?.let {
                throw IOException(tr(R.string.common_already_exists, it.name))
            }
            for ((part, target) in files.zip(targets)) {
                if (FsUtil.exists(target, access) || !part.renameTo(target))
                    throw IOException(tr(R.string.common_already_exists, target.name))
            }
        } finally {
            files.forEach { runCatching { it.delete() } }
            runCatching { stage.delete() }
        }
    }

    private inline fun writeStage(access: FileAccess, file: File, write: (OutputStream) -> Unit) {
        access.openOutput(file).use { raw ->
            val output = raw.buffered(BUFFER)
            write(output)
            output.flush()
            if (raw is FileOutputStream) raw.fd.sync()
        }
    }
}

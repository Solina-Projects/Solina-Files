// Batch text operations: bounded per-file decode, native codec/line-ending
// processing, streaming merge, and staged publication on the local filesystem.
package ir.solina.files.core.text

import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.stagedWrite
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.nio.charset.Charset

data class MergeInput(val file: File, val sourceCharset: Charset? = null)
data class MergeResult(val output: File, val files: Int, val chars: Long, val skipped: List<String>)
data class TranscodeResult(val input: File, val output: File?, val chars: Long, val error: String?)

object TextBatch {
    // A single huge/expanding input must not consume the whole Android heap.
    private const val MAX_INPUT = 16 * 1024 * 1024
    private fun readBounded(file: File): ByteArray {
        if (file.length() > MAX_INPUT) throw IOException("Text input exceeds 16 MiB")
        return file.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0 || n > MAX_INPUT - out.size()) throw IOException("Text input exceeds 16 MiB")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    private fun binary(bytes: ByteArray, charset: Charset?): Boolean =
        charset != Charsets.UTF_16LE && charset != Charsets.UTF_16BE && TextEncoding.looksBinary(bytes)

    fun merge(
        inputs: List<MergeInput>,
        output: File,
        targetCharset: Charset = Charsets.UTF_8,
        separator: String = "",
        addHeaders: Boolean = true,
        lineEnding: LineEnding = LineEnding.LF,
    ): MergeResult {
        val dir = output.absoluteFile.parentFile ?: throw IOException("Missing output directory")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Cannot create output directory")
        val target = File(dir, uniqueName(dir, output.name))
        val skipped = ArrayList<String>()
        var chars = 0L
        var files = 0
        LocalFileAccess.stagedWrite(target, replace = false) { stream ->
            // The staged writer owns the stream. Closing the text encoder
            // finalizes its state without closing the outer staged stream.
            stream.write(TextEncoding.encode("", targetCharset, bom = targetCharset == Charsets.UTF_8))
            val nonClosing = object : FilterOutputStream(stream) {
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                override fun close() = flush()
            }
            OutputStreamWriter(nonClosing, targetCharset).use { writer ->
                for (input in inputs) {
                    val bytes = try { readBounded(input.file) } catch (_: IOException) {
                        skipped += input.file.name
                        continue
                    }
                    if (binary(bytes, input.sourceCharset)) {
                        skipped += input.file.name
                        continue
                    }
                    val decoded = TextEncoding.decode(bytes, input.sourceCharset)
                    val body = TextEncoding.convertLineEndings(decoded.text, lineEnding)
                    if (files > 0 && separator.isNotEmpty()) writer.write(separator)
                    if (addHeaders) writer.append("===== ").append(input.file.name).append(" =====").append(lineEnding.chars)
                    writer.write(body)
                    if (!body.endsWith(lineEnding.chars)) writer.write(lineEnding.chars)
                    chars += body.length
                    files++
                }
                if (files == 0) throw IOException("No readable text inputs")
            }
        }
        return MergeResult(target, files, chars, skipped)
    }

    fun transcode(
        inputs: List<MergeInput>,
        outputDir: File,
        targetCharset: Charset,
        suffix: String = "",
    ): List<TranscodeResult> {
        require(suffix.none { it == '/' || it == '\\' || it == '\u0000' }) { "Invalid output suffix" }
        outputDir.mkdirs()
        return inputs.map { input ->
            try {
                val bytes = readBounded(input.file)
                if (binary(bytes, input.sourceCharset)) return@map TranscodeResult(input.file, null, 0, "binary")
                val decoded = TextEncoding.decode(bytes, input.sourceCharset)
                val name = input.file.nameWithoutExtension + suffix + "." + input.file.extension.ifEmpty { "txt" }
                val outFile = File(outputDir, uniqueName(outputDir, name))
                val encoded = TextEncoding.encode(decoded.text, targetCharset, bom = targetCharset == Charsets.UTF_8)
                LocalFileAccess.stagedWrite(outFile, replace = false) { it.write(encoded) }
                TranscodeResult(input.file, outFile, decoded.text.length.toLong(), null)
            } catch (e: Exception) {
                TranscodeResult(input.file, null, 0, e.message)
            }
        }
    }

    private fun uniqueName(dir: File, name: String): String {
        fun occupied(name: String): Boolean {
            val f = File(dir, name)
            return f.exists() || LocalFileAccess.isSymlink(f)
        }
        if (!occupied(name)) return name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var n = 2
        while (true) {
            val candidate = if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext"
            if (!occupied(candidate)) return candidate
            n++
        }
    }

    fun transcodeSuffix(targetCharset: Charset): String = "." + targetCharset.name().lowercase().replace("windows-", "win").replace("iso-8859-", "latin")
}

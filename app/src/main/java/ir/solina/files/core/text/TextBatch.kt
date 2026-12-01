// Batch C: text batch merge and charset transcode (stdlib only, java.nio.charset).
// Merge: several text files become one file, each decoded with its source
// charset (auto-detected when not given) and re-encoded in the target
// charset, with an optional header line per file and a separator between
// files. Transcode: each file is re-encoded into the target charset and
// written next to the output directory with a charset suffix.
package ir.solina.files.core.text

import java.io.File
import java.nio.charset.Charset

data class MergeInput(val file: File, val sourceCharset: Charset? = null)

data class MergeResult(val output: File, val files: Int, val chars: Long, val skipped: List<String>)

data class TranscodeResult(val input: File, val output: File?, val chars: Long, val error: String?)

object TextBatch {

    fun merge(
        inputs: List<MergeInput>,
        output: File,
        targetCharset: Charset = Charsets.UTF_8,
        separator: String = "",
        addHeaders: Boolean = true,
        lineEnding: LineEnding = LineEnding.LF,
    ): MergeResult {
        val skipped = ArrayList<String>()
        val out = StringBuilder()
        var chars = 0L
        var files = 0
        for ((index, input) in inputs.withIndex()) {
            val bytes = runCatching { input.file.readBytes() }.getOrElse {
                skipped += input.file.name
                continue
            }
            if (TextEncoding.looksBinary(bytes)) {
                skipped += input.file.name
                continue
            }
            if (index > 0 && separator.isNotEmpty()) out.append(separator)
            if (addHeaders) out.append("===== ").append(input.file.name).append(" =====").append(lineEnding.chars)
            val decoded = TextEncoding.decode(bytes, input.sourceCharset)
            val body = TextEncoding.convertLineEndings(decoded.text, lineEnding)
            out.append(body)
            if (!body.endsWith(lineEnding.chars)) out.append(lineEnding.chars)
            chars += body.length
            files++
        }
        output.parentFile?.mkdirs()
        output.writeBytes(TextEncoding.encode(out.toString(), targetCharset, bom = targetCharset == Charsets.UTF_8))
        return MergeResult(output, files, chars, skipped)
    }

    fun transcode(
        inputs: List<MergeInput>,
        outputDir: File,
        targetCharset: Charset,
        suffix: String = "",
    ): List<TranscodeResult> {
        outputDir.mkdirs()
        return inputs.map { input ->
            runCatching {
                val bytes = input.file.readBytes()
                if (TextEncoding.looksBinary(bytes)) {
                    return@map TranscodeResult(input.file, null, 0, "binary")
                }
                val decoded = TextEncoding.decode(bytes, input.sourceCharset)
                val name = input.file.nameWithoutExtension + suffix + "." + input.file.extension.ifEmpty { "txt" }
                val outFile = File(outputDir, uniqueName(outputDir, name))
                outFile.writeBytes(TextEncoding.encode(decoded.text, targetCharset, bom = targetCharset == Charsets.UTF_8))
                TranscodeResult(input.file, outFile, decoded.text.length.toLong(), null)
            }.getOrElse { e ->
                TranscodeResult(input.file, null, 0, e.message)
            }
        }
    }

    private fun uniqueName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var n = 2
        while (true) {
            val candidate = if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext"
            if (!File(dir, candidate).exists()) return candidate
            n++
        }
    }

    fun transcodeSuffix(targetCharset: Charset): String = "." + targetCharset.name().lowercase().replace("windows-", "win").replace("iso-8859-", "latin")
}

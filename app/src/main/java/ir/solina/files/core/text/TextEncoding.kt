package ir.solina.files.core.text

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

enum class LineEnding(val chars: String, val label: String) {
    LF("\n", "LF"),
    CRLF("\r\n", "CRLF"),
    CR("\r", "CR"),
}

data class DecodedText(
    val text: String,
    val charset: Charset,
    val bom: Boolean,
    val lineEnding: LineEnding,
)

object TextEncoding {

    private val UTF_16LE: Charset = Charsets.UTF_16LE
    private val UTF_16BE: Charset = Charsets.UTF_16BE

    val choices: List<Charset> = listOf(
        "UTF-8", "UTF-16LE", "UTF-16BE", "GBK", "GB18030", "Big5", "Shift_JIS", "EUC-JP", "EUC-KR",
        "windows-1256", "windows-1251", "windows-1252", "ISO-8859-1",
    ).mapNotNull { runCatching { Charset.forName(it) }.getOrNull() }.distinct()

    fun decode(bytes: ByteArray, charset: Charset? = null, native: Boolean = true): DecodedText {
        val (detected, bomLength) = if (charset != null) charset to bomLength(bytes, charset) else detect(bytes)
        val text = decodeBody(bytes, detected, bomLength, native)
        return DecodedText(text, detected, bomLength > 0, lineEnding(text))
    }

    private fun charsetId(charset: Charset): Int? = when (charset) {
        Charsets.UTF_8 -> 0
        UTF_16LE -> 1
        UTF_16BE -> 2
        Charsets.ISO_8859_1 -> 3
        else -> null
    }

    /** Raw body: does not remove a BOM from an interior editor page. */
    internal fun decodeBody(bytes: ByteArray, charset: Charset, offset: Int = 0, native: Boolean = true): String {
        require(offset in 0..bytes.size)
        val id = charsetId(charset)
        val size = bytes.size - offset
        if (native && id != null && size in 1024..16_000_000 && NativeTooling.enabled) {
            val raw = NativeTooling.bytes(NativeTooling.TEXT_DECODE,
                if (offset == 0) bytes else bytes.copyOfRange(offset, bytes.size), id)
            if (raw != null && raw.size % 2 == 0 && raw.size <= 16_000_000) {
                return NativeTooling.packet(raw).asCharBuffer().toString()
            }
        }
        return charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes, offset, size))
            .toString()
    }

    internal fun encodeBody(text: String, charset: Charset, native: Boolean = true): ByteArray {
        val id = charsetId(charset)
        if (native && id != null && text.length in 1024..8_000_000 && NativeTooling.enabled) {
            val input = ByteBuffer.allocate(text.length * 2).order(ByteOrder.LITTLE_ENDIAN)
            input.asCharBuffer().put(text)
            NativeTooling.bytes(NativeTooling.TEXT_ENCODE, input.array(), id)?.let { return it }
        }
        return text.toByteArray(charset)
    }

    fun detect(bytes: ByteArray): Pair<Charset, Int> {
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) return Charsets.UTF_8 to 3
        if (startsWith(bytes, 0xFF, 0xFE)) return UTF_16LE to 2
        if (startsWith(bytes, 0xFE, 0xFF)) return UTF_16BE to 2
        return if (isValidUtf8(bytes)) Charsets.UTF_8 to 0 else Charsets.ISO_8859_1 to 0
    }

    fun detectSample(bytes: ByteArray, complete: Boolean): Pair<Charset, Int> {
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) return Charsets.UTF_8 to 3
        if (startsWith(bytes, 0xFF, 0xFE)) return UTF_16LE to 2
        if (startsWith(bytes, 0xFE, 0xFF)) return UTF_16BE to 2
        val utf8 = if (complete) isValidUtf8(bytes) else isValidUtf8Prefix(bytes)
        return if (utf8) Charsets.UTF_8 to 0 else Charsets.ISO_8859_1 to 0
    }

    fun isValidUtf8Prefix(bytes: ByteArray): Boolean {
        if (bytes.size >= 1024) NativeTooling.bytes(NativeTooling.UTF8, bytes, 1)?.singleOrNull()?.let { return it.toInt() == 1 }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val out = java.nio.CharBuffer.allocate(8192)
        val input = ByteBuffer.wrap(bytes)
        while (true) {
            val r = decoder.decode(input, out, false)
            if (r.isError) return false
            if (r.isOverflow) { out.clear(); continue }
            return true
        }
    }

    fun isValidUtf8(bytes: ByteArray): Boolean {
        if (bytes.size >= 1024) NativeTooling.bytes(NativeTooling.UTF8, bytes)?.singleOrNull()?.let { return it.toInt() == 1 }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (_: CharacterCodingException) { false }
    }

    fun encode(text: String, charset: Charset, bom: Boolean, native: Boolean = true): ByteArray {
        val body = encodeBody(text, charset, native)
        if (!bom) return body
        val mark = when (charset) {
            Charsets.UTF_8 -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
            UTF_16LE -> byteArrayOf(0xFF.toByte(), 0xFE.toByte())
            UTF_16BE -> byteArrayOf(0xFE.toByte(), 0xFF.toByte())
            else -> return body
        }
        return mark + body
    }

    fun canEncode(text: String, charset: Charset): Boolean = charset.newEncoder().canEncode(text)

    fun lineEnding(text: String): LineEnding {
        NativeTooling.text(NativeTooling.LINE_ENDING, text)?.singleOrNull()?.code?.let { code ->
            LineEnding.entries.getOrNull(code)?.let { return it }
        }
        var crlf = 0
        var lf = 0
        var cr = 0
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '\r' -> if (i + 1 < text.length && text[i + 1] == '\n') { crlf++; i++ } else cr++
                '\n' -> lf++
            }
            i++
        }
        return when {
            crlf >= lf && crlf >= cr && crlf > 0 -> LineEnding.CRLF
            cr > lf -> LineEnding.CR
            else -> LineEnding.LF
        }
    }

    fun convertLineEndings(text: String, ending: LineEnding): String {
        NativeTooling.text(NativeTooling.CONVERT_ENDINGS, text, ending.ordinal)?.let { return it.concatToString() }
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when (c) {
                '\r' -> {
                    out.append(ending.chars)
                    if (i + 1 < text.length && text[i + 1] == '\n') i++
                }
                '\n' -> out.append(ending.chars)
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    fun looksBinary(bytes: ByteArray): Boolean {
        if (startsWith(bytes, 0xFF, 0xFE) || startsWith(bytes, 0xFE, 0xFF)) return false
        val n = minOf(bytes.size, 8192)
        for (i in 0 until n) if (bytes[i] == 0.toByte()) return true
        return false
    }

    fun bomLength(bytes: ByteArray, charset: Charset): Int = when (charset) {
        Charsets.UTF_8 -> if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) 3 else 0
        UTF_16LE -> if (startsWith(bytes, 0xFF, 0xFE)) 2 else 0
        UTF_16BE -> if (startsWith(bytes, 0xFE, 0xFF)) 2 else 0
        else -> 0
    }

    private fun startsWith(bytes: ByteArray, vararg prefix: Int): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it].toByte() }
}

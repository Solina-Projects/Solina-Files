package ir.solina.files.core.res

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Batch B1: decode binary Android XML (AXML) — the format AndroidManifest.xml
 * and every res/<name>.xml file inside an APK is stored in — back to readable XML
 * text. Pure Kotlin, no new dependency.
 *
 * Encoding back to binary AXML is the job of [AxmlCodec] (which already
 * existed); this decoder is its counterpart, so a manifest can be decoded,
 * edited as text and re-encoded.
 *
 * The decoder is intentionally forgiving: unknown chunks are skipped, and a
 * value whose type it does not know is rendered as its raw hex so the
 * document stays readable instead of failing the whole decode.
 */
object AxmlDecoder {

    private const val CHUNK_STRING_POOL = 0x0001
    private const val CHUNK_RESOURCE_MAP = 0x0180
    private const val CHUNK_START_NAMESPACE = 0x0100
    private const val CHUNK_END_NAMESPACE = 0x0101
    private const val CHUNK_START_ELEMENT = 0x0102
    private const val CHUNK_END_ELEMENT = 0x0103
    private const val CHUNK_CDATA = 0x0104

    private const val TYPE_NULL = 0
    private const val TYPE_REFERENCE = 1
    private const val TYPE_ATTRIBUTE = 2
    private const val TYPE_STRING = 3
    private const val TYPE_FLOAT = 4
    private const val TYPE_DIMENSION = 5
    private const val TYPE_FRACTION = 6
    private const val TYPE_INT_DEC = 16
    private const val TYPE_INT_HEX = 17
    private const val TYPE_INT_BOOLEAN = 18
    private const val TYPE_INT_COLOR_ARGB8 = 28
    private const val TYPE_INT_COLOR_RGB8 = 29
    private const val TYPE_INT_COLOR_ARGB4 = 30
    private const val TYPE_INT_COLOR_RGB4 = 31

    private val RADIX_MULTS = floatArrayOf(1f, 1f / 128f, 1f / 32768f, 1f / 8388608f)
    private val DIMENSION_UNITS = arrayOf("px", "dip", "sp", "pt", "in", "mm")

    fun decode(bytes: ByteArray): String {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(buf.remaining() >= 8) { "File too short for binary XML" }
        val magic = buf.int
        require(magic == 0x00080003) { "Not binary XML (bad magic 0x${magic.toString(16)})" }
        buf.int // file size
        val root = Node("document", null, null)
        val stack = ArrayDeque<Node>().apply { addLast(root) }
        var strings = emptyList<String>()
        val namespaces = LinkedHashMap<String, String>() // uri -> prefix
        while (buf.remaining() >= 8) {
            val chunkStart = buf.position()
            val type = buf.short.toInt() and 0xFFFF
            buf.short // header size
            val size = buf.int
            if (size < 8 || size > bytes.size - chunkStart) break
            val bodyEnd = chunkStart + size
            when (type) {
                CHUNK_STRING_POOL -> strings = readNativeStringPool(bytes, chunkStart, size) ?: readStringPool(buf, chunkStart)
                CHUNK_RESOURCE_MAP -> Unit // id map, not needed for text
                CHUNK_START_NAMESPACE -> {
                    buf.int // line number
                    buf.int // comment
                    val prefix = stringAt(strings, buf.int)
                    val uri = stringAt(strings, buf.int)
                    if (uri != null) namespaces[uri] = prefix ?: ""
                }
                CHUNK_END_NAMESPACE -> {
                    buf.int; buf.int; buf.int; buf.int
                }
                CHUNK_START_ELEMENT -> {
                    buf.int // line number
                    buf.int // comment
                    val ns = stringAt(strings, buf.int)
                    val name = stringAt(strings, buf.int) ?: "?"
                    buf.short // attributeStart
                    buf.short // attributeSize
                    val attrCount = buf.short.toInt() and 0xFFFF
                    buf.short // id index
                    buf.short // class index
                    buf.short // style index
                    val attrs = ArrayList<Attr>(attrCount)
                    repeat(attrCount) {
                        val aNs = stringAt(strings, buf.int)
                        val aName = stringAt(strings, buf.int) ?: "?"
                        val raw = buf.int
                        buf.short // value size (always 8)
                        buf.get() // res0
                        val dataType = buf.get().toInt() and 0xFF
                        val data = buf.int
                        val value = valueText(strings, raw, dataType, data)
                        attrs += Attr(aNs, aName, value)
                    }
                    val node = Node(name, ns, attrs)
                    stack.last().children += node
                    stack.addLast(node)
                }
                CHUNK_END_ELEMENT -> {
                    buf.int; buf.int
                    buf.int // ns
                    buf.int // name
                    if (stack.size > 1) stack.removeLast()
                }
                CHUNK_CDATA -> {
                    buf.int // line number
                    buf.int // comment
                    val raw = buf.int
                    buf.short // value size
                    buf.get()
                    val dataType = buf.get().toInt() and 0xFF
                    val data = buf.int
                    val text = valueText(strings, raw, dataType, data)
                    stack.last().children += Node("#text", null, null, text)
                }
                else -> Unit // unknown chunk: skip
            }
            buf.position(bodyEnd)
        }
        val out = StringBuilder()
        out.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        for (child in root.children) writeNode(child, namespaces, out, 0)
        return out.toString()
    }

    private class Node(
        val name: String,
        val ns: String?,
        val attrs: List<Attr>?,
        val text: String? = null,
    ) {
        val children = ArrayList<Node>()
    }

    private class Attr(val ns: String?, val name: String, val value: String)

    private fun writeNode(node: Node, namespaces: Map<String, String>, out: StringBuilder, depth: Int) {
        if (node.name == "#text") {
            out.append(escapeText(node.text ?: ""))
            return
        }
        val indent = "  ".repeat(depth)
        out.append(indent).append('<').append(qualifiedName(namespaces, node.ns, node.name))
        if (depth == 0) {
            for ((uri, prefix) in namespaces) {
                if (prefix.isEmpty()) out.append(" xmlns=\"").append(escapeAttr(uri)).append('"')
                else out.append(" xmlns:").append(prefix).append("=\"").append(escapeAttr(uri)).append('"')
            }
        }
        node.attrs?.forEach { attr ->
            out.append(' ').append(qualifiedName(namespaces, attr.ns, attr.name))
                .append("=\"").append(escapeAttr(attr.value)).append('"')
        }
        val content = node.children
        if (content.isEmpty()) {
            out.append(" />\n")
            return
        }
        if (content.size == 1 && content[0].name == "#text") {
            out.append('>').append(escapeText(content[0].text ?: "")).append("</")
                .append(qualifiedName(namespaces, node.ns, node.name)).append(">\n")
            return
        }
        out.append(">\n")
        for (child in content) writeNode(child, namespaces, out, depth + 1)
        out.append(indent).append("</").append(qualifiedName(namespaces, node.ns, node.name)).append(">\n")
    }

    private fun qualifiedName(namespaces: Map<String, String>, ns: String?, name: String): String {
        if (ns == null) return name
        val prefix = namespaces[ns] ?: return name
        return if (prefix.isEmpty()) name else "$prefix:$name"
    }

    private fun readNativeStringPool(bytes: ByteArray, start: Int, size: Int): List<String>? {
        val raw = NativeTooling.bytes(NativeTooling.AXML_POOL, bytes, start, size) ?: return null
        return runCatching {
            val p = NativeTooling.packet(raw)
            val charset = when (p.int) { 0 -> Charsets.UTF_16LE; 1 -> Charsets.UTF_8; else -> error("Invalid string pool encoding") }
            require(p.remaining() % 8 == 0 && p.remaining() / 8 <= 200_000)
            List(p.remaining() / 8) {
                if (charset == Charsets.UTF_8) NativeTooling.sourceText(bytes, p, charset)
                else {
                    val at = p.int
                    val len = p.int
                    require(at >= 0 && len >= 0 && len % 2 == 0 && at <= bytes.size && len <= bytes.size - at)
                    // Match old readPoolString exactly, including unpaired UTF-16 units.
                    CharArray(len / 2) { i ->
                        ((bytes[at + i * 2].toInt() and 255) or ((bytes[at + i * 2 + 1].toInt() and 255) shl 8)).toChar()
                    }.concatToString()
                }
            }
        }.getOrNull()
    }

    private fun readStringPool(buf: ByteBuffer, chunkStart: Int): List<String> {
        val stringCount = buf.int
        require(stringCount in 0..200_000) { "Binary XML string pool limit" }
        buf.int // style count
        val flags = buf.int
        val stringsStart = buf.int
        buf.int // styles start
        val utf8 = (flags and 0x100) != 0
        val offsets = IntArray(stringCount) { if (buf.remaining() >= 4) buf.int else 0 }
        val base = chunkStart + stringsStart
        val out = ArrayList<String>(stringCount)
        for (i in 0 until stringCount) {
            out += runCatching {
                val start = base + offsets[i]
                if (start < 0 || start >= buf.capacity()) "" else readPoolString(buf, start, utf8)
            }.getOrDefault("")
        }
        return out
    }

    private fun readPoolString(buf: ByteBuffer, start: Int, utf8: Boolean): String {
        val saved = buf.position()
        try {
            buf.position(start)
            return if (utf8) {
                var len = buf.get().toInt() and 0xFF
                if (len and 0x80 != 0) len = ((len and 0x7F) shl 8) or (buf.get().toInt() and 0xFF)
                var byteLen = buf.get().toInt() and 0xFF
                if (byteLen and 0x80 != 0) byteLen = ((byteLen and 0x7F) shl 8) or (buf.get().toInt() and 0xFF)
                val bytes = ByteArray(byteLen.coerceAtMost(buf.remaining()))
                buf.get(bytes)
                String(bytes, Charsets.UTF_8)
            } else {
                var len = buf.short.toInt() and 0xFFFF
                if (len and 0x8000 != 0) len = ((len and 0x7FFF) shl 16) or (buf.short.toInt() and 0xFFFF)
                val chars = CharArray(len.coerceAtMost(buf.remaining() / 2))
                for (i in chars.indices) chars[i] = buf.char
                String(chars)
            }
        } finally {
            buf.position(saved)
        }
    }

    private fun stringAt(strings: List<String>, index: Int): String? =
        if (index in strings.indices) strings[index] else null

    private fun valueText(strings: List<String>, raw: Int, dataType: Int, data: Int): String {
        return when (dataType) {
            TYPE_STRING -> stringAt(strings, data) ?: ""
            TYPE_REFERENCE -> String.format("@0x%08x", data)
            TYPE_ATTRIBUTE -> String.format("?0x%08x", data)
            TYPE_FLOAT -> trimFloat(java.lang.Float.intBitsToFloat(data))
            TYPE_DIMENSION -> complexToString(data, DIMENSION_UNITS, isFraction = false)
            TYPE_FRACTION -> complexToString(data, arrayOf("%", "%p"), isFraction = true)
            TYPE_INT_DEC -> data.toString()
            TYPE_INT_HEX -> "0x" + data.toString(16)
            TYPE_INT_BOOLEAN -> if (data != 0) "true" else "false"
            TYPE_INT_COLOR_ARGB8, TYPE_INT_COLOR_RGB8, TYPE_INT_COLOR_ARGB4, TYPE_INT_COLOR_RGB4 ->
                String.format("#%08x", data)
            TYPE_NULL -> if (raw >= 0) stringAt(strings, raw) ?: "" else ""
            else -> if (raw >= 0) stringAt(strings, raw) ?: "0x" + data.toString(16)
            else "0x" + data.toString(16)
        }
    }

    private fun complexToString(data: Int, units: Array<String>, isFraction: Boolean): String {
        val mantissa = data and -256 // top 24 bits
        val radix = (data shr 4) and 0x3
        val value = mantissa * RADIX_MULTS[radix]
        val unit = units.getOrNull(data and 0xF) ?: ""
        return trimFloat(value) + unit
    }

    private fun trimFloat(v: Float): String {
        val s = v.toString()
        return if (s.endsWith(".0")) s.dropLast(2) else s
    }

    private fun escapeAttr(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\n' -> append("&#10;")
            '\r' -> append("&#13;")
            '\t' -> append("&#9;")
            else -> append(c)
        }
    }

    private fun escapeText(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(c)
        }
    }
}

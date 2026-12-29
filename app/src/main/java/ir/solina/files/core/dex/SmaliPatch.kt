package ir.solina.files.core.dex

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Batch B2 — line-based smali helpers shared by the APK patch tools.
//
// Everything here is plain text surgery on baksmali output: no dex
// structure is changed by hand, so a bad edit can only drop that one
// class (the caller keeps the original and logs a warning) instead of
// corrupting the whole dex.

object SmaliPatch {

    data class SmaliMethod(
        val headerIndex: Int,
        val endIndex: Int,
        val name: String,
        val returnType: String,
        val isStatic: Boolean,
        val params: String,
        val localsIndex: Int,
        val localsKind: String,
        val localsCount: Int,
    ) {
        // Set by the native batch parser (which already computed
        // paramSlots); null for methods parsed by the Kotlin path.
        internal var nativeNewLocalBase: Int? = null

        // Index of the first free local register after the locals or
        // registers count is bumped. For .locals it is the old count;
        // for .registers the params sit at the end, so the first free
        // local is count minus the parameter slots.
        fun newLocalBase(): Int = nativeNewLocalBase ?: when (localsKind) {
            ".locals" -> localsCount
            ".registers" -> localsCount - paramSlots(params, isStatic)
            else -> -1
        }
    }

    private val METHOD_NAME = Regex("""^\.method\s+(?:\S+\s+)*(\S+)\(""")
    private val LOCALS_LINE = Regex("""^\s*\.(locals|registers)\s+(\d+)\s*$""")

    // Native smali-patch engine (toolBytes op 101). Null from the engine
    // always means "run the Kotlin code", so every Kotlin quirk the engine
    // does not reproduce stays exact. Text crosses as UTF-16LE code units.
    private const val MODE_PARSE_METHODS = 0
    private const val MODE_PARAM_SLOTS = 1
    private const val MODE_DECODE_STRING = 2
    private const val MODE_HEX_ENCODE = 3

    private fun unitsPacket(text: String): ByteArray {
        val packet = ByteArray(text.length * 2)
        for (i in text.indices) {
            val unit = text[i].code
            packet[i * 2] = unit.toByte()
            packet[i * 2 + 1] = (unit ushr 8).toByte()
        }
        return packet
    }

    private fun stringFromUnits(packet: ByteBuffer, length: Int): String {
        val chars = CharArray(length)
        for (i in 0 until length) chars[i] = packet.short.toInt().toChar()
        return String(chars)
    }

    private fun nativeParseMethods(lines: List<String>): List<SmaliMethod>? {
        if (lines.size > 2_000_000) return null
        var totalUnits = 0L
        for (line in lines) totalUnits += line.length
        if (totalUnits < 4096 || totalUnits > 8_000_000) return null
        val input = ByteBuffer.allocate(4 + lines.size * 4 + (totalUnits * 2).toInt())
            .order(ByteOrder.LITTLE_ENDIAN)
        input.putInt(lines.size)
        for (line in lines) {
            input.putInt(line.length)
            for (c in line) input.putShort(c.code.toShort())
        }
        val out = NativeTooling.bytes(NativeTooling.SMALI_PATCH, input.array(), MODE_PARSE_METHODS)
            ?: return null
        return try {
            val packet = NativeTooling.packet(out)
            val count = packet.int
            require(count in 0..500_000)
            val methods = ArrayList<SmaliMethod>(count)
            repeat(count) {
                val headerIndex = packet.int
                val endIndex = packet.int
                val localsIndex = packet.int
                val localsCount = packet.int
                packet.int // paramSlots, already folded into newLocalBase
                val newLocalBase = packet.int
                val isStatic = packet.get().toInt()
                val localsKind = packet.get().toInt()
                require(headerIndex in lines.indices && endIndex in headerIndex + 1 until lines.size)
                require(localsIndex == -1 || localsIndex in headerIndex + 1 until endIndex)
                require(isStatic == 0 || isStatic == 1)
                val nameLength = packet.int
                require(nameLength in 0..lines[headerIndex].length)
                val name = stringFromUnits(packet, nameLength)
                val returnLength = packet.int
                require(returnLength in 0..lines[headerIndex].length)
                val returnType = stringFromUnits(packet, returnLength)
                val paramsLength = packet.int
                require(paramsLength in 0..lines[headerIndex].length)
                val params = stringFromUnits(packet, paramsLength)
                val method = SmaliMethod(
                    headerIndex = headerIndex,
                    endIndex = endIndex,
                    name = name,
                    returnType = returnType,
                    isStatic = isStatic == 1,
                    params = params,
                    localsIndex = localsIndex,
                    localsKind = when (localsKind) {
                        0 -> ""
                        1 -> ".locals"
                        2 -> ".registers"
                        else -> throw IllegalArgumentException("localsKind $localsKind")
                    },
                    localsCount = localsCount,
                )
                method.nativeNewLocalBase = newLocalBase
                methods += method
            }
            require(!packet.hasRemaining())
            methods
        } catch (_: Exception) {
            null
        }
    }

    fun parseMethods(lines: List<String>): List<SmaliMethod> {
        nativeParseMethods(lines)?.let { return it }
        val out = ArrayList<SmaliMethod>()
        var i = 0
        while (i < lines.size) {
            val header = lines[i].trim()
            if (!header.startsWith(".method ")) {
                i++
                continue
            }
            var end = -1
            var j = i + 1
            while (j < lines.size) {
                if (lines[j].trim() == ".end method") {
                    end = j
                    break
                }
                j++
            }
            if (end < 0) break
            val name = METHOD_NAME.find(header)?.groupValues?.getOrNull(1) ?: ""
            val returnType = header.substringAfterLast(')', "").trim()
            val params = header.substringAfter('(', "").substringBeforeLast(')', "")
            var localsIndex = -1
            var localsKind = ""
            var localsCount = 0
            for (k in i + 1 until end) {
                val m = LOCALS_LINE.find(lines[k])
                if (m != null) {
                    localsIndex = k
                    localsKind = "." + m.groupValues[1]
                    localsCount = m.groupValues[2].toIntOrNull() ?: 0
                    break
                }
            }
            out += SmaliMethod(
                headerIndex = i,
                endIndex = end,
                name = name,
                returnType = returnType,
                isStatic = Regex("""\bstatic\b""").containsMatchIn(header),
                params = params,
                localsIndex = localsIndex,
                localsKind = localsKind,
                localsCount = localsCount,
            )
            i = end + 1
        }
        return out
    }

    // Rebuilds [lines] by applying [edit] to each method body, from the
    // last method to the first so line indices stay valid. [edit] gets
    // the method and a mutable copy of its body lines (everything
    // between .method and .end method, so the .locals line is inside)
    // and returns the replacement body, or null to keep it unchanged.
    // Returns the number of methods changed.
    fun rewriteMethods(lines: List<String>, edit: (SmaliMethod, MutableList<String>) -> List<String>?): List<String> {
        val out = lines.toMutableList()
        var changed = 0
        for (m in parseMethods(lines).asReversed()) {
            val body = out.subList(m.headerIndex + 1, m.endIndex).toMutableList()
            val replacement = edit(m, body) ?: continue
            out.subList(m.headerIndex + 1, m.endIndex).clear()
            out.addAll(m.headerIndex + 1, replacement)
            changed++
        }
        return out
    }

    // Bumps the .locals/.registers count of [method] inside [body] by
    // [extra] and returns the first new local register index, or -1
    // when the method has no locals directive at all.
    fun bumpLocals(body: MutableList<String>, method: SmaliMethod, extra: Int): Int {
        if (method.localsIndex < 0) return -1
        val at = method.localsIndex - (method.headerIndex + 1)
        if (at < 0 || at >= body.size) return -1
        body[at] = body[at].replaceFirst(Regex("""\d+"""), (method.localsCount + extra).toString())
        return method.newLocalBase()
    }

    // Parameter slots of a method descriptor: long and double take two,
    // everything else one, plus one for `this` on instance methods.
    fun paramSlots(params: String, isStatic: Boolean): Int {
        if (params.length >= 1024) {
            NativeTooling.bytes(
                NativeTooling.SMALI_PATCH, unitsPacket(params), MODE_PARAM_SLOTS,
                if (isStatic) 1 else 0,
            )?.let { out ->
                if (out.size == 4) return NativeTooling.packet(out).int
            }
        }
        var slots = if (isStatic) 0 else 1
        var i = 0
        while (i < params.length) {
            when (val c = params[i]) {
                'L' -> {
                    val end = params.indexOf(';', i)
                    if (end < 0) return slots + 1
                    i = end + 1
                    slots++
                }
                '[' -> {
                    var j = i
                    while (j < params.length && params[j] == '[') j++
                    if (j < params.length && params[j] == 'L') {
                        val end = params.indexOf(';', j)
                        i = if (end < 0) params.length else end + 1
                    } else {
                        i = j + 1
                    }
                    slots++
                }
                'J', 'D' -> {
                    i++
                    slots += 2
                }
                else -> {
                    i++
                    slots++
                }
            }
        }
        return slots
    }

    // Decodes a smali string literal body (without the surrounding
    // quotes) into the real string: handles \\ \" \n \r \t \b \f \' and
    // \uXXXX escapes.
    fun decodeSmaliString(escaped: String): String {
        if (!escaped.contains('\\')) return escaped
        if (escaped.length >= 1024) {
            NativeTooling.bytes(NativeTooling.SMALI_PATCH, unitsPacket(escaped), MODE_DECODE_STRING)
                ?.let { out ->
                    if (out.size % 2 == 0) {
                        return stringFromUnits(NativeTooling.packet(out), out.size / 2)
                    }
                }
        }
        val out = StringBuilder(escaped.length)
        var i = 0
        while (i < escaped.length) {
            val c = escaped[i]
            if (c != '\\' || i + 1 >= escaped.length) {
                out.append(c)
                i++
                continue
            }
            when (val e = escaped[i + 1]) {
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'b' -> out.append('\b')
                'f' -> out.append('\u000C')
                '\'' -> out.append('\'')
                '"' -> out.append('"')
                '\\' -> out.append('\\')
                'u' -> {
                    val hex = escaped.substring(i + 2, minOf(i + 6, escaped.length))
                    out.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                    i += hex.length
                }
                else -> out.append(e)
            }
            i += 2
        }
        return out.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()

    fun hexEncode(bytes: ByteArray): String {
        if (bytes.size >= 1024) {
            NativeTooling.bytes(NativeTooling.SMALI_PATCH, bytes, MODE_HEX_ENCODE)?.let {
                return String(it, Charsets.US_ASCII)
            }
        }
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4])
            out.append(HEX[v and 0x0F])
        }
        return out.toString()
    }
}

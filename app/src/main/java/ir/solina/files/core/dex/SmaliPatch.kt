package ir.solina.files.core.dex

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
        // Index of the first free local register after the locals or
        // registers count is bumped. For .locals it is the old count;
        // for .registers the params sit at the end, so the first free
        // local is count minus the parameter slots.
        fun newLocalBase(): Int = when (localsKind) {
            ".locals" -> localsCount
            ".registers" -> localsCount - paramSlots(params, isStatic)
            else -> -1
        }
    }

    private val METHOD_NAME = Regex("""^\.method\s+(?:\S+\s+)*(\S+)\(""")
    private val LOCALS_LINE = Regex("""^\s*\.(locals|registers)\s+(\d+)\s*$""")

    fun parseMethods(lines: List<String>): List<SmaliMethod> {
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
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4])
            out.append(HEX[v and 0x0F])
        }
        return out.toString()
    }
}

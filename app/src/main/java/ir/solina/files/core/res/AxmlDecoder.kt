package ir.solina.files.core.res

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded binary XML scan with native event planning and scoped text rendering. */
object AxmlDecoder {
    private const val MAX_ROWS = 200_000
    private const val MAX_TEXT = 32 * 1024 * 1024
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

    private val RADIX_MULTS = floatArrayOf(1f / 256f, 1f / 32768f, 1f / 8388608f, 1f / 2147483648f)
    private val DIMENSION_UNITS = arrayOf("px", "dip", "sp", "pt", "in", "mm")

    private data class Event(val kind: Int, val body: Int, val end: Int, val attr: Int, val count: Int, val stride: Int)
    private data class Scan(val pool: Int, val poolSize: Int, val events: List<Event>)
    private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 65535
    private fun nativeScan(bytes: ByteArray): Scan? {
        val raw = NativeTooling.bytes(NativeTooling.AXML_EVENTS, bytes) ?: return null
        return runCatching {
            val p = NativeTooling.packet(raw)
            val pool = p.int; val size = p.int; val n = p.int
            require(pool >= 0 && size >= 28 && pool <= bytes.size - size && n in 1..MAX_ROWS && p.remaining() == n * 24)
            var budget = n
            val events = List(n) {
                val e = Event(p.int, p.int, p.int, p.int, p.int, p.int)
                require(e.kind in 0x100..0x104 && e.body >= 0 && e.end <= bytes.size && e.end - e.body >= 8)
                require(e.count in 0..65535)
                if (e.kind == 0x102) require(e.stride >= 20 && e.attr >= e.body + 20 && e.attr.toLong() + e.count.toLong() * e.stride <= e.end)
                budget += e.count; require(budget <= MAX_ROWS)
                e
            }
            Scan(pool, size, events)
        }.getOrNull()
    }

    private fun scanJvm(b: ByteBuffer): Scan {
        require(b.capacity() >= 8 && b.u16(0) == 3)
        var at = b.u16(2); val limit = b.getInt(4)
        require(at in 8..limit && limit <= b.capacity())
        var pool = -1; var poolSize = 0; var budget = 0
        val events = ArrayList<Event>()
        while (at < limit) {
            require(limit - at >= 8)
            val kind = b.u16(at); val hs = b.u16(at + 2); val size = b.getInt(at + 4)
            require(hs >= 8 && size >= hs && size <= limit - at)
            val end = at + size; val body = at + hs
            when (kind) {
                1 -> { require(pool < 0 && events.isEmpty()); pool = at; poolSize = size }
                0x180 -> require(pool >= 0 && (size - hs) % 4 == 0)
                in 0x100..0x104 -> {
                    require(pool >= 0 && hs >= 16)
                    val min = if (kind == 0x102) 20 else if (kind == 0x104) 12 else 8
                    require(end - body >= min)
                    var attr = 0; var count = 0; var stride = 0
                    if (kind == 0x102) {
                        val start = b.u16(body + 8); stride = b.u16(body + 10); count = b.u16(body + 12)
                        require(start >= 20 && stride >= 20 && body.toLong() + start + count.toLong() * stride <= end)
                        attr = body + start
                    }
                    budget += 1 + count; require(budget <= MAX_ROWS)
                    events += Event(kind, body, end, attr, count, stride)
                }
            }
            at = end
        }
        require(pool >= 0)
        return Scan(pool, poolSize, events)
    }

    /** String pool offsets are bounded within the pool, including terminators and expansion. */
    private fun strings(bytes: ByteArray, b: ByteBuffer, scan: Scan, native: Boolean): List<String> {
        val start = scan.pool; val size = scan.poolSize
        require(size >= 28 && b.u16(start) == 1 && b.u16(start + 2) == 28)
        val count = b.getInt(start + 8); val styles = b.getInt(start + 12)
        val utf8 = b.getInt(start + 16) and 0x100 != 0
        val base = b.getInt(start + 20); val styleAt = b.getInt(start + 24)
        val limit = if (styleAt == 0) size else styleAt
        require(count in 0..MAX_ROWS && styles in 0..MAX_ROWS && base >= 28L + (count.toLong() + styles) * 4 && base <= limit && limit <= size)
        val ranges = if (native) NativeTooling.bytes(NativeTooling.AXML_POOL, bytes, start, size)?.let { NativeTooling.packet(it) } else null
        if (ranges != null) require(ranges.int == (if (utf8) 1 else 0))
        var total = 0L
        return List(count) { i ->
            var at: Int
            val len: Int
            if (ranges != null) {
                at = ranges.int; len = ranges.int
            } else {
                val relative = b.getInt(start + 28 + i * 4)
                require(relative >= 0 && relative < limit - base)
                at = start + base + relative
                fun len8(): Int {
                    require(at < start + limit)
                    val a = b.get(at++).toInt() and 255
                    if (a < 128) return a
                    require(at < start + limit)
                    return ((a and 127) shl 8) or (b.get(at++).toInt() and 255)
                }
                if (utf8) { len8(); len = len8() } else {
                    require(at <= start + limit - 2)
                    var n = b.u16(at); at += 2
                    if (n and 0x8000 != 0) {
                        require(at <= start + limit - 2)
                        n = ((n and 0x7fff) shl 16) or b.u16(at); at += 2
                    }
                    require(n <= MAX_TEXT / 2); len = n * 2
                }
            }
            val term = if (utf8) 1 else 2
            require(at >= start + base && len >= 0 && at.toLong() + len + term <= start + limit)
            repeat(term) { require(bytes[at + len + it] == 0.toByte()) }
            total += len; require(total <= MAX_TEXT)
            if (utf8) String(bytes, at, len, Charsets.UTF_8)
            else {
                require(len % 2 == 0)
                CharArray(len / 2) { b.getChar(at + it * 2) }.concatToString()
            }
        }.also { require(ranges == null || !ranges.hasRemaining()) }
    }

    private data class Ns(val prefix: Int, val uri: Int, val depth: Int)
    private class Node(val ns: Int, val name: Int, val qname: String, val attrs: List<Pair<String,String>>, val declarations: List<Pair<String,String>>, val text: String? = null) {
        val children = ArrayList<Node>()
    }

    fun decode(bytes: ByteArray, native: Boolean = true): String {
        require(bytes.size <= MAX_TEXT)
        if (native) NativeTooling.bytes(80, bytes)?.let { return it.toString(Charsets.UTF_8) }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val scan = (if (native) nativeScan(bytes) else null) ?: scanJvm(b)
        val strings = strings(bytes, b, scan, native)
        fun index(i: Int, optional: Boolean = false): Int {
            require(i in strings.indices || optional && i == -1)
            return i
        }
        val stack = ArrayDeque<Node>()
        val active = ArrayList<Ns>()
        val pending = ArrayList<Ns>()
        var root: Node? = null
        var expanded = 0L
        fun charge(s: String): String { expanded += s.length; require(expanded <= MAX_TEXT); return s }
        fun prefix(n: Ns) = if (n.prefix == -1) "" else strings[n.prefix]
        fun qname(ns: Int, name: Int, attr: Boolean = false): String {
            val local = strings[index(name)]
            require(local.isNotEmpty())
            if (index(ns, true) == -1) return charge(local)
            val seen = HashSet<String>()
            val found = active.asReversed().firstOrNull { n ->
                val p = prefix(n)
                seen.add(p) && strings[n.uri] == strings[ns] && (!attr || p.isNotEmpty())
            } ?: error("Unbound XML namespace")
            val p = prefix(found)
            return charge(if (p.isEmpty()) local else "$p:$local")
        }
        fun typed(raw: Int, at: Int, end: Int): String {
            index(raw, true)
            require(end - at >= 8 && b.u16(at) in 8..(end - at) && b.get(at + 2) == 0.toByte())
            val type = b.get(at + 3).toInt() and 255
            val data = b.getInt(at + 4)
            if (type == TYPE_STRING) index(data)
            return charge(valueText(strings, raw, type, data))
        }
        for (e in scan.events) {
            val a = b.getInt(e.body)
            val c = b.getInt(e.body + 4)
            when (e.kind) {
                0x100 -> {
                    require(active.size < 512)
                    val n = Ns(index(a, true), index(c), stack.size)
                    active += n; pending += n
                }
                0x101 -> {
                    require(pending.isEmpty() && active.removeLastOrNull() == Ns(index(a,true), index(c), stack.size))
                }
                0x102 -> {
                    require(stack.size < 128 && pending.all { it.depth == stack.size })
                    val q = qname(a, c)
                    val declarations = pending.map { charge(prefix(it)) to charge(strings[it.uri]) }
                    require(declarations.map { it.first }.distinct().size == declarations.size)
                    pending.clear()
                    val attrs = List(e.count) { i ->
                        val at = e.attr + i * e.stride
                        qname(b.getInt(at), b.getInt(at + 4), true) to typed(b.getInt(at + 8), at + 12, at + e.stride)
                    }
                    require(attrs.map { it.first }.distinct().size == attrs.size)
                    val node = Node(a, c, q, attrs, declarations)
                    if (stack.isEmpty()) { require(root == null); root = node } else stack.last().children += node
                    stack.addLast(node)
                }
                0x103 -> {
                    require(pending.isEmpty())
                    val n = stack.removeLast()
                    require(n.ns == a && n.name == c)
                }
                0x104 -> {
                    require(pending.isEmpty() && stack.isNotEmpty())
                    stack.last().children += Node(-1,-1,"",emptyList(),emptyList(), typed(a,e.body+4,e.end))
                }
            }
        }
        require(stack.isEmpty() && active.isEmpty() && pending.isEmpty())
        val out = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        writeNode(requireNotNull(root), out, 0, true)
        return out.toString()
    }

    private fun writeNode(node: Node, out: StringBuilder, depth: Int, pretty: Boolean) {
        require(out.length <= MAX_TEXT)
        if (node.text != null) { out.append(escapeText(node.text)); return }
        val indent = if (pretty) "  ".repeat(depth) else ""
        out.append(indent).append('<').append(node.qname)
        node.declarations.forEach { (p,u) ->
            out.append(" xmlns"); if (p.isNotEmpty()) out.append(':').append(p)
            out.append("=\"").append(escapeAttr(u)).append('"')
        }
        node.attrs.forEach { (name,value) -> out.append(' ').append(name).append("=\"").append(escapeAttr(value)).append('"') }
        if (node.children.isEmpty()) out.append(" />")
        else {
            val nestedPretty = pretty && node.children.none { it.text != null }
            out.append('>'); if (nestedPretty) out.append('\n')
            for (child in node.children) writeNode(child,out,depth+1,nestedPretty)
            if (nestedPretty) out.append(indent)
            out.append("</").append(node.qname).append('>')
        }
        if (pretty) out.append('\n')
        require(out.length <= MAX_TEXT)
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
            TYPE_INT_HEX -> "0x" + data.toUInt().toString(16)
            TYPE_INT_BOOLEAN -> if (data != 0) "true" else "false"
            TYPE_INT_COLOR_ARGB8, TYPE_INT_COLOR_RGB8, TYPE_INT_COLOR_ARGB4, TYPE_INT_COLOR_RGB4 ->
                String.format("#%08x", data)
            TYPE_NULL -> if (raw >= 0) stringAt(strings, raw) ?: "" else ""
            else -> if (raw >= 0) stringAt(strings, raw) ?: "0x" + data.toUInt().toString(16)
            else "0x" + data.toUInt().toString(16)
        }
    }

    private fun complexToString(data: Int, units: Array<String>, isFraction: Boolean): String {
        val mantissa = data and -256 // top 24 bits
        val radix = (data shr 4) and 0x3
        val value = mantissa * RADIX_MULTS[radix] * if (isFraction) 100 else 1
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

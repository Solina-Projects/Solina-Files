package ir.solina.files.core.pdf

import ir.solina.files.core.nativebridge.NativeTooling
import java.io.ByteArrayOutputStream

/** The tagged tree never contains file offsets or Android handles. */
internal object PdfNativeObjects {
    private const val MAX_NODES = 32_768
    private const val MAX_PACKET = 1024 * 1024
    private const val MAX_DEPTH = 200
    data class Parsed(val value: PdfObject, val consumed: Int)

    fun parse(window: ByteArray, eof: Boolean): Parsed? {
        val raw = NativeTooling.bytes(NativeTooling.PDF_OBJECT, window, if (eof) 1 else 0) ?: return null
        return decode(raw, window.size)
    }

    internal fun decode(raw: ByteArray, windowSize: Int): Parsed? = runCatching {
        require(raw.size <= MAX_PACKET)
        val p = NativeTooling.packet(raw)
        val consumed = p.int
        require(consumed in 0..windowSize)
        var budget = MAX_NODES
        fun sized(): ByteArray {
            val n = p.int
            require(n in 0..p.remaining())
            return ByteArray(n).also { p.get(it) }
        }
        fun count(): Int = p.int.also { require(it in 0..budget && it <= p.remaining()) }
        fun obj(depth: Int): PdfObject {
            require(depth <= MAX_DEPTH && budget-- > 0)
            return when (p.get().toInt()) {
                0 -> PdfNull
                1 -> PdfBoolean(false)
                2 -> PdfBoolean(true)
                3 -> PdfNumber(String(sized(), Charsets.ISO_8859_1))
                4 -> PdfName(String(sized(), Charsets.ISO_8859_1))
                5 -> PdfString(sized(), false)
                6 -> PdfString(sized(), true)
                7 -> PdfReference(p.int, p.int)
                8 -> PdfArray(MutableList(count()) { obj(depth + 1) })
                9 -> PdfDictionary().apply {
                    repeat(count()) {
                        val key = String(sized(), Charsets.ISO_8859_1)
                        this[key] = obj(depth + 1)
                    }
                }
                else -> error("Invalid PDF object packet")
            }
        }
        val value = obj(0)
        require(!p.hasRemaining())
        Parsed(value, consumed)
    }.getOrNull()

    fun render(value: PdfObject): ByteArray? {
        if (!NativeTooling.enabled) return null
        val packet = encode(value) ?: return null
        return NativeTooling.bytes(NativeTooling.PDF_RENDER, packet)
    }

    /** Assignments happen in original first-visit order. Resolution and
     * allocation are still owned by the caller, not by the native parser. */
    fun remapReferences(value: PdfObject, resolve: (Int) -> PdfObject): PdfObject? {
        if (!NativeTooling.enabled) return null
        val tree = encode(value) ?: return null
        val refs = NativeTooling.bytes(NativeTooling.PDF_REFERENCES, tree) ?: return null
        val ids = runCatching {
            val p = NativeTooling.packet(refs)
            val count = p.int
            require(count in 0..MAX_NODES && p.remaining() == count * 4)
            IntArray(count) { p.int }.also { require(it.toSet().size == count) }
        }.getOrNull() ?: return null
        val packet = java.nio.ByteBuffer.allocate(4 + ids.size * 8 + tree.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        packet.putInt(ids.size)
        for (old in ids) {
            val mapped = when (val v = resolve(old)) {
                PdfNull -> -1
                is PdfReference -> {
                    require(v.number > 0 && v.generation == 0)
                    v.number
                }
                else -> return null
            }
            packet.putInt(old).putInt(mapped)
        }
        packet.put(tree)
        val raw = NativeTooling.bytes(NativeTooling.PDF_REMAP, packet.array()) ?: return null
        return decode(raw,0)?.value
    }

    internal fun encode(value: PdfObject): ByteArray? = runCatching {
        val out = ByteArrayOutputStream()
        var budget = MAX_NODES
        fun checkRoom(n: Int) { require(n >= 0 && n <= MAX_PACKET - out.size()) }
        fun byte(n: Int) { checkRoom(1); out.write(n) }
        fun int(n: Int) {
            checkRoom(4)
            repeat(4) { out.write(n ushr (it * 8) and 255) }
        }
        fun sized(bytes: ByteArray) {
            int(bytes.size); checkRoom(bytes.size); out.write(bytes)
        }
        fun latin1(text: String) {
            require(text.length <= MAX_PACKET - out.size() && text.all { it.code <= 255 })
            sized(text.toByteArray(Charsets.ISO_8859_1))
        }
        fun obj(v: PdfObject, depth: Int) {
            require(depth <= MAX_DEPTH && budget-- > 0)
            when (v) {
                PdfNull -> byte(0)
                is PdfBoolean -> byte(if (v.value) 2 else 1)
                is PdfNumber -> { byte(3); latin1(v.text) }
                is PdfName -> { byte(4); latin1(v.name) }
                is PdfString -> { byte(if (v.hex) 6 else 5); sized(v.bytes) }
                is PdfReference -> { byte(7); int(v.number); int(v.generation) }
                is PdfArray -> {
                    byte(8); require(v.items.size <= budget); int(v.items.size)
                    v.items.forEach { obj(it, depth + 1) }
                }
                is PdfDictionary -> {
                    byte(9); require(v.entries.size <= budget); int(v.entries.size)
                    v.entries.forEach { (k, item) -> latin1(k); obj(item, depth + 1) }
                }
                is PdfStream -> obj(v.dictionary, depth + 1)
            }
        }
        obj(value, 0)
        out.toByteArray()
    }.getOrNull()
}

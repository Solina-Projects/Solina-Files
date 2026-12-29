package ir.solina.files.core.pdf

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import java.io.Closeable
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.NativeTooling

data class PdfPage(val ref: PdfReference, val dictionary: PdfDictionary)

class PdfFile private constructor(private val source: PdfSource, val version: String, private val password: String, private val native: Boolean) : Closeable {

    private sealed interface Entry {
        data class InFile(val offset: Long, val generation: Int) : Entry
        data class InStream(val stream: Int, val index: Int) : Entry
        data object Free : Entry
    }

    private class ObjectStream(val numbers: IntArray, val offsets: IntArray, val data: ByteArray, val first: Int)

    private class BadOffset : Exception()

    private val entries = HashMap<Int, Entry>()
    private val cache = HashMap<Int, PdfObject>()
    private val objectStreams = HashMap<Int, ObjectStream>()
    private val loading = HashSet<Int>()
    private var repaired = false

    var trailer: PdfDictionary = PdfDictionary()
        private set
    var security: PdfSecurity? = null
        private set
    private var encryptNumber: Int? = null

    val catalogNumber: Int? get() = (trailer["Root"] as? PdfReference)?.number

    val pageTreeNodes = HashSet<Int>()

    fun resolve(obj: PdfObject?): PdfObject? {
        var current = obj
        var hops = 0
        while (current is PdfReference && hops < 32) {
            current = getObject(current.number)
            hops++
        }
        return if (current is PdfReference) null else current
    }

    fun getObject(number: Int): PdfObject? {
        cache[number]?.let { return it.takeUnless { o -> o === PdfNull } }
        if (!loading.add(number)) return null
        try {
            val obj = when (val e = entries[number]) {
                is Entry.InFile -> try {
                    readIndirect(e.offset, number)
                } catch (_: BadOffset) {
                    if (!repaired) {
                        loading.remove(number)
                        repair()
                        return getObject(number)
                    }
                    null
                } catch (_: PdfException) {
                    null
                }
                is Entry.InStream -> runCatching { loadCompressed(number, e.stream, e.index) }.getOrNull()
                Entry.Free, null -> null
            }
            cache[number] = obj ?: PdfNull
            return obj
        } finally {
            loading.remove(number)
        }
    }

    fun streamBytes(stream: PdfStream): ByteArray = when (val d = stream.data) {
        is StreamData.Bytes -> d.bytes
        is StreamData.Range -> {
            if (d.length !in 0..64L * 1024 * 1024) throw PdfException("Stream exceeds in-memory limit")
            val raw = source.readFully(d.offset, d.length.toInt())
            if (raw.size.toLong() != d.length) throw PdfException("Truncated stream")
            val s = security
            if (s != null && d.owner != null) s.decryptStream(raw, d.owner) else raw
        }
    }

    fun decoded(stream: PdfStream): ByteArray = PdfFilters.decode(streamBytes(stream), stream.dictionary, ::resolve)

    fun copyRaw(stream: PdfStream, out: java.io.OutputStream) {
        val d = stream.data as? StreamData.Range
        if (d == null || (security != null && d.owner != null)) {
            out.write(streamBytes(stream))
            return
        }
        val buf = ByteArray(64 * 1024)
        var position = d.offset
        var left = d.length
        while (left > 0) {
            val n = source.read(position, buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) throw PdfException("Truncated stream")
            out.write(buf, 0, n)
            position += n
            left -= n
        }
    }

    fun rawLength(stream: PdfStream): Long? {
        val d = stream.data
        return when {
            d is StreamData.Bytes -> d.bytes.size.toLong()
            d is StreamData.Range && (security == null || d.owner == null) -> d.length
            else -> null
        }
    }

    fun pages(): List<PdfPage> {
        val catalog = resolve(trailer["Root"]) as? PdfDictionary ?: throw PdfException(tr(R.string.pdf_error_no_catalog))
        val result = ArrayList<PdfPage>()
        val visited = HashSet<Int>()
        pageTreeNodes.clear()

        fun walk(node: PdfObject?, inherited: Map<String, PdfObject>, depth: Int) {
            if (depth > 128) return
            val ref = node as? PdfReference ?: return
            if (!visited.add(ref.number)) return
            val dict = resolve(ref) as? PdfDictionary ?: return
            val kids = resolve(dict["Kids"]) as? PdfArray
            val type = dict.name("Type")
            if (type == "Pages" || (type != "Page" && kids != null)) {
                pageTreeNodes += ref.number
                val next = HashMap(inherited)
                for (key in PdfPageTree.keys) dict[key]?.let { next[key] = it }
                kids?.items?.forEach { walk(it, next, depth + 1) }
            } else {
                val page = dict.copy()
                for ((key, value) in inherited) if (page[key] == null) page[key] = value
                result += PdfPage(ref, page)
            }
        }

        val root = catalog["Pages"]
        val nativePlan = if (native && root is PdfReference) PdfPageTree.nativePlan(root, ::resolve) else null
        if (nativePlan != null) {
            result += nativePlan.pages
            pageTreeNodes += nativePlan.tree
        } else walk(root, emptyMap(), 0)
        if (result.isEmpty()) {
            for (number in entries.keys.sorted()) {
                val dict = getObject(number) as? PdfDictionary ?: continue
                if (dict.name("Type") == "Page") result += PdfPage(PdfReference(number, 0), dict.copy())
            }
        }
        if (result.isEmpty()) throw PdfException(tr(R.string.pdf_error_no_pages))
        for (page in result) {
            val d = page.dictionary
            if (resolve(d["MediaBox"]) !is PdfArray) d["MediaBox"] = PdfArray(mutableListOf(PdfNumber(0), PdfNumber(0), PdfNumber(612), PdfNumber(792)))
            if (d["Resources"] == null) d["Resources"] = PdfDictionary()
        }
        return result
    }

    override fun close() = source.close()

    private fun lexerAt(position: Long) = PdfLexer(source, position, native)

    private fun readIndirect(offset: Long, expected: Int?): PdfObject {
        val lexer = lexerAt(offset)
        val n = (lexer.nextToken() as? Token.Num)?.text?.toIntOrNull() ?: throw BadOffset()
        val g = (lexer.nextToken() as? Token.Num)?.text?.toIntOrNull() ?: throw BadOffset()
        val keyword = lexer.nextToken() as? Token.Word
        if (keyword?.text != "obj") throw BadOffset()
        if (expected != null && n != expected) throw BadOffset()
        val ref = PdfReference(n, g)
        val obj = lexer.readObject()
        val save = lexer.position
        val next = lexer.nextToken()
        if (obj is PdfDictionary && next is Token.Word && next.text == "stream") {
            val c = lexer.peek()
            if (c == 13) {
                lexer.position++
                if (lexer.peek() == 10) lexer.position++
            } else if (c == 10) {
                lexer.position++
            }
            val dataStart = lexer.position
            val declared = (resolve(obj["Length"]) as? PdfNumber)?.long
            val length = streamLength(dataStart, declared)
            val decrypt = security != null && n != encryptNumber && obj.name("Type") != "XRef" &&
                !(obj.name("Type") == "Metadata" && security?.encryptMetadata == false) &&
                !identityCrypt(obj)
            return PdfStream(decryptStrings(obj, ref) as PdfDictionary, StreamData.Range(dataStart, length, if (decrypt) ref else null))
        }
        lexer.position = save
        return decryptStrings(obj, ref)
    }

    private fun identityCrypt(dict: PdfDictionary): Boolean {
        val filters = PdfFilters.names(dict, ::resolve)
        if ("Crypt" !in filters) return false
        val params = resolve(dict["DecodeParms"])
        val p = when (params) {
            is PdfDictionary -> params
            is PdfArray -> resolve(params.items.getOrNull(filters.indexOf("Crypt"))) as? PdfDictionary
            else -> null
        }
        return (p?.name("Name") ?: "Identity") == "Identity"
    }

    private fun decryptStrings(obj: PdfObject, ref: PdfReference): PdfObject {
        val s = security ?: return obj
        if (ref.number == encryptNumber) return obj
        return decryptValue(obj, ref, s)
    }

    private fun decryptValue(obj: PdfObject, ref: PdfReference, s: PdfSecurity): PdfObject = when (obj) {
        is PdfString -> PdfString(s.decryptString(obj.bytes, ref), obj.hex)
        is PdfArray -> PdfArray(obj.items.mapTo(ArrayList(obj.items.size)) { decryptValue(it, ref, s) })
        is PdfDictionary -> PdfDictionary(LinkedHashMap<String, PdfObject>(obj.entries.size).also { m ->
            for ((k, v) in obj.entries) m[k] = decryptValue(v, ref, s)
        })
        else -> obj
    }

    private fun streamLength(dataStart: Long, declared: Long?): Long {
        // Native decision (op 104) only where the work is: large
        // declared streams, or a missing/invalid length that forces an
        // endstream scan. Small valid streams stay on the JVM checks.
        if (native && NativeTooling.enabled && (declared == null || declared < 0 || declared >= 65_536)) {
            nativeStreamLength(dataStart, declared)?.let { return it }
        }
        if (declared != null && declared >= 0 && dataStart <= source.size && declared <= source.size - dataStart && endstreamAt(dataStart + declared)) return declared
        val found = findEndstream(dataStart) ?: return (declared ?: 0).coerceIn(0, source.size - dataStart)
        var end = found
        if (end > dataStart && byteAt(end - 1) == 10) end--
        if (end > dataStart && byteAt(end - 1) == 13) end--
        return end - dataStart
    }

    private fun nativeStreamLength(dataStart: Long, declared: Long?): Long? {
        val inRange = declared != null && declared >= 0 && dataStart <= source.size &&
            declared <= source.size - dataStart
        val head = if (inRange) source.readFully(dataStart + declared!!, 32) else ByteArray(0)
        // The Rust side requires the exact head Kotlin would inspect;
        // a short read at EOF is fine, a longer one is not.
        if (inRange && head.size.toLong() != minOf(32L, source.size - (dataStart + declared!!))) return null
        fun call(foundState: Int, found: Long, before: Int, twoBefore: Int): Pair<Long, Int>? {
            val data = ByteArray(52 + head.size)
            val buffer = NativeTooling.packet(data)
            buffer.putLong(dataStart).putLong(declared ?: 0).putLong(source.size).putLong(found)
            buffer.putInt(if (declared != null) 1 else 0).putInt(foundState).putInt(head.size)
            buffer.putInt(before).putInt(twoBefore)
            buffer.put(head)
            val raw = NativeTooling.bytes(NativeTooling.PDF_DOC_LOGIC, data, 2) ?: return null
            if (raw.size != 12) return null
            val result = NativeTooling.packet(raw)
            val length = result.long
            val status = result.int
            if (status !in 0..1 || (status == 0 && length < 0)) return null
            return length to status
        }
        val first = call(0, 0, -1, -1) ?: return null
        if (first.second == 0) return first.first
        val found = findEndstream(dataStart)
            ?: return call(2, 0, -1, -1)?.takeIf { it.second == 0 }?.first
        val before = if (found > dataStart) byteAt(found - 1) else -1
        val twoBefore = if (before == 10 && found - 1 > dataStart) byteAt(found - 2) else -1
        return call(1, found, before, twoBefore)?.takeIf { it.second == 0 }?.first
    }

    private fun byteAt(position: Long): Int {
        val b = ByteArray(1)
        return if (source.read(position, b, 0, 1) == 1) b[0].toInt() and 0xFF else -1
    }

    private fun endstreamAt(position: Long): Boolean {
        val head = source.readFully(position, 32)
        var i = 0
        while (i < head.size && PdfLexer.isSpace(head[i].toInt() and 0xFF)) i++
        return String(head, i, head.size - i, Charsets.ISO_8859_1).startsWith("endstream")
    }

    private fun findEndstream(from: Long): Long? {
        val needle = "endstream".toByteArray(Charsets.ISO_8859_1)
        val chunk = 256 * 1024
        var position = from
        while (position < source.size) {
            val data = source.readFully(position, chunk + needle.size)
            val i = indexOf(data, needle)
            if (i >= 0) return position + i
            if (data.size < chunk + needle.size) break
            position += chunk
        }
        return null
    }

    private fun indexOf(data: ByteArray, needle: ByteArray, from: Int = 0): Int {
        if (native && NativeTooling.enabled && from == 0 && data.size >= 1024) {
            NativeBridge.tryToolSearch(data, data.size, needle, false)?.let { return it }
        }
        outer@ for (i in from..data.size - needle.size) {
            for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun loadCompressed(number: Int, streamNumber: Int, index: Int): PdfObject? {
        val os = objectStream(streamNumber) ?: return null
        val i = if (index in os.numbers.indices && os.numbers[index] == number) index else os.numbers.indexOf(number)
        if (i < 0) return null
        val lexer = PdfLexer(BytesSource(os.data), os.first.toLong() + os.offsets[i], native)
        return lexer.readObject()
    }

    private fun objectStream(number: Int): ObjectStream? {
        objectStreams[number]?.let { return it }
        val stream = getObject(number) as? PdfStream ?: return null
        val count = (resolve(stream.dictionary["N"]) as? PdfNumber)?.int ?: return null
        val first = (resolve(stream.dictionary["First"]) as? PdfNumber)?.int ?: return null
        val data = decoded(stream)
        if (first !in 0..data.size || count !in 0..PdfNativeIndex.MAX_ROWS || count > first / 3) return null
        if (native) PdfNativeIndex.objectPairs(data, first, count)?.let { (numbers, offsets) ->
            return ObjectStream(numbers, offsets, data, first).also { objectStreams[number] = it }
        }
        val lexer = PdfLexer(BytesSource(data), native = native)
        val numbers = IntArray(count)
        val offsets = IntArray(count)
        for (k in 0 until count) {
            numbers[k] = (lexer.nextToken() as? Token.Num)?.text?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
            offsets[k] = (lexer.nextToken() as? Token.Num)?.text?.toIntOrNull()?.takeIf { it in 0 until data.size - first } ?: return null
        }
        if (lexer.position > first) return null
        return ObjectStream(numbers, offsets, data, first).also { objectStreams[number] = it }
    }

    private fun readXref() {
        var offset: Long? = findStartXref() ?: throw PdfException("No startxref")
        val seen = HashSet<Long>()
        // Sections are read in the original order (entry insertion and
        // XRefStm side reads unchanged); only the trailer merge is
        // deferred so it can run as one native plan (op 104). Nothing
        // in section reading consults the trailer.
        val sections = ArrayList<PdfDictionary>()
        while (offset != null && offset in 0 until source.size && seen.add(offset)) {
            val section = readXrefSection(offset)
            sections += section
            (section["XRefStm"] as? PdfNumber)?.long?.let { stm -> if (seen.add(stm)) runCatching { readXrefStream(stm) } }
            offset = (section["Prev"] as? PdfNumber)?.long
        }
        if (sections.isEmpty()) throw PdfException("No cross-reference table")
        trailer = sections[0]
        val totalKeys = sections.sumOf { it.entries.size }
        val planned = native && NativeTooling.enabled && (totalKeys >= 32 || sections.size >= 4) &&
            nativeXrefMerge(sections)
        if (!planned) {
            for (section in sections.drop(1)) {
                for ((k, v) in section.entries) if (k != "Prev" && k != "XRefStm" && trailer[k] == null) trailer[k] = v
            }
        }
        trailer.remove("Prev")
        trailer.remove("XRefStm")
    }

    /** Applies the op-104 merge plan; false means use the JVM merge. */
    private fun nativeXrefMerge(sections: List<PdfDictionary>): Boolean {
        val keyLists = sections.map { it.entries.keys.toList() }
        val data = keyListsPacket(keyLists) ?: return false
        val raw = NativeTooling.bytes(NativeTooling.PDF_DOC_LOGIC, data, 3) ?: return false
        if (raw.size < 4 || (raw.size - 4) % 8 != 0) return false
        val result = NativeTooling.packet(raw)
        val count = result.int
        if (count < 0 || raw.size != 4 + count * 8) return false
        // Validate the whole plan before applying any of it.
        val records = List(count) { result.int to result.int }
        for ((section, index) in records) {
            if (section !in 1 until sections.size || index !in keyLists[section].indices) return false
        }
        for ((section, index) in records) {
            val key = keyLists[section][index]
            trailer[key] = sections[section][key]!!
        }
        return true
    }

    /** Key lists as u32 counts + UTF-16LE units; null past Rust caps. */
    private fun keyListsPacket(keyLists: List<List<String>>): ByteArray? {
        if (keyLists.size > 4096) return null
        var size = 4
        var keys = 0
        var units = 0
        for (list in keyLists) {
            size += 4
            for (key in list) {
                if (key.length > 1024) return null
                keys++
                units += key.length
                if (keys > 262_144 || units > 2_000_000) return null
                size += 4 + key.length * 2
            }
        }
        val data = ByteArray(size)
        val buffer = NativeTooling.packet(data)
        buffer.putInt(keyLists.size)
        for (list in keyLists) {
            buffer.putInt(list.size)
            for (key in list) {
                buffer.putInt(key.length)
                buffer.asCharBuffer().put(key)
                buffer.position(buffer.position() + key.length * 2)
            }
        }
        return data
    }

    /** Applies the op-104 repair merge plan; false means JVM merge. */
    private fun nativeRepairMerge(
        trailerDicts: List<PdfDictionary>,
        xrefOccurrences: List<Pair<String, PdfObject>>,
        repairedTrailer: PdfDictionary,
    ): Boolean {
        val keyLists = trailerDicts.map { it.entries.keys.toList() }
        val head = keyListsPacket(keyLists) ?: return false
        var size = head.size + 4
        for ((key, _) in xrefOccurrences) size += 4 + key.length * 2
        val data = ByteArray(size)
        head.copyInto(data)
        val buffer = NativeTooling.packet(data)
        buffer.position(head.size)
        buffer.putInt(xrefOccurrences.size)
        for ((key, _) in xrefOccurrences) {
            buffer.putInt(key.length)
            buffer.asCharBuffer().put(key)
            buffer.position(buffer.position() + key.length * 2)
        }
        val raw = NativeTooling.bytes(NativeTooling.PDF_DOC_LOGIC, data, 4) ?: return false
        if (raw.size < 4 || (raw.size - 4) % 12 != 0) return false
        val result = NativeTooling.packet(raw)
        val count = result.int
        if (count < 0 || raw.size != 4 + count * 12) return false
        val records = List(count) { Triple(result.int, result.int, result.int) }
        for ((kind, index, keyIndex) in records) {
            val valid = when (kind) {
                0 -> index in trailerDicts.indices && keyIndex in keyLists[index].indices
                1 -> index in xrefOccurrences.indices && keyIndex == 0
                else -> false
            }
            if (!valid) return false
        }
        for ((kind, index, keyIndex) in records) {
            if (kind == 0) {
                val key = keyLists[index][keyIndex]
                repairedTrailer[key] = trailerDicts[index][key]!!
            } else {
                val (key, value) = xrefOccurrences[index]
                repairedTrailer.entries.putIfAbsent(key, value)
            }
        }
        return true
    }

    private fun findStartXref(): Long? {
        val tail = minOf(source.size, 4096L)
        val data = source.readFully(source.size - tail, tail.toInt())
        if (native) PdfNativeIndex.startOffset(data)?.let { return it }
        val text = String(data, Charsets.ISO_8859_1)
        val i = text.lastIndexOf("startxref")
        if (i < 0) return null
        val lexer = PdfLexer(BytesSource(data), (i + "startxref".length).toLong(), native)
        return (lexer.nextToken() as? Token.Num)?.text?.toLongOrNull()
    }

    private fun readXrefSection(offset: Long): PdfDictionary {
        val lexer = lexerAt(offset)
        val save = lexer.position
        val t = lexer.nextToken()
        if (t is Token.Word && t.text == "xref") return readXrefTable(lexer)
        lexer.position = save
        return readXrefStream(offset)
    }

    private fun readXrefTable(lexer: PdfLexer): PdfDictionary {
        while (true) {
            val t = lexer.nextToken()
            if (t is Token.Word && t.text == "trailer") break
            val start = (t as? Token.Num)?.text?.toIntOrNull() ?: throw PdfException("Broken cross-reference table")
            val count = (lexer.nextToken() as? Token.Num)?.text?.toIntOrNull() ?: throw PdfException("Broken cross-reference table")
            if (start < 0 || count !in 0..PdfNativeIndex.MAX_ROWS || count > Int.MAX_VALUE - start ||
                entries.size.toLong() + count > PdfNativeIndex.MAX_ROWS) throw PdfException("Cross-reference table too large")
            var completed = 0
            if (native && NativeTooling.enabled) {
                while (completed < count) {
                    val batch = minOf(count - completed, 8192)
                    val available = source.size - lexer.position
                    if (available <= 0) break
                    val length = minOf(available, batch * 22L + 256).toInt()
                    val data = source.readFully(lexer.position, length)
                    // Commit a complete batch only. The lexer resumes at the
                    // first unread entry if a window ends in a partial row.
                    val parsed = PdfNativeIndex.table(data, batch) ?: break
                    repeat(batch) {
                        val number = start + completed++
                        val off = parsed.rows.long
                        val gen = parsed.rows.int
                        if (number != 0) entries.putIfAbsent(number, if (off > 0) Entry.InFile(off, gen) else Entry.Free)
                    }
                    lexer.position += parsed.consumed
                }
            }
            for (i in completed until count) {
                val off = (lexer.nextToken() as? Token.Num)?.text?.toLongOrNull() ?: throw PdfException("Broken cross-reference table")
                val gen = (lexer.nextToken() as? Token.Num)?.text?.toIntOrNull() ?: throw PdfException("Broken cross-reference table")
                val kind = (lexer.nextToken() as? Token.Word)?.text ?: throw PdfException("Broken cross-reference table")
                val number = start + i
                if (number == 0) continue
                entries.putIfAbsent(number, if (kind == "n" && off > 0) Entry.InFile(off, gen) else Entry.Free)
            }
        }
        return lexer.readObject() as? PdfDictionary ?: throw PdfException("Broken trailer")
    }

    private fun readXrefStream(offset: Long): PdfDictionary {
        val stream = readIndirect(offset, null) as? PdfStream ?: throw PdfException("Broken cross-reference stream")
        val dict = stream.dictionary
        val widths = (dict["W"] as? PdfArray)?.items?.map { (it as? PdfNumber)?.int ?: 0 } ?: throw PdfException("Broken cross-reference stream")
        if (widths.size != 3 || widths.any { it < 0 || it > 8 } || widths.sum() == 0) throw PdfException("Broken cross-reference stream")
        val size = (dict["Size"] as? PdfNumber)?.int ?: 0
        val index = (dict["Index"] as? PdfArray)?.items?.mapNotNull { (it as? PdfNumber)?.int } ?: listOf(0, size)
        val data = PdfFilters.decode(streamBytes(stream), dict, ::resolve)
        val rowSize = widths.sum()
        if (index.size % 2 != 0 || index.chunked(2).any { (start, count) ->
                start < 0 || count < 0 || count > Int.MAX_VALUE - start
            }) throw PdfException("Broken cross-reference ranges")
        val total = index.chunked(2).sumOf { it[1].toLong() }
        if (total + entries.size > PdfNativeIndex.MAX_ROWS || total * rowSize > data.size)
            throw PdfException("Broken cross-reference rows")
        val rows = if (native) PdfNativeIndex.stream(widths, index, data) else null
        if (rows != null) {
            for (r in rows) when (r.kind) {
                0 -> entries.putIfAbsent(r.number, Entry.Free)
                1 -> entries.putIfAbsent(r.number, Entry.InFile(r.second, r.third.toInt()))
                2 -> entries.putIfAbsent(r.number, Entry.InStream(r.second.toInt(), r.third.toInt()))
            }
            return dict.copy()
        }
        var p = 0
        for (pair in index.chunked(2)) {
            if (pair.size < 2) break
            for (i in 0 until pair[1]) {
                if (p + rowSize > data.size) break
                val type = if (widths[0] == 0) 1L else field(data, p, widths[0])
                p += widths[0]
                val f2 = field(data, p, widths[1])
                p += widths[1]
                val f3 = field(data, p, widths[2])
                p += widths[2]
                val number = pair[0] + i
                if (number == 0) continue
                when (type) {
                    0L -> entries.putIfAbsent(number, Entry.Free)
                    1L -> {
                        if (f2 < 0 || f3 !in 0..Int.MAX_VALUE.toLong()) throw PdfException("Invalid xref row")
                        entries.putIfAbsent(number, Entry.InFile(f2, f3.toInt()))
                    }
                    2L -> {
                        if (f2 !in 0..Int.MAX_VALUE.toLong() || f3 !in 0..Int.MAX_VALUE.toLong()) throw PdfException("Invalid xref row")
                        entries.putIfAbsent(number, Entry.InStream(f2.toInt(), f3.toInt()))
                    }
                }
            }
        }
        return dict.copy()
    }

    private fun field(data: ByteArray, at: Int, width: Int): Long {
        var v = 0L
        for (i in 0 until width) v = (v shl 8) or (data[at + i].toLong() and 0xFF)
        return v
    }

    private fun repair() {
        repaired = true
        entries.clear()
        cache.clear()
        objectStreams.clear()
        val objectHeader = Regex("(?<![0-9])(\\d{1,10})[ \\t\\r\\n\\u000c\\u0000]+(\\d{1,5})[ \\t\\r\\n\\u000c\\u0000]+obj(?![A-Za-z])")
        val trailers = ArrayList<Long>()
        val chunk = 4 * 1024 * 1024
        val overlap = 64
        var base = 0L
        while (base < source.size) {
            val data = source.readFully(base, chunk + overlap)
            val limit = minOf(chunk, data.size)
            val scanned = if (native) PdfNativeIndex.repair(data, limit) else null
            if (scanned != null) {
                for (r in scanned.rows) entries[r.number] = Entry.InFile(base + r.offset, r.generation)
                for (t in scanned.trailers) trailers += base + t
            } else {
                val text = String(data, Charsets.ISO_8859_1)
                for (m in objectHeader.findAll(text)) {
                    if (m.range.first >= limit) break
                    val number = m.groupValues[1].toIntOrNull() ?: continue
                    val gen = m.groupValues[2].toIntOrNull() ?: continue
                    if (number > 0) entries[number] = Entry.InFile(base + m.range.first, gen)
                }
                var t = text.indexOf("trailer")
                while (t in 0 until limit) {
                    trailers += base + t
                    t = text.indexOf("trailer", t + 1)
                }
            }
            if (entries.size > PdfNativeIndex.MAX_ROWS || trailers.size > PdfNativeIndex.MAX_ROWS)
                throw PdfException("Too many PDF objects")
            if (data.size < chunk + overlap) break
            base += chunk
        }
        // Trailer dictionaries and XRef-stream key occurrences are
        // collected in the original visit order, then merged in one
        // plan (op 104) or inline below. Object loading in the streams
        // loop does not consult the trailer, and security setup still
        // runs after the merge, as before.
        val trailerDicts = ArrayList<PdfDictionary>()
        for (position in trailers) {
            val lexer = lexerAt(position + "trailer".length)
            val dict = runCatching { lexer.readObject() as? PdfDictionary }.getOrNull() ?: continue
            trailerDicts += dict
        }
        val streams = entries.filterValues { it is Entry.InFile }.keys.sorted()
        val packed = ArrayList<Int>()
        val xrefOccurrences = ArrayList<Pair<String, PdfObject>>()
        for (number in streams) {
            val stream = runCatching { getObject(number) }.getOrNull() as? PdfStream ?: continue
            when (stream.dictionary.name("Type")) {
                "ObjStm" -> packed += number
                "XRef" -> for (key in listOf("Root", "Info", "ID", "Encrypt")) {
                    stream.dictionary[key]?.let { xrefOccurrences += key to it }
                }
            }
        }
        val repairedTrailer = PdfDictionary()
        val totalKeys = trailerDicts.sumOf { it.entries.size } + xrefOccurrences.size
        val planned = if (native && NativeTooling.enabled && totalKeys >= 64) {
            nativeRepairMerge(trailerDicts, xrefOccurrences, repairedTrailer)
        } else false
        if (!planned) {
            for (dict in trailerDicts) for ((k, v) in dict.entries) repairedTrailer[k] = v
            for ((key, value) in xrefOccurrences) repairedTrailer.entries.putIfAbsent(key, value)
        }
        trailer = repairedTrailer
        if (security == null && repairedTrailer["Encrypt"] != null) setupSecurity()
        for (number in packed) {
            val os = runCatching { objectStream(number) }.getOrNull() ?: continue
            os.numbers.forEachIndexed { i, n -> if (n > 0) entries.putIfAbsent(n, Entry.InStream(number, i)) }
        }
        if (resolve(repairedTrailer["Root"]) !is PdfDictionary) {
            repairedTrailer.remove("Root")
            for (number in entries.keys.sortedDescending()) {
                val dict = runCatching { getObject(number) }.getOrNull() as? PdfDictionary ?: continue
                if (dict.name("Type") == "Catalog") {
                    repairedTrailer["Root"] = PdfReference(number, 0)
                    break
                }
            }
        }
        repairedTrailer.remove("Prev")
        repairedTrailer.remove("XRefStm")
        trailer = repairedTrailer
        cache.clear()
    }

    private fun setupSecurity() {
        security = null
        val enc = trailer["Encrypt"] ?: return
        encryptNumber = (enc as? PdfReference)?.number
        cache.remove(encryptNumber ?: -1)
        val dict = resolve(enc) as? PdfDictionary ?: throw PdfException(tr(R.string.pdf_error_encryption_dictionary))
        val id = ((resolve(trailer["ID"]) as? PdfArray)?.items?.firstOrNull() as? PdfString)?.bytes ?: ByteArray(0)
        security = PdfSecurity.open(dict, id, password)
        cache.clear()
        objectStreams.clear()
    }

    companion object {

        fun header(source: PdfSource, native: Boolean = true): String? {
            val headBytes = source.readFully(0, minOf(source.size, 1024L).toInt())
            if (native && NativeTooling.enabled && headBytes.size >= 128) {
                nativeHeader(headBytes)?.let { return it }
            }
            val head = String(headBytes, Charsets.ISO_8859_1)
            val i = head.indexOf("%PDF-")
            if (i < 0) return null
            return Regex("^\\d\\.\\d").find(head.substring(i + 5))?.value ?: "1.4"
        }

        /**
         * Version string from the native scan, or null to fall back to
         * the JVM scan (which also yields null for a non-PDF head, so
         * the "not found" native result needs no separate signal).
         */
        private fun nativeHeader(headBytes: ByteArray): String? {
            val raw = NativeTooling.bytes(NativeTooling.PDF_DOC_LOGIC, headBytes, 1) ?: return null
            if (raw.size != 5 || raw[0].toInt() != 1 || raw[1].toInt() != 3 ||
                raw[2].toInt() !in '0'.code..'9'.code || raw[3].toInt() != '.'.code ||
                raw[4].toInt() !in '0'.code..'9'.code) return null
            return String(raw, 2, 3, Charsets.ISO_8859_1)
        }

        fun open(source: PdfSource, password: String = "", native: Boolean = true): PdfFile {
            val version = header(source, native) ?: throw PdfException(tr(R.string.pdf_error_not_pdf))
            val file = PdfFile(source, version, password, native)
            val read = try {
                file.readXref()
                true
            } catch (_: Exception) {
                false
            }
            if (read) {
                try {
                    file.setupSecurity()
                } catch (e: PdfPasswordException) {
                    throw e
                } catch (_: Exception) {
                    file.repair()
                }
                if (file.resolve(file.trailer["Root"]) !is PdfDictionary && !file.repaired) file.repair()
            } else {
                file.repair()
            }
            if (file.trailer["Encrypt"] != null && file.security == null) file.setupSecurity()
            if (file.resolve(file.trailer["Root"]) !is PdfDictionary) throw PdfException(tr(R.string.pdf_error_damaged))
            return file
        }
    }
}

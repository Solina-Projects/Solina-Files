package ir.solina.files.core.bookmarks

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeTooling
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@Serializable
data class Bookmark(
    val name: String,
    val path: String,
    val group: String = Bookmarks.DEFAULT_GROUP,
)

object Bookmarks {

    const val DEFAULT_GROUP = ""

    // toolBytes op 96 (native/src/bookmarks.rs). Coordinator may move this
    // constant into NativeTooling alongside the dispatch entry.
    private const val OP_BOOKMARKS = ir.solina.files.core.nativebridge.NativeTooling.BOOKMARKS

    // Below this many rows the packet copy + JNI crossing costs more than
    // the Kotlin list work it replaces (bookmarks are normally a handful);
    // at/above it the Rust slice engine avoids the intermediate
    // collections and per-row string hashing. Any null/malformed native
    // result falls back to the original implementation below.
    private const val MIN_NATIVE_ROWS = 64
    private const val MAX_PACKET_UNITS = 4_000_000

    private val json = Json { ignoreUnknownKeys = true }

    fun normalize(path: String): String {
        val p = path.trim()
        if (p.isEmpty()) return "/"
        return if (p.length > 1) p.trimEnd('/').ifEmpty { "/" } else p
    }

    fun defaultName(path: String): String = File(normalize(path)).name.ifEmpty { "/" }

    fun contains(list: List<Bookmark>, path: String): Boolean =
        nativeContains(list, path) ?: containsKt(list, path)

    fun add(list: List<Bookmark>, paths: List<String>, group: String = DEFAULT_GROUP): Pair<List<Bookmark>, Int> =
        nativeAdd(list, paths, group) ?: addKt(list, paths, group)

    fun update(list: List<Bookmark>, path: String, edited: Bookmark): Result<List<Bookmark>> =
        nativeUpdate(list, path, edited) ?: updateKt(list, path, edited)

    fun remove(list: List<Bookmark>, paths: Collection<String>): List<Bookmark> =
        nativeRemove(list, paths) ?: removeKt(list, paths)

    fun move(list: List<Bookmark>, path: String, offset: Int): List<Bookmark> =
        nativeMove(list, path, offset) ?: moveKt(list, path, offset)

    fun groups(list: List<Bookmark>): List<String> =
        nativeGroups(list) ?: groupsKt(list)

    fun inGroup(list: List<Bookmark>, group: String): List<Bookmark> =
        nativeInGroup(list, group) ?: inGroupKt(list, group)

    fun deleteGroup(list: List<Bookmark>, group: String): List<Bookmark> =
        nativeDeleteGroup(list, group) ?: deleteGroupKt(list, group)

    fun renameGroup(list: List<Bookmark>, from: String, to: String): List<Bookmark> =
        nativeRenameGroup(list, from, to) ?: renameGroupKt(list, from, to)

    fun encode(list: List<Bookmark>): String = json.encodeToString(list)

    fun decode(text: String?): List<Bookmark> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<Bookmark>>(text) }.getOrDefault(emptyList())
            .map { it.copy(path = normalize(it.path)) }
            .distinctBy { it.path }
    }

    // ---- Original Kotlin implementations (fallback, unchanged) ----

    private fun containsKt(list: List<Bookmark>, path: String): Boolean {
        val p = normalize(path)
        return list.any { it.path == p }
    }

    private fun addKt(list: List<Bookmark>, paths: List<String>, group: String): Pair<List<Bookmark>, Int> {
        val known = list.mapTo(HashSet()) { it.path }
        val added = paths.map(::normalize).filter { known.add(it) }.map { Bookmark(defaultName(it), it, group.trim()) }
        return (list + added) to added.size
    }

    private fun updateKt(list: List<Bookmark>, path: String, edited: Bookmark): Result<List<Bookmark>> {
        val old = normalize(path)
        val index = list.indexOfFirst { it.path == old }
        if (index < 0) return Result.failure(NoSuchElementException(tr(R.string.files_bookmark_missing)))
        val name = edited.name.trim()
        if (name.isEmpty()) return Result.failure(IllegalArgumentException(tr(R.string.files_name_empty)))
        val newPath = normalize(edited.path)
        if (newPath != old && list.any { it.path == newPath }) {
            return Result.failure(IllegalArgumentException(tr(R.string.files_bookmark_exists)))
        }
        val group = edited.group.trim()
        val replaced = Bookmark(name, newPath, group)
        val current = list[index]
        if (current.group == group) return Result.success(list.toMutableList().also { it[index] = replaced })
        return Result.success(list.filterIndexed { i, _ -> i != index } + replaced)
    }

    private fun removeKt(list: List<Bookmark>, paths: Collection<String>): List<Bookmark> {
        val gone = paths.mapTo(HashSet(), ::normalize)
        return list.filterNot { it.path in gone }
    }

    private fun moveKt(list: List<Bookmark>, path: String, offset: Int): List<Bookmark> {
        val p = normalize(path)
        val index = list.indexOfFirst { it.path == p }
        if (index < 0 || offset == 0) return list
        val group = list[index].group
        val sameGroup = list.indices.filter { list[it].group == group }
        val pos = sameGroup.indexOf(index)
        val targetPos = (pos + offset).coerceIn(0, sameGroup.lastIndex)
        if (targetPos == pos) return list
        val members = sameGroup.map { list[it] }.toMutableList()
        members.add(targetPos, members.removeAt(pos))
        val out = list.toMutableList()
        sameGroup.forEachIndexed { k, slot -> out[slot] = members[k] }
        return out
    }

    private fun groupsKt(list: List<Bookmark>): List<String> =
        (listOf(DEFAULT_GROUP) + list.map { it.group }).distinct()

    private fun inGroupKt(list: List<Bookmark>, group: String): List<Bookmark> =
        list.filter { it.group == group }

    private fun deleteGroupKt(list: List<Bookmark>, group: String): List<Bookmark> {
        if (group == DEFAULT_GROUP) return list
        val (moved, kept) = list.partition { it.group == group }
        return kept + moved.map { it.copy(group = DEFAULT_GROUP) }
    }

    private fun renameGroupKt(list: List<Bookmark>, from: String, to: String): List<Bookmark> {
        val target = to.trim()
        if (from == DEFAULT_GROUP || target == from) return list
        return list.map { if (it.group == from) it.copy(group = target) else it }
    }

    // ---- Native adapter (op 96) ----
    // Kotlin pre-trims exactly where the original code trims, so Unicode
    // whitespace semantics never leave Kotlin. Group arguments that the
    // original does not trim (inGroup/deleteGroup/renameGroup-from) are
    // sent raw. JSON stays Kotlin.

    private class Packet {
        private val out = ByteArrayOutputStream()
        fun int(v: Int) {
            out.write(v)
            out.write(v shr 8)
            out.write(v shr 16)
            out.write(v shr 24)
        }
        fun str(s: String) {
            int(s.length)
            for (c in s) {
                out.write(c.code)
                out.write(c.code shr 8)
            }
        }
        fun rows(list: List<Bookmark>) {
            int(list.size)
            for (b in list) {
                str(b.name)
                str(b.path)
                str(b.group)
            }
        }
        fun bytes(): ByteArray = out.toByteArray()
    }

    private class Cursor(bytes: ByteArray) {
        private val buf: ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun int(): Int = buf.int
        fun str(): String {
            val n = buf.int
            require(n in 0..65_535 && buf.remaining() >= n * 2)
            return String(CharArray(n) { buf.short.toInt().toChar() })
        }
        fun done(): Boolean = buf.remaining() == 0
    }

    private fun fits(list: List<Bookmark>, extras: Collection<String>): Boolean {
        var units = 0L
        for (b in list) units += b.name.length + b.path.length + b.group.length
        for (s in extras) units += s.length
        return units <= MAX_PACKET_UNITS
    }

    private fun call(list: List<Bookmark>, extras: Collection<String>, subOp: Int, b: Int = 0, build: Packet.() -> Unit): Cursor? {
        if (!NativeTooling.enabled || !fits(list, extras)) return null
        val packet = Packet().apply { rows(list); build() }
        val result = NativeTooling.bytes(OP_BOOKMARKS, packet.bytes(), subOp, b) ?: return null
        return Cursor(result)
    }

    /** Reads header + row payload; null on any inconsistency. */
    private fun readRows(list: List<Bookmark>, cursor: Cursor, identityKeepsOriginal: Boolean, maxRows: Int = list.size): Triple<Int, Int, List<Bookmark>>? =
        runCatching {
            val error = cursor.int()
            val aux = cursor.int()
            val count = cursor.int()
            require(error in 0..3 && count in 0..maxRows)
            if (error != 0) {
                require(count == 0 && cursor.done())
                return@runCatching Triple(error, aux, emptyList())
            }
            var identity = count == list.size
            val out = ArrayList<Bookmark>(count)
            for (i in 0 until count) {
                when (cursor.int()) {
                    0 -> {
                        val src = cursor.int()
                        require(src in list.indices)
                        if (src != i) identity = false
                        out.add(list[src])
                    }
                    1 -> {
                        val src = cursor.int()
                        require(src in list.indices)
                        identity = false
                        out.add(list[src].copy(group = cursor.str()))
                    }
                    2 -> {
                        identity = false
                        out.add(Bookmark(cursor.str(), cursor.str(), cursor.str()))
                    }
                    else -> error("kind")
                }
            }
            require(cursor.done())
            Triple(error, aux, if (identity && identityKeepsOriginal) list else out)
        }.getOrNull()

    private fun nativeContains(list: List<Bookmark>, path: String): Boolean? {
        if (list.size < MIN_NATIVE_ROWS) return null
        val trimmed = path.trim()
        val cursor = call(list, listOf(trimmed), subOp = 1) { str(trimmed) } ?: return null
        return runCatching {
            val error = cursor.int()
            val aux = cursor.int()
            val count = cursor.int()
            require(error == 0 && aux in 0..1 && count == 0 && cursor.done())
            aux == 1
        }.getOrNull()
    }

    private fun nativeAdd(list: List<Bookmark>, paths: List<String>, group: String): Pair<List<Bookmark>, Int>? {
        if (list.size + paths.size < MIN_NATIVE_ROWS) return null
        val trimmedPaths = paths.map { it.trim() }
        val trimmedGroup = group.trim()
        val cursor = call(list, trimmedPaths + trimmedGroup, subOp = 2) {
            int(trimmedPaths.size)
            trimmedPaths.forEach { str(it) }
            str(trimmedGroup)
        } ?: return null
        val (error, aux, rows) = readRows(list, cursor, identityKeepsOriginal = false, maxRows = list.size + paths.size) ?: return null
        if (error != 0 || aux !in 0..paths.size || rows.size != list.size + aux) return null
        return rows to aux
    }

    private fun nativeUpdate(list: List<Bookmark>, path: String, edited: Bookmark): Result<List<Bookmark>>? {
        if (list.size < MIN_NATIVE_ROWS) return null
        val extras = listOf(path.trim(), edited.name.trim(), edited.path.trim(), edited.group.trim())
        val cursor = call(list, extras, subOp = 3) { extras.forEach { str(it) } } ?: return null
        val (error, _, rows) = readRows(list, cursor, identityKeepsOriginal = false) ?: return null
        return when (error) {
            0 -> if (rows.size == list.size) Result.success(rows) else null
            1 -> Result.failure(NoSuchElementException(tr(R.string.files_bookmark_missing)))
            2 -> Result.failure(IllegalArgumentException(tr(R.string.files_name_empty)))
            3 -> Result.failure(IllegalArgumentException(tr(R.string.files_bookmark_exists)))
            else -> null
        }
    }

    private fun nativeRemove(list: List<Bookmark>, paths: Collection<String>): List<Bookmark>? {
        if (list.size < MIN_NATIVE_ROWS) return null
        val trimmed = paths.map { it.trim() }
        val cursor = call(list, trimmed, subOp = 4) {
            int(trimmed.size)
            trimmed.forEach { str(it) }
        } ?: return null
        val (error, _, rows) = readRows(list, cursor, identityKeepsOriginal = false) ?: return null
        return if (error == 0) rows else null
    }

    private fun nativeMove(list: List<Bookmark>, path: String, offset: Int): List<Bookmark>? {
        if (list.size < MIN_NATIVE_ROWS) return null
        val trimmed = path.trim()
        val cursor = call(list, listOf(trimmed), subOp = 5, b = offset) { str(trimmed) } ?: return null
        val (error, _, rows) = readRows(list, cursor, identityKeepsOriginal = true) ?: return null
        return if (error == 0 && rows.size == list.size) rows else null
    }

    private fun nativeGroups(list: List<Bookmark>): List<String>? {
        if (list.size < MIN_NATIVE_ROWS) return null
        val cursor = call(list, emptyList(), subOp = 6) {} ?: return null
        return runCatching {
            val error = cursor.int()
            cursor.int() // aux
            val count = cursor.int()
            require(error == 0 && count in 1..list.size + 1)
            val groups = List(count) { cursor.str() }
            require(cursor.done() && groups.first() == DEFAULT_GROUP)
            groups
        }.getOrNull()
    }

    private fun nativeInGroup(list: List<Bookmark>, group: String): List<Bookmark>? {
        if (list.size < MIN_NATIVE_ROWS) return null
        val cursor = call(list, listOf(group), subOp = 7) { str(group) } ?: return null
        val (error, _, rows) = readRows(list, cursor, identityKeepsOriginal = false) ?: return null
        return if (error == 0) rows else null
    }

    private fun nativeDeleteGroup(list: List<Bookmark>, group: String): List<Bookmark>? {
        if (list.size < MIN_NATIVE_ROWS) return null
        val cursor = call(list, listOf(group), subOp = 8) { str(group) } ?: return null
        val (error, _, rows) = readRows(list, cursor, identityKeepsOriginal = true) ?: return null
        return if (error == 0 && rows.size == list.size) rows else null
    }

    private fun nativeRenameGroup(list: List<Bookmark>, from: String, to: String): List<Bookmark>? {
        if (list.size < MIN_NATIVE_ROWS) return null
        val target = to.trim()
        val cursor = call(list, listOf(from, target), subOp = 9) {
            str(from)
            str(target)
        } ?: return null
        val (error, _, rows) = readRows(list, cursor, identityKeepsOriginal = true) ?: return null
        return if (error == 0 && rows.size == list.size) rows else null
    }
}

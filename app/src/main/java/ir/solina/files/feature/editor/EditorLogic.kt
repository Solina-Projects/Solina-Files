package ir.solina.files.feature.editor

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure editor planning logic (find/replace-all plans, line/column mapping,
 * word ranges, undo/redo history model) backed by the Rust engine at
 * NativeTooling op 105, with an exact Kotlin fallback for every mode.
 *
 * Sora still owns the live view, highlighting and its internal undo stack;
 * this object only computes plans the controller can verify before applying.
 * Regex search never comes here.
 *
 * Native threshold: the document (or history payload) must be at least
 * [NATIVE_MIN_UNITS] UTF-16 units — below that, packing a packet costs more
 * than the Kotlin scan it replaces. Word ranges use a lower bar because the
 * input is a single line, which is only long in long-line files. Any native
 * failure or malformed reply silently runs the Kotlin implementation, which
 * implements the same semantics (non-overlapping matches, ZWNJ/ZWJ as
 * word-internal, CRLF/CR/LF line breaks, surrogate-safe ranges).
 */
internal object EditorLogic {

    private const val OP = ir.solina.files.core.nativebridge.NativeTooling.EDITOR_LOGIC
    private const val MODE_FIND = 0
    private const val MODE_REPLACE_ALL = 1
    private const val MODE_MAP = 2
    private const val MODE_WORD = 3
    private const val MODE_HISTORY = 4

    private const val FLAG_MATCH_CASE = 1
    private const val FLAG_WHOLE_WORD = 2

    const val NATIVE_MIN_UNITS = 16_384
    private const val NATIVE_MIN_WORD_UNITS = 4_096
    private const val MAX_PATTERN_UNITS = 4_096
    private const val MAX_QUERIES = 8_192

    data class Match(val start: Int, val end: Int, val line: Int, val column: Int)

    data class ReplacePlan(
        val count: Int,
        /** Range of the first/last replacement in [text]; -1 when count is 0. */
        val firstStart: Int,
        val lastEnd: Int,
        val text: String,
    )

    sealed interface HistoryOp {
        data class Push(
            val start: Int,
            val removed: String,
            val inserted: String,
            val coalesce: Boolean = false,
        ) : HistoryOp

        data object Undo : HistoryOp
        data object Redo : HistoryOp
    }

    data class HistoryResult(
        val canUndo: Boolean,
        val canRedo: Boolean,
        val undoDepth: Int,
        val redoDepth: Int,
        val cursor: Int,
        val evicted: Int,
        val text: String,
    )

    // -- packet helpers ------------------------------------------------------

    private class Packet(capacity: Int) {
        val buffer: ByteBuffer = ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN)

        fun int(value: Int): Packet = apply { buffer.putInt(value) }

        fun text(value: CharSequence): Packet = apply {
            buffer.putInt(value.length)
            for (i in value.indices) buffer.putChar(value[i])
        }

        fun bytes(): ByteArray = if (buffer.hasRemaining()) buffer.array().copyOf(buffer.position()) else buffer.array()
    }

    private fun packetSize(vararg texts: CharSequence): Int =
        texts.sumOf { 4 + it.length * 2 }

    private fun flags(matchCase: Boolean, wholeWord: Boolean): Int =
        (if (matchCase) FLAG_MATCH_CASE else 0) or (if (wholeWord) FLAG_WHOLE_WORD else 0)

    // -- find ----------------------------------------------------------------

    /** Every non-overlapping match of [pattern], left to right. */
    fun find(text: String, pattern: String, matchCase: Boolean, wholeWord: Boolean): List<Match> {
        if (pattern.isEmpty() || pattern.length > text.length) return emptyList()
        if (text.length in NATIVE_MIN_UNITS..8_000_000 && pattern.length <= MAX_PATTERN_UNITS &&
            NativeTooling.enabled
        ) {
            val data = Packet(packetSize(text, pattern)).text(text).text(pattern).bytes()
            NativeTooling.bytes(OP, data, MODE_FIND, flags(matchCase, wholeWord))?.let { raw ->
                parseMatches(raw, text.length, pattern.length)?.let { return it }
            }
        }
        return findKotlin(text, pattern, matchCase, wholeWord)
    }

    private fun parseMatches(raw: ByteArray, textLength: Int, patternLength: Int): List<Match>? {
        if (raw.size < 4) return null
        val packet = NativeTooling.packet(raw)
        val count = packet.int
        if (count < 0 || raw.size != 4 + count * 16) return null
        val matches = ArrayList<Match>(count)
        var previousEnd = 0
        repeat(count) {
            val start = packet.int
            val end = packet.int
            val line = packet.int
            val column = packet.int
            if (start < previousEnd || end != start + patternLength || end > textLength ||
                line < 0 || column < 0
            ) {
                return null
            }
            previousEnd = end
            matches += Match(start, end, line, column)
        }
        return matches
    }

    private fun findKotlin(
        text: String,
        pattern: String,
        matchCase: Boolean,
        wholeWord: Boolean,
    ): List<Match> {
        val starts = lineStarts(text)
        val matches = ArrayList<Match>()
        var from = 0
        while (from <= text.length - pattern.length) {
            val at = indexOf(text, pattern, from, matchCase)
            if (at < 0) break
            val end = at + pattern.length
            if (!wholeWord || wholeWordAt(text, at, end)) {
                val (line, column) = offsetToLineCol(starts, at)
                matches += Match(at, end, line, column)
                from = end
            } else {
                from = at + 1
            }
        }
        return matches
    }

    private fun indexOf(text: String, pattern: String, from: Int, matchCase: Boolean): Int {
        if (matchCase) return text.indexOf(pattern, from)
        var at = from
        while (at <= text.length - pattern.length) {
            if (text.regionMatches(at, pattern, 0, pattern.length, ignoreCase = true)) return at
            at++
        }
        return -1
    }

    // -- replace-all -----------------------------------------------------------

    internal fun fitsReplacement(length: Int, pattern: Int, replacement: Int, count: Int): Boolean {
        if (count !in 0..1_000_000 || replacement !in 0..1_000_000 || pattern <= 0) return false
        val result = length.toLong() + count.toLong() * (replacement.toLong() - pattern)
        return result in 0L..8_000_000L
    }

    fun replaceAll(
        text: String,
        pattern: String,
        replacement: String,
        matchCase: Boolean,
        wholeWord: Boolean,
    ): ReplacePlan? {
        if (pattern.isEmpty() || text.length > 8_000_000 || replacement.length > 1_000_000) return null
        if (text.length in NATIVE_MIN_UNITS..8_000_000 && pattern.length <= MAX_PATTERN_UNITS &&
            NativeTooling.enabled
        ) {
            val data = Packet(packetSize(text, pattern, replacement))
                .text(text).text(pattern).text(replacement).bytes()
            NativeTooling.bytes(OP, data, MODE_REPLACE_ALL, flags(matchCase, wholeWord))
                ?.let { raw -> parseReplacePlan(raw)?.let { return it } }
        }
        val out = StringBuilder(text.length)
        var cursor = 0
        var from = 0
        var count = 0
        var firstStart = -1
        var lastEnd = -1
        while (from <= text.length - pattern.length) {
            val at = indexOf(text, pattern, from, matchCase)
            if (at < 0) break
            val end = at + pattern.length
            if (wholeWord && !wholeWordAt(text, at, end)) {
                from = at + 1
                continue
            }
            count++
            if (!fitsReplacement(text.length, pattern.length, replacement.length, count)) return null
            out.append(text, cursor, at)
            if (firstStart < 0) firstStart = out.length
            out.append(replacement)
            lastEnd = out.length
            cursor = end
            from = end
        }
        if (count == 0) return ReplacePlan(0, -1, -1, text)
        out.append(text, cursor, text.length)
        return ReplacePlan(count, firstStart, lastEnd, out.toString())
    }

    private fun parseReplacePlan(raw: ByteArray): ReplacePlan? {
        if (raw.size < 16) return null
        val packet = NativeTooling.packet(raw)
        val count = packet.int
        val firstStart = packet.int
        val lastEnd = packet.int
        val length = packet.int
        if (count < 0 || length < 0 || raw.size != 16 + length * 2) return null
        if (count == 0 && (firstStart != -1 || lastEnd != -1)) return null
        if (count > 0 && (firstStart !in 0..length || lastEnd !in firstStart..length)) return null
        val chars = CharArray(length)
        packet.asCharBuffer().get(chars)
        return ReplacePlan(count, firstStart, lastEnd, String(chars))
    }

    // -- line/column mapping ---------------------------------------------------

    /** (line, column) for each offset, clamped to the document. */
    fun mapOffsets(text: String, offsets: IntArray): List<Pair<Int, Int>> {
        if (offsets.isEmpty()) return emptyList()
        if (text.length <= 8_000_000 && offsets.size <= MAX_QUERIES &&
            (text.length >= NATIVE_MIN_UNITS || offsets.size >= 64) && NativeTooling.enabled
        ) {
            val data = Packet(packetSize(text) + 4 + offsets.size * 12).text(text)
                .int(offsets.size)
                .apply { for (offset in offsets) { int(0); int(offset.coerceAtLeast(0)); int(0) } }
                .bytes()
            NativeTooling.bytes(OP, data, MODE_MAP, 0)?.let { raw ->
                parseMap(raw, offsets.size)?.let { return it }
            }
        }
        val starts = lineStarts(text)
        return offsets.map { offsetToLineCol(starts, it.coerceIn(0, text.length)) }
    }

    private fun parseMap(raw: ByteArray, queries: Int): List<Pair<Int, Int>>? {
        if (raw.size != 8 + queries * 8) return null
        val packet = NativeTooling.packet(raw)
        if (packet.int < 1 || packet.int != queries) return null
        return List(queries) {
            val first = packet.int
            val second = packet.int
            if (first < 0 || second < 0) return null
            first to second
        }
    }

    /**
     * (line, column) just past [replacement] inserted at
     * ([startLine], [startColumn]). Exact for LF breaks; the caller keeps
     * Sora's indexer for replacements containing CR.
     */
    fun endPosition(startLine: Int, startColumn: Int, replacement: String): Pair<Int, Int> {
        if (replacement.length >= NATIVE_MIN_UNITS) {
            val (line, column) = mapOffsets(replacement, intArrayOf(replacement.length)).single()
            return if (line == 0) startLine to startColumn + column else startLine + line to column
        }
        var line = startLine
        var column = startColumn
        for (ch in replacement) {
            if (ch == '\n') {
                line++
                column = 0
            } else {
                column++
            }
        }
        return line to column
    }

    private fun lineStarts(text: String): IntArray {
        val starts = ArrayList<Int>()
        starts += 0
        var at = 0
        while (at < text.length) {
            when (text[at]) {
                '\n' -> {
                    starts += at + 1
                    at++
                }
                '\r' -> {
                    at += if (at + 1 < text.length && text[at + 1] == '\n') 2 else 1
                    starts += at
                }
                else -> at++
            }
        }
        return starts.toIntArray()
    }

    private fun offsetToLineCol(starts: IntArray, offset: Int): Pair<Int, Int> {
        var line = starts.binarySearch(offset)
        if (line < 0) line = -line - 2
        return line to offset - starts[line]
    }

    // -- word ranges -------------------------------------------------------------

    /** Word range (start, end) at [offset]; empty at the offset if none. */
    fun wordRange(text: String, offset: Int): Pair<Int, Int> {
        if (text.length in NATIVE_MIN_WORD_UNITS..8_000_000 && NativeTooling.enabled) {
            val data = Packet(packetSize(text) + 8).text(text).int(1).int(offset).bytes()
            NativeTooling.bytes(OP, data, MODE_WORD, 0)?.let { raw ->
                if (raw.size == 12) {
                    val packet = NativeTooling.packet(raw)
                    if (packet.int == 1) {
                        val start = packet.int
                        val end = packet.int
                        if (start in 0..end && end <= text.length) return start to end
                    }
                }
            }
        }
        return wordRangeKotlin(text, offset)
    }

    private fun wordRangeKotlin(text: String, rawOffset: Int): Pair<Int, Int> {
        val offset = rawOffset.coerceIn(0, text.length)
        // Offset between a surrogate pair's halves anchors on the whole pair.
        if (offset > 0 && offset < text.length &&
            text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()
        ) {
            val value = Character.codePointAt(text, offset - 1)
            return if (isWordCodePoint(value)) {
                expandWord(text, offset - 1, offset + 1)
            } else {
                offset to offset
            }
        }
        val anchor: Pair<Int, Int> = when {
            offset < text.length && isWordCodePoint(Character.codePointAt(text, offset)) ->
                offset to offset + Character.charCount(Character.codePointAt(text, offset))
            offset > 0 && isWordCodePoint(Character.codePointBefore(text, offset)) -> {
                val start = offset - Character.charCount(Character.codePointBefore(text, offset))
                start to offset
            }
            else -> return offset to offset
        }
        return expandWord(text, anchor.first, anchor.second)
    }

    private fun expandWord(text: String, from: Int, to: Int): Pair<Int, Int> {
        var start = from
        var end = to
        while (start > 0 && isWordCodePoint(Character.codePointBefore(text, start))) {
            start -= Character.charCount(Character.codePointBefore(text, start))
        }
        while (end < text.length && isWordCodePoint(Character.codePointAt(text, end))) {
            end += Character.charCount(Character.codePointAt(text, end))
        }
        while (start < end && (text[start] == '\u200C' || text[start] == '\u200D')) start++
        while (end > start && (text[end - 1] == '\u200C' || text[end - 1] == '\u200D')) end--
        return start to end
    }

    private fun wholeWordAt(text: String, start: Int, end: Int): Boolean {
        val beforeOk = start == 0 || !isWordCodePoint(Character.codePointBefore(text, start))
        val afterOk = end == text.length || !isWordCodePoint(Character.codePointAt(text, end))
        return beforeOk && afterOk
    }

    /** Same word-character definition as the Rust engine. */
    private fun isWordCodePoint(value: Int): Boolean = when (value) {
        0x200C, 0x200D, 0x5F -> true
        in 0x0300..0x036F, in 0x064B..0x065F, 0x0670, in 0x06D6..0x06ED,
        in 0x20D0..0x20F0, in 0xFE00..0xFE0F, in 0xFE20..0xFE2F,
        in 0xE0100..0xE01EF -> true
        else -> Character.isLetterOrDigit(value)
    }

    // -- history -----------------------------------------------------------------

    /**
     * Applies [ops] to [initial] under the undo/redo stack model. Returns
     * null when an edit does not match the document it claims to edit, so
     * the caller keeps its own state instead of corrupting text. [cap] is
     * the retained entry limit (0 = 200).
     */
    fun history(initial: String, ops: List<HistoryOp>, cap: Int = 0): HistoryResult? {
        val payload = initial.length.toLong() + ops.sumOf {
            if (it is HistoryOp.Push) it.removed.length.toLong() + it.inserted.length else 0L
        }
        if (payload in NATIVE_MIN_UNITS.toLong()..8_000_000L && ops.size <= MAX_QUERIES && NativeTooling.enabled) {
            var size = packetSize(initial) + 4
            for (op in ops) {
                size += if (op is HistoryOp.Push) {
                    12 + packetSize(op.removed, op.inserted)
                } else {
                    4
                }
            }
            val packet = Packet(size).text(initial).int(ops.size)
            for (op in ops) {
                when (op) {
                    is HistoryOp.Push -> packet.int(0).int(op.start)
                        .int(if (op.coalesce) 1 else 0).text(op.removed).text(op.inserted)
                    HistoryOp.Undo -> packet.int(1)
                    HistoryOp.Redo -> packet.int(2)
                }
            }
            NativeTooling.bytes(OP, packet.bytes(), MODE_HISTORY, cap)?.let { raw ->
                parseHistory(raw)?.let { return it }
            }
            // A native null can also mean "history does not match"; the
            // Kotlin run below decides that definitively.
        }
        return historyKotlin(initial, ops, cap)
    }

    private fun parseHistory(raw: ByteArray): HistoryResult? {
        if (raw.size < 32) return null
        val packet = NativeTooling.packet(raw)
        val canUndo = packet.int
        val canRedo = packet.int
        val undoDepth = packet.int
        val redoDepth = packet.int
        val cursor = packet.int
        val evicted = packet.int
        packet.int // ops applied
        val length = packet.int
        if (length < 0 || raw.size != 32 + length * 2) return null
        if (canUndo !in 0..1 || canRedo !in 0..1 || undoDepth < 0 || redoDepth < 0 ||
            cursor !in 0..length || evicted < 0
        ) {
            return null
        }
        val chars = CharArray(length)
        packet.asCharBuffer().get(chars)
        return HistoryResult(
            canUndo == 1, canRedo == 1, undoDepth, redoDepth, cursor, evicted, String(chars),
        )
    }

    private class Entry(val start: Int, val removed: String, var inserted: String)

    private fun historyKotlin(initial: String, ops: List<HistoryOp>, capArg: Int): HistoryResult? {
        val cap = when {
            capArg == 0 -> 200
            capArg in 1..4096 -> capArg
            else -> return null
        }
        val text = StringBuilder(initial)
        val entries = ArrayList<Entry>()
        var applied = 0
        var cursor = 0
        var evicted = 0

        fun apply(start: Int, expect: String, replacement: String): Boolean {
            if (start < 0 || start + expect.length > text.length) return false
            if (text.substring(start, start + expect.length) != expect) return false
            text.replace(start, start + expect.length, replacement)
            return true
        }

        for (op in ops) {
            when (op) {
                is HistoryOp.Push -> {
                    if (op.removed == op.inserted) {
                        if (!apply(op.start, op.removed, op.inserted)) return null
                        cursor = op.start + op.inserted.length
                        continue
                    }
                    if (!apply(op.start, op.removed, op.inserted)) return null
                    cursor = op.start + op.inserted.length
                    while (entries.size > applied) entries.removeAt(entries.lastIndex)
                    val last = entries.lastOrNull()
                    if (op.coalesce && op.removed.isEmpty() && last != null &&
                        last.removed.isEmpty() &&
                        last.start + last.inserted.length == op.start
                    ) {
                        last.inserted += op.inserted
                    } else {
                        entries += Entry(op.start, op.removed, op.inserted)
                        applied++
                        while (entries.size > cap) {
                            entries.removeAt(0)
                            applied--
                            evicted++
                        }
                    }
                }
                HistoryOp.Undo -> if (applied > 0) {
                    val entry = entries[applied - 1]
                    if (!apply(entry.start, entry.inserted, entry.removed)) return null
                    applied--
                    cursor = entry.start + entry.removed.length
                }
                HistoryOp.Redo -> if (applied < entries.size) {
                    val entry = entries[applied]
                    if (!apply(entry.start, entry.removed, entry.inserted)) return null
                    applied++
                    cursor = entry.start + entry.inserted.length
                }
            }
        }
        return HistoryResult(
            applied > 0, applied < entries.size, applied, entries.size - applied,
            cursor, evicted, text.toString(),
        )
    }
}

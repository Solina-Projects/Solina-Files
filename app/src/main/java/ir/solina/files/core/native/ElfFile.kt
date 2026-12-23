package ir.solina.files.core.native

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Batch B1, gap 13 — minimal pure-Kotlin ELF reader for native libraries
 * (.so). No new dependency: it only parses what the .so patcher needs —
 * the header (32/64-bit, endian, machine), the section table, the dynamic
 * symbol table and printable strings with their file offsets.
 *
 * What it deliberately does NOT do: disassembly. There is no ARM64
 * disassembler in the app (that is a separate gap); patching here means
 * replacing bytes and strings, which covers the common .so edits
 * (toggle a flag string, change a URL/host, flip a constant byte).
 *
 * A string replacement must fit: the new text may be shorter (the rest is
 * padded with NUL bytes) but never longer than the original, because
 * growing a string would shift every offset after it.
 */
object ElfFile {

    data class Section(
        val name: String,
        val type: Int,
        val address: Long,
        val offset: Long,
        val size: Long,
        val link: Int,
        val entrySize: Long,
    ) {
        val isStringTable: Boolean get() = type == SHT_STRTAB
        val isSymbolTable: Boolean get() = type == SHT_SYMTAB || type == SHT_DYNSYM
    }

    data class Symbol(
        val name: String,
        val value: Long,
        val size: Long,
        val bind: Int,
        val type: Int,
        val sectionIndex: Int,
    ) {
        val bindName: String get() = when (bind) { 0 -> "LOCAL"; 1 -> "GLOBAL"; 2 -> "WEAK"; else -> "?" }
        val typeName: String get() = when (type) {
            0 -> "NOTYPE"; 1 -> "OBJECT"; 2 -> "FUNC"; 3 -> "SECTION"; 4 -> "FILE"; 6 -> "TLS"; 10 -> "IFUNC"; else -> "?"
        }
    }

    data class FoundString(val offset: Long, val value: String)

    data class Patch(val offset: Long, val newBytes: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Patch && offset == other.offset && newBytes.contentEquals(other.newBytes)
        override fun hashCode(): Int = offset.hashCode() * 31 + newBytes.contentHashCode()
    }

    data class Info(
        val is64Bit: Boolean,
        val littleEndian: Boolean,
        val machine: Int,
        val machineName: String,
        val entry: Long,
        val sections: List<Section>,
        val symbols: List<Symbol>,
        val fileSize: Long,
    ) {
        val dynamicSymbols: List<Symbol> get() = symbols
        val isDynamic: Boolean get() = sections.any { it.type == SHT_DYNSYM }
    }

    const val SHT_SYMTAB = 2
    const val SHT_STRTAB = 3
    const val SHT_DYNSYM = 11

    fun isElf(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x7F.toByte() && bytes[1] == 'E'.code.toByte() &&
            bytes[2] == 'L'.code.toByte() && bytes[3] == 'F'.code.toByte()

    fun machineName(machine: Int): String = when (machine) {
        0x03 -> "x86"
        0x3E -> "x86-64"
        0x28 -> "ARM"
        0xB7 -> "AArch64"
        0x08 -> "MIPS"
        0xF3 -> "RISC-V"
        else -> "0x" + machine.toString(16)
    }

    fun parse(bytes: ByteArray): Info {
        NativeTooling.bytes(NativeTooling.ELF, bytes)?.let { packet ->
            decodeNative(bytes, packet)?.let { return it }
        }
        require(isElf(bytes)) { "Not an ELF file" }
        require(bytes.size >= 52) { "ELF file too short" }
        val is64 = bytes[4] == 2.toByte()
        val little = bytes[5] != 2.toByte()
        val order = if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        val buf = ByteBuffer.wrap(bytes).order(order)
        buf.position(16)
        val eType = buf.short.toInt() and 0xFFFF
        val machine = buf.short.toInt() and 0xFFFF
        buf.int // version
        val entry: Long
        val shoff: Long
        val shentsize: Int
        val shnum: Int
        val shstrndx: Int
        if (is64) {
            entry = buf.long
            buf.long // phoff
            shoff = buf.long
            buf.int // flags
            buf.short // ehsize
            buf.short // phentsize
            buf.short // phnum
            shentsize = buf.short.toInt() and 0xFFFF
            shnum = buf.short.toInt() and 0xFFFF
            shstrndx = buf.short.toInt() and 0xFFFF
        } else {
            entry = buf.int.toLong() and 0xFFFFFFFFL
            buf.int // phoff
            shoff = buf.int.toLong() and 0xFFFFFFFFL
            buf.int // flags
            buf.short // ehsize
            buf.short // phentsize
            buf.short // phnum
            shentsize = buf.short.toInt() and 0xFFFF
            shnum = buf.short.toInt() and 0xFFFF
            shstrndx = buf.short.toInt() and 0xFFFF
        }
        require(eType == 3 || eType == 2 || eType == 1) { "Not a shared object or executable (e_type=$eType)" }
        val sections = readSections(bytes, order, is64, shoff, shentsize, shnum, shstrndx)
        val symbols = readSymbols(bytes, order, is64, sections)
        return Info(is64, little, machine, machineName(machine), entry, sections, symbols, bytes.size.toLong())
    }

    private fun decodeNative(source: ByteArray, packet: ByteArray): Info? = runCatching {
        val p = NativeTooling.packet(packet)
        val is64 = p.int == 1
        val little = p.int == 1
        val machine = p.int
        val entry = p.long
        val sectionCount = p.int
        require(sectionCount in 0..65535 && sectionCount.toLong() * 48 + 4 <= p.remaining())
        val sections = List(sectionCount) {
            Section(NativeTooling.sourceText(source, p), p.int, p.long, p.long, p.long, p.int, p.long)
        }
        val count = p.int
        require(count in 0..200_000 && count.toLong() * 36 == p.remaining().toLong())
        val symbols = List(count) {
            Symbol(NativeTooling.sourceText(source, p), p.long, p.long, p.int, p.int, p.int)
        }
        Info(is64, little, machine, machineName(machine), entry, sections, symbols, source.size.toLong())
    }.getOrNull()

    private fun readSections(
        bytes: ByteArray, order: ByteOrder, is64: Boolean,
        shoff: Long, shentsize: Int, shnum: Int, shstrndx: Int,
    ): List<Section> {
        if (shoff <= 0 || shnum <= 0 || shentsize < if (is64) 64 else 40) return emptyList()
        val raw = ArrayList<Section>(shnum)
        val buf = ByteBuffer.wrap(bytes).order(order)
        for (i in 0 until shnum) {
            val at = shoff + i.toLong() * shentsize
            if (at < 0 || at + shentsize > bytes.size) break
            buf.position(at.toInt())
            val nameOff = buf.int
            val type = buf.int
            val flags: Long
            val addr: Long
            val offset: Long
            val size: Long
            val link: Int
            val entsize: Long
            if (is64) {
                flags = buf.long; addr = buf.long; offset = buf.long; size = buf.long
                link = buf.int; buf.int; buf.long; entsize = buf.long
            } else {
                flags = buf.int.toLong() and 0xFFFFFFFFL
                addr = buf.int.toLong() and 0xFFFFFFFFL
                offset = buf.int.toLong() and 0xFFFFFFFFL
                size = buf.int.toLong() and 0xFFFFFFFFL
                link = buf.int; buf.int; buf.int
                entsize = buf.int.toLong() and 0xFFFFFFFFL
            }
            raw += Section("", type, addr, offset, size, link, entsize).let {
                // stash name offset in a copy; resolved below
                it.copy(name = nameOff.toString())
            }
        }
        // Resolve names via the section-header string table.
        val strTab = raw.getOrNull(shstrndx)
        return raw.map { s ->
            val nameOff = s.name.toIntOrNull() ?: 0
            val name = if (strTab != null && nameOff > 0) {
                readCString(bytes, strTab.offset + nameOff, strTab.size)
            } else ""
            s.copy(name = name)
        }
    }

    private fun readSymbols(bytes: ByteArray, order: ByteOrder, is64: Boolean, sections: List<Section>): List<Symbol> {
        val out = ArrayList<Symbol>()
        for (section in sections) {
            if (!section.isSymbolTable) continue
            val strTab = sections.getOrNull(section.link) ?: continue
            if (!strTab.isStringTable) continue
            val entSize = if (section.entrySize > 0) section.entrySize else if (is64) 24L else 16L
            if (entSize <= 0) continue
            val count = (section.size / entSize).toInt().coerceAtMost(100_000)
            val buf = ByteBuffer.wrap(bytes).order(order)
            for (i in 0 until count) {
                val at = section.offset + i * entSize
                if (at < 0 || at + entSize > bytes.size) break
                buf.position(at.toInt())
                val nameOff: Int
                val info: Int
                val value: Long
                val size: Long
                val shndx: Int
                if (is64) {
                    nameOff = buf.int
                    info = buf.get().toInt() and 0xFF
                    buf.get() // other
                    shndx = buf.short.toInt() and 0xFFFF
                    value = buf.long
                    size = buf.long
                } else {
                    nameOff = buf.int
                    value = buf.int.toLong() and 0xFFFFFFFFL
                    size = buf.int.toLong() and 0xFFFFFFFFL
                    info = buf.get().toInt() and 0xFF
                    buf.get() // other
                    shndx = buf.short.toInt() and 0xFFFF
                }
                val name = if (nameOff > 0) readCString(bytes, strTab.offset + nameOff, strTab.size) else ""
                out += Symbol(name, value, size, info shr 4, info and 0xF, shndx)
            }
        }
        return out
    }

    /** Printable ASCII/UTF-8 runs (length >= [minLen]) with their file offsets. */
    fun findStrings(bytes: ByteArray, minLen: Int = 4, limit: Int = 5000): List<FoundString> {
        NativeTooling.bytes(NativeTooling.PRINTABLE, bytes, minLen, limit)?.let { packet ->
            val rows = runCatching {
                val p = NativeTooling.packet(packet)
                require(p.remaining() % 8 == 0 && p.remaining() / 8 <= limit)
                List(p.remaining() / 8) {
                    val offset = p.getInt(p.position()).toLong()
                    FoundString(offset, NativeTooling.sourceText(bytes, p))
                }
            }.getOrNull()
            if (rows != null) return rows
        }
        val out = ArrayList<FoundString>()
        var start = -1
        fun flush(end: Int) {
            if (start >= 0 && end - start >= minLen) {
                out += FoundString(start.toLong(), String(bytes, start, end - start, Charsets.UTF_8))
            }
            start = -1
        }
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xFF
            if (b in 0x20..0x7E) {
                if (start < 0) start = i
            } else {
                flush(i)
                if (out.size >= limit) return out
            }
        }
        flush(bytes.size)
        return out
    }

    /** Replace the string at [offset] (found by [findStrings]) with [newValue]. */
    fun stringPatch(bytes: ByteArray, offset: Long, oldValue: String, newValue: String): Patch {
        val encoded = newValue.toByteArray(Charsets.UTF_8)
        require(encoded.size <= oldValue.toByteArray(Charsets.UTF_8).size) {
            "Replacement must not be longer than the original string"
        }
        require(offset >= 0 && offset + oldValue.length <= bytes.size) { "String offset out of range" }
        val padded = ByteArray(oldValue.toByteArray(Charsets.UTF_8).size)
        encoded.copyInto(padded)
        return Patch(offset, padded)
    }

    /** Parse "AA BB CC" / "AABBCC" into bytes, or null when the text is not hex. */
    fun parseHex(text: String): ByteArray? {
        val clean = text.filter { it.isLetterOrDigit() }
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return runCatching {
            ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    /** Apply [patches] to a copy of [bytes]; overlapping patches are rejected. */
    fun applyPatches(bytes: ByteArray, patches: List<Patch>): ByteArray {
        val sorted = patches.sortedBy { it.offset }
        for (i in sorted.indices) {
            val p = sorted[i]
            require(p.offset >= 0 && p.offset + p.newBytes.size <= bytes.size) { "Patch at 0x${p.offset.toString(16)} is out of range" }
            if (i > 0) {
                val prev = sorted[i - 1]
                require(p.offset >= prev.offset + prev.newBytes.size) { "Patches overlap" }
            }
        }
        val out = bytes.copyOf()
        for (p in sorted) p.newBytes.copyInto(out, p.offset.toInt())
        return out
    }

    private fun readCString(bytes: ByteArray, start: Long, limit: Long): String {
        if (start < 0 || start >= bytes.size) return ""
        var end = start
        val max = minOf(bytes.size.toLong(), start + limit)
        while (end < max && bytes[end.toInt()] != 0.toByte()) end++
        return String(bytes, start.toInt(), (end - start).toInt(), Charsets.UTF_8)
    }
}

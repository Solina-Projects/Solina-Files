// Batch C, gap 16 — pure-Kotlin A64 (ARM64) disassembler.
// No new dependency: it decodes 32-bit little-endian A64 words by hand.
//
// Coverage (honest subset): data-processing immediate and register forms
// (ADD/SUB, logical ops, bitfield moves, wide moves, MADD/MSUB, divides,
// shifts, conditional select, REV/CLZ group), loads and stores (unsigned
// immediate, pre/post-index, unscaled, register offset, literal, pair),
// branches (B, BL, B.cond, CBZ/CBNZ, TBZ/TBNZ, RET, BR, BLR, SVC, BRK)
// and common aliases (MOV, CMP, CMN, TST, NEG, MVN, LSL/LSR/ASR, CSET).
//
// What it does NOT decode: SIMD and floating-point, system registers
// (MRS/MSR), atomics, PAC/BTI, SVE and crypto. Those words are shown as
// ".word 0x........" so the listing never lies about an instruction.
package ir.solina.files.core.native

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Arm64Disassembler {

    data class Insn(
        val address: Long,
        val word: Int,
        val text: String,
        val known: Boolean,
        val label: String? = null,
    )

    fun disassemble(
        bytes: ByteArray,
        baseAddress: Long,
        startOffset: Int = 0,
        maxCount: Int = 20_000,
        symbols: Map<Long, String> = emptyMap(),
    ): List<Insn> {
        require(startOffset in 0..bytes.size && maxCount >= 0)
        val available = minOf(maxCount, (bytes.size - startOffset) / 4)
        if (available in 1..100_000 && NativeTooling.enabled) {
            val payload = ByteBuffer.allocate(8 + available * 4).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(baseAddress).put(bytes, startOffset, available * 4).array()
            NativeTooling.bytes(NativeTooling.ARM64, payload)?.let { packet ->
                val decoded = runCatching {
                    val p = NativeTooling.packet(packet)
                    val words = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    val out = List(available) { i ->
                        val word = words.getInt(startOffset + i * 4)
                        val address = baseAddress + i.toLong() * 4
                        val length = p.int
                        val text = if (length == -1) null else {
                            require(length in 1..256 && length <= p.remaining())
                            String(ByteArray(length).also { p.get(it) }, Charsets.US_ASCII)
                        }
                        Insn(address, word, text ?: wordText(word), text != null, symbols[address])
                    }
                    require(!p.hasRemaining())
                    out
                }.getOrNull()
                if (decoded != null) return decoded
            }
        }
        val out = ArrayList<Insn>(available)
        var offset = startOffset
        var count = 0
        while (offset + 4 <= bytes.size && count < maxCount) {
            val word = (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
            val address = baseAddress + (offset - startOffset)
            val text = decode(word, address)
            val known = text != null
            out += Insn(address, word, text ?: wordText(word), known, symbols[address])
            offset += 4
            count++
        }
        return out
    }

    fun wordText(word: Int): String =
        ".word 0x" + (word.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0')

    fun addressText(address: Long): String = "0x" + address.toString(16)

    private fun signExtend(value: Long, bits: Int): Long {
        val shift = 64 - bits
        return (value shl shift) shr shift
    }

    private fun gpr(n: Int, sf: Boolean, sp: Boolean = false): String {
        if (n == 31) return if (sp) "sp" else if (sf) "xzr" else "wzr"
        return (if (sf) "x" else "w") + n
    }

    private fun condName(cond: Int): String = when (cond) {
        0x0 -> "EQ"
        0x1 -> "NE"
        0x2 -> "CS"
        0x3 -> "CC"
        0x4 -> "MI"
        0x5 -> "PL"
        0x6 -> "VS"
        0x7 -> "VC"
        0x8 -> "HI"
        0x9 -> "LS"
        0xA -> "GE"
        0xB -> "LT"
        0xC -> "GT"
        0xD -> "LE"
        0xE -> "AL"
        else -> "NV"
    }

    private fun shiftName(code: Int): String = when (code) {
        0 -> "LSL"
        1 -> "LSR"
        2 -> "ASR"
        else -> "ROR"
    }

    private fun shiftSuffix(code: Int, amount: Int): String =
        if (amount == 0) "" else " " + shiftName(code) + " #" + amount

    // Standard bitmask-immediate decode (ARM ARM DecodeBitMasks).
    // Returns the immediate value, or null when the encoding is reserved.
    private fun decodeLogicalImm(n: Int, immr: Int, imms: Int, is64: Boolean): Long? {
        val combined = (n shl 6) or imms
        if (combined == 0) return null
        var len = 0
        for (i in 6 downTo 0) {
            if ((combined shr i) and 1 == 1) {
                len = i + 1
                break
            }
        }
        val esize = if (len == 7) 64 else 1 shl len
        if (!is64 && esize > 32) return null
        val levels = esize - 1
        val s = imms and levels
        if (s == levels) return null
        val r = immr and levels
        val width = if (is64) 64 else 32
        var elem = (1L shl (s + 1)) - 1L
        if (r != 0) {
            val mask = if (esize == 64) -1L else (1L shl esize) - 1L
            elem = ((elem ushr r) or (elem shl (esize - r))) and mask
        }
        var value = 0L
        var filled = 0
        while (filled < width) {
            value = value or (elem shl filled)
            filled += esize
        }
        return if (is64) value else value and 0xFFFFFFFFL
    }

    private fun immHex(value: Long): String = "0x" + value.toString(16)

    // Decodes one word at [pc]. Returns null when the word is outside the
    // covered subset (the caller then shows it as .word).
    fun decode(word: Int, pc: Long): String? {
        val u = word.toLong() and 0xFFFFFFFFL
        val sf = (word ushr 31) and 1 == 1
        val rd = word and 0x1F
        val rn = (word ushr 5) and 0x1F
        val rm = (word ushr 16) and 0x1F

        // HINT / NOP (check NOP first: it is HINT #0).
        if ((u and 0xFFFFF01FL) == 0xD503201FL) return "NOP"
        if ((u and 0xFFFFF000L) == 0xD5032000L) {
            return "HINT #" + ((word ushr 5) and 0x7F)
        }
        // SVC / BRK / HLT.
        if ((u and 0xFFE0001FL) == 0xD4000001L) return "SVC #" + ((word ushr 5) and 0xFFFF)
        if ((u and 0xFFE0001FL) == 0xD4200000L) return "BRK #" + ((word ushr 5) and 0xFFFF)
        if ((u and 0xFFE0001FL) == 0xD4400000L) return "HLT #" + ((word ushr 5) and 0xFFFF)
        // RET / BR / BLR.
        if ((u and 0xFFFFFC1FL) == 0xD65F0000L) return if (rn == 30) "RET" else "RET " + gpr(rn, true)
        if ((u and 0xFFFFFC1FL) == 0xD61F0000L) return "BR " + gpr(rn, true)
        if ((u and 0xFFFFFC1FL) == 0xD63F0000L) return "BLR " + gpr(rn, true)

        // B / BL (imm26).
        if ((u and 0x7C000000L) == 0x14000000L) {
            val isBl = ((word ushr 31) and 1) == 1
            val offset = signExtend((word and 0x3FFFFFF).toLong(), 26) shl 2
            return (if (isBl) "BL " else "B ") + addressText(pc + offset)
        }
        // B.cond (imm19).
        if ((u and 0xFF000010L) == 0x54000000L) {
            val offset = signExtend(((word ushr 5) and 0x7FFFF).toLong(), 19) shl 2
            return "B." + condName(word and 0xF) + " " + addressText(pc + offset)
        }
        // CBZ / CBNZ (imm19).
        if ((u and 0x7F000000L) == 0x34000000L || (u and 0x7F000000L) == 0x35000000L ||
            (u and 0x7F000000L) == 0xB4000000L || (u and 0x7F000000L) == 0xB5000000L
        ) {
            val isCbnz = ((word ushr 24) and 1) == 1
            val offset = signExtend(((word ushr 5) and 0x7FFFF).toLong(), 19) shl 2
            return (if (isCbnz) "CBNZ " else "CBZ ") + gpr(rd, sf) + ", " + addressText(pc + offset)
        }
        // TBZ / TBNZ (imm14).
        if ((u and 0x7F000000L) == 0x36000000L || (u and 0x7F000000L) == 0x37000000L) {
            val isTbnz = ((word ushr 24) and 1) == 1
            val bit = (((word ushr 31) and 1) shl 5) or ((word ushr 19) and 0x1F)
            val offset = signExtend(((word ushr 5) and 0x3FFF).toLong(), 14) shl 2
            return (if (isTbnz) "TBNZ " else "TBZ ") + gpr(rd, bit >= 32) + ", #" + bit + ", " + addressText(pc + offset)
        }

        // ADR / ADRP.
        if ((u and 0x9F000000L) == 0x10000000L || (u and 0x9F000000L) == 0x90000000L) {
            val isAdrp = (u and 0x9F000000L) == 0x90000000L
            val immLo = (word ushr 29) and 3
            val immHi = (word ushr 5) and 0x7FFFF
            val imm = signExtend(((immHi shl 2) or immLo).toLong(), 21) shl 2
            val target = (if (isAdrp) pc and -4096L else pc) + imm
            return (if (isAdrp) "ADRP " else "ADR ") + gpr(rd, true) + ", " + addressText(target)
        }

        // MOV (wide immediate): MOVN / MOVZ / MOVK.
        if ((u and 0x1F800000L) == 0x12800000L) {
            val opc = (word ushr 29) and 3
            if (opc == 1) return null
            val hw = (word ushr 21) and 3
            val imm16 = (word ushr 5) and 0xFFFF
            val name = when (opc) {
                0 -> "MOVN"
                2 -> "MOVZ"
                else -> "MOVK"
            }
            if (opc == 2 && imm16 == 0 && hw == 0) return "MOV " + gpr(rd, sf) + ", #0"
            val shift = if (hw == 0) "" else ", LSL #" + (hw * 16)
            return name + " " + gpr(rd, sf) + ", #" + immHex(imm16.toLong()) + shift
        }

        // ADD / SUB (immediate).
        if ((u and 0x1F800000L) == 0x11000000L) {
            val op = (word ushr 30) and 1
            val setFlags = ((word ushr 29) and 1) == 1
            val shift = (word ushr 22) and 1
            var imm = ((word ushr 10) and 0xFFF).toLong()
            if (shift == 1) imm = imm shl 12
            val immText = "#" + imm
            if (setFlags && rd == 31) {
                return (if (op == 0) "CMN " else "CMP ") + gpr(rn, sf, sp = true) + ", " + immText
            }
            val name = (if (op == 0) "ADD" else "SUB") + if (setFlags) "S" else ""
            return name + " " + gpr(rd, sf, sp = true) + ", " + gpr(rn, sf, sp = true) + ", " + immText
        }

        // Logical (immediate): AND / ORR / EOR / ANDS with a bitmask.
        if ((u and 0x1F800000L) == 0x12000000L) {
            val opc = (word ushr 29) and 3
            val n = (word ushr 22) and 1
            val immr = (word ushr 16) and 0x3F
            val imms = (word ushr 10) and 0x3F
            val value = decodeLogicalImm(n, immr, imms, sf)
            val immText = if (value == null) "#immr=" + immr + " imms=" + imms else "#" + immHex(value)
            if (opc == 1 && rn == 31) return "MOV " + gpr(rd, sf) + ", " + immText
            if (opc == 3 && rd == 31) return "TST " + gpr(rn, sf) + ", " + immText
            val name = when (opc) {
                0 -> "AND"
                1 -> "ORR"
                2 -> "EOR"
                else -> "ANDS"
            }
            return name + " " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + immText
        }

        // Logical (shifted register): AND / ORR / EOR / ANDS (+ BIC / ORN / EON / BICS).
        if ((u and 0x1F000000L) == 0x0A000000L) {
            val opc = (word ushr 29) and 3
            val negated = ((word ushr 21) and 1) == 1
            val shift = (word ushr 22) and 3
            val imm6 = (word ushr 10) and 0x3F
            if (opc == 1 && !negated && rn == 31 && imm6 == 0) return "MOV " + gpr(rd, sf) + ", " + gpr(rm, sf)
            if (opc == 1 && negated && rn == 31) return "MVN " + gpr(rd, sf) + ", " + gpr(rm, sf) + shiftSuffix(shift, imm6)
            if (opc == 3 && rd == 31 && !negated) {
                return "TST " + gpr(rn, sf) + ", " + gpr(rm, sf) + shiftSuffix(shift, imm6)
            }
            val name = when (opc) {
                0 -> if (negated) "BIC" else "AND"
                1 -> if (negated) "ORN" else "ORR"
                2 -> if (negated) "EON" else "EOR"
                else -> if (negated) "BICS" else "ANDS"
            }
            return name + " " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf) + shiftSuffix(shift, imm6)
        }

        // ADD / SUB (shifted register).
        if ((u and 0x1F000000L) == 0x0B000000L && ((word ushr 21) and 1) == 0) {
            val op = (word ushr 30) and 1
            val setFlags = ((word ushr 29) and 1) == 1
            val shift = (word ushr 22) and 3
            val imm6 = (word ushr 10) and 0x3F
            if (setFlags && rd == 31) {
                return (if (op == 0) "CMN " else "CMP ") + gpr(rn, sf, sp = true) + ", " + gpr(rm, sf) + shiftSuffix(shift, imm6)
            }
            if (op == 1 && !setFlags && rn == 31 && shift == 0 && imm6 == 0) {
                return "NEG " + gpr(rd, sf) + ", " + gpr(rm, sf)
            }
            val name = (if (op == 0) "ADD" else "SUB") + if (setFlags) "S" else ""
            return name + " " + gpr(rd, sf, sp = true) + ", " + gpr(rn, sf, sp = true) + ", " + gpr(rm, sf) + shiftSuffix(shift, imm6)
        }

        // ADD / SUB (extended register).
        if ((u and 0x1F200000L) == 0x0B200000L) {
            val op = (word ushr 30) and 1
            val setFlags = ((word ushr 29) and 1) == 1
            val option = (word ushr 13) and 7
            val imm3 = (word ushr 10) and 7
            if (setFlags && rd == 31) {
                return (if (op == 0) "CMN " else "CMP ") + gpr(rn, sf, sp = true) + ", " + gpr(rm, sf) + extendSuffix(option, imm3)
            }
            val name = (if (op == 0) "ADD" else "SUB") + if (setFlags) "S" else ""
            return name + " " + gpr(rd, sf, sp = true) + ", " + gpr(rn, sf, sp = true) + ", " + gpr(rm, sf) + extendSuffix(option, imm3)
        }

        // Bitfield: SBFM / BFM / UBFM, with LSL / LSR / ASR aliases.
        if ((u and 0x1F800000L) == 0x13000000L) {
            val opc = (word ushr 29) and 3
            if (opc == 1) {
                val immr = (word ushr 16) and 0x3F
                val imms = (word ushr 10) and 0x3F
                return "BFM " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", #" + immr + ", #" + imms
            }
            val size = if (sf) 64 else 32
            val immr = (word ushr 16) and 0x3F
            val imms = (word ushr 10) and 0x3F
            if (opc == 2) {
                if (imms == size - 1 && immr == 0) return "MOV " + gpr(rd, sf) + ", " + gpr(rn, sf)
                if (imms == size - 1) return "LSR " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", #" + ((size - immr) % size)
                if (imms == immr - 1 && immr != 0) return "LSL " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", #" + (size - immr)
                return "UBFM " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", #" + immr + ", #" + imms
            }
            if (imms == size - 1 && immr == 0) return "MOV " + gpr(rd, sf) + ", " + gpr(rn, sf)
            if (imms == size - 1) return "ASR " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", #" + immr
            return "SBFM " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", #" + immr + ", #" + imms
        }

        // MADD / MSUB (MUL alias when Ra is XZR/WZR).
        if ((u and 0x7FE00000L) == 0x1B000000L) {
            val isSub = ((word ushr 15) and 1) == 1
            val ra = (word ushr 10) and 0x1F
            if (!isSub && ra == 31) return "MUL " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf)
            return (if (isSub) "MSUB " else "MADD ") + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf) + ", " + gpr(ra, sf)
        }
        // SDIV / UDIV.
        if ((u and 0x7FE0FC00L) == 0x1AC00800L) return "SDIV " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf)
        if ((u and 0x7FE0FC00L) == 0x1AC00C00L) return "UDIV " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf)
        // LSLV / LSRV / ASRV / RORV (shifted register).
        if ((u and 0x7FE0FC00L) == 0x1AC02000L) return "LSLV " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf)
        if ((u and 0x7FE0FC00L) == 0x1AC02400L) return "LSRV " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf)
        if ((u and 0x7FE0FC00L) == 0x1AC02800L) return "ASRV " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf)
        if ((u and 0x7FE0FC00L) == 0x1AC02C00L) return "RORV " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf)
        // RBIT / REV16 / REV32 / REV / CLZ / CLS.
        if ((u and 0xFFFFFC00L) == 0xDAC00000L) return regOp("RBIT", word, sf)
        if ((u and 0xFFFFFC00L) == 0xDAC00400L) return regOp("REV16", word, sf)
        if ((u and 0xFFFFFC00L) == 0xDAC00800L) return regOp("REV32", word, sf)
        if ((u and 0xFFFFFC00L) == 0xDAC00C00L) return regOp("REV", word, sf)
        if ((u and 0xFFFFFC00L) == 0xDAC01000L) return regOp("CLZ", word, sf)
        if ((u and 0xFFFFFC00L) == 0xDAC01400L) return regOp("CLS", word, sf)
        // Conditional select (CSEL / CSINC / CSINV / CSNEG, CSET alias).
        val csel = u and 0x7FE00C00L
        if (csel == 0x1A800000L || csel == 0x1A800400L || csel == 0x1A800800L || csel == 0x5A800C00L) {
            val cond = (word ushr 12) and 0xF
            if (csel == 0x1A800400L && rn == 31 && rm == 31) {
                return "CSET " + gpr(rd, sf) + ", " + condName(cond xor 1)
            }
            val name = when (csel) {
                0x1A800000L -> "CSEL"
                0x1A800400L -> "CSINC"
                0x1A800800L -> "CSINV"
                else -> "CSNEG"
            }
            return name + " " + gpr(rd, sf) + ", " + gpr(rn, sf) + ", " + gpr(rm, sf) + ", " + condName(cond)
        }

        // Loads and stores.
        val size = (word ushr 30) and 3
        val opc = (word ushr 22) and 3
        // Unsigned immediate: LDR / STR / LDRB / LDRH / LDRSW / LDRSB / LDRSH.
        if ((u and 0xFFC00000L) == (((size shl 30) or (0b111001 shl 24) or (opc shl 22)).toLong() and 0xFFFFFFFFL)) {
            val name = loadStoreName(opc, size) ?: return null
            val isSigned = opc == 2
            val regSize = size == 3 || (isSigned && size == 2)
            val imm = ((word ushr 10) and 0xFFF) shl size
            val base = gpr(rn, true, sp = true)
            val addr = if (imm == 0) "[$base]" else "[$base, #$imm]"
            return name + " " + gpr(rd, regSize) + ", " + addr
        }
        // Pre-index / post-index / unscaled: LDUR / STUR / LDR / STR
        // (plus the signed-load forms LDURSB / LDURSH / LDURSW).
        if ((u and 0xFFC00000L) == (((size shl 30) or (0b111000 shl 24) or (opc shl 22)).toLong() and 0xFFFFFFFFL)) {
            val mode = (word ushr 10) and 3
            val imm9 = signExtend(((word ushr 12) and 0x1FF).toLong(), 9)
            val regSize = size == 3 || opc == 2 && size == 2
            val base = gpr(rn, true, sp = true)
            val unscaledName: String
            val indexedName: String
            when (opc) {
                0 -> {
                    unscaledName = "STUR"
                    indexedName = "STR"
                }
                1 -> {
                    unscaledName = "LDUR"
                    indexedName = "LDR"
                }
                2 -> when (size) {
                    0 -> {
                        unscaledName = "LDURSB"
                        indexedName = "LDRSB"
                    }
                    1 -> {
                        unscaledName = "LDURSH"
                        indexedName = "LDRSH"
                    }
                    2 -> {
                        unscaledName = "LDURSW"
                        indexedName = "LDRSW"
                    }
                    else -> return null
                }
                else -> return null
            }
            return when (mode) {
                0 -> unscaledName + " " + gpr(rd, regSize) + addrImm(base, imm9)
                1 -> indexedName + " " + gpr(rd, regSize) + ", [$base], #${imm9 shl size}"
                3 -> indexedName + " " + gpr(rd, regSize) + ", [$base, #${imm9 shl size}]!"
                else -> null
            }
        }
        // Register offset: LDR / STR with [Xn, Xm]. Bit 24 is 0 here,
        // which is what separates this form from the unsigned-immediate
        // form above (bit 24 is 1 there).
        if ((u and 0xFFC00C00L) == (((size shl 30) or (0b111 shl 27) or (opc shl 22) or 0x0800).toLong() and 0xFFFFFFFFL)) {
            val name = loadStoreName(opc, size) ?: return null
            val isSigned = opc == 2
            val regSize = size == 3 || (isSigned && size == 2)
            val option = (word ushr 13) and 7
            val scaled = ((word ushr 12) and 1) == 1
            val ext = if (option == 3 && scaled) ", LSL #$size" else ""
            return name + " " + gpr(rd, regSize) + ", [" + gpr(rn, true, sp = true) + ", " + gpr(rm, true) + ext + "]"
        }
        // Literal: LDR (literal) / LDRSW (literal).
        if ((u and 0xFF000000L) == 0x18000000L || (u and 0xFF000000L) == 0x58000000L || (u and 0xFF000000L) == 0x98000000L) {
            val is64 = (u and 0xFF000000L) != 0x18000000L
            val offset = signExtend(((word ushr 5) and 0x7FFFF).toLong(), 19) shl 2
            return "LDR " + gpr(rd, is64) + ", " + addressText(pc + offset)
        }
        // Pair: LDP / STP / LDPSW (signed offset, pre-index, post-index).
        if ((u and 0x7F000000L) == 0x29000000L) {
            val is64 = sf
            val isLoad = ((word ushr 22) and 1) == 1
            val mode = (word ushr 23) and 3
            if (mode == 0) return null
            val scale = if (is64) 8 else 4
            val imm = signExtend(((word ushr 15) and 0x7F).toLong(), 7) * scale
            val rt2 = (word ushr 10) and 0x1F
            val base = gpr(rn, true, sp = true)
            val regs = gpr(rd, is64) + ", " + gpr(rt2, is64)
            return when (mode) {
                1 -> (if (isLoad) "LDP " else "STP ") + regs + ", [$base, #$imm]"
                3 -> (if (isLoad) "LDP " else "STP ") + regs + ", [$base, #$imm]!"
                else -> (if (isLoad) "LDP " else "STP ") + regs + ", [$base], #$imm"
            }
        }
        if ((u and 0xFFC00000L) == 0x69400000L) {
            val mode = (word ushr 23) and 3
            if (mode == 0) return null
            val imm = signExtend(((word ushr 15) and 0x7F).toLong(), 7) * 4
            val rt2 = (word ushr 10) and 0x1F
            val base = gpr(rn, true, sp = true)
            val regs = gpr(rd, false) + ", " + gpr(rt2, false)
            return when (mode) {
                1 -> "LDPSW " + regs + ", [$base, #$imm]"
                3 -> "LDPSW " + regs + ", [$base, #$imm]!"
                else -> "LDPSW " + regs + ", [$base], #$imm"
            }
        }
        return null
    }

    private fun regOp(name: String, word: Int, sf: Boolean): String {
        val rn = (word ushr 5) and 0x1F
        val rd = word and 0x1F
        return name + " " + gpr(rd, sf) + ", " + gpr(rn, sf)
    }

    private fun extendSuffix(option: Int, imm3: Int): String {
        val name = when (option) {
            0 -> "UXTB"
            1 -> "UXTH"
            2 -> "UXTW"
            3 -> "LSL"
            4 -> "SXTB"
            5 -> "SXTH"
            6 -> "SXTW"
            else -> "SXTX"
        }
        return if (imm3 == 0) " " + name else " " + name + " #" + imm3
    }

    private fun addrImm(base: String, offset: Long): String =
        if (offset == 0L) ", [$base]" else ", [$base, #$offset]"

    // opc 0 = store, 1 = load, 2 = signed load. Returns null for reserved combos.
    private fun loadStoreName(opc: Int, size: Int): String? {
        return when (opc) {
            0 -> when (size) {
                0 -> "STRB"
                1 -> "STRH"
                2 -> "STR"
                else -> "STR"
            }
            1 -> when (size) {
                0 -> "LDRB"
                1 -> "LDRH"
                2 -> "LDR"
                else -> "LDR"
            }
            2 -> when (size) {
                0 -> "LDRSB"
                1 -> "LDRSH"
                2 -> "LDRSW"
                else -> null
            }
            else -> null
        }
    }
}

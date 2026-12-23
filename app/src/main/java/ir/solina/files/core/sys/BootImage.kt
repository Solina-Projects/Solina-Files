package ir.solina.files.core.sys

import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.NativeTooling
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import ir.solina.files.core.fs.LocalFileAccess
import java.security.MessageDigest
import java.util.UUID

data class BootImageInfo(
    val headerVersion: Int, val pageSize: Int, val kernelSize: Long, val ramdiskSize: Long,
    val secondSize: Long, val dtbSize: Long, val signatureSize: Long, val osVersion: String,
    val name: String, val cmdline: String, val kernelAddr: Long, val ramdiskAddr: Long,
    val recoveryDtboSize: Long = 0, val recoveryDtboOffset: Long = 0, val osPatchLevel: String = "",
) {
    val hasSecond: Boolean get() = secondSize > 0
    val hasDtb: Boolean get() = dtbSize > 0
    val hasSignature: Boolean get() = signatureSize > 0
    internal val sizes get() = longArrayOf(kernelSize, ramdiskSize, secondSize, recoveryDtboSize, dtbSize, signatureSize)
}

data class BootPart(val name: String, val file: File)
class BootImageException(message: String) : Exception(message)

/** File-only boot image operations. Rebuilt images are unsigned; AVB is not rebuilt. */
object BootImage {
    private val headerSizes = intArrayOf(1632, 1648, 1660, 1580, 1584)
    private val names = listOf("kernel", "ramdisk", "second", "recovery_dtbo", "dtb", "signature")
    private data class Part(val slot: Int, val offset: Long, val size: Long)
    private data class Plan(val info: BootImageInfo, val parts: List<Part>)
    private fun fail(code: String): Nothing = throw BootImageException(code)
    private fun check(ok: Boolean, code: String) { if (!ok) fail(code) }
    private fun buf(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
    private fun u32(b: ByteBuffer, at: Int) = b.getInt(at).toLong() and 0xffffffffL
    private fun align(n: Long, page: Long) = (n + page - 1) / page * page
    private fun str(b: ByteArray, start: Int, end: Int): String {
        val slice = b.copyOfRange(start, end)
        return String(slice, 0, slice.indexOf(0).let { if (it < 0) slice.size else it }, Charsets.UTF_8).trim()
    }
    private fun makeInfo(head: ByteArray, v: Int, page: Int, os: Long, ka: Long, ra: Long, sizes: LongArray, rec: Long): BootImageInfo {
        check(v in 0..4 && head.size >= headerSizes[v], "bad-header-size")
        check(page in headerSizes[v]..1048576 && page % 512 == 0, "bad-page-size")
        val version = os ushr 11
        val osText = if (version == 0L) "" else "${version shr 14}.${(version shr 7) and 127}.${version and 127}"
        val month = (os and 15).toInt()
        val patch = if (month in 1..12) "${2000 + ((os shr 4) and 127)}-${month.toString().padStart(2, '0')}" else ""
        val cmd = if (v >= 3) str(head, 44, 1580) else listOf(str(head, 64, 576), str(head, 608, 1632)).filter { it.isNotEmpty() }.joinToString(" ")
        return BootImageInfo(v, page, sizes[0], sizes[1], sizes[2], sizes[4], sizes[5], osText,
            if (v >= 3) "" else str(head, 48, 64), cmd, ka, ra, sizes[3], rec, patch)
    }

    private fun jvmInfo(head: ByteArray): BootImageInfo {
        check(head.size >= 1580, "too-small")
        check(head.copyOfRange(0, 8).contentEquals("ANDROID!".toByteArray()), "bad-magic")
        val b = buf(head)
        val field = u32(b, 40)
        val v = if (field in 1..4) field.toInt() else 0
        check(head.size >= headerSizes[v], "too-small")
        val sizes = LongArray(6)
        sizes[0] = u32(b, 8)
        return if (v >= 3) {
            check(u32(b, 20) == headerSizes[v].toLong(), "bad-header-size")
            sizes[1] = u32(b, 12)
            if (v == 4) sizes[5] = u32(b, 1580)
            makeInfo(head, v, 4096, u32(b, 16), 0, 0, sizes, 0)
        } else {
            if (v > 0) check(u32(b, 1644) == headerSizes[v].toLong(), "bad-header-size")
            sizes[1] = u32(b, 16); sizes[2] = u32(b, 24)
            if (v > 0) sizes[3] = u32(b, 1632)
            sizes[4] = if (v == 2) u32(b, 1648) else if (v == 0) field else 0
            makeInfo(head, v, u32(b, 36).toInt(), u32(b, 44), u32(b, 12), u32(b, 20), sizes,
                if (sizes[3] > 0) b.getLong(1636) else 0)
        }
    }

    private fun layout(info: BootImageInfo): List<Part> {
        val page = info.pageSize.toLong()
        var at = page
        return buildList {
            info.sizes.forEachIndexed { slot, size ->
                check(size in 0..0xffffffffL, "bad-layout")
                if (size == 0L) return@forEachIndexed
                if (slot == 3) {
                    check(info.recoveryDtboOffset >= at && info.recoveryDtboOffset % page == 0L, "bad-layout")
                    at = info.recoveryDtboOffset
                }
                check(at <= Long.MAX_VALUE - align(size, page), "bad-layout")
                add(Part(slot, at, size))
                at += align(size, page)
            }
        }
    }

    private fun plan(head: ByteArray, native: Boolean): Plan {
        if (native) NativeTooling.bytes(NativeTooling.BOOT_LAYOUT, head)?.let { packet ->
            runCatching {
                val p = NativeTooling.packet(packet)
                val v = p.int; val hs = p.int; val page = p.int
                fun u() = p.int.toLong() and 0xffffffffL
                val os = u(); val ka = u(); val ra = u()
                val sizes = LongArray(6) { p.long }; val rec = p.long
                require(v in 0..4 && hs == headerSizes[v])
                val info = makeInfo(head, v, page, os, ka, ra, sizes, rec)
                val count = p.int
                require(count in 0..6)
                val parts = List(count) { Part(p.int, p.long, p.long) }
                require(!p.hasRemaining() && parts == layout(info))
                Plan(info, parts)
            }.getOrNull()?.let { return it }
        }
        val info = jvmInfo(head)
        return Plan(info, layout(info))
    }
    private fun readHead(raf: RandomAccessFile) = ByteArray(minOf(1660, raf.length()).toInt()).also { raf.readFully(it) }
    fun parse(file: File, native: Boolean = true): BootImageInfo {
        check(file.isFile, "no-file")
        return RandomAccessFile(file, "r").use { plan(readHead(it), native).info }
    }
    fun partOffsets(info: BootImageInfo): List<Pair<String, Long>> = layout(info).map { names[it.slot] to it.offset }
    private fun validateLength(plan: Plan, length: Long) {
        check(length >= plan.info.pageSize && plan.parts.all { it.offset <= length && it.size <= length - it.offset }, "truncated")
    }
    private fun newStage(parent: File): File {
        check(parent.isDirectory || parent.mkdirs(), "repack-failed")
        return File(parent, ".solina-boot-${UUID.randomUUID()}").also { check(it.mkdir(), "repack-failed") }
    }
    // Stages contain only flat component files; never recursively follow links.
    private fun cleanStage(dir: File) {
        if (LocalFileAccess.isSymlink(dir)) { dir.delete(); return }
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }
    private fun present(file: File) = file.exists() || LocalFileAccess.isSymlink(file)
    private fun regular(file: File) = file.isFile && !LocalFileAccess.isSymlink(file)
    private fun copy(raf: RandomAccessFile, out: java.io.OutputStream, size: Long) {
        val buffer = ByteArray(128 * 1024)
        var left = size
        while (left > 0) {
            val n = minOf(left, buffer.size.toLong()).toInt()
            raf.readFully(buffer, 0, n)
            out.write(buffer, 0, n)
            left -= n
        }
    }

    fun unpack(file: File, outDir: File, native: Boolean = true): List<BootPart> {
        check(file.isFile, "no-file")
        val dest = outDir.absoluteFile
        check(!present(dest), "output-exists")
        val stage = newStage(dest.parentFile!!)
        try {
            val parts = RandomAccessFile(file, "r").use { raf ->
                val length = raf.length(); val modified = file.lastModified()
                val head = readHead(raf); val plan = plan(head, native)
                validateLength(plan, length)
                val code = if (native && NativeTooling.enabled && regular(file))
                    NativeBridge.tryToolBootUnpack(file.absolutePath,stage.absolutePath,head) else null
                if (code == null) {
                    for (p in plan.parts) {
                        raf.seek(p.offset)
                        File(stage, names[p.slot]).outputStream().use { copy(raf, it, p.size) }
                    }
                    File(stage, "header.bin").writeBytes(head.copyOf(headerSizes[plan.info.headerVersion]))
                } else check(code == 0, "truncated")
                check(raf.length() == length && file.lastModified() == modified, "truncated")
                val i = plan.info
                File(stage, "info.txt").writeText("header_version=${i.headerVersion}\npage_size=${i.pageSize}\n" +
                    names.zip(i.sizes.toList()).joinToString("\n") { (n, s) -> "${n}_size=$s" } +
                    "\nrecovery_dtbo_offset=${i.recoveryDtboOffset}\nos_version=${i.osVersion}\nos_patch_level=${i.osPatchLevel}\nname=${i.name}\ncmdline=${i.cmdline}\n")
                plan.parts.map { BootPart(names[it.slot], File(dest, names[it.slot])) }
            }
            check(!present(dest) && stage.renameTo(dest), "output-exists")
            return parts
        } finally { if (stage.exists()) cleanStage(stage) }
    }

    fun repack(unpackDir: File, outFile: File, native: Boolean = true): BootImageInfo {
        val header = File(unpackDir, "header.bin")
        check(regular(header), "no-header")
        val dest = outFile.absoluteFile
        check(!present(dest) || regular(dest), "output-exists")
        val oldTarget = if (present(dest)) dest.length() to dest.lastModified() else null
        check((names + "header.bin" + "info.txt").none { File(unpackDir, it).canonicalFile == dest.canonicalFile }, "output-exists")
        val dir = newStage(dest.parentFile!!)
        val stage = File(dir, "boot.img")
        try {
            val status = if (native && NativeTooling.enabled) NativeBridge.tryToolBootRepack(unpackDir.absolutePath, stage.absolutePath) else null
            if (status == null) repackJvm(unpackDir, stage)
            else check(status == 0, "repack-failed")
            val result = RandomAccessFile(stage, "r").use { raf ->
                val p = plan(readHead(raf), native)
                validateLength(p, raf.length()); p.info
            }
            val current = if (regular(dest)) dest.length() to dest.lastModified() else null
            check(current == oldTarget && (!present(dest) || regular(dest)), "output-exists")
            check(stage.renameTo(dest), "repack-failed")
            return result
        } finally { cleanStage(dir) }
    }

    private fun repackJvm(dir: File, stage: File) {
        val headerFile = File(dir, "header.bin")
        check(regular(headerFile) && headerFile.length() in 1580..1660, "no-header")
        val head = RandomAccessFile(headerFile, "r").use { readHead(it) }
        val info = plan(head, false).info
        val v = info.headerVersion
        check(head.size == headerSizes[v], "bad-header-size")
        val allowed = when (v) {
            0 -> setOf(0,1,2,4); 1 -> setOf(0,1,2,3); 2 -> setOf(0,1,2,3,4)
            else -> setOf(0,1)
        }
        val files = names.mapIndexed { slot, name ->
            val f = File(dir, name)
            if (slot == 5) null else if (present(f)) {
                check(slot in allowed && regular(f) && f.length() in 0..0xffffffffL, "bad-layout"); f
            } else {
                check(info.sizes[slot] == 0L && (slot != 0 || v >= 3), "missing-part"); null
            }
        }
        val sizes = LongArray(6) { files[it]?.length() ?: 0 }
        check((v >= 3 || sizes[0] > 0) && (sizes[0] > 0 || sizes[1] > 0), "no-kernel")
        val page = info.pageSize.toLong()
        val rec = if (sizes[3] > 0) page + sizes.take(3).sumOf { align(it, page) } else 0
        val sha = MessageDigest.getInstance("SHA-1")
        val buffer = ByteArray(128 * 1024)
        RandomAccessFile(stage, "rw").use { out ->
            out.write(ByteArray(info.pageSize))
            for ((slot, f) in files.withIndex()) {
                val hash = v < 3 && (slot < 3 || slot == 3 && v > 0 || slot == 4 && (v == 2 || v == 0 && (info.dtbSize > 0 || sizes[4] > 0)))
                if (f != null) {
                    val stamp = f.lastModified()
                    RandomAccessFile(f, "r").use { input ->
                        var left = sizes[slot]
                        while (left > 0) {
                            val n = minOf(left, buffer.size.toLong()).toInt()
                            input.readFully(buffer, 0, n); out.write(buffer, 0, n)
                            if (hash) sha.update(buffer, 0, n)
                            left -= n
                        }
                        check(input.length() == sizes[slot] && f.lastModified() == stamp, "truncated")
                    }
                }
                if (hash) sha.update(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sizes[slot].toInt()).array())
                out.write(ByteArray((align(sizes[slot], page) - sizes[slot]).toInt()))
            }
            val b = buf(head); b.putInt(8, sizes[0].toInt())
            if (v >= 3) {
                b.putInt(12, sizes[1].toInt()); if (v == 4) b.putInt(1580, 0)
            } else {
                b.putInt(16, sizes[1].toInt()); b.putInt(24, sizes[2].toInt())
                if (v == 0) {
                    check(sizes[4] !in 1..4, "bad-layout"); b.putInt(40, sizes[4].toInt())
                } else {
                    b.putInt(1632, sizes[3].toInt()); b.putLong(1636, rec)
                    if (v == 2) b.putInt(1648, sizes[4].toInt())
                }
                head.fill(0, 576, 608); sha.digest().copyInto(head, 576)
            }
            out.seek(0); out.write(head); out.fd.sync()
        }
    }
}

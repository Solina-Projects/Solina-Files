// Batch D: Android boot image (boot.img) parser, unpacker and repacker.
// Pure Kotlin, no root needed for files the app can read. Supports header
// versions 0–4. The header layout differs between v0–v2 and v3–v4, and v0
// has no header_version field at all (offset 40 is dt_size there), so the
// version is decided by checking the header_size field where it exists;
// when that check fails the image is treated as v0.
package ir.solina.files.core.sys

import ir.solina.files.core.nativebridge.NativeTooling
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class BootImageInfo(
    val headerVersion: Int,
    val pageSize: Int,
    val kernelSize: Long,
    val ramdiskSize: Long,
    val secondSize: Long,
    val dtbSize: Long,
    val signatureSize: Long,
    val osVersion: String,
    val name: String,
    val cmdline: String,
    val kernelAddr: Long,
    val ramdiskAddr: Long,
) {
    val hasSecond: Boolean get() = secondSize > 0
    val hasDtb: Boolean get() = dtbSize > 0
    val hasSignature: Boolean get() = signatureSize > 0
}

data class BootPart(
    val name: String,
    val file: File,
)

class BootImageException(message: String) : Exception(message)

object BootImage {

    private const val MAGIC = "ANDROID!"
    private const val V0_HEADER_SIZE = 1632
    private const val V1_HEADER_SIZE = 1648
    private const val V2_HEADER_SIZE = 1660
    private const val V3_HEADER_SIZE = 1580
    private const val V4_HEADER_SIZE = 1584
    private const val V3_PAGE_SIZE = 4096

    private fun align(value: Long, pageSize: Long): Long =
        ((value + pageSize - 1) / pageSize) * pageSize

    private fun u32(buf: ByteBuffer, offset: Int): Long =
        (buf.getInt(offset).toLong() and 0xFFFFFFFFL)

    private fun cString(bytes: ByteArray): String {
        val end = bytes.indexOf(0).let { if (it < 0) bytes.size else it }
        return String(bytes, 0, end, Charsets.UTF_8).trim()
    }

    private fun osVersionString(raw: Long): String {
        val major = (raw shr 25) and 0x7F
        val minor = (raw shr 18) and 0x7F
        val patch = raw and 0x7FFFF
        return if (major == 0L && minor == 0L && patch == 0L) "" else "$major.$minor.$patch"
    }

    fun parse(file: File, native: Boolean = true): BootImageInfo {
        if (!file.exists()) throw BootImageException("no-file")
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < V3_HEADER_SIZE) throw BootImageException("too-small")
            val head = ByteArray(minOf(2048L, raf.length()).toInt())
            raf.readFully(head)
            if (native) NativeTooling.bytes(NativeTooling.BOOT_HEADER, head)?.let { packet ->
                val result = runCatching {
                    val p = NativeTooling.packet(packet)
                    val version = p.int
                    val pageSize = p.int
                    val kernel = p.int.toLong() and 0xffffffffL
                    val ramdisk = p.int.toLong() and 0xffffffffL
                    val signature = p.int.toLong() and 0xffffffffL
                    val os = p.int.toLong() and 0xffffffffL
                    require(version in 3..4 && pageSize == V3_PAGE_SIZE && !p.hasRemaining())
                    BootImageInfo(version, pageSize, kernel, ramdisk, 0, 0, signature,
                        osVersionString(os), "", cString(head.copyOfRange(44, 44 + 1536)), 0, 0)
                }.getOrNull()
                if (result != null) return result
            }
            if (native) NativeTooling.bytes(NativeTooling.BOOT_LEGACY, head)?.let { packet ->
                val result = runCatching {
                    val p = NativeTooling.packet(packet)
                    val version = p.int
                    val page = p.int
                    fun field() = p.int.toLong() and 0xffffffffL
                    val kernel = field()
                    val ramdisk = field()
                    val second = field()
                    val dtb = field()
                    val os = field()
                    val kernelAddr = field()
                    val ramdiskAddr = field()
                    require(version in 0..2 && page > 0 && page % 512 == 0 && !p.hasRemaining())
                    val name = cString(head.copyOfRange(48, 64))
                    val cmdline = cString(head.copyOfRange(64, 576)) +
                        cString(head.copyOfRange(608, 1632)).let { if (it.isEmpty()) "" else " $it" }
                    BootImageInfo(version, page, kernel, ramdisk, second, dtb, 0,
                        osVersionString(os), name, cmdline.trim(), kernelAddr, ramdiskAddr)
                }.getOrNull()
                if (result != null) return result
            }
            val buf = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            val magic = String(head, 0, 8, Charsets.US_ASCII)
            if (magic != MAGIC) throw BootImageException("bad-magic")
            val versionField = u32(buf, 40).toInt()
            if (versionField != 3 && versionField != 4 && head.size < V2_HEADER_SIZE) {
                throw BootImageException("too-small")
            }
            return when (versionField) {
                3, 4 -> parseV3V4(buf, versionField)
                1, 2 -> parseV0V1V2(buf, versionField)
                else -> parseV0V1V2(buf, 0)
            }
        }
    }

    private fun parseV3V4(buf: ByteBuffer, version: Int): BootImageInfo {
        val headerSize = u32(buf, 20).toInt()
        val expected = if (version == 4) V4_HEADER_SIZE else V3_HEADER_SIZE
        if (headerSize != expected) throw BootImageException("bad-header-size")
        if (buf.capacity() < expected) throw BootImageException("too-small")
        val kernelSize = u32(buf, 8)
        val ramdiskSize = u32(buf, 12)
        val osVersion = u32(buf, 16)
        val cmdline = cString(buf.array().copyOfRange(44, 44 + 1536))
        val signatureSize = if (version == 4) u32(buf, V3_HEADER_SIZE) else 0L
        return BootImageInfo(
            headerVersion = version,
            pageSize = V3_PAGE_SIZE,
            kernelSize = kernelSize,
            ramdiskSize = ramdiskSize,
            secondSize = 0,
            dtbSize = 0,
            signatureSize = signatureSize,
            osVersion = osVersionString(osVersion),
            name = "",
            cmdline = cmdline,
            kernelAddr = 0,
            ramdiskAddr = 0,
        )
    }

    private fun parseV0V1V2(buf: ByteBuffer, version: Int): BootImageInfo {
        // v1/v2 carry a header_size field at the end of their header;
        // a v0 image never has that value there, which is how v0 is told
        // apart from a v1 image whose dt_size happens to be 1.
        val realVersion = when (version) {
            1 -> if (u32(buf, V1_HEADER_SIZE - 4).toInt() == V1_HEADER_SIZE) 1 else 0
            2 -> if (u32(buf, V2_HEADER_SIZE - 4).toInt() == V2_HEADER_SIZE) 2 else 0
            else -> 0
        }
        val pageSize = u32(buf, 36).toInt()
        if (pageSize <= 0 || pageSize % 512 != 0) throw BootImageException("bad-page-size")
        val kernelSize = u32(buf, 8)
        val ramdiskSize = u32(buf, 16)
        val secondSize = u32(buf, 24)
        val dtSize = if (realVersion == 0) u32(buf, 40) else 0L
        val dtbSize = if (realVersion == 2) u32(buf, V1_HEADER_SIZE) else 0L
        val osVersion = u32(buf, 44)
        val name = cString(buf.array().copyOfRange(48, 64))
        val cmdline = cString(buf.array().copyOfRange(64, 64 + 512)) +
            cString(buf.array().copyOfRange(608, 608 + 1024)).let { if (it.isEmpty()) "" else " $it" }
        return BootImageInfo(
            headerVersion = realVersion,
            pageSize = pageSize,
            kernelSize = kernelSize,
            ramdiskSize = ramdiskSize,
            secondSize = secondSize,
            dtbSize = if (realVersion == 2) dtbSize else dtSize,
            signatureSize = 0,
            osVersion = osVersionString(osVersion),
            name = name,
            cmdline = cmdline.trim(),
            kernelAddr = u32(buf, 12),
            ramdiskAddr = u32(buf, 20),
        )
    }

    // Offsets of each part inside the image, in order.
    fun partOffsets(info: BootImageInfo): List<Pair<String, Long>> {
        val page = info.pageSize.toLong()
        var offset = page
        val out = ArrayList<Pair<String, Long>>()
        fun add(name: String, size: Long) {
            if (size > 0) {
                out += name to offset
                offset += align(size, page)
            }
        }
        add("kernel", info.kernelSize)
        add("ramdisk", info.ramdiskSize)
        if (info.headerVersion < 3) {
            add("second", info.secondSize)
            if (info.headerVersion == 1) {
                // Recovery dtbo is not tracked in the info (size lives at
                // offset 1632); it is skipped here and preserved on repack
                // only when the caller keeps the original file.
            }
            add("dtb", info.dtbSize)
        }
        if (info.headerVersion == 4) add("signature", info.signatureSize)
        return out
    }

    fun unpack(file: File, outDir: File): List<BootPart> {
        val info = parse(file)
        outDir.mkdirs()
        val parts = ArrayList<BootPart>()
        RandomAccessFile(file, "r").use { raf ->
            for ((name, offset) in partOffsets(info)) {
                val size = when (name) {
                    "kernel" -> info.kernelSize
                    "ramdisk" -> info.ramdiskSize
                    "second" -> info.secondSize
                    "dtb" -> info.dtbSize
                    "signature" -> info.signatureSize
                    else -> 0L
                }
                val target = File(outDir, name)
                raf.seek(offset)
                copyBytes(raf, target, size)
                parts += BootPart(name, target)
            }
        }
        // Keep the original header bytes so repack can preserve fields
        // this parser does not model (recovery dtbo, ids, extra cmdline).
        RandomAccessFile(file, "r").use { raf ->
            val headerSize = when (info.headerVersion) {
                0 -> V0_HEADER_SIZE
                1 -> V1_HEADER_SIZE
                2 -> V2_HEADER_SIZE
                3 -> V3_HEADER_SIZE
                else -> V4_HEADER_SIZE
            }
            val header = ByteArray(headerSize)
            raf.seek(0)
            raf.readFully(header)
            File(outDir, "header.bin").writeBytes(header)
        }
        File(outDir, "info.txt").writeText(
            "header_version=${info.headerVersion}\npage_size=${info.pageSize}\n" +
                "kernel_size=${info.kernelSize}\nramdisk_size=${info.ramdiskSize}\n" +
                "second_size=${info.secondSize}\ndtb_size=${info.dtbSize}\n" +
                "signature_size=${info.signatureSize}\nos_version=${info.osVersion}\n" +
                "name=${info.name}\ncmdline=${info.cmdline}\n",
            Charsets.UTF_8,
        )
        return parts
    }

    private fun copyBytes(raf: RandomAccessFile, target: File, size: Long) {
        val buf = ByteArray(64 * 1024)
        var left = size
        target.outputStream().use { out ->
            while (left > 0) {
                val want = minOf(buf.size.toLong(), left).toInt()
                val read = raf.read(buf, 0, want)
                if (read <= 0) break
                out.write(buf, 0, read)
                left -= read
            }
        }
    }

    // Rebuilds a boot image from an unpack directory produced by unpack().
    // Sizes come from the part files; header fields are preserved from the
    // saved header.bin. Recovery dtbo (v1) is not rebuilt — repacking a v1
    // image drops it, which the UI states.
    fun repack(unpackDir: File, outFile: File): BootImageInfo {
        val headerFile = File(unpackDir, "header.bin")
        if (!headerFile.exists()) throw BootImageException("no-header")
        val header = headerFile.readBytes()
        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val magic = String(header, 0, 8, Charsets.US_ASCII)
        if (magic != MAGIC) throw BootImageException("bad-magic")
        val versionField = u32(buf, 40).toInt()
        val info = if (versionField == 3 || versionField == 4) parseV3V4(buf, versionField)
        else parseV0V1V2(buf, versionField)
        val pageSize = info.pageSize.toLong()

        fun partFile(name: String): File? = File(unpackDir, name).takeIf { it.exists() }
        val kernel = partFile("kernel")
        val ramdisk = partFile("ramdisk")
        val second = partFile("second")
        val dtb = partFile("dtb")
        val signature = partFile("signature")
        if (kernel == null) throw BootImageException("no-kernel")

        // Rewrite the size fields in the saved header.
        val out = ByteBuffer.wrap(header.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
        if (info.headerVersion >= 3) {
            out.putInt(8, kernel.length().toInt())
            out.putInt(12, (ramdisk?.length() ?: 0L).toInt())
            if (info.headerVersion == 4) out.putInt(V3_HEADER_SIZE, (signature?.length() ?: 0L).toInt())
        } else {
            out.putInt(8, kernel.length().toInt())
            out.putInt(16, (ramdisk?.length() ?: 0L).toInt())
            out.putInt(24, (second?.length() ?: 0L).toInt())
            if (info.headerVersion == 0) out.putInt(40, (dtb?.length() ?: 0L).toInt())
            if (info.headerVersion == 2) out.putInt(V1_HEADER_SIZE, (dtb?.length() ?: 0L).toInt())
        }
        val newInfo = parseHeaderBytes(out.array(), info.headerVersion)
        outFile.parentFile?.mkdirs()
        outFile.outputStream().use { sink ->
            sink.write(out.array())
            sink.write(ByteArray((align(out.array().size.toLong(), pageSize) - out.array().size).toInt()))
            fun writePart(f: File?) {
                if (f == null) return
                f.inputStream().use { it.copyTo(sink) }
                val pad = align(f.length(), pageSize) - f.length()
                if (pad > 0) sink.write(ByteArray(pad.toInt()))
            }
            writePart(kernel)
            writePart(ramdisk)
            if (info.headerVersion < 3) {
                writePart(second)
                writePart(dtb)
            }
            if (info.headerVersion == 4) writePart(signature)
        }
        return newInfo
    }

    private fun parseHeaderBytes(bytes: ByteArray, versionHint: Int): BootImageInfo {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return if (versionHint >= 3) parseV3V4(buf, versionHint) else parseV0V1V2(buf, versionHint)
    }
}

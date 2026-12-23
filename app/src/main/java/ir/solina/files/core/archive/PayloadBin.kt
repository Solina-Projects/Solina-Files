package ir.solina.files.core.archive

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeTooling
import ir.solina.files.core.nativebridge.NativeBridge
import java.nio.file.Files
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * OTA v2 `payload.bin` (Android update_engine) unpack.
 * Schema: https://android.googlesource.com/platform/system/update_engine/+/refs/tags/aml_doc_310851020/update_metadata.proto
 *
 * Layout: magic `CrAU`, version (u64 BE), manifest size (u64 BE),
 * [metadata signature size (u32 BE) when version == 2], the manifest
 * (a protobuf `DeltaArchiveManifest`), the metadata signature, then the
 * operation data blobs.
 *
 * The manifest is parsed by Rust with a bounded Kotlin compatibility reader —
 * no new dependency. A partition can be extracted when every one of its
 * operations is a full operation: REPLACE (raw bytes), REPLACE_BZ / REPLACE_XZ
 * (decompressed with the commons-compress streams the app already has),
 * ZERO (writes zeros) or DISCARD (leaves zeros). Partitions that need the
 * old partition image — BSDIFF, SOURCE_COPY, SOURCE_BSDIFF, MOVE, PUFFDIFF,
 * BROTLI, ZUCCHINI and friends — are listed as delta-only and are NOT
 * extracted: applying a delta without the source partition is impossible.
 * REPLACE blobs are SHA-256-checked against `data_sha256_hash` when present.
 */
data class PayloadExtent(val startBlock: Long, val numBlocks: Long)

data class PayloadOperation(
    val type: Int,
    val dataOffset: Long,
    val dataLength: Long,
    val dstLength: Long,
    val dstExtents: List<PayloadExtent>,
    val dataSha256: ByteArray?,
) {
    val typeName: String get() = PayloadBin.opTypeName(type)
}

data class PayloadPartition(
    val name: String,
    val size: Long,
    val operations: List<PayloadOperation>,
) {
    /** True when the partition can be rebuilt from the payload alone. */
    val fullExtractable: Boolean get() = operations.isNotEmpty() && operations.all { it.type in PayloadBin.FULL_OP_TYPES }
    val hasDeltaOps: Boolean get() = !fullExtractable
}

data class PayloadManifest(
    val version: Long,
    val blockSize: Long,
    val partitions: List<PayloadPartition>,
    /** Absolute file offset where the operation data blobs start. */
    val dataBaseOffset: Long,
)

object PayloadBin {

    const val PAYLOAD_NAME = "payload.bin"

    val FULL_OP_TYPES = setOf(OP_REPLACE, OP_REPLACE_BZ, OP_REPLACE_XZ, OP_ZERO, OP_DISCARD)

    const val OP_REPLACE = 0
    const val OP_REPLACE_BZ = 1
    const val OP_MOVE = 2
    const val OP_BSDIFF = 3
    const val OP_SOURCE_COPY = 4
    const val OP_SOURCE_BSDIFF = 5
    const val OP_ZERO = 6
    const val OP_DISCARD = 7
    const val OP_REPLACE_XZ = 8
    const val OP_PUFFDIFF = 9
    const val OP_BROTLI = 10
    const val OP_ZUCCHINI = 12

    fun opTypeName(type: Int): String = when (type) {
        OP_REPLACE -> "REPLACE"
        OP_REPLACE_BZ -> "REPLACE_BZ"
        OP_MOVE -> "MOVE"
        OP_BSDIFF -> "BSDIFF"
        OP_SOURCE_COPY -> "SOURCE_COPY"
        OP_SOURCE_BSDIFF -> "SOURCE_BSDIFF"
        OP_ZERO -> "ZERO"
        OP_DISCARD -> "DISCARD"
        OP_REPLACE_XZ -> "REPLACE_XZ"
        OP_PUFFDIFF -> "PUFFDIFF"
        OP_BROTLI -> "BROTLI"
        OP_ZUCCHINI -> "ZUCCHINI"
        else -> "OP_$type"
    }

    fun isPayload(file: File): Boolean =
        file.name.equals(PAYLOAD_NAME, ignoreCase = true) || hasMagic(file)

    private fun hasMagic(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(4)
            var off = 0
            while (off < 4) {
                val n = input.read(head, off, 4 - off)
                if (n < 0) break
                off += n
            }
            off == 4 && head.contentEquals("CrAU".toByteArray(Charsets.US_ASCII))
        }
    }.getOrDefault(false)

    fun parse(file: File, native: Boolean = true): PayloadManifest {
        if (!file.isFile) throw IOException(tr(R.string.b1_payload_not_payload))
        file.inputStream().buffered().use { input ->
            val header = ByteArray(20)
            readFully(input, header)
            if (!header.copyOf(4).contentEquals("CrAU".toByteArray(Charsets.US_ASCII))) {
                throw IOException(tr(R.string.b1_payload_not_payload))
            }
            val version = beLong(header, 4)
            if (version != 2L) throw IOException(tr(R.string.b1_payload_bad_manifest))
            val manifestSize = beLong(header, 12)
            if (manifestSize < 0 || manifestSize > file.length() || manifestSize > 64L * 1024 * 1024) {
                throw IOException(tr(R.string.b1_payload_bad_manifest))
            }
            val headerSize = 24L
            val sigBytes = ByteArray(4)
            readFully(input, sigBytes)
            val signatureSize = beInt(sigBytes, 0).toLong() and 0xFFFFFFFFL
            if (headerSize + manifestSize + signatureSize > file.length()) throw IOException(tr(R.string.b1_payload_bad_manifest))
            val manifestBytes = ByteArray(manifestSize.toInt())
            readFully(input, manifestBytes)
            val dataBaseOffset = headerSize + manifestSize + signatureSize
            val result = if (native) readNativeManifest(manifestBytes, version, dataBaseOffset) else null
            return (result ?: parseManifest(manifestBytes, version, dataBaseOffset)).also { validateManifest(it, file.length()) }
        }
    }

    private fun badManifest(): Nothing = throw IOException(tr(R.string.b1_payload_bad_manifest))

    private fun readNativeManifest(bytes: ByteArray, version: Long, base: Long): PayloadManifest? {
        val raw = NativeTooling.bytes(NativeTooling.PAYLOAD, bytes) ?: return null
        return runCatching {
            val p = NativeTooling.packet(raw)
            fun sized(max: Int): ByteArray {
                val n = p.int
                require(n in 0..max && n <= p.remaining())
                return ByteArray(n).also { p.get(it) }
            }
            val block = p.long
            val count = p.int
            require(count in 1..4096)
            var remainingOps = 200_000
            var remainingExtents = 1_000_000
            val parts = List(count) {
                val name = String(sized(255), Charsets.UTF_8)
                val size = p.long
                val ops = p.int
                require(ops in 0..remainingOps)
                remainingOps -= ops
                val operations = List(ops) {
                    val type = p.int
                    val offset = p.long
                    val len = p.long
                    val dst = p.long
                    val hash = sized(32).takeIf { it.isNotEmpty() }
                    val extents = p.int
                    require(extents in 0..remainingExtents && extents <= p.remaining() / 16)
                    remainingExtents -= extents
                    PayloadOperation(type, offset, len, dst,
                        List(extents) { PayloadExtent(p.long, p.long) }, hash)
                }
                PayloadPartition(name, size, operations)
            }
            require(!p.hasRemaining())
            PayloadManifest(version, block, parts, base)
        }.getOrNull()
    }

    private fun validateManifest(manifest: PayloadManifest, fileSize: Long) {
        if (manifest.blockSize !in 1..0xffffffffL || manifest.partitions.size > 4096) badManifest()
        val available = fileSize - manifest.dataBaseOffset
        val names = HashSet<String>()
        var operations = 0L
        var extents = 0L
        for (partition in manifest.partitions) {
            if (partition.name.length !in 1..255 || partition.name.any { it == '/' || it == '\\' || it.code < 32 } ||
                !names.add(partition.name) || partition.size < 0) badManifest()
            operations += partition.operations.size
            if (operations > 200_000) badManifest()
            for (op in partition.operations) {
                if (op.type < 0 || op.dataOffset !in 0..available || op.dataLength !in 0..(available-op.dataOffset) ||
                    op.dstLength < 0 || (op.dataSha256 != null && op.dataSha256.size != 32)) badManifest()
                extents += op.dstExtents.size
                if (extents > 1_000_000) badManifest()
            }
        }
    }

    private fun parseManifest(bytes: ByteArray, version: Long, dataBaseOffset: Long): PayloadManifest {
        var blockSize = 4096L
        val budget = ParseBudget()
        val partitions = ArrayList<PayloadPartition>()
        val reader = ProtoReader(bytes, 0, bytes.size)
        while (!reader.atEnd) {
            val (field, wire) = reader.readTag()
            when {
                field == 3 && wire == 0 -> blockSize = reader.readVarint()
                field == 13 && wire == 2 -> { if (partitions.size >= 4096) badManifest(); partitions += parsePartition(reader.readBytes(), budget) }
                else -> reader.skip(wire)
            }
        }
        if (partitions.isEmpty()) throw IOException(tr(R.string.b1_payload_empty))
        return PayloadManifest(version, blockSize, partitions, dataBaseOffset)
    }

    private class ParseBudget(var ops: Int = 0, var extents: Int = 0)

    private fun parsePartition(bytes: ByteArray, budget: ParseBudget): PayloadPartition {
        var name = ""
        var size = 0L
        val operations = ArrayList<PayloadOperation>()
        val reader = ProtoReader(bytes, 0, bytes.size)
        while (!reader.atEnd) {
            val (field, wire) = reader.readTag()
            when {
                field == 1 && wire == 2 -> name = reader.readBytes().let { raw ->
                    if (raw.size !in 1..255) badManifest()
                    Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString()
                }
                field == 7 && wire == 2 -> size = parsePartitionInfo(reader.readBytes())
                field == 8 && wire == 2 -> { if (++budget.ops > 200_000) badManifest(); operations += parseOperation(reader.readBytes(), budget) }
                else -> reader.skip(wire)
            }
        }
        return PayloadPartition(name, size, operations)
    }

    private fun parsePartitionInfo(bytes: ByteArray): Long {
        var size = 0L
        val reader = ProtoReader(bytes, 0, bytes.size)
        while (!reader.atEnd) {
            val (field, wire) = reader.readTag()
            if (field == 1 && wire == 0) size = reader.readVarint() else reader.skip(wire)
        }
        return size
    }

    private fun parseOperation(bytes: ByteArray, budget: ParseBudget): PayloadOperation {
        var type = -1
        var dataOffset = 0L
        var dataLength = 0L
        var dstLength = 0L
        var sha: ByteArray? = null
        val dstExtents = ArrayList<PayloadExtent>()
        val reader = ProtoReader(bytes, 0, bytes.size)
        while (!reader.atEnd) {
            val (field, wire) = reader.readTag()
            when {
                field == 1 && wire == 0 -> type = reader.readVarint().also { if (it !in 0..Int.MAX_VALUE.toLong()) badManifest() }.toInt()
                field == 2 && wire == 0 -> dataOffset = reader.readVarint()
                field == 3 && wire == 0 -> dataLength = reader.readVarint()
                field == 6 && wire == 2 -> { if (++budget.extents > 1_000_000) badManifest(); dstExtents += parseExtent(reader.readBytes()) }
                field == 7 && wire == 0 -> dstLength = reader.readVarint()
                field == 8 && wire == 2 -> sha = reader.readBytes()
                else -> reader.skip(wire)
            }
        }
        if (type < 0) throw IOException(tr(R.string.b1_payload_bad_manifest))
        return PayloadOperation(type, dataOffset, dataLength, dstLength, dstExtents, sha?.takeIf { it.isNotEmpty() })
    }

    private fun parseExtent(bytes: ByteArray): PayloadExtent {
        var start = 0L
        var num = 0L
        val reader = ProtoReader(bytes, 0, bytes.size)
        while (!reader.atEnd) {
            val (field, wire) = reader.readTag()
            when {
                field == 1 && wire == 0 -> start = reader.readVarint()
                field == 2 && wire == 0 -> num = reader.readVarint()
                else -> reader.skip(wire)
            }
        }
        return PayloadExtent(start, num)
    }

    /**
     * Extract one full-extractable partition into [destDir] as `<name>.img`
     * and return the written file. Throws for delta-only partitions.
     */
    fun extract(file: File, partition: PayloadPartition, destDir: File): File {
        val manifest = parse(file)
        val target = manifest.partitions.firstOrNull { it.name == partition.name }
            ?: throw IOException(tr(R.string.b1_payload_no_partition, partition.name))
        if (!target.fullExtractable) throw IOException(tr(R.string.b1_payload_delta_only, target.name))
        if (!destDir.mkdirs() && !destDir.isDirectory) throw IOException(tr(R.string.b1_payload_bad_manifest))
        val out = File(destDir, "${target.name}.img")
        if (out.exists()) throw IOException(tr(R.string.common_already_exists, out.name))
        if (target.size <= 0) badManifest()
        val occupied = ArrayList<Pair<Long, Long>>()
        var writtenLimit = target.size
        val outputSizes = target.operations.map { op ->
            var total = 0L
            for (extent in op.dstExtents) {
                if (extent.startBlock < 0 || extent.numBlocks < 0 ||
                    extent.startBlock > target.size / manifest.blockSize ||
                    extent.numBlocks > target.size / manifest.blockSize - extent.startBlock) badManifest()
                val length = extent.numBlocks * manifest.blockSize
                if (length > 0) occupied += extent.startBlock to (extent.startBlock + extent.numBlocks)
                if (length > target.size - total) badManifest()
                total += length
            }
            if (total <= 0 || (op.dstLength != 0L && op.dstLength != total) ||
                (op.type == OP_REPLACE && op.dataLength != total)) badManifest()
            if (total > writtenLimit) badManifest()
            writtenLimit -= total
            total
        }
        occupied.sortBy { it.first }
        for (i in 1 until occupied.size) if (occupied[i-1].second > occupied[i].first) badManifest()
        val pending = File.createTempFile(".payload-", ".part", destDir)
        try {
            RandomAccessFile(file, "r").use { payload ->
                RandomAccessFile(pending, "rw").use { image ->
                    image.setLength(target.size)
                    for ((index, op) in target.operations.withIndex()) {
                        val expected = outputSizes[index]
                        when (op.type) {
                            OP_REPLACE -> {
                                val raw = blobStream(payload, manifest.dataBaseOffset + op.dataOffset, op.dataLength)
                                val hashed = hashing(raw, op.dataSha256)
                                writeToExtents(image, manifest.blockSize, op.dstExtents, hashed, op.dataLength)
                                hashed.check()
                            }
                            OP_REPLACE_BZ -> {
                                val raw = blobStream(payload, manifest.dataBaseOffset + op.dataOffset, op.dataLength)
                                val hashed = hashing(raw, op.dataSha256)
                                BZip2CompressorInputStream(hashed.buffered()).use { decoded ->
                                    writeToExtents(image, manifest.blockSize, op.dstExtents, decoded, expected)
                                }
                                hashed.check()
                            }
                            OP_REPLACE_XZ -> {
                                val raw = blobStream(payload, manifest.dataBaseOffset + op.dataOffset, op.dataLength)
                                val hashed = hashing(raw, op.dataSha256)
                                XZCompressorInputStream(hashed.buffered(), false, 128 * 1024).use { decoded ->
                                    writeToExtents(image, manifest.blockSize, op.dstExtents, decoded, expected)
                                }
                                hashed.check()
                            }
                            OP_ZERO -> writeZeros(image, manifest.blockSize, op.dstExtents)
                            OP_DISCARD -> Unit
                            else -> throw IOException(tr(R.string.b1_payload_delta_only, target.name))
                        }
                    }
                    image.fd.sync()
                }
            }
            // Native no-replace rename rejects even a late collision. Only use
            // the platform move when JNI was unavailable, never after rejection.
            val unused = File(destDir, pending.name + ".unused")
            val state = NativeBridge.tryRenameGroup(arrayOf(pending.path, out.path, unused.path), true)
            if (state == null) Files.move(pending.toPath(), out.toPath())
            else if (state.singleOrNull() != 1) {
                if (out.exists()) throw IOException(tr(R.string.common_already_exists, out.name))
                badManifest()
            }
            return out
        } finally { pending.delete() }
    }

    private fun blobStream(payload: RandomAccessFile, offset: Long, length: Long): InputStream {
        payload.seek(offset)
        var remaining = length
        return object : InputStream() {
            override fun read(): Int {
                if (remaining <= 0) return -1
                val b = payload.read()
                if (b < 0) return -1
                remaining--
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = payload.read(b, off, minOf(len.toLong(), remaining).toInt())
                if (n > 0) remaining -= n
                return n
            }
        }
    }

    private class HashingInputStream(
        private val inner: InputStream,
        private val expected: ByteArray?,
    ) : InputStream() {
        private val digest: MessageDigest? = expected?.let { MessageDigest.getInstance("SHA-256") }

        override fun read(): Int {
            val b = inner.read()
            if (b >= 0) digest?.update(b.toByte())
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = inner.read(b, off, len)
            if (n > 0) digest?.update(b, off, n)
            return n
        }

        override fun close() = inner.close()

        fun check() {
            val d = digest ?: return
            val actual = d.digest()
            if (!actual.contentEquals(expected)) throw IOException(tr(R.string.b1_payload_bad_hash))
        }
    }

    private fun hashing(inner: InputStream, expected: ByteArray?): HashingInputStream =
        HashingInputStream(inner, expected)

    private fun writeToExtents(
        image: RandomAccessFile,
        blockSize: Long,
        extents: List<PayloadExtent>,
        input: InputStream,
        expectedBytes: Long,
    ) {
        val buf = ByteArray(1 shl 16)
        var remaining = expectedBytes
        for (extent in extents) {
            if (remaining <= 0) break
            image.seek(extent.startBlock * blockSize)
            var extentBytes = extent.numBlocks * blockSize
            while (extentBytes > 0 && remaining > 0) {
                val want = minOf(buf.size.toLong(), extentBytes, remaining).toInt()
                val n = input.read(buf, 0, want)
                if (n <= 0) throw IOException(tr(R.string.b1_payload_short_data))
                image.write(buf, 0, n)
                extentBytes -= n
                remaining -= n
            }
        }
        if (remaining > 0 || input.read() != -1) throw IOException(tr(R.string.b1_payload_short_data))
    }

    private fun writeZeros(image: RandomAccessFile, blockSize: Long, extents: List<PayloadExtent>) {
        val zeros = ByteArray(1 shl 16)
        for (extent in extents) {
            image.seek(extent.startBlock * blockSize)
            var left = extent.numBlocks * blockSize
            while (left > 0) {
                val n = minOf(zeros.size.toLong(), left).toInt()
                image.write(zeros, 0, n)
                left -= n
            }
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n <= 0) throw IOException(tr(R.string.b1_payload_short_data))
            off += n
        }
    }

    private fun beLong(bytes: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (bytes[off + i].toLong() and 0xFF)
        return v
    }

    private fun beInt(bytes: ByteArray, off: Int): Int {
        var v = 0
        for (i in 0 until 4) v = (v shl 8) or (bytes[off + i].toInt() and 0xFF)
        return v
    }

    /** Minimal protobuf reader: varints, length-delimited fields, skipping. */
    private class ProtoReader(private val bytes: ByteArray, private var pos: Int, private val end: Int) {
        val atEnd: Boolean get() = pos >= end

        fun readTag(): Pair<Int, Int> {
            val tag = readVarint()
            if (tag !in 8..0xffffffffL || (tag and 7) !in listOf(0L, 1L, 2L, 5L)) badManifest()
            return (tag ushr 3).toInt() to (tag and 0x7).toInt()
        }

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (pos >= end) throw IOException(tr(R.string.b1_payload_bad_manifest))
                val b = bytes[pos++].toLong() and 0xFF
                if (shift == 63 && b > 1) badManifest()
                result = result or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0L) return result
                shift += 7
                if (shift > 63) throw IOException(tr(R.string.b1_payload_bad_manifest))
            }
        }

        fun readBytes(): ByteArray {
            val len = readVarint()
            if (len < 0 || len > (end - pos)) throw IOException(tr(R.string.b1_payload_bad_manifest))
            val out = bytes.copyOfRange(pos, pos + len.toInt())
            pos += len.toInt()
            return out
        }

        fun skip(wire: Int) {
            when (wire) {
                0 -> readVarint()
                1 -> pos += 8
                2 -> {
                    val len = readVarint()
                    if (len < 0 || len > (end - pos)) throw IOException(tr(R.string.b1_payload_bad_manifest))
                    pos += len.toInt()
                }
                5 -> pos += 4
                else -> throw IOException(tr(R.string.b1_payload_bad_manifest))
            }
            if (pos > end) throw IOException(tr(R.string.b1_payload_bad_manifest))
        }
    }
}

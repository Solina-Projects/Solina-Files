package ir.solina.files.core.archive

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Batch B1: OTA `payload.bin` (Android update_engine) unpack.
 *
 * Layout: magic `CrAU`, version (u64 BE), manifest size (u64 BE),
 * [metadata signature size (u32 BE) when version == 2], the manifest
 * (a protobuf `DeltaArchiveManifest`), the metadata signature, then the
 * operation data blobs.
 *
 * Only the manifest is parsed with a small hand-written protobuf reader —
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
    val fullExtractable: Boolean get() = operations.all { it.type in PayloadBin.FULL_OP_TYPES }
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

    fun parse(file: File): PayloadManifest {
        if (!file.isFile) throw IOException(tr(R.string.b1_payload_not_payload))
        file.inputStream().buffered().use { input ->
            val header = ByteArray(24)
            readFully(input, header)
            if (!header.copyOf(4).contentEquals("CrAU".toByteArray(Charsets.US_ASCII))) {
                throw IOException(tr(R.string.b1_payload_not_payload))
            }
            val version = beLong(header, 4)
            val manifestSize = beLong(header, 12)
            if (manifestSize < 0 || manifestSize > file.length() || manifestSize > 64L * 1024 * 1024) {
                throw IOException(tr(R.string.b1_payload_bad_manifest))
            }
            var headerSize = 24L
            var signatureSize = 0L
            if (version == 2L) {
                val sigBytes = ByteArray(4)
                readFully(input, sigBytes)
                signatureSize = beInt(sigBytes, 0).toLong() and 0xFFFFFFFFL
                headerSize = 28L
            }
            val manifestBytes = ByteArray(manifestSize.toInt())
            readFully(input, manifestBytes)
            val dataBaseOffset = headerSize + manifestSize + signatureSize
            return parseManifest(manifestBytes, version, dataBaseOffset)
        }
    }

    private fun parseManifest(bytes: ByteArray, version: Long, dataBaseOffset: Long): PayloadManifest {
        var blockSize = 4096L
        val partitions = ArrayList<PayloadPartition>()
        val reader = ProtoReader(bytes, 0, bytes.size)
        while (!reader.atEnd) {
            val (field, wire) = reader.readTag()
            when {
                field == 1 && wire == 0 -> blockSize = reader.readVarint()
                field == 2 && wire == 2 -> partitions += parsePartition(reader.readBytes())
                else -> reader.skip(wire)
            }
        }
        if (partitions.isEmpty()) throw IOException(tr(R.string.b1_payload_empty))
        return PayloadManifest(version, blockSize, partitions, dataBaseOffset)
    }

    private fun parsePartition(bytes: ByteArray): PayloadPartition {
        var name = ""
        var size = 0L
        val operations = ArrayList<PayloadOperation>()
        val reader = ProtoReader(bytes, 0, bytes.size)
        while (!reader.atEnd) {
            val (field, wire) = reader.readTag()
            when {
                field == 1 && wire == 2 -> name = String(reader.readBytes(), Charsets.UTF_8)
                field == 5 && wire == 2 -> size = parsePartitionInfo(reader.readBytes())
                field == 7 && wire == 2 -> operations += parseOperation(reader.readBytes())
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

    private fun parseOperation(bytes: ByteArray): PayloadOperation {
        var type = OP_REPLACE
        var dataOffset = 0L
        var dataLength = 0L
        var dstLength = 0L
        var sha: ByteArray? = null
        val dstExtents = ArrayList<PayloadExtent>()
        val reader = ProtoReader(bytes, 0, bytes.size)
        while (!reader.atEnd) {
            val (field, wire) = reader.readTag()
            when {
                field == 1 && wire == 0 -> type = reader.readVarint().toInt()
                field == 2 && wire == 0 -> dataOffset = reader.readVarint()
                field == 3 && wire == 0 -> dataLength = reader.readVarint()
                field == 5 && wire == 2 -> dstExtents += parseExtent(reader.readBytes())
                field == 7 && wire == 0 -> dstLength = reader.readVarint()
                field == 8 && wire == 2 -> sha = reader.readBytes()
                else -> reader.skip(wire)
            }
        }
        return PayloadOperation(type, dataOffset, dataLength, dstLength, dstExtents, sha)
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
        destDir.mkdirs()
        val out = File(destDir, "${target.name}.img")
        RandomAccessFile(file, "r").use { payload ->
            RandomAccessFile(out, "rw").use { image ->
                if (target.size > 0) image.setLength(target.size)
                for (op in target.operations) {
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
                                writeToExtents(image, manifest.blockSize, op.dstExtents, decoded, op.dstLength)
                            }
                            hashed.check()
                        }
                        OP_REPLACE_XZ -> {
                            val raw = blobStream(payload, manifest.dataBaseOffset + op.dataOffset, op.dataLength)
                            val hashed = hashing(raw, op.dataSha256)
                            XZCompressorInputStream(hashed.buffered()).use { decoded ->
                                writeToExtents(image, manifest.blockSize, op.dstExtents, decoded, op.dstLength)
                            }
                            hashed.check()
                        }
                        OP_ZERO -> writeZeros(image, manifest.blockSize, op.dstExtents)
                        OP_DISCARD -> Unit
                        else -> throw IOException(tr(R.string.b1_payload_delta_only, target.name))
                    }
                }
            }
        }
        return out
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
                if (n < 0) throw IOException(tr(R.string.b1_payload_short_data))
                image.write(buf, 0, n)
                extentBytes -= n
                remaining -= n
            }
        }
        if (remaining > 0) throw IOException(tr(R.string.b1_payload_short_data))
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
            if (n < 0) throw IOException(tr(R.string.b1_payload_short_data))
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
            return (tag ushr 3).toInt() to (tag and 0x7).toInt()
        }

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (pos >= end) throw IOException(tr(R.string.b1_payload_bad_manifest))
                val b = bytes[pos++].toLong() and 0xFF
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

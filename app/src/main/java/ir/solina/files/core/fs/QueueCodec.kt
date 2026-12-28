package ir.solina.files.core.fs

import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.*
import java.util.zip.CRC32

/** The disk contract is unchanged: version 1 + Java modified UTF + CRC32.
 * The internal packet carries UTF-16 code units, even isolated surrogates. */
internal object QueueCodec {
    const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_ITEMS = 250_000
    private const val OP = 45

    private fun DataOutputStream.units(s: String) {
        require(s.length <= 65535)
        writeInt(s.length)
        writeChars(s)
    }

    private fun DataInputStream.units(): String {
        val n = readInt()
        require(n in 0..65535 && n <= available()/2)
        return CharArray(n) { readChar() }.concatToString()
    }

    private fun job(r: TransferRequest, packet: Boolean): ByteArray {
        require(r.items.size in 1..MAX_ITEMS)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun string(s: String) { if (packet) out.units(s) else out.writeUTF(s) }
            out.writeInt(1)
            string(r.source)
            string(r.destination)
            out.writeBoolean(r.move)
            string(r.conflict.name)
            out.writeBoolean(r.keepTime)
            out.writeInt(r.items.size)
            for (item in r.items) {
                require(item.size >= 0)
                string(item.path)
                out.writeBoolean(item.isDirectory)
                out.writeLong(item.size)
                out.writeLong(item.lastModified)
                require(bytes.size() <= MAX_BYTES - 8)
            }
        }
        return bytes.toByteArray()
    }

    internal fun nativePacket(r: TransferRequest): ByteArray? =
        try { job(r, true) } catch (_: IllegalArgumentException) { null }

    internal fun nativeEncode(r: TransferRequest): ByteArray? =
        nativePacket(r)?.let { NativeBridge.tryToolBytes(OP, it, 0) }

    fun encode(r: TransferRequest, native: Boolean): ByteArray =
        (if (native) nativeEncode(r) else null) ?: seal(job(r, false))

    private fun seal(body: ByteArray): ByteArray {
        require(body.size <= MAX_BYTES - 8)
        return ByteArrayOutputStream(body.size + 8).apply {
            write(body)
            DataOutputStream(this).writeLong(CRC32().apply { update(body) }.value)
        }.toByteArray()
    }

    private fun unseal(data: ByteArray): DataInputStream {
        require(data.size in 9..MAX_BYTES)
        val end = data.size - 8
        val crc = CRC32().apply { update(data, 0, end) }
        require(crc.value == DataInputStream(ByteArrayInputStream(data, end, 8)).readLong())
        return DataInputStream(ByteArrayInputStream(data, 0, end))
    }

    private fun decode(input: DataInputStream, packet: Boolean, id: String, start: Int): TransferRequest = input.use {
        fun string() = if (packet) input.units() else input.readUTF()
        fun boolean(): Boolean = when (input.readUnsignedByte()) {
            0 -> false
            1 -> true
            else -> error("Invalid queue flag")
        }
        require(input.readInt() == 1)
        val source = string()
        val destination = string()
        require(File(source).isAbsolute && File(destination).isAbsolute)
        val move = boolean()
        val conflict = Conflict.valueOf(string())
        val keep = boolean()
        val count = input.readInt()
        require(count in 1..MAX_ITEMS && start in 0 until count)
        val remaining = buildList {
            repeat(count) { i ->
                val path = File(string())
                require(path.isAbsolute && path.name !in setOf("", ".", "..") && '\u0000' !in path.path)
                val folder = boolean()
                val size = input.readLong()
                val time = input.readLong()
                require(size >= 0)
                if (i >= start) add(FileItem(path.name, path.path, folder, size, time, path.name.startsWith('.'), true))
            }
        }
        require(input.available() == 0)
        TransferRequest(remaining, source, destination, move, conflict, keep, id = id)
    }

    internal fun nativeDecode(data: ByteArray, id: String, start: Int): TransferRequest? {
        val packet = NativeBridge.tryToolBytes(OP, data, 1) ?: return null
        return decode(DataInputStream(ByteArrayInputStream(packet)), true, id, start)
    }

    fun decode(data: ByteArray, id: String, start: Int, native: Boolean): TransferRequest =
        (if (native) nativeDecode(data, id, start) else null) ?: decode(unseal(data), false, id, start)

    // The disk v1 blob remains independently readable. The v2 envelope
    // commits the job and file identities in one rename, with no sidecar race.
    private const val VERSION = 2
    private const val STAMP = 32
    private const val IDENTITY_OP = 79

    private fun snapshot(job: ByteArray, count: Int): ByteArray? =
        NativeBridge.tryToolBytes(IDENTITY_OP, job)?.takeIf { it.size == count * STAMP }

    fun journal(r: TransferRequest, native: Boolean): ByteArray {
        val job = encode(r, native)
        if (!native || r.fromRoot || r.toRoot) return job
        val length = 8L + job.size + STAMP.toLong() * r.items.size
        if (length > MAX_BYTES - 8) return job
        val tokens = snapshot(job, r.items.size) ?: return job
        val payload = java.nio.ByteBuffer.allocate(length.toInt())
            .putInt(VERSION).putInt(job.size).put(job).put(tokens)
        return seal(payload.array())
    }

    fun restore(data: ByteArray, id: String, start: Int, native: Boolean): TransferRequest {
        if (java.nio.ByteBuffer.wrap(data).int != VERSION) {
            return decode(data, id, start, native).also { it.originalStart = start }
        }
        return unseal(data).use { input ->
            require(input.readInt() == VERSION)
            val size = input.readInt()
            require(size in 9..input.available())
            val job = ByteArray(size).also(input::readFully)
            val request = decode(job, id, start, native)
            require(input.available() == (start + request.items.size) * STAMP)
            require(input.skipBytes(start * STAMP) == start * STAMP)
            request.originalStart = start
            request.stamps = ByteArray(input.available()).also(input::readFully)
            request
        }
    }

    fun verified(r: TransferRequest, candidates: List<FileItem>): List<FileItem> {
        val expected = r.stamps ?: return candidates
        if (candidates.isEmpty()) return candidates
        val current = snapshot(encode(r, true), r.items.size) ?: return emptyList()
        if (expected.size != current.size) return emptyList()
        val keep = ArrayList<FileItem>()
        var candidate = 0
        for ((i, item) in r.items.withIndex()) {
            if (candidate == candidates.size) break
            if (item !== candidates[candidate]) continue
            candidate++
            val range = i * STAMP until (i + 1) * STAMP
            if (range.any { expected[it] != 0.toByte() } && range.all { expected[it] == current[it] }) keep.add(item)
        }
        return keep
    }

    fun resumed(r: TransferRequest, items: List<FileItem>): TransferRequest {
        val next = r.copy(items = items, conflict = Conflict.SKIP, recovered = true)
        val indices = IntArray(items.size)
        val subset = r.stamps?.let { ByteArray(items.size * STAMP) }
        var j = 0
        for ((i, item) in r.items.withIndex()) {
            if (j == items.size) break
            if (item !== items[j]) continue
            indices[j] = r.originalStart + i
            if (subset != null) requireNotNull(r.stamps).copyInto(subset, j * STAMP, i * STAMP, (i + 1) * STAMP)
            j++
        }
        require(j == items.size)
        next.stamps = subset
        next.originalIndices = indices
        return next
    }

    fun cursor(index: Int, native: Boolean): ByteArray {
        require(index >= 0)
        val payload = java.nio.ByteBuffer.allocate(4).putInt(index).array()
        return (if (native) NativeBridge.tryToolBytes(OP, payload, 2) else null) ?: seal(payload)
    }

    fun cursor(data: ByteArray, native: Boolean): Int {
        val packet = if (native) NativeBridge.tryToolBytes(OP, data, 3) else null
        return (packet?.let { DataInputStream(ByteArrayInputStream(it)) } ?: unseal(data)).use {
            val value = it.readInt()
            require(value >= 0 && it.available() == 0)
            value
        }
    }

    fun read(file: File): ByteArray {
        val count = file.length()
        require(count in 9L..MAX_BYTES.toLong())
        val data = ByteArray(count.toInt())
        DataInputStream(file.inputStream()).use {
            it.readFully(data)
            require(it.read() == -1)
        }
        return data
    }
}

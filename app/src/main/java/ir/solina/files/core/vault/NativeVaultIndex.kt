package ir.solina.files.core.vault

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer

/** STRAVIDX plaintext remains the version-one JSON understood by older builds. */
internal object NativeVaultIndex {
    const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAX_ROWS = 50_000
    private const val MAX_TEXT = 16 * 1024
    private const val MAGIC = 0x56495831
    private fun supported(enabled: Boolean) = enabled && NativeBridge.supportsVaultIndex()
    private fun wellFormed(s: String) = s.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == s
    private fun size(s: String) = s.toByteArray(Charsets.UTF_8).size
    /** Apply identical safety constraints even on builds without native codec. */
    fun validate(rows: List<VaultEntry>) {
        if (rows.size > MAX_ROWS) throw VaultDamagedException()
        val paths = HashMap<String, Boolean>()
        val blobs = HashSet<String>()
        var bytes = 0L
        var budget = 0L
        for (r in rows) {
            val components = r.path.removePrefix("/").split('/')
            if (!r.path.startsWith('/') || '\\' in r.path || '\u0000' in r.path || !wellFormed(r.path) ||
                size(r.path) > MAX_TEXT || components.size > 64 || components.any { it.isEmpty() || it == "." || it == ".." || it.length > 4096 } ||
                r.origin?.let { !wellFormed(it) || size(it) > MAX_TEXT } == true || paths.put(r.path,r.dir) != null ||
                r.size < 0 || r.dir && (r.blob != null || r.size != 0L) ||
                !r.dir && (r.blob == null || !Hex.isBlobName(r.blob) || !blobs.add(r.blob))) throw VaultDamagedException()
            budget += size(r.path) + (r.origin?.let(::size) ?: 0)
            if (budget > MAX_BYTES || r.size > Long.MAX_VALUE - bytes) throw VaultDamagedException()
            bytes += r.size
        }
        for (r in rows) {
            val p = r.path.substringBeforeLast('/')
            if (p.isNotEmpty() && paths[p] != true) throw VaultDamagedException()
        }
    }

    private class WipingBuffer : ByteArrayOutputStream() {
        override fun close() { buf.fill(0); reset() }
    }

    fun encode(rows: List<VaultEntry>, enabled: Boolean = BuildConfig.NATIVE_TOOLING): ByteArray? {
        validate(rows)
        if (!supported(enabled)) return null
        val packet = WipingBuffer().use { buffer ->
            val out = DataOutputStream(buffer)
            fun text(s: String?) {
                if (s == null) { out.writeInt(-1); return }
                val bytes = s.toByteArray(Charsets.UTF_8)
                try { out.writeInt(bytes.size); out.write(bytes) } finally { bytes.fill(0) }
            }
            out.writeInt(MAGIC); out.writeInt(rows.size)
            for (r in rows) {
                text(r.path); out.writeBoolean(r.dir); text(r.blob)
                out.writeLong(r.size); out.writeLong(r.modified); out.writeLong(r.added); text(r.origin)
                if (buffer.size() > MAX_BYTES) throw VaultDamagedException()
            }
            out.flush()
            buffer.toByteArray()
        }
        return try { NativeBridge.runVaultIndex(packet,true) ?: throw VaultDamagedException() }
        finally { packet.fill(0) }
    }

    fun decode(plain: ByteArray, enabled: Boolean = BuildConfig.NATIVE_TOOLING): List<VaultEntry>? {
        if (plain.size > MAX_BYTES) throw VaultDamagedException()
        if (!supported(enabled)) return null
        val packet = NativeBridge.runVaultIndex(plain,false) ?: throw VaultDamagedException()
        try {
            return DataInputStream(ByteArrayInputStream(packet)).use { input ->
                fun text(): String? {
                    val n = input.readInt()
                    if (n == -1) return null
                    if (n !in 0..MAX_TEXT || n > input.available()) throw VaultDamagedException()
                    val data = ByteArray(n)
                    try {
                        input.readFully(data)
                        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()
                    } finally { data.fill(0) }
                }
                if (input.readInt() != MAGIC) throw VaultDamagedException()
                val count = input.readInt()
                if (count !in 0..MAX_ROWS || count > input.available()/37) throw VaultDamagedException()
                val rows = List(count) {
                    val path = text() ?: throw VaultDamagedException()
                    val dir = when (input.readUnsignedByte()) { 0 -> false; 1 -> true; else -> throw VaultDamagedException() }
                    VaultEntry(path,dir,text(),input.readLong(),input.readLong(),input.readLong(),text())
                }
                if (input.read() != -1) throw VaultDamagedException()
                rows
            }
        } finally { packet.fill(0) }
    }
}

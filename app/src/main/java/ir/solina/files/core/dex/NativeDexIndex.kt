package ir.solina.files.core.dex

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File

/** Read-only metadata engine. Unsupported DEX/ZIP layouts fall back to dexlib.
 * The container supplies its entry names; no entry name is guessed in Rust. */
internal object NativeDexIndex {
    fun identity(file: File): LongArray? =
        if (BuildConfig.NATIVE_TOOLING) NativeBridge.tryDexIdentity(file.absolutePath) else null

    fun scan(file: File, names: List<String>, query: String? = null, sensitive: Boolean = true,
        expected: LongArray? = null, enabled: Boolean = BuildConfig.NATIVE_TOOLING, memberMode: Int = 0): List<List<String>>? {
        if (!enabled || memberMode !in listOf(0,2,3) || memberMode != 0 && query == null || names.isEmpty() || names.size > 512 || query != null && query.length !in 1..4096 ||
            query != null && !sensitive && query.any { it.code > 127 }) return null
        fun valid(s: String) = s.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == s
        if (!valid(file.absolutePath) || names.any { !valid(it) }) return null
        val packet = NativeBridge.tryDexScan(file.absolutePath, names.toTypedArray(), if (query == null) 0 else if (memberMode == 0) 1 else memberMode,
            query?.toCharArray() ?: CharArray(0), sensitive, expected ?: LongArray(0)) ?: return null
        return DataInputStream(ByteArrayInputStream(packet)).use { input ->
            require(input.readInt() == names.size)
            val groups = List(names.size) {
                val n = input.readInt()
                require(n in 0..1_000_000 && n <= input.available() / 4)
                List(n) {
                    val units = input.readInt()
                    require(units in 0..1_048_576 && units <= input.available()/2)
                    CharArray(units) { input.readChar() }.concatToString()
                }
            }
            require(input.read() == -1)
            groups
        }
    }
}

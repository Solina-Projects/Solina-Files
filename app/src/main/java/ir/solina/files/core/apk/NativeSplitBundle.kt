package ir.solina.files.core.apk

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer

/** Read-only ZIP inventory and selection. Android/apksig retain final
 * manifest interpretation, certificate verification and installation. */
internal object NativeSplitBundle {
    const val MAX_ENTRIES = 50_000
    const val MAX_MANIFEST = 8 * 1024 * 1024
    const val MAX_JSON = 1024 * 1024
    private const val MAX_NAME = 4096
    private fun wellFormed(s: String) = s.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == s
    fun safeEntry(s: String): Boolean = s.isNotEmpty() && s.length <= MAX_NAME &&
        s.none { it == '\\' || it == '\u0000' || it == '\r' || it == '\n' } &&
        s.split('/').none { it.isEmpty() || it == "." || it == ".." }

    fun read(file: File, enabled: Boolean = BuildConfig.NATIVE_TOOLING): SplitBundle? {
        if (!enabled || !wellFormed(file.absolutePath)) return null
        val packet = NativeBridge.tryApkBundle(file.absolutePath) ?: return null
        return runCatching {
            DataInputStream(ByteArrayInputStream(packet)).use { input ->
                fun text(): String {
                    val n = input.readInt()
                    require(n in 0..MAX_NAME && n <= input.available())
                    val data = ByteArray(n); input.readFully(data)
                    return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()
                }
                require(input.readInt() == 0x41504231)
                val count = input.readInt(); require(count in 0..MAX_ENTRIES)
                val apks = List(count) {
                    val entry = text(); val size = input.readLong()
                    val tag = input.readUnsignedByte(); val value = text()
                    require(size >= 0 && safeEntry(entry))
                    val kind = when (tag) {
                        0 -> { require(value.isEmpty()); SplitKind.Base }
                        1 -> SplitKind.Abi(value)
                        2 -> SplitKind.Density(value)
                        3 -> SplitKind.Language(value)
                        4 -> SplitKind.Feature(value)
                        else -> error("split kind")
                    }
                    SplitApk(entry,size,kind)
                }
                val obbCount = input.readInt(); require(obbCount in 0..MAX_ENTRIES-count)
                val obbs = List(obbCount) { text().also { require(safeEntry(it)) } }
                val manifestSize = input.readInt()
                val pkg = if (manifestSize == -1) null else {
                    require(manifestSize in 0..MAX_JSON && manifestSize <= input.available())
                    val data = ByteArray(manifestSize); input.readFully(data)
                    SplitBundles.packageFromXapkManifest(data.toString(Charsets.UTF_8))
                }
                require(input.read() == -1 && (apks.map { it.entry } + obbs).distinct().size == count + obbCount)
                SplitBundle(apks,obbs,pkg)
            }
        }.getOrNull()
    }

    fun baseManifest(file: File, entry: String, enabled: Boolean = BuildConfig.NATIVE_TOOLING): ByteArray? {
        if (!enabled || !safeEntry(entry) || !wellFormed(file.absolutePath) || !wellFormed(entry)) return null
        return NativeBridge.tryApkBundle(file.absolutePath,entry)?.takeIf { it.size <= MAX_MANIFEST }
    }

    fun select(bundle: SplitBundle, device: DeviceConfig, enabled: Boolean = BuildConfig.NATIVE_TOOLING): List<SplitApk>? {
        if (!enabled || bundle.apks.size > MAX_ENTRIES || device.abis.size > 512 || device.languages.size > 512 ||
            device.densityDpi !in 1..100_000 || bundle.apks.distinct().size != bundle.apks.size) return null
        val kinds = bundle.apks.map {
            when (val k = it.kind) {
                SplitKind.Base -> 0 to ""
                is SplitKind.Abi -> 1 to k.abi
                is SplitKind.Density -> 2 to k.density
                is SplitKind.Language -> 3 to k.language
                is SplitKind.Feature -> 4 to k.name
            }
        }
        val text = kinds.map { it.second } + device.abis + device.languages
        if (text.sumOf { it.length.toLong() } > 4_000_000L ||
            text.any { it.length > MAX_NAME || it.any { c -> c.code > 127 } }) return null
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            fun s(v: String) { out.writeInt(v.length); out.writeBytes(v) }
            out.writeInt(kinds.size)
            for ((tag,v) in kinds) { out.writeByte(tag); s(v) }
            out.writeInt(device.densityDpi)
            out.writeInt(device.abis.size); device.abis.forEach(::s)
            out.writeInt(device.languages.size); device.languages.forEach(::s)
        }
        val packet = NativeBridge.tryToolBytes(54,buffer.toByteArray()) ?: return null
        return runCatching {
            DataInputStream(ByteArrayInputStream(packet)).use { input ->
                val n = input.readInt(); require(n in 0..bundle.apks.size)
                var last = -1
                val result = List(n) {
                    val i = input.readInt(); require(i in bundle.apks.indices && i > last)
                    last = i; bundle.apks[i]
                }
                require(input.read() == -1)
                result
            }
        }.getOrNull()
    }
}

package ir.solina.files.core.dex

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.DataInputStream

/** Native ranges are UTF-16 offsets into the caller's exact source text. */
internal object NativeSmaliMembers {
    private const val MAX_UNITS = 4_000_000
    private fun packet(op: Int, text: String, enabled: Boolean): ByteArray? {
        if (!enabled || text.length > MAX_UNITS) return null
        // UTF-16BE, not an encoder which could replace isolated surrogates.
        val bytes = ByteArray(text.length * 2)
        text.forEachIndexed { i,c ->
            bytes[i*2] = (c.code ushr 8).toByte()
            bytes[i*2+1] = c.code.toByte()
        }
        return NativeBridge.tryToolBytes(op,bytes)
    }

    fun spans(line: String, enabled: Boolean = BuildConfig.NATIVE_TOOLING): List<RefSpan>? {
        if (line.length > 65_536) return null
        val packet = packet(55,line,enabled) ?: return null
        return runCatching {
            DataInputStream(ByteArrayInputStream(packet)).use { input ->
                fun range(): Pair<Int,Int> {
                    val a = input.readInt(); val b = input.readInt()
                    require(a in 0..line.length && b in a..line.length)
                    return a to b
                }
                fun text(r: Pair<Int,Int>) = line.substring(r.first,r.second)
                val n = input.readInt()
                require(n in 0..100_000 && input.available() == n*36)
                List(n) {
                    val kind = input.readInt(); val span = range(); val owner = range()
                    val name = range(); val type = range()
                    require(span.first < span.second && owner.first < owner.second)
                    val ref = when (kind) {
                        0 -> { require(name.first == name.second && type.first == type.second); SmaliRef.Type(text(owner)) }
                        1 -> SmaliRef.Method(text(owner),text(name),text(type))
                        2 -> SmaliRef.Field(text(owner),text(name),text(type))
                        else -> error("reference kind")
                    }
                    RefSpan(span.first,span.second,ref)
                }
            }
        }.getOrNull()
    }

    fun outline(smali: String, enabled: Boolean = BuildConfig.NATIVE_TOOLING): List<ClassMember>? {
        val packet = packet(56,smali,enabled) ?: return null
        return runCatching {
            DataInputStream(ByteArrayInputStream(packet)).use { input ->
                fun text(): String {
                    val a = input.readInt(); val b = input.readInt()
                    require(a in 0..smali.length && b in a..smali.length && a < b)
                    return smali.substring(a,b)
                }
                val n = input.readInt()
                require(n in 0..100_000 && input.available() == n*32)
                var last = 0
                List(n) {
                    val line = input.readInt(); require(line > last); last = line
                    val kind = MemberKind.entries[input.readInt()]
                    val name = text(); val descriptor = text()
                    val static = when (input.readInt()) { 0 -> false; 1 -> true; else -> error("flags") }
                    val column = input.readInt(); require(column in 0..65_536)
                    val label = if (kind == MemberKind.FIELD) "$name: ${SmaliOutline.readable(descriptor)}"
                        else "$name(${SmaliOutline.params(descriptor).joinToString(", ") { SmaliOutline.readable(it) }}): ${SmaliOutline.readable(descriptor.substringAfter(')'))}"
                    ClassMember(kind,name,descriptor,label,line,static,column)
                }
            }
        }.getOrNull()
    }
}

package ir.solina.files.core.res

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Select values for the ARSC translation view, preserving ARSCLib indices. */
internal object NativeTranslationPlan {
    data class Value(val qualifiers: String,val text: String)
    data class Resource(val name: String,val values: List<Value>)
    data class Selection(val resource: Int,val source: Int,val target: Int?)
    fun select(resources: List<Resource>,source: String,target: String,query: String,missing: Boolean,
        enabled: Boolean = BuildConfig.NATIVE_TOOLING): List<Selection>? {
        if (!enabled || resources.size>250_000 || query.length>4096 || query.any { it.code>127 } ||
            resources.sumOf { it.values.size.toLong() }>1_000_000) return null
        val buffer=ByteArrayOutputStream()
        var units=0L
        val data=runCatching {
            DataOutputStream(buffer).use { out ->
                fun text(s: String) {
                    units+=s.length; require(units<=8_000_000)
                    require(buffer.size().toLong()+4+s.length.toLong()*2<=32L*1024*1024)
                    out.writeInt(s.length);out.writeChars(s)
                }
                out.writeInt(0x41545031);text(source);text(target);text(query);out.writeBoolean(missing)
                out.writeInt(resources.size)
                for (resource in resources) {
                    text(if (query.isEmpty()) "" else resource.name)
                    out.writeInt(resource.values.size)
                    for (v in resource.values) { text(v.qualifiers);text(if (query.isEmpty()) "" else v.text) }
                }
                require(buffer.size()<=32*1024*1024)
            }
            buffer.toByteArray()
        }.getOrNull() ?: return null
        val packet=NativeBridge.tryToolBytes(59,data) ?: return null
        return runCatching {
            DataInputStream(ByteArrayInputStream(packet)).use { input ->
                val n=input.readInt();require(n in 0..resources.size && input.available()==n*12)
                var last=-1
                List(n) {
                    val r=input.readInt();val s=input.readInt();val t=input.readInt()
                    require(r in resources.indices && r>last);last=r
                    val values=resources[r].values
                    require(s in values.indices && (t==-1 || t in values.indices))
                    require(values[s].qualifiers==source || values[s].qualifiers.isEmpty())
                    require(t==-1 || values[t].qualifiers==target)
                    require(!missing || t==-1)
                    Selection(r,s,t.takeIf { it>=0 })
                }
            }
        }.getOrNull()
    }

    /** Exact JVM behavior after the optional conservative native query filter. */
    fun matches(name: String,source: String,target: String?,query: String) =
        query.isEmpty() || name.contains(query,true) || source.contains(query,true) || target?.contains(query,true)==true
}

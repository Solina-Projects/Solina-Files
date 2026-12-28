package ir.solina.files.core.compare

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.nio.ByteBuffer

internal object ApkInventory {
    data class Value(val qualifiers: String, val type: String, val text: String)
    data class Resource(val name: String, val type: String, val values: List<Value>)
    private const val LIMIT = 24 * 1024 * 1024
    private val order = compareBy<Value> { it.qualifiers }.thenBy { it.type }.thenBy { it.text }

    private fun ByteBuffer.text(s: String) {
        putInt(s.length)
        for (c in s) putChar(c)
    }

    private fun <K: Comparable<K>, V> compare(
        left: Map<K,V>, right: Map<K,V>, kind: Int, native: Boolean,
        size: (K,V) -> Long, write: ByteBuffer.(K,V) -> Unit,
        equal: (V,V) -> Boolean,
    ): List<K>? {
        if (!native) return (left.keys + right.keys).sorted().filter { key ->
            val a = left[key]
            val b = right[key]
            a == null || b == null || !equal(a,b)
        }
        if (left.size.toLong()+right.size > 250_000) return null
        val sides = listOf(left,right)
        var bytes = 8L
        for (side in sides) for ((k,v) in side) {
            bytes += size(k,v)
            if (bytes > LIMIT) return null
        }
        val packet = ByteBuffer.allocate(bytes.toInt())
        val keys = sides.map { side ->
            packet.putInt(side.size)
            side.map { (k,v) -> packet.write(k,v); k }
        }
        val raw = NativeBridge.tryToolBytes(62,packet.array(),kind) ?: return null
        if (raw.size % 8 != 0 || raw.size/8 > left.size+right.size) return null
        val result = ArrayList<K>(raw.size/8)
        val data = ByteBuffer.wrap(raw)
        while (data.hasRemaining()) {
            val i = data.int
            val j = data.int
            if (i !in -1 until left.size || j !in -1 until right.size) return null
            val key = keys[0].getOrNull(i) ?: keys[1].getOrNull(j) ?: return null
            if (i == -1 && left.containsKey(key) || j == -1 && right.containsKey(key)) return null
            if (j >= 0 && keys[1][j] != key || result.isNotEmpty() && result.last() >= key) return null
            result.add(key)
        }
        return result
    }

    fun classes(a: Map<String,String>, b: Map<String,String>, native: Boolean = BuildConfig.NATIVE_COMPARE) =
        compare(a,b,0,native,{ k,v -> 8L + 2L*(k.length.toLong()+v.length) },
            { k,v -> text(k); text(v) }, { x,y -> x == y })

    fun resources(a: Map<Int,Resource>, b: Map<Int,Resource>, native: Boolean = BuildConfig.NATIVE_COMPARE): List<Int>? {
        if (native && a.values.sumOf { it.values.size.toLong() } + b.values.sumOf { it.values.size.toLong() } > 500_000) return null
        return compare(a,b,1,native,{ _,r ->
            16L + 2L*(r.name.length.toLong()+r.type.length) +
                r.values.sumOf { 12L + 2L*(it.qualifiers.length.toLong()+it.type.length+it.text.length) }
        }, { id,r ->
            putInt(id); text(r.name); text(r.type); putInt(r.values.size)
            for (v in r.values) { text(v.qualifiers); text(v.type); text(v.text) }
        }, { x,y ->
            x.name == y.name && x.type == y.type && x.values.sortedWith(order) == y.values.sortedWith(order)
        })
    }
}

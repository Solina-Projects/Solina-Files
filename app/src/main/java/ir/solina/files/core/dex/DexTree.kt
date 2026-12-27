package ir.solina.files.core.dex

sealed interface DexNode {
    data class Package(val path: String, val label: String, val classCount: Int) : DexNode
    data class Class(val cls: DexClass) : DexNode
}

data class DexCrumb(val path: String, val label: String)

class DexTree(classes: List<DexClass>, native: Boolean = ir.solina.files.BuildConfig.NATIVE_TOOLING) {
    internal val plan = if (native) PackagePlan.build(classes) else null

    private val direct = HashMap<String, MutableList<DexClass>>()
    private val subs = HashMap<String, MutableSet<String>>()
    private val counts = HashMap<String, Int>()

    val size: Int = classes.size

    init {
        if (plan != null) {
            for ((i,c) in classes.withIndex()) direct.getOrPut(plan.paths[plan.owners[i]]) { ArrayList() } += c
            counts[""] = classes.size
            for (i in 1 until plan.paths.size) {
                val path = plan.paths[i]
                counts[path] = plan.totals[i]
                subs.getOrPut(plan.paths[plan.parents[i]]) { LinkedHashSet() } += path
            }
        } else for (c in classes) {
            val pkg = c.packageName
            direct.getOrPut(pkg) { ArrayList() } += c
            counts[""] = (counts[""] ?: 0) + 1
            var p = pkg
            while (p.isNotEmpty()) {
                counts[p] = (counts[p] ?: 0) + 1
                val parent = p.substringBeforeLast('.', "")
                subs.getOrPut(parent) { LinkedHashSet() } += p
                p = parent
            }
        }
    }

    fun count(pkg: String): Int = counts[pkg] ?: 0

    fun exists(pkg: String): Boolean = pkg.isEmpty() || counts.containsKey(pkg)

    fun children(pkg: String): List<DexNode> {
        val packages = subs[pkg].orEmpty().map { compact(it) }
            .map { DexNode.Package(it, label(pkg, it), count(it)) }
            .sortedWith(compareBy<DexNode.Package> { it.label.lowercase() }.thenBy { it.label })
        val classes = direct[pkg].orEmpty()
            .sortedWith(compareBy<DexClass> { it.simpleName.lowercase() }.thenBy { it.simpleName })
            .map { DexNode.Class(it) }
        return packages + classes
    }

    fun shown(pkg: String): Boolean = pkg.isEmpty() || !direct[pkg].isNullOrEmpty() || subs[pkg].orEmpty().size != 1

    fun landing(pkg: String): String {
        var p = pkg
        while (p.isNotEmpty() && !counts.containsKey(p)) p = p.substringBeforeLast('.', "")
        while (p.isNotEmpty() && !shown(p)) p = p.substringBeforeLast('.', "")
        return p
    }

    fun parent(pkg: String): String? {
        if (pkg.isEmpty()) return null
        plan?.let { p -> p.ids[pkg]?.let { return p.paths[p.visibleParents[it]] } }
        var p = pkg.substringBeforeLast('.', "")
        while (!shown(p)) p = p.substringBeforeLast('.', "")
        return p
    }

    fun crumbs(pkg: String): List<DexCrumb> {
        val chain = ArrayList<String>()
        var p: String? = pkg
        while (p != null) {
            chain += p
            p = parent(p)
        }
        chain.reverse()
        return chain.mapIndexed { i, path -> DexCrumb(path, if (i == 0) "" else label(chain[i - 1], path)) }
    }

    private fun compact(pkg: String): String {
        plan?.let { p -> p.ids[pkg]?.let { return p.paths[p.compact[it]] } }
        var p = pkg
        while (direct[p].isNullOrEmpty() && subs[p].orEmpty().size == 1) p = subs[p]!!.first()
        return p
    }

    private fun label(parent: String, pkg: String): String = if (parent.isEmpty()) pkg else pkg.removePrefix("$parent.")
}

internal class PackagePlan private constructor(val paths: Array<String>, val ids: Map<String,Int>,
    val parents: IntArray,val totals: IntArray,val compact: IntArray,val visibleParents: IntArray,val owners: IntArray) {
    companion object {
        fun build(classes: List<DexClass>): PackagePlan? {
            if (classes.size > 250_000) return null
            val packages = classes.map { it.packageName }
            val units = packages.sumOf { it.length.toLong() }
            if (units > 4_000_000 || packages.any { it.length > 65535 }) return null
            val input = java.nio.ByteBuffer.allocate(4 + classes.size*4 + units.toInt()*2)
            input.putInt(classes.size)
            for (path in packages) {
                input.putInt(path.length)
                for (c in path) input.putChar(c)
            }
            val bytes = ir.solina.files.core.nativebridge.NativeBridge.tryToolBytes(60,input.array()) ?: return null
            return runCatching {
                val data = java.nio.ByteBuffer.wrap(bytes)
                val n = data.int
                require(n in 0 until 250_000 && data.remaining() == n*24 + classes.size*4)
                val paths = Array(n+1) { "" }
                val ids = HashMap<String,Int>()
                val parents = IntArray(n+1)
                val totals = IntArray(n+1)
                val compact = IntArray(n+1)
                val visible = IntArray(n+1)
                var budget = 4_000_000
                for (i in 1..n) {
                    val parent = data.int
                    val source = packages[data.int]
                    val length = data.int
                    require(parent in 0 until i && length in 1..minOf(source.length,budget))
                    budget -= length
                    val path = source.substring(0,length)
                    require(path.substringBeforeLast('.', "") == paths[parent] && ids.put(path,i)==null)
                    paths[i] = path
                    parents[i] = parent
                    totals[i] = data.int.also { require(it in 1..classes.size) }
                    compact[i] = data.int.also { require(it in i..n) }
                    visible[i] = data.int.also { require(it in 0..parent) }
                }
                val owners = IntArray(classes.size) { i ->
                    data.int.also { require(it in 0..n && paths[it] == packages[i]) }
                }
                PackagePlan(paths,ids,parents,totals,compact,visible,owners)
            }.getOrNull()
        }
    }
}

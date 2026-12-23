package ir.solina.files.core.pdf

import ir.solina.files.core.nativebridge.NativeTooling
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Resolve PDF objects lazily in Kotlin, then let the native DFS determine
 * leaf order and inherited values. Never scan unrelated PDF objects. */
internal object PdfPageTree {
    val keys = listOf("Resources", "MediaBox", "CropBox", "Rotate")
    private const val MAX_NODES = 100_000
    private const val MAX_EDGES = 250_000
    private data class Node(val dictionary: PdfDictionary, val branch: Boolean, val mask: Int, val kids: List<PdfReference>)
    private data class Pending(val reference: PdfReference, val depth: Int)
    data class Plan(val pages: List<PdfPage>, val tree: Set<Int>)

    fun nativePlan(root: PdfReference, resolve: (PdfObject?) -> PdfObject?): Plan? {
        if (!NativeTooling.enabled || root.number < 0 || root.generation < 0) return null
        return runCatching {
            val pending = ArrayDeque<Pending>()
            val seen = HashSet<Int>()
            val nodes = LinkedHashMap<Int, Node>()
            pending.addLast(Pending(root,0))
            seen += root.number
            var edges = 0
            // Breadth-first collection reaches every node accessible within
            // the depth bound; Rust performs the original first-visit DFS.
            while (pending.isNotEmpty()) {
                val (ref,depth)=pending.removeFirst()
                val dict=resolve(ref) as? PdfDictionary ?: continue
                val kids=resolve(dict["Kids"]) as? PdfArray
                val type=dict.name("Type")
                val branch=type=="Pages" || (type!="Page" && kids!=null)
                val refs=if (branch) kids?.items?.filterIsInstance<PdfReference>().orEmpty() else emptyList()
                require(refs.size<=MAX_EDGES-edges)
                edges+=refs.size
                var mask=0
                keys.forEachIndexed { i,k -> if (dict[k]!=null) mask=mask or (1 shl i) }
                nodes[ref.number]=Node(dict,branch,mask,refs)
                for (child in refs) {
                    require(child.number>=0 && child.generation>=0)
                    if (depth<128 && seen.add(child.number)) {
                        require(seen.size<=MAX_NODES)
                        pending.addLast(Pending(child,depth+1))
                    }
                }
            }
            val packet=ByteBuffer.allocate(12+nodes.size*16+edges*8).order(ByteOrder.LITTLE_ENDIAN)
            packet.putInt(root.number).putInt(root.generation).putInt(nodes.size)
            for ((id,node) in nodes) {
                packet.putInt(id).putInt(if (node.branch) 1 else 0).putInt(node.mask).putInt(node.kids.size)
                for (kid in node.kids) packet.putInt(kid.number).putInt(kid.generation)
            }
            val raw=NativeTooling.bytes(NativeTooling.PDF_PAGES,packet.array()) ?: return null
            val p=NativeTooling.packet(raw)
            val treeCount=p.int; val pageCount=p.int
            require(treeCount in 0..nodes.size && pageCount in 0..(nodes.size-treeCount))
            require(p.remaining()==treeCount*4+pageCount*24)
            val tree=HashSet<Int>()
            repeat(treeCount) {
                val id=p.int
                require(nodes[id]?.branch==true && tree.add(id))
            }
            val leaves=HashSet<Int>()
            val pages=List(pageCount) {
                val id=p.int; val gen=p.int
                val node=requireNotNull(nodes[id])
                require(!node.branch && leaves.add(id) && gen>=0)
                val page=node.dictionary.copy()
                for (key in keys) {
                    val owner=p.int
                    if (owner!=-1) {
                        require(owner in tree && page[key]==null)
                        page[key]=requireNotNull(nodes[owner]?.dictionary?.get(key))
                    }
                }
                PdfPage(PdfReference(id,gen),page)
            }
            Plan(pages,tree)
        }.getOrNull()
    }
}

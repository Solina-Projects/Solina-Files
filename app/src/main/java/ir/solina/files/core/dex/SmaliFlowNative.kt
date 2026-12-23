package ir.solina.files.core.dex

import ir.solina.files.core.nativebridge.NativeTooling

/** Decode the bounded read-only native graph, retaining the original line text. */
internal object SmaliFlowNative {
    private data class Block(val start:Int,val end:Int,val id:String,val label:String?,val successors:List<Int>)

    fun parse(lines:List<String>, name:String, firstLine:Int): SmaliFlowGraph? {
        // Embedded newlines and invalid UTF-16 require the exact JVM path.
        if (lines.any { '\n' in it }) return null
        val text=lines.joinToString("\n")
        val data=text.toByteArray(Charsets.UTF_8)
        if (data.toString(Charsets.UTF_8)!=text) return null
        val raw=NativeTooling.bytes(NativeTooling.SMALI_FLOW,data) ?: return null
        return runCatching {
            val p=NativeTooling.packet(raw)
            val rowCount=p.int; val blockCount=p.int; val count=p.int
            require(rowCount in 0..lines.size && blockCount in 0..rowCount && count in 0..rowCount)
            fun string(nullable:Boolean=false):String? {
                val n=p.int
                if (nullable && n==-1) return null
                require(n in 0..p.remaining())
                return ByteArray(n).also(p::get).toString(Charsets.UTF_8)
            }
            var lastLine=-1
            var nextOffset=0
            var items=0L
            val rows=List(rowCount) {
                val offset=p.int; val line=p.int; val hasSource=p.int; val source=p.int
                val kind=SmaliIrKind.entries[p.int]
                require(line in lines.indices && line>lastLine && hasSource in 0..1)
                require(offset == if (kind==SmaliIrKind.LABEL) -1 else nextOffset++)
                lastLine=line
                val opcode=requireNotNull(string()); val target=string(true)
                val n=p.int
                require(n in 0..100_000)
                items+=n; require(items<=1_000_000)
                val regs=List(n) {requireNotNull(string())}
                SmaliIrLine(offset,firstLine+line,source.takeIf {hasSource==1},opcode,regs,lines[line],kind,target)
            }
            require(nextOffset==count)
            var cursor=0
            val ids=HashSet<String>()
            val blocks=List(blockCount) {
                val start=p.int;val end=p.int
                require(start==cursor && end in start+1..rows.size)
                cursor=end
                val id=requireNotNull(string()); val label=string(true)
                require(ids.add(id))
                val n=p.int
                require(n in 0..blockCount)
                items+=n;require(items<=2_000_000)
                val edges=List(n) {p.int.also {require(it in 0 until blockCount)}}
                require(edges.distinct().size==edges.size)
                Block(start,end,id,label,edges)
            }
            require(cursor==rows.size && !p.hasRemaining())
            SmaliFlowGraph(name,blocks.map { b ->
                val part=rows.subList(b.start,b.end)
                val first=part.firstOrNull {it.kind!=SmaliIrKind.LABEL}
                val last=part.lastOrNull {it.kind!=SmaliIrKind.LABEL}
                SmaliBlock(b.id,b.label,first?.offset?:0,last?.offset?:0,part.first().line,part.toList(),
                    b.successors.map {blocks[it].id},last?.kind==SmaliIrKind.RETURN)
            },count)
        }.getOrNull()
    }
}

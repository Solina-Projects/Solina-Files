package ir.solina.files.core.compare

import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.NativeTooling
import java.io.File
import java.util.zip.ZipFile

enum class EntryDiff { ADDED, REMOVED, CHANGED, SAME, UNREADABLE }
data class ArchiveEntryDiff(val path: String, val diff: EntryDiff, val leftSize: Long, val rightSize: Long)

/** Compare central-directory metadata, not content hashes. */
internal object ArchiveDiffEngine {
    fun compare(left:File,right:File,native:Boolean=true):List<ArchiveEntryDiff> {
        if (native && NativeTooling.enabled) NativeBridge.tryToolArchiveDiff(left.absolutePath,right.absolutePath)?.let {raw ->
            runCatching {
                val p=NativeTooling.packet(raw)
                val count=p.int
                require(count in 0..100_000)
                var previous: String? = null
                val result=List(count) {
                    val len=p.int
                    require(len>0 && len<=p.remaining()-17)
                    val name=ByteArray(len).also(p::get).toString(Charsets.UTF_8)
                    require(previous?.let { it < name } ?: true)
                    previous = name
                    val diff=EntryDiff.entries[p.get().toInt()]
                    val l=p.long;val r=p.long
                    require(when(diff) {
                        EntryDiff.ADDED -> l == -1L && r>=0
                        EntryDiff.REMOVED -> l>=0 && r == -1L
                        EntryDiff.SAME -> l>=0 && l==r
                        EntryDiff.CHANGED -> l>=0 && r>=0
                        EntryDiff.UNREADABLE -> false
                    })
                    ArchiveEntryDiff(name,diff,l,r)
                }
                require(!p.hasRemaining())
                result
            }.getOrNull()?.let {return it}
        }
        val a=entryMap(left);val b=entryMap(right)
        return (a.keys+b.keys).toSortedSet().map {name ->
            val l=a[name];val r=b[name]
            val diff=when {
                l==null -> EntryDiff.ADDED
                r==null -> EntryDiff.REMOVED
                l==r -> EntryDiff.SAME
                else -> EntryDiff.CHANGED
            }
            ArchiveEntryDiff(name,diff,l?.size?:-1,r?.size?:-1)
        }
    }
    private data class Meta(val size:Long,val crc:Long)
    private fun entryMap(file:File):Map<String,Meta> = ZipFile(file).use {zip ->
        zip.entries().asSequence().filterNot {it.isDirectory}.associate {it.name to Meta(it.size,it.crc)}
    }
}

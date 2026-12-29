package ir.solina.files.core.dex

import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import ir.solina.files.R
import ir.solina.files.core.archive.ZipEditor
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.i18n.tr
import java.io.File
import java.io.IOException

// DEX batch fix / batch class delete.
//
// Deletes several classes from a .dex / .apk / .jar in one operation.
// Fix-ups done on every run: the rewritten dex is written back through
// DexFileFactory, which recomputes the dex checksum and signature, and
// the result is reloaded to prove it is still a valid dex. Dangling
// references (a remaining class still using a deleted one) are detected
// and reported, not silently removed: deleting the reference itself
// would mean rewriting other classes, which is out of scope here.

data class DexDanglingRef(val deletedType: String, val referencedBy: String, val kind: String)

data class DexBatchReport(
    val deleted: List<DexClass>,
    val remainingCount: Int,
    val dangling: List<DexDanglingRef>,
    val danglingTotal: Int,
    val rewrittenEntries: List<String>,
) {
    val deletedCount: Int get() = deleted.size
}

object DexBatch {

    const val MAX_DANGLING = 100

    fun deleteClasses(input: File, types: Set<String>, workDir: File, log: BuildListener = BuildListener.NONE): DexBatchReport {
        workDir.mkdirs()
        log.step(tr(R.string.b2_batch_step_scan))
        val bareDex = input.name.lowercase().endsWith(".dex")
        // Load every entry first so the hit/kept/deleted decision is one
        // batch (op 106); the Kotlin computation below is the fallback.
        val entries = ArrayList<Triple<String, DexBackedDexFile, List<ClassDef>>>()
        if (bareDex) {
            val dex = DexFileFactory.loadDexFile(input, null)
            entries += Triple(input.name, dex, dex.classes.toList())
        } else {
            val container = DexFileFactory.loadDexContainer(input, null)
            for (entryName in container.dexEntryNames) {
                val dex = container.getEntry(entryName)?.dexFile ?: continue
                entries += Triple(entryName, dex, dex.classes.toList())
            }
        }
        val present = entries.map { (_, _, classes) -> classes.map { it.type } }
        val partition = DexLogicNative.partition(types, present) ?: run {
            val hits = present.map { entry -> entry.indices.filter { entry[it] in types } }
            val kept = present.map { entry -> entry.indices.filter { entry[it] !in types } }
            val deleted = ArrayList<String>()
            for (entry in present) {
                deleted += types.intersect(entry.toSet())
                    .sortedBy { DexClass(it).fqcn }
            }
            DexLogicNative.Partition(
                hits, kept,
                deleted.sortedBy { DexClass(it).fqcn },
                hits.indices.filter { hits[it].isNotEmpty() },
            )
        }
        if (partition.rewritten.isEmpty()) throw IOException(tr(R.string.b2_batch_none_found))
        val rewritten = ArrayList<String>()
        for (e in partition.rewritten) {
            val (entryName, dex, classes) = entries[e]
            val hitCount = partition.hits[e].map { classes[it].type }.distinct().size
            log.step(tr(R.string.b2_batch_step_delete))
            val kept = partition.kept[e].map { classes[it] }
            if (bareDex) {
                log.info(tr(R.string.b2_batch_deleted, BuildRun.number(hitCount)))
            } else {
                log.info("$entryName · ${tr(R.string.b2_batch_deleted, BuildRun.number(hitCount))}")
            }
            log.step(tr(R.string.b2_batch_step_fixup))
            val out = File(workDir, if (bareDex) "out.dex" else "entry-${rewritten.size}.dex")
            DexFileFactory.writeDexFile(out.absolutePath, ImmutableDexFile(Opcodes.forApi(DexIndex.apiOf(dex)), kept))
            log.step(tr(R.string.b2_batch_step_write))
            if (bareDex) {
                out.copyTo(input, overwrite = true)
            } else {
                ZipEditor.put(input, entryName, out)
            }
            out.delete()
            log.info(tr(R.string.b2_batch_checksum))
            rewritten += entryName
        }
        val deleted = partition.deleted.map { DexClass(it) }
        val index = DexIndex.load(input)
        val deletedTypes = deleted.map { it.type }.toSet()
        for (t in deletedTypes) {
            if (t in index) throw IOException(tr(R.string.dex_class_not_in_dex, DexClass(t).fqcn))
        }
        val dangling = scanDangling(index, deletedTypes)
        return DexBatchReport(
            deleted = deleted,
            remainingCount = index.size,
            dangling = dangling.take(MAX_DANGLING),
            danglingTotal = dangling.size,
            rewrittenEntries = rewritten,
        )
    }

    private fun scanDangling(index: DexIndex, deletedTypes: Set<String>): List<DexDanglingRef> {
        val refs = ArrayList<Triple<String, String, String>>()
        fun add(deleted: String, by: String, kind: String) {
            refs += Triple(deleted, by, kind)
        }
        for (cls in index.classes) {
            val def = index.def(cls.type) ?: continue
            def.superclass?.let { add(it, cls.type, tr(R.string.b2_batch_kind_superclass)) }
            for (i in def.interfaces) add(i, cls.type, tr(R.string.b2_batch_kind_interface))
            for (f in def.fields) add(f.type, cls.type, tr(R.string.b2_batch_kind_field))
            for (m in def.methods) {
                add(m.returnType, cls.type, tr(R.string.b2_batch_kind_method))
                for (p in m.parameterTypes) add(p.toString(), cls.type, tr(R.string.b2_batch_kind_method))
                val impl = m.implementation ?: continue
                for (insn in impl.instructions) {
                    if (insn !is ReferenceInstruction) continue
                    when (val ref = insn.reference) {
                        is MethodReference -> add(ref.definingClass, cls.type, tr(R.string.b2_batch_kind_method))
                        is FieldReference -> add(ref.definingClass, cls.type, tr(R.string.b2_batch_kind_field))
                        is TypeReference -> add(ref.type, cls.type, tr(R.string.b2_batch_kind_type))
                    }
                }
            }
        }
        DexLogicNative.dangling(deletedTypes, refs)?.let { return it }
        return refs
            .filter { it.first in deletedTypes }
            .map { DexDanglingRef(DexClass(it.first).fqcn, DexClass(it.second).fqcn, it.third) }
            .distinct()
    }
}

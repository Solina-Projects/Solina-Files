package ir.solina.files.core.dex

import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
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
        val rewritten = ArrayList<String>()
        val deleted = ArrayList<DexClass>()
        if (bareDex) {
            val dex = DexFileFactory.loadDexFile(input, null)
            val present = dex.classes.map { it.type }.toSet()
            val hit = types.intersect(present)
            if (hit.isEmpty()) throw IOException(tr(R.string.b2_batch_none_found))
            log.step(tr(R.string.b2_batch_step_delete))
            val kept = dex.classes.filter { it.type !in hit }
            log.info(tr(R.string.b2_batch_deleted, BuildRun.number(hit.size)))
            log.step(tr(R.string.b2_batch_step_fixup))
            val out = File(workDir, "out.dex")
            DexFileFactory.writeDexFile(out.absolutePath, ImmutableDexFile(Opcodes.forApi(DexIndex.apiOf(dex)), kept))
            log.step(tr(R.string.b2_batch_step_write))
            out.copyTo(input, overwrite = true)
            out.delete()
            log.info(tr(R.string.b2_batch_checksum))
            rewritten += input.name
            deleted += hit.map { DexClass(it) }.sortedBy { it.fqcn }
        } else {
            val container = DexFileFactory.loadDexContainer(input, null)
            for (entryName in container.dexEntryNames) {
                val dex = container.getEntry(entryName)?.dexFile ?: continue
                val present = dex.classes.map { it.type }.toSet()
                val hit = types.intersect(present)
                if (hit.isEmpty()) continue
                log.step(tr(R.string.b2_batch_step_delete))
                val kept = dex.classes.filter { it.type !in hit }
                log.info("$entryName · ${tr(R.string.b2_batch_deleted, BuildRun.number(hit.size))}")
                log.step(tr(R.string.b2_batch_step_fixup))
                val out = File(workDir, "entry-${rewritten.size}.dex")
                DexFileFactory.writeDexFile(out.absolutePath, ImmutableDexFile(Opcodes.forApi(DexIndex.apiOf(dex)), kept))
                log.step(tr(R.string.b2_batch_step_write))
                ZipEditor.put(input, entryName, out)
                out.delete()
                log.info(tr(R.string.b2_batch_checksum))
                rewritten += entryName
                deleted += hit.map { DexClass(it) }.sortedBy { it.fqcn }
            }
            if (rewritten.isEmpty()) throw IOException(tr(R.string.b2_batch_none_found))
        }
        val index = DexIndex.load(input)
        val deletedTypes = deleted.map { it.type }.toSet()
        for (t in deletedTypes) {
            if (t in index) throw IOException(tr(R.string.dex_class_not_in_dex, DexClass(t).fqcn))
        }
        val dangling = scanDangling(index, deletedTypes)
        return DexBatchReport(
            deleted = deleted.sortedBy { it.fqcn },
            remainingCount = index.size,
            dangling = dangling.take(MAX_DANGLING),
            danglingTotal = dangling.size,
            rewrittenEntries = rewritten,
        )
    }

    private fun scanDangling(index: DexIndex, deletedTypes: Set<String>): List<DexDanglingRef> {
        val out = ArrayList<DexDanglingRef>()
        fun add(deleted: String, by: String, kind: String) {
            if (deleted in deletedTypes) out += DexDanglingRef(DexClass(deleted).fqcn, DexClass(by).fqcn, kind)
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
        return out.distinct()
    }
}

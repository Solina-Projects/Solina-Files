package ir.solina.files.core.compare

import ir.solina.files.core.dex.DexIndex
import ir.solina.files.core.res.ArscDocument
import ir.solina.files.core.res.BinaryResources
import java.io.File
import java.security.MessageDigest

enum class ApkEntryDiff { ADDED, REMOVED, CHANGED }

data class DexClassDiff(
    val fqcn: String,
    val diff: ApkEntryDiff,
    val leftFingerprint: String?,
    val rightFingerprint: String?,
)

data class DexDiff(val classes: List<DexClassDiff>, val added: Int, val removed: Int, val changed: Int) {
    val identical: Boolean get() = added == 0 && removed == 0 && changed == 0
}

data class ArscResDiff(
    val hexId: String,
    val type: String,
    val name: String,
    val diff: ApkEntryDiff,
    val leftPreview: String?,
    val rightPreview: String?,
)

data class ArscDiff(val resources: List<ArscResDiff>, val added: Int, val removed: Int, val changed: Int) {
    val identical: Boolean get() = added == 0 && removed == 0 && changed == 0
}

data class ApkCompareResult(
    val dex: DexDiff?,
    val arsc: ArscDiff?,
    val dexError: String?,
    val arscError: String?,
    /** Batch B1: decoded AndroidManifest.xml text diff (null when undecodable). */
    val manifestLines: List<DiffLine>? = null,
    val manifestStats: DiffStats? = null,
    val manifestError: String? = null,
) {
    val identical: Boolean get() =
        (dex?.identical ?: true) && (arsc?.identical ?: true) && dexError == null && arscError == null &&
            (manifestStats?.identical ?: true) && manifestError == null
}

/**
 * Batch A1: compare two APKs by DEX content and by resources (resources.arsc),
 * reusing the existing DEX index and ARSC tooling.
 *
 * DEX classes are compared by a member-level fingerprint (superclass,
 * interfaces, fields and methods with their signatures). This catches added,
 * removed and changed classes without disassembling every class to smali,
 * which would be far slower on large APKs; it does not see pure bytecode
 * changes inside an otherwise identical method.
 */
object ApkCompare {

    fun compare(left: File, right: File): ApkCompareResult {
        var dex: DexDiff? = null
        var dexError: String? = null
        var arsc: ArscDiff? = null
        var arscError: String? = null
        try {
            dex = dexDiff(left, right)
        } catch (e: Exception) {
            dexError = e.message ?: e.javaClass.simpleName
        }
        try {
            arsc = arscDiff(left, right)
        } catch (e: Exception) {
            arscError = e.message ?: e.javaClass.simpleName
        }
        var manifestLines: List<DiffLine>? = null
        var manifestStats: DiffStats? = null
        var manifestError: String? = null
        try {
            manifestLines = manifestDiff(left, right)
            manifestStats = FileCompare.stats(manifestLines)
        } catch (e: Exception) {
            manifestError = e.message ?: e.javaClass.simpleName
        }
        return ApkCompareResult(dex, arsc, dexError, arscError, manifestLines, manifestStats, manifestError)
    }

    /** Batch B1: line diff of the decoded AndroidManifest.xml of two APKs. */
    fun manifestDiff(left: File, right: File): List<DiffLine> {
        val lt = BinaryResources.decodeXmlInApk(left, "AndroidManifest.xml")
        val rt = BinaryResources.decodeXmlInApk(right, "AndroidManifest.xml")
        return FileCompare.textDiff(lt, rt)
    }

    fun dexDiff(left: File, right: File): DexDiff {
        val a = fingerprints(DexIndex.load(left))
        val b = fingerprints(DexIndex.load(right))
        val names = ApkInventory.classes(a,b) ?: requireNotNull(ApkInventory.classes(a,b,false))
        val diffs = names.mapNotNull { fqcn ->
            val l = a[fqcn]
            val r = b[fqcn]
            when {
                l == null -> DexClassDiff(fqcn, ApkEntryDiff.ADDED, null, r)
                r == null -> DexClassDiff(fqcn, ApkEntryDiff.REMOVED, l, null)
                l != r -> DexClassDiff(fqcn, ApkEntryDiff.CHANGED, l, r)
                else -> null
            }
        }
        return DexDiff(
            classes = diffs,
            added = diffs.count { it.diff == ApkEntryDiff.ADDED },
            removed = diffs.count { it.diff == ApkEntryDiff.REMOVED },
            changed = diffs.count { it.diff == ApkEntryDiff.CHANGED },
        )
    }

    private fun fingerprints(index: DexIndex): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (cls in index.classes) {
            val def = index.def(cls.type) ?: continue
            val md = MessageDigest.getInstance("SHA-256")
            fun add(text: String) {
                md.update(text.toByteArray(Charsets.UTF_8))
                md.update(0)
            }
            add(def.superclass ?: "")
            def.interfaces.sorted().forEach { add("i:$it") }
            def.fields.sortedBy { it.name + it.type }.forEach { f ->
                add("f:${f.name}:${f.type}:${f.accessFlags}")
            }
            def.methods.sortedBy { it.name + DexIndex.protoOf(it) }.forEach { m ->
                add("m:${m.name}:${DexIndex.protoOf(m)}:${m.accessFlags}")
            }
            out[cls.fqcn] = md.digest().joinToString("") { "%02x".format(it) }
        }
        return out
    }

    fun arscDiff(left: File, right: File): ArscDiff {
        val a = arscMap(left)
        val b = arscMap(right)
        val first = a.mapValues { it.value.signature }
        val second = b.mapValues { it.value.signature }
        val ids = ApkInventory.resources(first,second) ?: requireNotNull(ApkInventory.resources(first,second,false))
        val diffs = ids.mapNotNull { id ->
            val l = a[id]
            val r = b[id]
            when {
                l == null -> ArscResDiff(r!!.hexId, r.type, r.name, ApkEntryDiff.ADDED, null, r.preview)
                r == null -> ArscResDiff(l!!.hexId, l.type, l.name, ApkEntryDiff.REMOVED, l.preview, null)
                else -> ArscResDiff(l.hexId, l.type, l.name, ApkEntryDiff.CHANGED, l.preview, r.preview)
            }
        }
        return ArscDiff(
            resources = diffs,
            added = diffs.count { it.diff == ApkEntryDiff.ADDED },
            removed = diffs.count { it.diff == ApkEntryDiff.REMOVED },
            changed = diffs.count { it.diff == ApkEntryDiff.CHANGED },
        )
    }

    private data class ArscEntry(
        val hexId: String,
        val type: String,
        val name: String,
        val signature: ApkInventory.Resource,
        val preview: String?,
    )

    private fun arscMap(apk: File): Map<Int, ArscEntry> {
        val doc = ArscDocument.readFromZip(apk)
        val out = LinkedHashMap<Int, ArscEntry>()
        for (type in doc.types()) {
            for (res in doc.resources(type.type)) {
                val signature = ApkInventory.Resource(res.name,res.type,res.values.map {
                    ApkInventory.Value(it.qualifiers,it.valueType,it.text)
                })
                out[res.id] = ArscEntry(res.hexId, res.type, res.name, signature, res.preview?.text)
            }
        }
        return out
    }
}

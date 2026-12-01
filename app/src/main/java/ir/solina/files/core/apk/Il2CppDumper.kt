package ir.solina.files.core.apk

import ir.solina.files.R
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.util.Formatters
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * IL2CPP dumper (MP Manager gap 11): finds `global-metadata.dat` and
 * `libil2cpp.so` inside an APK, parses the metadata with [Il2CppMetadataParser]
 * and writes a `dump.cs`-style text file with every image, type, method,
 * field, property and event.
 *
 * Honest limits: this is a metadata-only dump. Method *addresses* (which
 * Il2CppDumper resolves from libil2cpp.so) are not included, field access
 * modifiers are not in the metadata, and generic instantiations / arrays /
 * pointers show as `type#N` — full names for those need libil2cpp.so.
 */
object Il2CppDumper {

    /** Hard cap so a hostile APK cannot OOM the app by inflating metadata. */
    const val MAX_METADATA_BYTES: Long = 256L * 1024 * 1024

    data class Info(
        val isIl2Cpp: Boolean,
        val metadataEntry: String?,
        val libil2cppAbis: List<String>,
    )

    data class DumpResult(
        val output: File,
        val metadata: Il2CppMetadata,
    )

    fun detect(apk: File): Info {
        var metadataEntry: String? = null
        val abis = ArrayList<String>()
        ZipFile(apk).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (name.endsWith("global-metadata.dat")) {
                    // Prefer the standard Unity path when several match.
                    if (metadataEntry == null || name == "assets/bin/Data/Managed/Metadata/global-metadata.dat") {
                        metadataEntry = name
                    }
                }
                if (name.startsWith("lib/") && name.endsWith("/libil2cpp.so")) {
                    abis += name.removePrefix("lib/").substringBefore('/')
                }
            }
        }
        return Info(
            isIl2Cpp = metadataEntry != null || abis.isNotEmpty(),
            metadataEntry = metadataEntry,
            libil2cppAbis = abis.distinct().sorted(),
        )
    }

    fun dump(apk: File, outDir: File, log: BuildListener = BuildListener.NONE): DumpResult {
        log.step(tr(R.string.b1_il2cpp_dumping))
        val info = detect(apk)
        val entryName = info.metadataEntry
            ?: throw IOException(tr(R.string.b1_il2cpp_no_metadata, apk.name))
        log.info(tr(R.string.b1_il2cpp_metadata_entry, entryName))
        if (info.libil2cppAbis.isNotEmpty()) {
            log.info("libil2cpp.so: " + info.libil2cppAbis.joinToString(", "))
        }
        val bytes = ZipFile(apk).use { zip ->
            val entry = zip.getEntry(entryName)
                ?: throw IOException(tr(R.string.b1_il2cpp_no_metadata, apk.name))
            if (entry.size > MAX_METADATA_BYTES) {
                throw IOException(tr(R.string.b1_il2cpp_too_big, Formatters.size(entry.size)))
            }
            zip.getInputStream(entry).use { it.readBytes() }
        }
        log.info("${apk.name} · ${Formatters.size(bytes.size.toLong())}")
        val metadata = try {
            Il2CppMetadataParser.parse(bytes)
        } catch (e: Il2CppMetadataException) {
            throw IOException(tr(R.string.b1_il2cpp_failed, e.message ?: e.javaClass.simpleName), e)
        }
        log.info(
            tr(
                R.string.b1_il2cpp_counts,
                Formatters.number(metadata.images.size.toLong()),
                Formatters.number(metadata.typeCount.toLong()),
                Formatters.number(metadata.methodCount.toLong()),
                Formatters.number(metadata.fieldCount.toLong()),
            ),
        )
        outDir.mkdirs()
        val output = FsUtil.uniqueSibling(File(outDir, apk.nameWithoutExtension + "-il2cpp-dump.txt"), false)
        output.writeText(render(apk.name, metadata), Charsets.UTF_8)
        log.info(tr(R.string.b1_il2cpp_output, output.name) + " · " + Formatters.size(output.length()))
        return DumpResult(output, metadata)
    }

    fun render(apkName: String, metadata: Il2CppMetadata): String = buildString {
        appendLine("// IL2CPP metadata dump — Solina Files")
        appendLine("// APK: $apkName")
        appendLine("// Metadata version: ${metadata.version}")
        appendLine("// Images: ${metadata.images.size}, Types: ${metadata.typeCount}, Methods: ${metadata.methodCount}, Fields: ${metadata.fieldCount}, String literals: ${metadata.stringLiteralCount}")
        appendLine("// Note: type names come from global-metadata.dat only. Generic")
        appendLine("// instantiations and array/pointer types show as type#N; method")
        appendLine("// addresses and field access modifiers need libil2cpp.so.")
        appendLine()
        for ((imageIndex, image) in metadata.images.withIndex()) {
            appendLine("// ===== Image $imageIndex: ${image.name} (${image.assembly}) — ${image.types.size} types =====")
            appendLine()
            var currentNamespace = ""
            for (type in image.types) {
                if (type.namespace != currentNamespace) {
                    if (currentNamespace.isNotEmpty()) appendLine("} // namespace $currentNamespace")
                    appendLine()
                    appendLine("namespace ${type.namespace.ifEmpty { "<global>" }} {")
                    currentNamespace = type.namespace
                }
                renderType(type, this, indent = "  ")
                appendLine()
            }
            if (currentNamespace.isNotEmpty()) appendLine("} // namespace $currentNamespace")
            appendLine()
        }
    }

    private fun renderType(type: Il2CppTypeInfo, out: StringBuilder, indent: String) {
        // Keep the declaring-type chain (Outer.Inner) so nested types stay
        // distinct; only the namespace prefix is stripped.
        val simpleName = type.qualifiedName.removePrefix(
            if (type.namespace.isEmpty()) "" else type.namespace + ".",
        )
        val bases = listOfNotNull(type.parent) + type.interfaces
        val header = buildString {
            if (type.access.isNotEmpty()) append(type.access).append(' ')
            if (type.isAbstract && type.kind != "interface") append("abstract ")
            if (type.isSealed && type.kind != "struct") append("sealed ")
            append(type.kind).append(' ').append(simpleName)
            if (bases.isNotEmpty()) append(" : ").append(bases.joinToString(", "))
        }
        out.appendLine("$indent// Type ${type.index}")
        out.appendLine("$indent$header {")
        for (field in type.fields) {
            val default = field.defaultValue?.let { " = $it" }.orEmpty()
            out.appendLine("$indent  ${field.type} ${field.name}$default;")
        }
        for (property in type.properties) {
            val accessors = listOfNotNull(
                property.getter?.let { "get;" },
                property.setter?.let { "set;" },
            ).joinToString(" ")
            out.appendLine("$indent  ${property.type} ${property.name} { $accessors }")
        }
        for (event in type.events) {
            out.appendLine("$indent  event ${event.type} ${event.name};")
        }
        for (method in type.methods) {
            val params = method.parameters.joinToString(", ") { "${it.type} ${it.name}" }
            val mods = buildString {
                if (method.access.isNotEmpty()) append(method.access).append(' ')
                if (method.isStatic) append("static ")
                if (method.isAbstract) append("abstract ")
                else if (method.isVirtual) append("virtual ")
            }
            out.appendLine("$indent  $mods${method.returnType} ${method.name}($params);")
        }
        out.appendLine("$indent}")
    }
}

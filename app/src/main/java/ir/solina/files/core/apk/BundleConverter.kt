package ir.solina.files.core.apk

import ir.solina.files.R
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Batch B2, gap 38 — APKS / XAPK → APK conversion.
 *
 * Containers handled (all are ZIPs; listed through [SplitBundles]):
 * - .apks — bundletool output (base + splits + toc.pb) or the plain ZIP
 *   of APKs [ApkExtractor] writes when extracting a split app.
 * - .xapk — APKPure format: manifest.json + APKs (+ optional OBBs).
 * - .apkm — APKMirror format: same shape as XAPK, detected by
 *   extension; its manifest (when present) is parsed the same way.
 * - Any other ZIP that only contains APKs.
 *
 * What "conversion" honestly means here:
 * - One APK inside -> that APK is copied out as a standalone .apk.
 *   That is the only true merge this code does.
 * - Several split APKs -> they CANNOT be merged into one APK: the parts
 *   share one resources.arsc and one manifest, and a real merge needs a
 *   full APK rebuild (apktool-style), which this app does not have. The
 *   screen says so and instead installs the device-matching parts
 *   through the existing split-APK installer ([install.ApkInstaller]),
 *   or extracts every part to a folder.
 * - toc.pb (bundletool metadata) is only detected, not parsed: there is
 *   no protobuf dependency in the app and the split list is already
 *   known from the ZIP entries.
 */
enum class BundleKind {
    APKS,
    XAPK,
    APKM,
    ZIP_OF_APKS,
    UNKNOWN,
}

data class XapkManifestInfo(
    val packageName: String?,
    val appName: String?,
    val versionName: String?,
    val versionCode: Long?,
    val minSdk: Int?,
    val apkFiles: List<String>,
)

data class BundleInfo(
    val path: String,
    val kind: BundleKind,
    val bundle: SplitBundle,
    val baseInfo: BaseInfo?,
    val xapk: XapkManifestInfo?,
    val hasToc: Boolean,
) {
    val fileName: String get() = File(path).name
    val packageName: String? get() = baseInfo?.packageName ?: bundle.packageName ?: xapk?.packageName
    val versionName: String? get() = xapk?.versionName
    val singleApk: SplitApk? get() = bundle.apks.singleOrNull()
}

object BundleConverter {

    fun inspect(file: File): BundleInfo {
        require(file.isFile) { tr(R.string.apk_error_not_a_file, file.name) }
        val bundle = SplitBundles.read(file)
        var hasToc = false
        var manifestText: String? = null
        ZipFile(file).use { zip ->
            hasToc = zip.getEntry("toc.pb") != null
            zip.getEntry("manifest.json")?.let { e ->
                manifestText = runCatching { zip.getInputStream(e).bufferedReader().use { it.readText() } }.getOrNull()
            }
        }
        val xapk = manifestText?.let { parseXapkManifest(it) }
        val kind = when {
            file.name.endsWith(".apks", ignoreCase = true) -> BundleKind.APKS
            file.name.endsWith(".xapk", ignoreCase = true) -> BundleKind.XAPK
            file.name.endsWith(".apkm", ignoreCase = true) -> BundleKind.APKM
            bundle.apks.isNotEmpty() -> BundleKind.ZIP_OF_APKS
            else -> BundleKind.UNKNOWN
        }
        val baseInfo = bundle.base?.let { SplitBundles.readBaseInfo(file, it) }
        return BundleInfo(file.absolutePath, kind, bundle, baseInfo, xapk, hasToc)
    }

    /** Minimal manifest.json reader (same regex style as SplitBundles). */
    fun parseXapkManifest(json: String): XapkManifestInfo {
        fun text(key: String): String? =
            Regex("\"$key\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1)
        fun number(key: String): Long? =
            Regex("\"$key\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toLongOrNull()
        val files = Regex("\"file\"\\s*:\\s*\"([^\"]+\\.apk)\"").findAll(json).map { it.groupValues[1] }.toList()
        return XapkManifestInfo(
            packageName = text("package_name"),
            appName = text("name"),
            versionName = text("version_name"),
            versionCode = number("version_code"),
            minSdk = number("min_sdk_version")?.toInt(),
            apkFiles = files,
        )
    }

    /**
     * Copy the single APK out of a one-APK container as a standalone
     * .apk next to the bundle. Throws when the bundle holds more than
     * one APK (see the class doc: those cannot be merged here).
     */
    fun extractSingleApk(bundleFile: File, info: BundleInfo, outDir: File): File {
        val part = info.singleApk ?: throw IllegalStateException(tr(R.string.b2_convert_single_only))
        if (!outDir.isDirectory && !outDir.mkdirs()) throw IOException(tr(R.string.apk_error_cannot_create, outDir.path))
        val name = (info.packageName ?: bundleFile.nameWithoutExtension) + ".apk"
        val target = FsUtil.uniqueSibling(File(outDir, name), isDirectory = false)
        copyEntry(bundleFile, part.entry, target)
        return target
    }

    /** Extract every APK part into a fresh folder next to the bundle. */
    fun extractAll(bundleFile: File, info: BundleInfo, outDir: File): List<File> {
        if (!outDir.isDirectory && !outDir.mkdirs()) throw IOException(tr(R.string.apk_error_cannot_create, outDir.path))
        val dir = FsUtil.uniqueSibling(File(outDir, bundleFile.nameWithoutExtension + "_apks"), isDirectory = true)
        if (!dir.mkdirs()) throw IOException(tr(R.string.apk_error_cannot_create, dir.path))
        val used = HashSet<String>()
        val out = ArrayList<File>()
        for (part in info.bundle.apks) {
            var name = part.fileName
            var i = 1
            while (!used.add(name)) name = "${part.fileName.substringBeforeLast(".apk")}_${i++}.apk"
            val target = File(dir, name)
            copyEntry(bundleFile, part.entry, target)
            out += target
        }
        return out
    }

    private fun copyEntry(bundleFile: File, entry: String, target: File) {
        ZipFile(bundleFile).use { zip ->
            val e = zip.getEntry(entry) ?: throw IOException(tr(R.string.apk_error_entry_missing, entry, bundleFile.name))
            zip.getInputStream(e).use { input -> target.outputStream().use { input.copyTo(it) } }
        }
    }
}

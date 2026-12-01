package ir.solina.files.core.apk

import com.reandroid.apk.ApkModule
import ir.solina.files.core.dex.DexIndex
import java.io.File
import java.util.zip.ZipFile

/**
 * Detection for 360 "Jiagu" protected APKs (MP Manager gap 12).
 *
 * Jiagu ships a stub dex whose Application is `com.stub.StubApp` (older
 * builds: `com.qihoo.util.StubApplication`); the real dexes are encrypted
 * inside the APK (usually under `assets/libjiagu*`) and only decrypted into
 * memory by the stub at runtime. Nothing here decrypts anything offline —
 * detection is just evidence for the dumper / unpacker.
 */
object JiaguDetector {

    const val STUB_APP_JAVA = "com.stub.StubApp"
    const val STUB_APP_DESCRIPTOR = "Lcom/stub/StubApp;"
    const val STUB_APP_ALT_JAVA = "com.qihoo.util.StubApplication"
    const val STUB_APP_ALT_DESCRIPTOR = "Lcom/qihoo/util/StubApplication;"

    data class Info(
        val isJiagu: Boolean,
        val evidence: List<String>,
        val manifestApp: String?,
        val packageName: String?,
    )

    fun detect(apk: File): Info {
        val evidence = ArrayList<String>()
        var hasLibJiagu = false
        var hasJiaguAssets = false
        var hasStubDex = false
        ZipFile(apk).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (name.startsWith("lib/") && name.substringAfterLast('/').startsWith("libjiagu")) {
                    hasLibJiagu = true
                }
                if (name.startsWith("assets/libjiagu")) hasJiaguAssets = true
            }
        }
        if (hasLibJiagu) evidence += "libjiagu.so"
        if (hasJiaguAssets) evidence += "assets/libjiagu*"
        val manifestApp = manifestApplication(apk)
        val packageName = manifestPackage(apk)
        if (manifestApp == STUB_APP_JAVA || manifestApp == STUB_APP_ALT_JAVA) {
            evidence += "Application: $manifestApp"
        }
        runCatching { DexIndex.load(apk) }.getOrNull()?.let { index ->
            if (STUB_APP_DESCRIPTOR in index || STUB_APP_ALT_DESCRIPTOR in index) {
                hasStubDex = true
                evidence += "StubApp class in dex"
            }
        }
        val isJiagu = manifestApp == STUB_APP_JAVA ||
            manifestApp == STUB_APP_ALT_JAVA ||
            hasStubDex ||
            hasJiaguAssets
        return Info(isJiagu, evidence, manifestApp, packageName)
    }

    /** Manifest `application android:name` via reandroid, or null if unreadable. */
    fun manifestApplication(apk: File): String? = runCatching {
        ApkModule.loadApkFile(apk).use { module ->
            module.androidManifest?.applicationClassName
        }
    }.getOrNull()

    fun manifestPackage(apk: File): String? = runCatching {
        ApkModule.loadApkFile(apk).use { module ->
            module.androidManifest?.packageName
        }
    }.getOrNull()
}

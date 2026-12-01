package ir.solina.files.core.apk

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import java.io.File

/**
 * Batch B1, gap 10 — LSPatch integrated mode.
 *
 * There is no published LSPatch library: upstream ships only a jar
 * (desktop, needs a JVM) and a manager APK, and the original LSPosed
 * repo is archived — the maintained fork is JingMatrix/LSPatch.
 * So Files cannot patch an APK in-process. What it CAN do, and what this
 * file does, is the integrated handoff:
 *
 *  1. detect whether the LSPatch manager (org.lsposed.lspatch — verified
 *     against F-Droid/IzzyOnDroid and the upstream repo) is installed,
 *  2. list the Xposed modules already installed on the device so the user
 *     can pick which ones to patch in,
 *  3. hand the target APK to the LSPatch manager and open it, so the user
 *     finishes the patch there without hunting for the APK themselves.
 *
 * The actual patching (injecting the loader dex/so, embedding modules,
 * re-signing) happens inside the LSPatch manager; this is stated plainly
 * in the UI so nobody thinks Files patched anything itself.
 */
object LsPatch {

    /** Package name of the LSPatch manager app (verified: F-Droid/IzzyOnDroid). */
    const val PACKAGE_NAME = "org.lsposed.lspatch"

    /** Maintained fork (original LSPosed/LSPatch is archived, no updates). */
    const val RELEASES_URL = "https://github.com/JingMatrix/LSPatch/releases"

    /** Original upstream releases page, kept for reference. */
    const val UPSTREAM_URL = "https://github.com/LSPosed/LSPatch/releases"

    /** LSPatch needs Android 9 (API 28) or newer. */
    const val MIN_SDK = 28

    data class Status(
        val installed: Boolean,
        val versionName: String?,
        val versionCode: Long,
        val deviceSupported: Boolean,
    ) {
        val ready: Boolean get() = installed && deviceSupported
    }

    data class XposedModule(
        val packageName: String,
        val label: String,
        val versionName: String?,
        val minVersion: Int?,
        val description: String?,
    )

    @Suppress("DEPRECATION")
    fun status(pm: PackageManager): Status {
        val deviceSupported = Build.VERSION.SDK_INT >= MIN_SDK
        return try {
            val info = pm.getPackageInfo(PACKAGE_NAME, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            Status(installed = true, versionName = info.versionName, versionCode = code, deviceSupported = deviceSupported)
        } catch (e: PackageManager.NameNotFoundException) {
            Status(installed = false, versionName = null, versionCode = 0, deviceSupported = deviceSupported)
        }
    }

    /** Open the LSPatch manager app. False when it is not installed. */
    fun launchManager(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    /**
     * Hand the target APK to the LSPatch manager (ACTION_SEND, addressed to
     * its package) and open it. Returns false when LSPatch is not installed
     * or no activity accepts the share — the caller should then fall back
     * to [launchManager] or to the install prompt.
     */
    fun handOffApk(context: Context, apk: File): Boolean {
        if (!status(context.packageManager).installed) return false
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        }.getOrNull() ?: return false
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.android.package-archive"
            putExtra(Intent.EXTRA_STREAM, uri)
            setPackage(PACKAGE_NAME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, tr(R.string.b1_lspatch_share_title))
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(chooser); true }.getOrDefault(false)
    }

    /** Open the LSPatch releases page in the browser so the user can install it. */
    fun openReleases(context: Context): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_URL)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    /**
     * Installed Xposed/LSPosed modules: apps whose manifest meta-data has
     * the "xposedmodule" key (the standard marker every Xposed module sets).
     */
    @Suppress("DEPRECATION")
    fun listModules(pm: PackageManager): List<XposedModule> {
        val apps = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList())
        val out = ArrayList<XposedModule>()
        for (app in apps) {
            val meta = app.metaData ?: continue
            if (!meta.containsKey("xposedmodule")) continue
            val label = runCatching { app.loadLabel(pm).toString() }.getOrDefault(app.packageName)
            val version = runCatching { pm.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
            out += XposedModule(
                packageName = app.packageName,
                label = label,
                versionName = version,
                minVersion = meta.getInt("xposedminversion", 0).takeIf { it != 0 },
                description = meta.getString("xposeddescription"),
            )
        }
        return out.sortedBy { it.label.lowercase() }
    }
}

// Batch D: SetEdit — view and edit the Settings.System / Settings.Secure /
// Settings.Global tables. Reading single keys works for any app through
// ContentResolver. Writing needs WRITE_SECURE_SETTINGS, which a normal app
// cannot request at runtime: it is granted once from a computer with ADB
// (the UI shows the exact command) or the write goes through a root shell
// (`settings put`). Listing every key needs root (`settings list`); without
// root the UI still lets the user look up and edit single keys.
package ir.solina.files.core.sys

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import ir.solina.files.core.root.RootCommands
import ir.solina.files.core.root.RootManager

enum class SettingsTable(val table: String) {
    SYSTEM("system"),
    SECURE("secure"),
    GLOBAL("global"),
}

data class SettingsEntry(
    val key: String,
    val value: String,
)

data class SettingsWriteResult(
    val ok: Boolean,
    val note: String? = null,
)

object SettingsEditor {

    private const val PERMISSION = "android.permission.WRITE_SECURE_SETTINGS"

    fun adbGrantCommand(context: Context): String =
        "adb shell pm grant ${context.packageName} $PERMISSION"

    // True when the permission was granted once with ADB (or the app is a
    // system app). checkSelfPermission needs API 23+; minSdk is 24.
    fun hasWritePermission(context: Context): Boolean =
        context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    suspend fun hasRoot(): Boolean = RootManager.isGranted || RootManager.request()

    // Full key list. Root only — there is no ContentResolver API for it.
    suspend fun list(table: SettingsTable): List<SettingsEntry>? {
        if (!hasRoot()) return null
        val result = RootManager.exec("settings list --user 0 " + table.table)
        if (!result.isSuccess) return null
        return result.out.mapNotNull { line ->
            val eq = line.indexOf('=')
            if (eq <= 0) null else SettingsEntry(line.substring(0, eq), line.substring(eq + 1))
        }.sortedBy { it.key }
    }

    fun get(context: Context, table: SettingsTable, key: String): String? {
        val resolver = context.contentResolver
        return runCatching {
            when (table) {
                SettingsTable.SYSTEM -> Settings.System.getString(resolver, key)
                SettingsTable.SECURE -> Settings.Secure.getString(resolver, key)
                SettingsTable.GLOBAL -> Settings.Global.getString(resolver, key)
            }
        }.getOrNull()
    }

    suspend fun put(context: Context, table: SettingsTable, key: String, value: String): SettingsWriteResult {
        if (hasWritePermission(context)) {
            val ok = runCatching {
                when (table) {
                    SettingsTable.SYSTEM -> Settings.System.putString(context.contentResolver, key, value)
                    SettingsTable.SECURE -> Settings.Secure.putString(context.contentResolver, key, value)
                    SettingsTable.GLOBAL -> Settings.Global.putString(context.contentResolver, key, value)
                }
            }.getOrDefault(false)
            return if (ok) SettingsWriteResult(true) else SettingsWriteResult(false, "write-failed")
        }
        if (!hasRoot()) return SettingsWriteResult(false, "no-permission")
        val result = RootManager.exec(
            "settings put --user 0 " + table.table + " " + RootCommands.quote(key) + " " + RootCommands.quote(value),
        )
        return if (result.isSuccess) SettingsWriteResult(true)
        else SettingsWriteResult(false, result.err.joinToString("\n").ifBlank { "settings-failed" })
    }

    suspend fun delete(context: Context, table: SettingsTable, key: String): SettingsWriteResult {
        if (hasWritePermission(context)) {
            val ok = runCatching {
                when (table) {
                    SettingsTable.SYSTEM -> Settings.System.putString(context.contentResolver, key, null)
                    SettingsTable.SECURE -> Settings.Secure.putString(context.contentResolver, key, null)
                    SettingsTable.GLOBAL -> Settings.Global.putString(context.contentResolver, key, null)
                }
            }.getOrDefault(false)
            return if (ok) SettingsWriteResult(true) else SettingsWriteResult(false, "write-failed")
        }
        if (!hasRoot()) return SettingsWriteResult(false, "no-permission")
        val result = RootManager.exec(
            "settings delete --user 0 " + table.table + " " + RootCommands.quote(key),
        )
        return if (result.isSuccess) SettingsWriteResult(true)
        else SettingsWriteResult(false, result.err.joinToString("\n").ifBlank { "settings-failed" })
    }
}

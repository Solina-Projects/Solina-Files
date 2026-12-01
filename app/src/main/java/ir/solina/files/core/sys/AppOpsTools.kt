// Batch D: Smart App Ops — view and change per-app AppOps modes.
// Reading modes for any app works through AppOpsManager.checkOpNoThrow.
// Changing another app's ops needs root (`appops set`); the UI says so.
// Op names are plain strings so no API-level constants are needed.
package ir.solina.files.core.sys

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import ir.solina.files.R
import ir.solina.files.core.root.RootCommands
import ir.solina.files.core.root.RootManager

data class AppOpDef(
    val op: String,
    val labelRes: Int,
)

object AppOpsTools {

    const val MODE_ALLOW = "allow"
    const val MODE_DENY = "deny"
    const val MODE_IGNORE = "ignore"
    const val MODE_DEFAULT = "default"
    const val MODE_FOREGROUND = "foreground"

    val MODES = listOf(MODE_ALLOW, MODE_DENY, MODE_IGNORE, MODE_DEFAULT)

    val COMMON_OPS = listOf(
        AppOpDef("android:camera", R.string.d_sys_appops_camera),
        AppOpDef("android:record_audio", R.string.d_sys_appops_mic),
        AppOpDef("android:coarse_location", R.string.d_sys_appops_location_coarse),
        AppOpDef("android:fine_location", R.string.d_sys_appops_location_fine),
        AppOpDef("android:read_external_storage", R.string.d_sys_appops_storage_read),
        AppOpDef("android:write_external_storage", R.string.d_sys_appops_storage_write),
        AppOpDef("android:post_notification", R.string.d_sys_appops_notifications),
        AppOpDef("android:system_alert_window", R.string.d_sys_appops_overlay),
        AppOpDef("android:run_in_background", R.string.d_sys_appops_background),
        AppOpDef("android:read_contacts", R.string.d_sys_appops_contacts),
        AppOpDef("android:read_phone_state", R.string.d_sys_appops_phone_state),
        AppOpDef("android:read_sms", R.string.d_sys_appops_sms_read),
        AppOpDef("android:send_sms", R.string.d_sys_appops_sms_send),
        AppOpDef("android:vibrate", R.string.d_sys_appops_vibrate),
        AppOpDef("android:read_calendar", R.string.d_sys_appops_calendar),
    )

    fun modeLabelRes(mode: String): Int = when (mode) {
        MODE_ALLOW -> R.string.d_sys_appops_mode_allow
        MODE_DENY -> R.string.d_sys_appops_mode_deny
        MODE_IGNORE -> R.string.d_sys_appops_mode_ignore
        MODE_FOREGROUND -> R.string.d_sys_appops_mode_foreground
        else -> R.string.d_sys_appops_mode_default
    }

    suspend fun hasRoot(): Boolean = RootManager.isGranted || RootManager.request()

    // Modes from `appops get` (root). The output is parsed tolerantly:
    // each line is "op: mode; …" and only known ops are kept.
    suspend fun getModes(packageName: String): Map<String, String>? {
        if (!hasRoot()) return null
        val result = RootManager.exec("appops get --user 0 " + RootCommands.quote(packageName))
        if (!result.isSuccess) return null
        val found = HashMap<String, String>()
        val known = COMMON_OPS.map { it.op.lowercase() }.toSet()
        for (raw in result.out) {
            val line = raw.trim().lowercase()
            for (op in known) {
                if (!line.contains(op)) continue
                val after = line.substringAfter(op).trim().removePrefix(":").trim()
                val mode = after.split(Regex("[;\\s]")).firstOrNull().orEmpty()
                if (mode in MODES + MODE_FOREGROUND) found[op] = mode
            }
        }
        return found
    }

    // No-root fallback: checkOpNoThrow answers for any package, but only
    // for the ops the framework knows on this Android version.
    fun checkMode(context: Context, uid: Int, packageName: String, op: String): String? {
        val am = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return null
        val opInt = opStringToInt(op) ?: return null
        val mode = runCatching { am.checkOpNoThrow(opInt, uid, packageName) }.getOrNull() ?: return null
        return when (mode) {
            AppOpsManager.MODE_ALLOWED -> MODE_ALLOW
            AppOpsManager.MODE_IGNORED -> MODE_IGNORE
            AppOpsManager.MODE_DEFAULT -> MODE_DEFAULT
            AppOpsManager.MODE_FOREGROUND -> if (Build.VERSION.SDK_INT >= 29) MODE_FOREGROUND else MODE_ALLOW
            else -> MODE_DENY
        }
    }

    // The OPSTR_* constants are just these strings; mapping by hand keeps
    // this file free of API-level guards.
    private fun opStringToInt(op: String): Int? = when (op) {
        "android:camera" -> AppOpsManager.OPSTR_CAMERA
        "android:record_audio" -> AppOpsManager.OPSTR_RECORD_AUDIO
        "android:coarse_location" -> AppOpsManager.OPSTR_COARSE_LOCATION
        "android:fine_location" -> AppOpsManager.OPSTR_FINE_LOCATION
        "android:read_external_storage" -> AppOpsManager.OPSTR_READ_EXTERNAL_STORAGE
        "android:write_external_storage" -> AppOpsManager.OPSTR_WRITE_EXTERNAL_STORAGE
        "android:post_notification" -> AppOpsManager.OPSTR_POST_NOTIFICATION
        "android:system_alert_window" -> AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW
        "android:run_in_background" -> AppOpsManager.OPSTR_RUN_IN_BACKGROUND
        "android:read_contacts" -> AppOpsManager.OPSTR_READ_CONTACTS
        "android:read_phone_state" -> AppOpsManager.OPSTR_READ_PHONE_STATE
        "android:read_sms" -> AppOpsManager.OPSTR_READ_SMS
        "android:send_sms" -> AppOpsManager.OPSTR_SEND_SMS
        "android:vibrate" -> AppOpsManager.OPSTR_VIBRATE
        "android:read_calendar" -> AppOpsManager.OPSTR_READ_CALENDAR
        else -> null
    }

    // Root only. Returns false without root so the UI can explain why.
    suspend fun setMode(packageName: String, op: String, mode: String): Boolean {
        if (!hasRoot()) return false
        val result = RootManager.exec(
            "appops set --user 0 " + RootCommands.quote(packageName) + " " +
                RootCommands.quote(op) + " " + RootCommands.quote(mode),
        )
        return result.isSuccess
    }
}

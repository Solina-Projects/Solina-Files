package ir.solina.files.core.sys

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.annotation.StringRes
import ir.solina.files.R
import ir.solina.files.core.root.RootCommands
import ir.solina.files.core.root.RootManager

// Batch C: process manager. Honest limits: a normal app can only end its
// own processes freely; killBackgroundProcesses works for background
// processes of a package, while force-stop and kill -9 need root.
data class ProcInfo(
    val pid: Int,
    val processName: String,
    val packageName: String?,
    val uid: Int,
    val importance: Int,
    val pssKb: Long,
)

object ProcessManager {

    fun list(context: Context): List<ProcInfo> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        @Suppress("DEPRECATION")
        val running = am.runningAppProcesses.orEmpty()
        val pids = running.map { it.pid }.toIntArray()
        val memByPid = if (pids.isNotEmpty()) {
            // getProcessMemoryInfo returns infos in the same order as the
            // requested pids (Debug.MemoryInfo has no pid field of its own).
            runCatching { am.getProcessMemoryInfo(pids) }.getOrNull()
                ?.let { infos -> pids.zip(infos) { pid, info -> pid to info.totalPss.toLong() }.toMap() }
                .orEmpty()
        } else emptyMap()
        return running.map { p ->
            ProcInfo(
                pid = p.pid,
                processName = p.processName,
                packageName = p.pkgList?.firstOrNull(),
                uid = p.uid,
                importance = p.importance,
                pssKb = memByPid[p.pid] ?: 0L,
            )
        }.sortedByDescending { it.pssKb }
    }

    // Ends background processes of the package. Works without root for
    // background processes; foreground ones are left alone by the system.
    fun killBackground(context: Context, packageName: String): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return runCatching { am.killBackgroundProcesses(packageName) }.isSuccess
    }

    // Root only: fully stops the app (same as "Force stop" in settings).
    suspend fun forceStop(packageName: String): Boolean {
        if (!RootManager.isGranted && !RootManager.request()) return false
        val result = RootManager.exec("am force-stop " + RootCommands.quote(packageName))
        return result.isSuccess
    }

    // Root only: kill one pid by signal.
    suspend fun killPid(pid: Int): Boolean {
        if (!RootManager.isGranted && !RootManager.request()) return false
        val result = RootManager.exec("kill -9 $pid")
        return result.isSuccess
    }

    @StringRes
    fun importanceLabel(importance: Int): Int = when (importance) {
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> R.string.c_sys_proc_importance_foreground
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> R.string.c_sys_proc_importance_visible
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> R.string.c_sys_proc_importance_service
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_BACKGROUND -> R.string.c_sys_proc_importance_background
        else -> R.string.c_sys_proc_importance_cached
    }

    val ownPid: Int get() = android.os.Process.myPid()
    val ownUid: Int get() = if (Build.VERSION.SDK_INT >= 29) android.os.Process.myUid() else -1
}

package ir.solina.files.core.sys

import android.content.Context
import android.content.pm.PackageManager
import android.os.Environment
import ir.solina.files.core.apk.InstalledApp
import ir.solina.files.core.root.RootCommands
import com.topjohnwu.superuser.Shell
import ir.solina.files.core.root.RootManager
import java.io.File

// Batch C: batch app operations. Privileged ops go through root shell
// (pm disable/enable/uninstall/clear, tar for data backup/restore).
// Shizuku/Dhizuku in this app only expose a file-system service, not a
// shell, so there is no privileged path without root; the UI says so.
// Without root, disable/enable are attempted through PackageManager (they
// fail for other apps) and uninstall falls back to the system dialog.
enum class BatchOp { FREEZE, UNFREEZE, UNINSTALL, CLEAR_DATA, BACKUP_DATA, RESTORE_DATA }

data class BatchOpResult(
    val packageName: String,
    val ok: Boolean,
    val note: String? = null,
    // True when the op needs the system uninstall dialog instead.
    val needsSystemDialog: Boolean = false,
)

class BatchAppOps(private val context: Context) {

    private fun errText(result: Shell.Result): String? =
        result.err.joinToString("\n").ifBlank { null }

    val backupDir: File
        get() = File(Environment.getExternalStorageDirectory(), "Solina/AppBackups").apply { mkdirs() }

    fun backupFileFor(packageName: String): File = File(backupDir, "$packageName.tar.gz")

    fun hasBackup(packageName: String): Boolean = backupFileFor(packageName).exists()

    suspend fun hasRoot(): Boolean = RootManager.isGranted || RootManager.request()

    suspend fun apply(op: BatchOp, app: InstalledApp): BatchOpResult {
        return when (op) {
            BatchOp.FREEZE -> freeze(app, unfreeze = false)
            BatchOp.UNFREEZE -> freeze(app, unfreeze = true)
            BatchOp.UNINSTALL -> uninstall(app)
            BatchOp.CLEAR_DATA -> clearData(app)
            BatchOp.BACKUP_DATA -> backupData(app)
            BatchOp.RESTORE_DATA -> restoreData(app)
        }
    }

    private suspend fun freeze(app: InstalledApp, unfreeze: Boolean): BatchOpResult {
        if (hasRoot()) {
            val cmd = if (unfreeze) {
                "pm enable " + RootCommands.quote(app.packageName)
            } else {
                "pm disable-user --user 0 " + RootCommands.quote(app.packageName)
            }
            val result = RootManager.exec(cmd)
            return BatchOpResult(app.packageName, result.isSuccess, errText(result))
        }
        val state = if (unfreeze) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
        }
        return runCatching {
            context.packageManager.setApplicationEnabledSetting(app.packageName, state, 0)
            BatchOpResult(app.packageName, true)
        }.getOrElse { e ->
            BatchOpResult(app.packageName, false, e.message)
        }
    }

    private suspend fun uninstall(app: InstalledApp): BatchOpResult {
        if (hasRoot()) {
            val result = RootManager.exec("pm uninstall --user 0 " + RootCommands.quote(app.packageName))
            return BatchOpResult(app.packageName, result.isSuccess, errText(result))
        }
        // No root: the caller opens the system uninstall dialog per app.
        return BatchOpResult(app.packageName, false, needsSystemDialog = true)
    }

    private suspend fun clearData(app: InstalledApp): BatchOpResult {
        if (!hasRoot()) return BatchOpResult(app.packageName, false, "root")
        val result = RootManager.exec("pm clear " + RootCommands.quote(app.packageName))
        return BatchOpResult(app.packageName, result.isSuccess, errText(result))
    }

    private suspend fun backupData(app: InstalledApp): BatchOpResult {
        if (!hasRoot()) return BatchOpResult(app.packageName, false, "root")
        val target = backupFileFor(app.packageName)
        val dataDir = app.dataDir ?: return BatchOpResult(app.packageName, false, "no-data-dir")
        val parent = File(dataDir).parent ?: "/data/data"
        val name = File(dataDir).name
        val cmd = "tar -czf " + RootCommands.quote(target.path) + " -C " +
            RootCommands.quote(parent) + " " + RootCommands.quote(name)
        val result = RootManager.exec(cmd)
        if (!result.isSuccess || !target.exists()) {
            return BatchOpResult(app.packageName, false, errText(result) ?: "tar-failed")
        }
        return BatchOpResult(app.packageName, true)
    }

    private suspend fun restoreData(app: InstalledApp): BatchOpResult {
        if (!hasRoot()) return BatchOpResult(app.packageName, false, "root")
        val target = backupFileFor(app.packageName)
        if (!target.exists()) return BatchOpResult(app.packageName, false, "no-backup")
        val dataDir = app.dataDir ?: return BatchOpResult(app.packageName, false, "no-data-dir")
        val parent = File(dataDir).parent ?: "/data/data"
        val commands = arrayOf(
            "am force-stop " + RootCommands.quote(app.packageName),
            "tar -xzf " + RootCommands.quote(target.path) + " -C " + RootCommands.quote(parent),
            "chown -R ${app.uid}:${app.uid} " + RootCommands.quote(dataDir),
            "chmod 751 " + RootCommands.quote(dataDir),
        )
        val result = RootManager.exec(*commands)
        return BatchOpResult(app.packageName, result.isSuccess, errText(result))
    }
}

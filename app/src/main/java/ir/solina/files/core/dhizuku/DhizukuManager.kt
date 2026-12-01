package ir.solina.files.core.dhizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Build
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuRequestPermissionListener
import com.rosan.dhizuku.api.DhizukuUserServiceArgs
import com.topjohnwu.superuser.nio.FileSystemManager
import ir.solina.files.core.root.RootFileAccess
import ir.solina.files.core.shizuku.IShizukuFileService
import ir.solina.files.core.shizuku.ShizukuFsService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Batch A2: Dhizuku support, mirroring ShizukuManager. Dhizuku shares
 * device-owner access with apps; on a device where Dhizuku (not Shizuku)
 * is the provider, privileged file operations go through it instead.
 * The same in-app user service (ShizukuFsService) is bound, because
 * Dhizuku speaks the same user-service protocol as Shizuku.
 */
object DhizukuManager {

    enum class Status { NOT_RUNNING, NEEDS_PERMISSION, READY }

    private val _state = MutableStateFlow(Status.NOT_RUNNING)
    val state: StateFlow<Status> = _state.asStateFlow()
    val isReady: Boolean get() = _state.value == Status.READY

    @Volatile private var appContext: Context? = null
    @Volatile private var remoteFs: FileSystemManager? = null
    private val bindMutex = Mutex()

    // Dhizuku itself needs Android 8.0 (API 26) or newer, while the app
    // keeps minSdk 24. Never touch the Dhizuku API below API 26: the
    // manifest only overrides the library's minSdk so the build merges.
    private val supported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    fun init(context: Context) {
        appContext = context.applicationContext
        if (!supported) {
            _state.value = Status.NOT_RUNNING
            return
        }
        runCatching { Dhizuku.init(context) }
        refresh()
    }

    fun refresh() {
        val next = when {
            !availableSafe() -> Status.NOT_RUNNING
            permittedSafe() -> Status.READY
            else -> Status.NEEDS_PERMISSION
        }
        if (next != Status.READY) remoteFs = null
        _state.value = next
    }

    val isInstalled: Boolean
        get() {
            val pm = appContext?.packageManager ?: return false
            return runCatching { pm.getPackageInfo("com.rosan.dhizuku", 0); true }.getOrDefault(false)
        }

    // Dhizuku-API 2.5.4 has no isAvailable(): init() returning true is the
    // availability check (binder received from an active device owner).
    private fun availableSafe(): Boolean {
        if (!supported) return false
        val ctx = appContext ?: return false
        return runCatching { Dhizuku.init(ctx) }.getOrDefault(false)
    }

    private fun permittedSafe() = runCatching { Dhizuku.isPermissionGranted() }.getOrDefault(false)

    suspend fun ensurePermission(): Boolean {
        if (!availableSafe()) return false
        if (permittedSafe()) return true
        val granted = suspendCancellableCoroutine { cont ->
            val listener = object : DhizukuRequestPermissionListener() {
                override fun onRequestPermission(grantResult: Int) {
                    if (cont.isActive) cont.resume(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            }
            runCatching { Dhizuku.requestPermission(listener) }.onFailure {
                if (cont.isActive) cont.resume(false)
            }
        }
        refresh()
        return granted
    }

    suspend fun access(): RootFileAccess? = fileSystem()?.let { RootFileAccess(it) }

    private suspend fun fileSystem(): FileSystemManager? {
        remoteFs?.let { return it }
        if (!ensurePermission()) return null
        return bindMutex.withLock { remoteFs ?: bind()?.also { remoteFs = it; _state.value = Status.READY } }
    }

    private suspend fun bind(): FileSystemManager? {
        val ctx = appContext ?: return null
        val args = DhizukuUserServiceArgs(ComponentName(ctx.packageName, ShizukuFsService::class.java.name))
        return withTimeoutOrNull(20_000) {
            suspendCancellableCoroutine { cont ->
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val fs = binder?.takeIf { it.pingBinder() }?.let {
                            runCatching {
                                FileSystemManager.getRemote(IShizukuFileService.Stub.asInterface(it).fileSystemService)
                            }.getOrNull()
                        }
                        if (cont.isActive) cont.resume(fs)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        remoteFs = null
                        _state.value = Status.NOT_RUNNING
                    }
                }
                runCatching { Dhizuku.bindUserService(args, connection) }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }
}

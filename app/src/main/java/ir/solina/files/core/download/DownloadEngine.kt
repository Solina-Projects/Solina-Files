package ir.solina.files.core.download

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.AtomicFile
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.remote.RemoteCredentialCrypto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class DownloadStatus { QUEUED, DOWNLOADING, WAITING_NETWORK, FINALIZING, DONE, FAILED, CANCELLED, RESTART_REQUIRED }

data class DownloadItem(
    val id: String,
    val url: String,
    val fileName: String,
    val status: DownloadStatus,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val error: String?,
    val destUri: String?,
    val destPath: String?,
    val createdAt: Long,
    val sealedUrl: String? = null,
    val managed: Boolean = true,
) {
    val sourceHost: String get() = Uri.parse(url).host.orEmpty()
}

object DownloadEngine {
    const val RELATIVE_DIR = "Download/SolinaFiles"
    const val MAX_ACTIVE = 2
    private const val MAX_RETRIES = 3

    private val http = HttpDownload(OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        // The journal, not hidden client retries, owns recovery.
        .retryOnConnectionFailure(false).build())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slots = DownloadLimiter(MAX_ACTIVE)
    private class Transfer {
        val lock = Mutex()
        var job: Job? = null
        var call: Call? = null
        fun stop() { job?.cancel(); call?.cancel(); call = null }
    }

    private val jobs = HashMap<String, Transfer>()
    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()
    private var appContext: Context? = null
    private var loaded = false
    private var storageReadable = true
    val storageReady: Boolean @Synchronized get() = storageReadable

    private fun journal(context: Context, id: String) = DownloadJournal(File(context.noBackupFilesDir, "downloads"), id) { file, bytes ->
        if (NativeBridge.trySaveQueueRecord(file.path, bytes) != true) throw IOException("download checkpoint")
    }

    @Synchronized fun init(context: Context) {
        if (loaded) return
        appContext = context.applicationContext
        RemoteCredentialCrypto.init(context.applicationContext)
        try {
            _items.value = readPersisted(context)
        } catch (_: Exception) {
            // Do not silently overwrite an unreadable saved queue with an empty one.
            storageReadable = false
        }
        loaded = true
        if (storageReadable && _items.value.isNotEmpty()) {
            val app = context.applicationContext
            val completed = _items.value.filter { it.managed && it.status == DownloadStatus.DONE }
            scope.launch {
                // Persist repaired statuses and seal old plaintext queue URLs.
                runCatching { persist(app) }
                // Crash after DONE but before cleanup is harmless and reclaimable.
                completed.forEach { runCatching { journal(app, it.id).discard() } }
            }
        }
    }

    fun downloadsFolder(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SolinaFiles")

    @Synchronized fun enqueue(context: Context, url: String, fileName: String? = null): DownloadItem? {
        init(context)
        if (!storageReadable) return null
        val cleanUrl = url.trim().toHttpUrlOrNull()?.toString() ?: return null
        val item = DownloadItem(UUID.randomUUID().toString(), cleanUrl,
            sanitizeFileName(fileName?.takeIf { it.isNotBlank() } ?: nameFromUrl(cleanUrl)),
            DownloadStatus.QUEUED, 0, -1, null, null, null, System.currentTimeMillis())
        update(item)
        start(item)
        return item
    }

    @Synchronized fun start(item: DownloadItem, fromBeginning: Boolean = false) {
        val context = appContext ?: return
        val latest = _items.value.find { it.id == item.id } ?: return
        if (!storageReadable || latest.status == DownloadStatus.DONE || latest.url.isBlank()) return
        if (latest.status == DownloadStatus.RESTART_REQUIRED && !fromBeginning) return
        if (fromBeginning && latest.status != DownloadStatus.RESTART_REQUIRED) return
        val transfer = jobs.getOrPut(item.id) { Transfer() }
        if (transfer.job?.isActive == true) return
        val queued = latest.copy(status = DownloadStatus.QUEUED, error = null)
        update(queued)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]!!
            try {
                transfer.lock.withLock {
                    runDownload(context, queued, transfer, owner, fromBeginning)
                }
            } finally {
                synchronized(this@DownloadEngine) {
                    if (transfer.job === owner) jobs.remove(item.id)
                }
            }
        }
        transfer.job = job
        job.start()
    }

    fun retry(item: DownloadItem) = start(item)
    fun restart(item: DownloadItem) = start(item, fromBeginning = true)

    @Synchronized fun cancel(item: DownloadItem) {
        val transfer = jobs[item.id] ?: return
        val latest = _items.value.find { it.id == item.id } ?: return
        if (latest.status !in listOf(DownloadStatus.QUEUED, DownloadStatus.DOWNLOADING, DownloadStatus.WAITING_NETWORK)) return
        transfer.stop()
        val paused = latest.copy(status = DownloadStatus.CANCELLED, error = null)
        update(paused)
        val context = appContext ?: return
        // Capture the last durable offset after the cancelled writer has closed.
        scope.launch {
            transfer.lock.withLock {
                synchronized(this@DownloadEngine) {
                    val current = _items.value.find { it.id == item.id }
                    if (current?.status == DownloadStatus.CANCELLED && jobs[item.id]?.job?.isActive != true) {
                        val checked = recoverItem(context, current)
                        update(checked)
                        runCatching { persist(context) }
                    }
                }
            }
        }
    }

    @Synchronized fun remove(context: Context, item: DownloadItem) {
        val latest = _items.value.find { it.id == item.id } ?: return
        if (latest.status == DownloadStatus.FINALIZING) return
        val transfer = jobs.remove(item.id)
        transfer?.stop()
        _items.update { list -> list.filter { it.id != item.id } }
        // Persist removal before cleanup; no public file is deleted by this action.
        scope.launch {
            suspend fun clean() {
                val removed = synchronized(this@DownloadEngine) {
                    try { persist(context); true }
                    catch (_: Exception) {
                        update(latest.copy(status = if (latest.status == DownloadStatus.DONE) latest.status else DownloadStatus.FAILED,
                            error = tr(R.string.c2_dl_storage_error)))
                        false
                    }
                }
                if (removed && latest.managed) {
                    runCatching { DownloadPublication(context, downloadsFolder()).removePending(latest) }
                    runCatching { journal(context, latest.id).discard() }
                }
            }
            if (transfer == null) clean() else transfer.lock.withLock { clean() }
        }
    }

    private suspend fun runDownload(context: Context, item: DownloadItem, transfer: Transfer, owner: Job, restart: Boolean) {
        var current = item
        fun publish(next: DownloadItem, durable: Boolean = false) = synchronized(this@DownloadEngine) {
            owner.ensureActive()
            if (transfer.job !== owner || _items.value.none { it.id == item.id }) throw CancellationException()
            update(next)
            if (durable) persist(context)
        }
        fun status(next: DownloadStatus, error: String? = null) {
            current = current.copy(status = next, error = error)
            publish(current, true)
        }
        try {
            owner.ensureActive()
            val journal = journal(context, item.id)
            if (current.sealedUrl == null) current = current.copy(sealedUrl = RemoteCredentialCrypto.encrypt("download:${item.id}", item.url))
            if (restart) {
                // An explicit restart abandons an unpublished destination; a
                // previously public file is never overwritten or removed.
                if (current.managed) runCatching { DownloadPublication(context, downloadsFolder()).removePending(current) }
                // Migration never reuses or deletes a legacy public partial file.
                journal.discard()
                current = current.copy(managed = true, fileName = sanitizeFileName(current.fileName),
                    destUri = null, destPath = null, downloadedBytes = 0, totalBytes = -1)
            }
            if (!current.managed) throw RestartRequired()
            publish(current, true) // Queue and encrypted address are durable before I/O.
            var attempt = 0
            while (true) {
                owner.ensureActive()
                try {
                    slots.run {
                        status(DownloadStatus.DOWNLOADING)
                        val checkpoint = http.receive(current.url, journal, registerCall = { call ->
                            synchronized(this@DownloadEngine) {
                                owner.ensureActive()
                                if (transfer.job !== owner) throw CancellationException()
                                transfer.call = call
                            }
                        }, active = { owner.ensureActive() }, progress = { bytes, total ->
                            current = current.copy(downloadedBytes = bytes, totalBytes = total)
                            publish(current)
                        })
                        current = current.copy(status = DownloadStatus.FINALIZING, downloadedBytes = checkpoint.offset, totalBytes = checkpoint.total)
                        publish(current, true)
                        current = DownloadPublication(context, downloadsFolder()).publish(current, journal, checkpoint,
                            { owner.ensureActive() }, { reserved -> current = reserved; publish(current, true) })
                        status(DownloadStatus.DONE)
                        // A failure here does not undo a successful publication.
                        runCatching { journal.discard() }
                    }
                    return
                } catch (e: RetryableDownload) {
                    owner.ensureActive()
                    val point = journal.read()
                    current = current.copy(downloadedBytes = point?.offset ?: 0, totalBytes = point?.total ?: -1)
                    if (point != null && point.offset > 0 && point.etag == null && !point.complete) throw RestartRequired()
                    if (attempt >= MAX_RETRIES) throw e
                    val wait = maxOf(e.retryAfterMs, requireNotNull(ResumePolicy.retryDelay(attempt, null)))
                    attempt++
                    status(DownloadStatus.WAITING_NETWORK, tr(R.string.c2_dl_reconnecting, attempt, MAX_RETRIES))
                    delay(wait)
                } finally {
                    synchronized(this@DownloadEngine) { if (transfer.job === owner) transfer.call = null }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            owner.ensureActive()
            val point = runCatching { journal(context, item.id).read() }.getOrNull()
            current = current.copy(downloadedBytes = point?.offset ?: current.downloadedBytes,
                totalBytes = point?.total ?: current.totalBytes)
            val restartNeeded = e is RestartRequired
            val error = when (e) {
                is RestartRequired -> tr(R.string.c2_dl_restart_reason)
                is DownloadHttpError -> tr(R.string.c2_dl_http_error, e.code)
                is RetryableDownload, is javax.net.ssl.SSLException -> tr(R.string.c2_dl_network_error)
                is UnverifiableResponse -> tr(R.string.c2_dl_unverifiable)
                // Never expose signed URLs or server-provided secrets in error text.
                else -> tr(R.string.c2_dl_storage_error)
            }
            current = current.copy(status = if (restartNeeded) DownloadStatus.RESTART_REQUIRED else DownloadStatus.FAILED, error = error)
            runCatching { publish(current, true) }
        }
    }

    fun nameFromUrl(url: String): String {
        return url.toHttpUrlOrNull()?.pathSegments?.lastOrNull().orEmpty().ifBlank { "download" }
    }

    internal fun sanitizeFileName(name: String): String {
        val clean = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}\u202A-\u202E\u2066-\u2069]"), "_").trim().trim('.')
        // Bound by UTF-8 bytes, not UTF-16 units (Persian, CJK, emoji).
        val result = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < clean.length) {
            val code = clean.codePointAt(index)
            val char = String(Character.toChars(code))
            val size = char.toByteArray(Charsets.UTF_8).size
            if (bytes + size > 200) break
            result.append(char); bytes += size; index += Character.charCount(code)
        }
        return result.toString().ifBlank { "download" }
    }

    @Synchronized private fun update(item: DownloadItem) {
        _items.update { list ->
            (if (list.any { it.id == item.id }) list.map { if (it.id == item.id) item else it } else list + item)
                .sortedByDescending { it.createdAt }
        }
    }

    /** The list is small metadata; byte checkpoints are stored separately. */
    @Synchronized private fun persist(context: Context) {
        if (!storageReadable) throw IOException("download queue")
        val array = JSONArray()
        for (item in _items.value) {
            val obj = JSONObject()
            obj.put("id", item.id)
            if (item.status == DownloadStatus.DONE) {
                obj.put("url", Uri.parse(item.url).scheme.orEmpty() + "://" + item.sourceHost)
            } else {
                val encrypted = item.sealedUrl ?: RemoteCredentialCrypto.encrypt("download:${item.id}", item.url)
                obj.put("sealedUrl", encrypted)
            }
            obj.put("fileName", item.fileName); obj.put("status", item.status.name)
            obj.put("downloadedBytes", item.downloadedBytes); obj.put("totalBytes", item.totalBytes)
            obj.put("error", item.error); obj.put("destUri", item.destUri); obj.put("destPath", item.destPath)
            obj.put("createdAt", item.createdAt); obj.put("managed", item.managed)
            array.put(obj)
        }
        val file = File(context.filesDir, "downloads.json")
        if (NativeBridge.trySaveQueueRecord(file.path, array.toString().toByteArray()) != true)
            throw IOException("download queue")
    }

    private fun recoverItem(context: Context, item: DownloadItem): DownloadItem {
        if (item.status == DownloadStatus.DONE) return item
        if (!item.managed) return item.copy(status = DownloadStatus.RESTART_REQUIRED, error = tr(R.string.c2_dl_legacy_partial))
        return try {
            val point = journal(context, item.id).read()
            val restart = item.status == DownloadStatus.RESTART_REQUIRED || (point != null && point.offset > 0 && point.etag == null && !point.complete)
            val interrupted = item.status in listOf(DownloadStatus.QUEUED, DownloadStatus.DOWNLOADING,
                DownloadStatus.WAITING_NETWORK, DownloadStatus.FINALIZING)
            item.copy(downloadedBytes = point?.offset ?: 0, totalBytes = point?.total ?: -1,
                status = if (restart) DownloadStatus.RESTART_REQUIRED else if (interrupted) DownloadStatus.FAILED else item.status,
                error = if (restart) tr(R.string.c2_dl_restart_reason) else if (interrupted) tr(R.string.c2_dl_interrupted) else item.error)
        } catch (_: Exception) {
            item.copy(status = DownloadStatus.RESTART_REQUIRED, error = tr(R.string.c2_dl_restart_reason))
        }
    }

    private fun readPersisted(context: Context): List<DownloadItem> {
        val file = File(context.filesDir, "downloads.json")
        if (!file.exists() && !File(file.path + ".bak").exists()) return emptyList()
        val array = JSONArray(AtomicFile(file).readFully().decodeToString())
        val out = ArrayList<DownloadItem>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val id = obj.getString("id")
            require(UUID.fromString(id).toString() == id && out.none { it.id == id })
            val encrypted = obj.optString("sealedUrl").takeIf { it.isNotBlank() }
            val address = if (encrypted == null) obj.optString("url") else runCatching {
                RemoteCredentialCrypto.decrypt("download:$id", encrypted)
            }.getOrNull().orEmpty()
            val rawName = obj.getString("fileName")
            val safeName = rawName.takeIf { it.isNotBlank() && it !in listOf(".", "..") && '/' !in it && '\\' !in it }
                ?: sanitizeFileName(rawName)
            val item = DownloadItem(id, address, safeName,
                DownloadStatus.valueOf(obj.getString("status")), obj.optLong("downloadedBytes"), obj.optLong("totalBytes", -1),
                obj.optString("error").takeIf { it.isNotBlank() }, obj.optString("destUri").takeIf { it.isNotBlank() },
                obj.optString("destPath").takeIf { it.isNotBlank() }, obj.optLong("createdAt"), encrypted, obj.optBoolean("managed", false))
            out += recoverItem(context, item)
        }
        return out.sortedByDescending { it.createdAt }
    }
}

// Batch C, gap 28 — built-in downloader.
// Uses the OkHttp dependency the app already has (no new dependency).
// Files land in the public Downloads/SolinaFiles folder through MediaStore
// (Android 10+) or the public Downloads folder below that. Interrupted
// downloads keep their partial file and can be resumed with a Range
// request; the list is persisted as JSON in the app's files dir.
package ir.solina.files.core.download

import ir.solina.files.core.remote.RemoteCredentialCrypto
import android.content.ContentValues
import android.util.AtomicFile
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class DownloadStatus { QUEUED, DOWNLOADING, DONE, FAILED, CANCELLED }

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
    val etag: String? = null,
    val sealedUrl: String? = null,
) {
    val sourceHost: String get() = Uri.parse(url).host.orEmpty()
}

object DownloadEngine {

    const val RELATIVE_DIR = "Download/SolinaFiles"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private class Transfer {
        val lock = Mutex()
        var job: Job? = null
        var call: okhttp3.Call? = null
        fun stop() {
            job?.cancel()
            call?.cancel()
            job = null
            call = null
        }
    }

    private val jobs = HashMap<String, Transfer>()
    private val writes = Channel<Context>(Channel.CONFLATED)
    private val writer = scope.launch {
        for (context in writes) {
            persist(context)
            delay(750)
        }
    }

    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    private var appContext: Context? = null
    private var loaded = false

    @Synchronized fun init(context: Context) {
        if (loaded) return
        loaded = true
        appContext = context.applicationContext
        _items.value = readPersisted(context)
        if (_items.value.isNotEmpty()) writes.trySend(context.applicationContext)
    }

    fun downloadsFolder(): File {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return File(downloads, "SolinaFiles")
    }

    fun enqueue(context: Context, url: String, fileName: String? = null): DownloadItem? {
        init(context)
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) return null
        val name = sanitizeFileName(fileName?.takeIf { it.isNotBlank() } ?: nameFromUrl(cleanUrl))
        val dest = createDestination(context, name) ?: return null
        val item = DownloadItem(
            id = UUID.randomUUID().toString(),
            url = cleanUrl,
            fileName = name,
            status = DownloadStatus.QUEUED,
            downloadedBytes = 0L,
            totalBytes = -1L,
            error = null,
            destUri = dest.first,
            destPath = dest.second,
            createdAt = System.currentTimeMillis(),
        )
        updateItem(item)
        start(item)
        return item
    }

    @Synchronized fun start(item: DownloadItem) {
        val context = appContext ?: return
        val latest = _items.value.find { it.id == item.id } ?: return
        if (latest.status == DownloadStatus.DONE || latest.url.isBlank()) return
        val transfer = jobs.getOrPut(item.id) { Transfer() }
        transfer.stop()
        val queued = latest.copy(status = DownloadStatus.QUEUED, error = null)
        updateItem(queued)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]!!
            try {
                transfer.lock.withLock { runDownload(context, queued, transfer, owner) }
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

    @Synchronized fun cancel(item: DownloadItem) {
        val transfer = jobs[item.id] ?: return
        transfer.stop()
        _items.value.find { it.id == item.id && it.status != DownloadStatus.DONE }?.let {
            updateItem(it.copy(status = DownloadStatus.CANCELLED))
        }
    }

    @Synchronized fun remove(context: Context, item: DownloadItem, deleteFile: Boolean = true) {
        val transfer = jobs.remove(item.id)
        transfer?.stop()
        _items.update { list -> list.filter { it.id != item.id } }
        writes.trySend(context.applicationContext)
        if (deleteFile) scope.launch {
            if (transfer == null) deleteDestination(context, item)
            else transfer.lock.withLock { deleteDestination(context, item) }
        }
    }

    private suspend fun runDownload(context: Context, item: DownloadItem, transfer: Transfer, owner: Job) {
        var current = item.copy(status = DownloadStatus.DOWNLOADING, error = null)
        fun publish(next: DownloadItem) = synchronized(this@DownloadEngine) {
            if (transfer.job === owner && owner.isActive) updateItem(next)
        }
        publish(current)
        try {
            if (current.sealedUrl == null) {
                val encrypted = runCatching { RemoteCredentialCrypto.encrypt("download:${item.id}", item.url) }.getOrNull()
                current = current.copy(sealedUrl = encrypted)
            }
            val existing = destinationSize(context, current)
            val validator = ResumePolicy.validator(item.etag)
            val resume = existing > 0 && validator != null && existing == item.downloadedBytes
            val request = Request.Builder().url(current.url).header("Accept-Encoding", "identity")
            if (resume) request.header("Range", "bytes=$existing-").header("If-Range", validator!!)
            val call = client.newCall(request.build())
            synchronized(this@DownloadEngine) {
                owner.ensureActive()
                transfer.call = call
            }
            call.execute().use { response ->
                owner.ensureActive()
                if (response.code == 416) {
                    publish(current.copy(status = DownloadStatus.FAILED, etag = null, error = "HTTP 416"))
                    return
                }
                if (response.code != 200 && response.code != 206) throw IOException("HTTP ${response.code}")
                val body = response.body
                val append = response.code == 206
                val tag = ResumePolicy.validator(response.header("ETag"))
                val total = if (append) ResumePolicy.total(
                    if (resume) existing else 0L, body.contentLength(), response.header("Content-Range"), validator, tag,
                ) else body.contentLength()
                var written = if (append) existing else 0L
                owner.ensureActive()
                val output = openDestination(context, current, append) ?: throw IOException("Cannot open output")
                output.use { out ->
                    current = current.copy(downloadedBytes = written, totalBytes = total, etag = tag)
                    publish(current)
                    val buffer = ByteArray(64 * 1024)
                    val input = body.byteStream()
                    var last = 0L
                    while (true) {
                        owner.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        owner.ensureActive()
                        out.write(buffer, 0, read)
                        written += read
                        val now = System.nanoTime()
                        if (now - last >= 200_000_000L) {
                            last = now
                            current = current.copy(downloadedBytes = written)
                            publish(current)
                        }
                    }
                    out.flush()
                }
                owner.ensureActive()
                if ((total >= 0 && written != total) || destinationSize(context, current) != written) {
                    throw IOException("Incomplete download")
                }
                publish(current.copy(status = DownloadStatus.DONE, downloadedBytes = written, totalBytes = written))
            }
        } catch (e: Exception) {
            owner.ensureActive()
            publish(current.copy(status = DownloadStatus.FAILED,
                etag = if (e is java.net.SocketException || e is java.net.SocketTimeoutException) current.etag else null,
                error = e.message ?: "IO error"))
        }
    }

    // Returns (content Uri string, legacy file path); exactly one is set.
    private fun createDestination(context: Context, fileName: String): Pair<String?, String?>? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mime = mimeFor(fileName)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SolinaFiles")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            return uri.toString() to null
        }
        val dir = downloadsFolder().apply { mkdirs() }
        var file = File(dir, fileName)
        var n = 1
        while (file.exists()) {
            val base = fileName.substringBeforeLast('.', fileName)
            val ext = fileName.substringAfterLast('.', "")
            file = File(dir, base + " (" + n + ")" + if (ext.isEmpty()) "" else "." + ext)
            n++
        }
        return null to file.absolutePath
    }

    private fun destinationSize(context: Context, item: DownloadItem): Long {
        item.destUri?.let { uriString ->
            val uri = Uri.parse(uriString)
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0) return cursor.getLong(index)
                }
            }
            return 0L
        }
        item.destPath?.let { return File(it).let { file -> if (file.exists()) file.length() else 0L } }
        return 0L
    }

    private fun openDestination(context: Context, item: DownloadItem, append: Boolean): OutputStream? {
        item.destUri?.let { uriString ->
            return context.contentResolver.openOutputStream(Uri.parse(uriString), if (append) "wa" else "wt")
        }
        item.destPath?.let { path ->
            val file = File(path)
            file.parentFile?.mkdirs()
            return FileOutputStream(file, append)
        }
        return null
    }

    private fun deleteDestination(context: Context, item: DownloadItem) {
        item.destUri?.let { uriString ->
            runCatching { context.contentResolver.delete(Uri.parse(uriString), null, null) }
            return
        }
        item.destPath?.let { runCatching { File(it).delete() } }
    }

    private fun mimeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    fun nameFromUrl(url: String): String {
        val raw = url.substringAfterLast('/').substringBefore('?').substringBefore('#')
        if (raw.isBlank()) return "download"
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrNull()?.takeIf { it.isNotBlank() } ?: raw
    }

    private fun sanitizeFileName(name: String): String {
        val clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return clean.ifBlank { "download" }
    }

    @Synchronized private fun updateItem(item: DownloadItem) {
        _items.update { list ->
            val exists = list.any { it.id == item.id }
            val next = if (exists) list.map { if (it.id == item.id) item else it } else list + item
            next.sortedByDescending { it.createdAt }
        }
        appContext?.let { writes.trySend(it) }
    }

    private fun persist(context: Context) {
        runCatching {
            val array = JSONArray()
            for (item in _items.value) {
                val obj = JSONObject()
                obj.put("id", item.id)
                if (item.status == DownloadStatus.DONE) {
                    obj.put("url", Uri.parse(item.url).scheme.orEmpty() + "://" + item.sourceHost)
                } else {
                    val encrypted = item.sealedUrl ?: RemoteCredentialCrypto.encrypt("download:${item.id}", item.url)
                    obj.put("sealedUrl", encrypted)
                    obj.put("etag", item.etag)
                }
                obj.put("fileName", item.fileName)
                obj.put("status", item.status.name)
                obj.put("downloadedBytes", item.downloadedBytes)
                obj.put("totalBytes", item.totalBytes)
                obj.put("destUri", item.destUri)
                obj.put("destPath", item.destPath)
                obj.put("createdAt", item.createdAt)
                array.put(obj)
            }
            val file = AtomicFile(File(context.filesDir, "downloads.json"))
            val output = file.startWrite()
            try {
                output.write(array.toString().toByteArray())
                file.finishWrite(output)
            } catch (e: Exception) {
                file.failWrite(output)
                throw e
            }
        }
    }

    private fun readPersisted(context: Context): List<DownloadItem> {
        val file = File(context.filesDir, "downloads.json")
        return runCatching {
            val array = JSONArray(AtomicFile(file).readFully().decodeToString())
            val out = ArrayList<DownloadItem>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val status = runCatching { DownloadStatus.valueOf(obj.optString("status")) }.getOrDefault(DownloadStatus.FAILED)
                // A download that was running when the app died is failed, not stuck.
                val fixed = if (status == DownloadStatus.DOWNLOADING || status == DownloadStatus.QUEUED) DownloadStatus.FAILED else status
                val id = obj.optString("id")
                val encrypted = obj.optString("sealedUrl").takeIf { it.isNotBlank() }
                val address = if (encrypted == null) obj.optString("url") else runCatching {
                    RemoteCredentialCrypto.decrypt("download:$id", encrypted)
                }.getOrNull().orEmpty()
                out += DownloadItem(
                    id = id,
                    url = address,
                    sealedUrl = encrypted,
                    fileName = obj.optString("fileName"),
                    status = fixed,
                    downloadedBytes = obj.optLong("downloadedBytes"),
                    totalBytes = obj.optLong("totalBytes", -1L),
                    error = obj.optString("error").takeIf { it.isNotEmpty() },
                    destUri = obj.optString("destUri").takeIf { it.isNotEmpty() },
                    destPath = obj.optString("destPath").takeIf { it.isNotEmpty() },
                    createdAt = obj.optLong("createdAt"),
                    etag = ResumePolicy.validator(obj.optString("etag")),
                )
            }
            out.sortedByDescending { it.createdAt }
        }.getOrDefault(emptyList())
    }
}

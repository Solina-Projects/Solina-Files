// Batch C, gap 28 — built-in downloader.
// Uses the OkHttp dependency the app already has (no new dependency).
// Files land in the public Downloads/SolinaFiles folder through MediaStore
// (Android 10+) or the public Downloads folder below that. Interrupted
// downloads keep their partial file and can be resumed with a Range
// request; the list is persisted as JSON in the app's files dir.
package ir.solina.files.core.download

import android.content.ContentValues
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
)

object DownloadEngine {

    const val RELATIVE_DIR = "Download/SolinaFiles"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = HashMap<String, Job>()

    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    private var appContext: Context? = null
    private var loaded = false

    fun init(context: Context) {
        if (loaded) return
        loaded = true
        appContext = context.applicationContext
        _items.value = readPersisted(context)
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

    fun start(item: DownloadItem) {
        val context = appContext ?: return
        jobs[item.id]?.cancel()
        jobs[item.id] = scope.launch {
            runDownload(context, item)
        }
    }

    fun retry(item: DownloadItem) {
        updateItem(item.copy(status = DownloadStatus.QUEUED, error = null))
        start(item)
    }

    fun cancel(item: DownloadItem) {
        jobs.remove(item.id)?.cancel()
        updateItem(item.copy(status = DownloadStatus.CANCELLED))
    }

    fun remove(context: Context, item: DownloadItem, deleteFile: Boolean = true) {
        jobs.remove(item.id)?.cancel()
        if (deleteFile) deleteDestination(context, item)
        _items.update { list -> list.filter { it.id != item.id } }
        persist(context)
    }

    private suspend fun runDownload(context: Context, item: DownloadItem) {
        var current = item.copy(status = DownloadStatus.DOWNLOADING, error = null)
        updateItem(current)
        try {
            val existing = destinationSize(context, current)
            val requestBuilder = Request.Builder().url(current.url)
            if (existing > 0) requestBuilder.header("Range", "bytes=$existing-")
            val call = client.newCall(requestBuilder.build())
            currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
            call.execute().use { response ->
                if (response.code == 416 && existing > 0) {
                    updateItem(current.copy(status = DownloadStatus.DONE, downloadedBytes = existing, totalBytes = existing))
                    return
                }
                if (!response.isSuccessful) {
                    updateItem(current.copy(status = DownloadStatus.FAILED, error = "HTTP " + response.code))
                    return
                }
                val body = response.body
                val resumed = response.code == 206 && existing > 0
                val startAt = if (resumed) existing else 0L
                val total = if (body.contentLength() >= 0) startAt + body.contentLength() else -1L
                current = current.copy(downloadedBytes = startAt, totalBytes = total)
                updateItem(current)
                openDestination(context, current, append = resumed)?.use { out ->
                    val buffer = ByteArray(8192)
                    var written = startAt
                    var lastEmit = 0L
                    while (true) {
                        val read = body.byteStream().read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        written += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 200) {
                            lastEmit = now
                            updateItem(current.copy(downloadedBytes = written, totalBytes = total))
                        }
                    }
                    out.flush()
                    current = current.copy(downloadedBytes = written, totalBytes = if (total >= 0) total else written)
                    updateItem(current.copy(status = DownloadStatus.DONE))
                } ?: updateItem(current.copy(status = DownloadStatus.FAILED, error = "Cannot open output"))
            }
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) {
                updateItem(current.copy(status = DownloadStatus.CANCELLED))
            } else {
                updateItem(current.copy(status = DownloadStatus.FAILED, error = e.message ?: "IO error"))
            }
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                updateItem(current.copy(status = DownloadStatus.CANCELLED))
            } else {
                updateItem(current.copy(status = DownloadStatus.FAILED, error = e.message ?: "Error"))
            }
        } finally {
            jobs.remove(item.id)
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
            return context.contentResolver.openOutputStream(Uri.parse(uriString), if (append) "wa" else "w")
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

    private fun updateItem(item: DownloadItem) {
        _items.update { list ->
            val exists = list.any { it.id == item.id }
            val next = if (exists) list.map { if (it.id == item.id) item else it } else list + item
            next.sortedByDescending { it.createdAt }
        }
        appContext?.let { persist(it) }
    }

    private fun persist(context: Context) {
        runCatching {
            val array = JSONArray()
            for (item in _items.value) {
                val obj = JSONObject()
                obj.put("id", item.id)
                obj.put("url", item.url)
                obj.put("fileName", item.fileName)
                obj.put("status", item.status.name)
                obj.put("downloadedBytes", item.downloadedBytes)
                obj.put("totalBytes", item.totalBytes)
                obj.put("error", item.error)
                obj.put("destUri", item.destUri)
                obj.put("destPath", item.destPath)
                obj.put("createdAt", item.createdAt)
                array.put(obj)
            }
            File(context.filesDir, "downloads.json").writeText(array.toString())
        }
    }

    private fun readPersisted(context: Context): List<DownloadItem> {
        val file = File(context.filesDir, "downloads.json")
        if (!file.exists()) return emptyList()
        return runCatching {
            val array = JSONArray(file.readText())
            val out = ArrayList<DownloadItem>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val status = runCatching { DownloadStatus.valueOf(obj.optString("status")) }.getOrDefault(DownloadStatus.FAILED)
                // A download that was running when the app died is failed, not stuck.
                val fixed = if (status == DownloadStatus.DOWNLOADING || status == DownloadStatus.QUEUED) DownloadStatus.FAILED else status
                out += DownloadItem(
                    id = obj.optString("id"),
                    url = obj.optString("url"),
                    fileName = obj.optString("fileName"),
                    status = fixed,
                    downloadedBytes = obj.optLong("downloadedBytes"),
                    totalBytes = obj.optLong("totalBytes", -1L),
                    error = obj.optString("error").takeIf { it.isNotEmpty() },
                    destUri = obj.optString("destUri").takeIf { it.isNotEmpty() },
                    destPath = obj.optString("destPath").takeIf { it.isNotEmpty() },
                    createdAt = obj.optLong("createdAt"),
                )
            }
            out.sortedByDescending { it.createdAt }
        }.getOrDefault(emptyList())
    }
}

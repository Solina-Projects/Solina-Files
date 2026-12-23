package ir.solina.files.core.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** The private part stays intact until a verified public copy is durable and recorded. */
internal class DownloadPublication(private val context: Context, directory: File) {
    private val directory = File(requireNotNull(directory.parentFile).canonicalFile, directory.name)
    private val resolver = context.contentResolver
    private val relative = Environment.DIRECTORY_DOWNLOADS + "/SolinaFiles/"

    fun publish(
        item: DownloadItem, journal: DownloadJournal, checkpoint: DownloadCheckpoint,
        active: () -> Unit, record: (DownloadItem) -> Unit,
    ): DownloadItem {
        require(checkpoint.complete)
        journal.verifiedDigest(checkpoint, active)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            publishMedia(item, journal, checkpoint, active, record)
        else publishLegacy(item, journal, checkpoint, active, record)
    }

    private data class MediaRow(val name: String, val pending: Boolean)
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun mediaRowOrMissing(uri: Uri): MediaRow? {
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
        return resolver.query(uri, columns, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return null
            if (c.getString(2)?.trimEnd('/') != relative.trimEnd('/') ||
                c.getString(3) != context.packageName) throw IOException("download destination")
            MediaRow(c.getString(0), c.getInt(1) != 0)
        } ?: throw IOException("download destination")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun mediaRow(uri: Uri): MediaRow = mediaRowOrMissing(uri) ?: throw IOException("download destination missing")

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishMedia(
        item: DownloadItem, journal: DownloadJournal, checkpoint: DownloadCheckpoint,
        active: () -> Unit, record: (DownloadItem) -> Unit,
    ): DownloadItem {
        var current = item
        val existing = current.destUri?.let(Uri::parse)?.takeIf { mediaRowOrMissing(it) != null }
        val uri = existing ?: run {
            active()
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, current.fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeFor(current.fileName))
                put(MediaStore.Downloads.RELATIVE_PATH, relative)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val inserted = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("download destination")
            current = current.copy(destUri = inserted.toString(), fileName = mediaRow(inserted).name)
            record(current) // Save the URI before touching the row.
            // If durable saving is uncertain, leave the hidden row intact;
            // it may already be referenced by the record on disk.
            inserted
        }
        val row = mediaRow(uri)
        if (!row.pending) {
            // Previous publication may have succeeded before DONE was recorded.
            // Never reopen a public row for writing.
            if (!matches(resolver.openInputStream(uri), checkpoint, active)) throw IOException("published download changed")
            return current.copy(fileName = row.name)
        }
        active()
        val pfd = resolver.openFileDescriptor(uri, "rwt") ?: throw IOException("download destination")
        ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { output ->
            journal.part.inputStream().use { input -> copy(input, output, active) }
            output.fd.sync()
        }
        if (!matches(resolver.openInputStream(uri), checkpoint, active)) throw IOException("publication integrity")
        active()
        if (!mediaRow(uri).pending) throw IOException("download destination changed")
        if (resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) != 1)
            throw IOException("download publication")
        return current.copy(fileName = mediaRow(uri).name)
    }

    private fun publishLegacy(
        item: DownloadItem, journal: DownloadJournal, checkpoint: DownloadCheckpoint,
        active: () -> Unit, record: (DownloadItem) -> Unit,
    ): DownloadItem {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("download directory")
        if (directory.absoluteFile != directory.canonicalFile) throw IOException("download directory")
        var current = item
        val staging = File(directory, ".solina-download-${item.id}.part")
        fun valid(f: File) = f.parentFile == directory && f.canonicalFile == f.absoluteFile && (!f.exists() || f.isFile)
        if (!valid(staging)) throw IOException("download staging")
        val previous = current.destPath?.let(::File)
        if (previous != null) {
            if (!valid(previous)) throw IOException("download destination")
            if (!staging.exists() && previous.exists() && matches(previous.inputStream(), checkpoint, active))
                return current.copy(fileName = previous.name)
        }
        if (!staging.exists() || !matches(staging.inputStream(), checkpoint, active)) {
            if (staging.exists() && !staging.delete()) throw IOException("download staging")
            val fd = Os.open(staging.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or
                OsConstants.O_EXCL or OsConstants.O_NOFOLLOW, 0x1b6)
            FileOutputStream(fd).use { output ->
                journal.part.inputStream().use { input -> copy(input, output, active) }
                output.fd.sync()
            }
        }
        if (!matches(staging.inputStream(), checkpoint, active)) throw IOException("publication integrity")
        val requested = current.fileName
        // Every competing name is preserved, including a late name collision.
        val base = requested.substringBeforeLast('.', requested)
        val extension = requested.substringAfterLast('.', "").takeIf { it != requested && it.isNotEmpty() }?.let { ".$it" }.orEmpty()
        for (n in 0..9999) {
            active()
            val target = File(directory, if (n == 0) requested else "$base ($n)$extension")
            if (!valid(target)) continue
            if (target.exists()) continue
            current = current.copy(destPath = target.path)
            record(current)
            val unused = File(directory, ".solina-download-${item.id}.unused")
            val result = NativeBridge.tryRenameGroup(arrayOf(staging.path, target.path, unused.path), true)?.singleOrNull()
            if (result == 1) return current.copy(fileName = target.name)
            if (!staging.exists() || !target.exists()) throw IOException("download publication")
        }
        throw IOException("download destination")
    }

    /** Removing a list entry never removes a completed/public file. */
    fun removePending(item: DownloadItem) {
        if (!item.managed) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            item.destUri?.let { value ->
                val uri = Uri.parse(value)
                if (mediaRow(uri).pending) resolver.delete(uri, null, null)
            }
        } else {
            val part = File(directory, ".solina-download-${item.id}.part")
            if (part.canonicalFile == part.absoluteFile && part.isFile) part.delete()
        }
    }

    private fun copy(input: InputStream, output: java.io.OutputStream, active: () -> Unit) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            active()
            val n = input.read(buffer)
            if (n < 0) break
            if (n > 0) output.write(buffer, 0, n)
        }
    }

    private fun matches(input: InputStream?, expected: DownloadCheckpoint, active: () -> Unit): Boolean {
        if (input == null) return false
        return input.use {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var remaining = expected.offset
            while (true) {
                active()
                val n = it.read(buffer)
                if (n < 0) break
                if (n.toLong() > remaining) return@use false
                digest.update(buffer, 0, n)
                remaining -= n
            }
            remaining == 0L && ResumePolicy.sha(digest.digest()) == expected.sha256
        }
    }

    private fun mimeFor(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
}

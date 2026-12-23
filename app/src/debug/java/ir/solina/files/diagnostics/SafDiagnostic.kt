package ir.solina.files.diagnostics

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import ir.solina.files.core.remote.RemoteConnection
import ir.solina.files.core.remote.RemoteProtocol
import ir.solina.files.core.remote.SafFileSystem
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Tests the actual SAF adapter, not a local-path substitute. The user selects
 * an EMPTY disposable tree. Only a fresh UUID child and its two known file
 * names are touched; no broad deletion or persisted grant.
 */
internal object SafDiagnostic {
    private const val BYTES = 32 * 1024 * 1024L
    private fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000.0
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    suspend fun run(context: Context, tree: Uri, report: (String) -> Unit) {
        val active = currentCoroutineContext()
        check(context.cacheDir.usableSpace >= BYTES + 64 * 1024 * 1024L) { "Insufficient private cache" }
        // Reject nonempty trees before allocating test data or materializing a
        // potentially huge provider listing. The actual adapter is tested below.
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
        val empty = requireNotNull(context.contentResolver.query(childUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)).use { !it.moveToFirst() }
        if (!empty) {
            report("SAF refused: selected tree is not empty")
            error("Select an empty disposable test folder")
        }
        val name = "solina-saf-test-${UUID.randomUUID()}"
        val folder = "/$name"
        val first = "$folder/آزمون.bin"
        val renamed = "$folder/renamed.bin"
        val cache = File.createTempFile("solina-saf-", ".bin", context.cacheDir)
        report("SAF preparing bytes=$BYTES")
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            val block = ByteArray(64 * 1024) { (it * 31).toByte() }
            cache.outputStream().use { out ->
                var offset = 0L
                while (offset < BYTES) {
                    active.ensureActive()
                    java.nio.ByteBuffer.wrap(block).putLong(offset)
                    out.write(block)
                    hash.update(block)
                    offset += block.size
                }
            }
            val expected = hex(hash.digest())
            val connection = RemoteConnection(UUID.randomUUID().toString(), "SAF diagnostic", RemoteProtocol.SAF, tree.toString())
            SafFileSystem(connection, context).use { fs ->
                fs.connect()
                if (fs.list("/").isNotEmpty()) {
                    report("SAF refused: selected tree is not empty")
                    error("Select an empty disposable test folder")
                }
                active.ensureActive()
                report("SAF creating_test_folder=$name")
                fs.mkdir(folder)
                report("SAF created_test_folder=$name")
                var failure: Throwable? = null
                try {
                    // Verify the exact fresh directory before touching its contents.
                    check(fs.list("/").singleOrNull()?.let { it.path == folder && it.isDirectory } == true)
                    check(fs.list(folder).isEmpty())
                    val startUpload = System.nanoTime()
                    var uploaded = 0L
                    cache.inputStream().use { input ->
                        fs.upload(input, first) { n -> active.ensureActive(); uploaded = n }
                    }
                    check(uploaded == BYTES)
                    val listed = fs.list(folder).single()
                    check(listed.path == first && !listed.isDirectory)
                    report("SAF upload bytes=$uploaded reportedSize=${listed.size} ms=${elapsed(startUpload)}")
                    active.ensureActive()
                    fs.rename(first, renamed)
                    check(fs.list(folder).single().path == renamed) { "Provider did not perform rename" }
                    val downloadedHash = MessageDigest.getInstance("SHA-256")
                    var downloaded = 0L
                    val startDownload = System.nanoTime()
                    val sink = object : OutputStream() {
                        override fun write(b: Int) { active.ensureActive(); downloaded++; check(downloaded <= BYTES); downloadedHash.update(b.toByte()) }
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            active.ensureActive()
                            downloaded += len
                            check(downloaded <= BYTES)
                            downloadedHash.update(b, off, len)
                        }
                    }
                    fs.download(renamed, sink) { active.ensureActive() }
                    check(downloaded == BYTES && hex(downloadedHash.digest()) == expected)
                    report("SAF download bytes=$downloaded ms=${elapsed(startDownload)} sha256_ok=true rename_ok=true")
                } catch (e: Throwable) {
                    failure = e
                    throw e
                } finally {
                    // Cancellation must still clean up. If the provider is gone,
                    // report only the generated folder name; do not retry writes,
                    // delete unknown files or recursively delete the selected tree.
                    try {
                        val entries = fs.list(folder)
                        check(entries.all { !it.isDirectory && (it.path == first || it.path == renamed) })
                        for (entry in entries) fs.delete(entry.path, recursive = false)
                        check(fs.list(folder).isEmpty())
                        fs.delete(folder, recursive = false)
                        check(fs.list("/").none { it.path == folder })
                        report("SAF cleanup=true")
                    } catch (cleanup: Exception) {
                        report("SAF cleanup=false generated_folder=$name reason=${cleanup.javaClass.simpleName}")
                        if (failure == null) throw cleanup
                        failure.addSuppressed(cleanup)
                    }
                }
            }
        } finally {
            check(cache.delete() || !cache.exists()) { "Private SAF fixture cleanup failed" }
        }
        report("SAF PASS")
    }
}

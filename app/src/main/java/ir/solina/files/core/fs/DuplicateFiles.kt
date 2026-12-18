package ir.solina.files.core.fs

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class DuplicateReport(val groups: List<List<File>>, val unreadable: Int)

/** Read-only, scoped to the supplied regular files. Skip singleton sizes before hashing. */
internal suspend fun findDuplicates(files: List<File>): DuplicateReport = withContext(Dispatchers.IO) {
    val context = currentCoroutineContext()
    val buffer = ByteArray(128 * 1024)
    val digest = MessageDigest.getInstance("SHA-256")
    var unreadable = 0
    val candidates = files.distinctBy { it.path }.filter {
        context.ensureActive()
        val valid = it.isFile && !FsUtil.isSymlink(it) && it.canRead()
        if (!valid) unreadable++
        valid
    }.groupBy { it.length() }
    val groups = mutableListOf<List<File>>()
    for ((length, bucket) in candidates) {
        if (bucket.size < 2) continue
        val hashes = linkedMapOf<List<Byte>, MutableList<File>>()
        for (file in bucket) {
            context.ensureActive()
            try {
                val stamp = file.lastModified()
                digest.reset()
                var count = 0L
                file.inputStream().use { input ->
                    while (true) {
                        context.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        count += n
                    }
                }
                if (count != length || stamp != file.lastModified()) unreadable++
                else hashes.getOrPut(digest.digest().toList()) { mutableListOf() }.add(file)
            } catch (_: IOException) {
                unreadable++
            } catch (_: SecurityException) {
                unreadable++
            }
        }
        groups.addAll(hashes.values.filter { it.size > 1 })
    }
    DuplicateReport(groups, unreadable)
}

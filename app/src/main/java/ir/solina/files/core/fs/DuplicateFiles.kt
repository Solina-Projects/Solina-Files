package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class DuplicateReport(val groups: List<List<File>>, val unreadable: Int, val recoverable: Long? = null)

/** Read-only, scoped to the supplied regular files. Skip singleton sizes before hashing. */
internal suspend fun findDuplicates(
    files: List<File>,
    native: Boolean = BuildConfig.NATIVE_DUPLICATES,
): DuplicateReport = withContext(Dispatchers.IO) {
    if (native && files.isNotEmpty()) {
        val rows = if (files is RandomAccess) files else files.toList()
        val bytes = LongArray(1)
        val ids = NativeBridge.duplicateIds(Array(rows.size) { ensureActive(); rows[it].absolutePath }, bytes)
        if (ids != null) {
            val groups = linkedMapOf<Int, MutableList<File>>()
            var skipped = 0
            ids.forEachIndexed { index, id ->
                ensureActive()
                if (id < 0) skipped++
                if (id > 0) groups.getOrPut(id) { mutableListOf() }.add(rows[index])
            }
            return@withContext DuplicateReport(groups.values.filter { it.size > 1 }, skipped, bytes[0])
        }
    }
    ensureActive()
    kotlinDuplicates(files.distinctBy { it.absolutePath })
}

private suspend fun kotlinDuplicates(files: List<File>): DuplicateReport {
    val context = currentCoroutineContext()
    val buffer = ByteArray(128 * 1024)
    val digest = MessageDigest.getInstance("SHA-256")
    var unreadable = 0
    val stamps = mutableMapOf<File, Long>()
    val candidates = files.filter {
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
                else {
                    stamps[file] = stamp
                    hashes.getOrPut(digest.digest().toList()) { mutableListOf() }.add(file)
                }
            } catch (_: IOException) {
                unreadable++
            } catch (_: SecurityException) {
                unreadable++
            }
        }
        for (peers in hashes.values) {
            if (peers.size < 2) continue
            val verified = mutableListOf<File>()
            for (file in peers) {
                context.ensureActive()
                try {
                    if (!file.isFile || FsUtil.isSymlink(file) || file.length() != length ||
                        file.lastModified() != stamps[file]
                    ) {
                        unreadable++
                    } else if (verified.isEmpty() || sameBytes(verified.first(), file, length, buffer)) {
                        verified.add(file)
                    }
                } catch (_: IOException) {
                    unreadable++
                } catch (_: SecurityException) {
                    unreadable++
                }
            }
            val stable = verified.filter {
                it.isFile && !FsUtil.isSymlink(it) && it.length() == length && it.lastModified() == stamps[it]
            }
            unreadable += verified.size - stable.size
            if (stable.size > 1) groups.add(stable)
        }
    }
    return DuplicateReport(groups, unreadable)
}

private suspend fun sameBytes(a: File, b: File, length: Long, buffer: ByteArray): Boolean {
    val half = buffer.size / 2
    java.io.DataInputStream(a.inputStream()).use { first ->
        java.io.DataInputStream(b.inputStream()).use { second ->
            var remaining = length
            while (remaining > 0) {
                currentCoroutineContext().ensureActive()
                val count = minOf(remaining, half.toLong()).toInt()
                first.readFully(buffer, 0, count)
                second.readFully(buffer, half, count)
                for (i in 0 until count) if (buffer[i] != buffer[half + i]) return false
                remaining -= count
            }
            return first.read() == -1 && second.read() == -1
        }
    }
}

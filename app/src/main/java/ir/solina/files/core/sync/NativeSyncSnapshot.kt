package ir.solina.files.core.sync

import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

/** One bounded, read-only JNI inventory. A native error aborts the preview:
 * fallback is allowed only if the feature is not available before scanning. */
internal object NativeSyncSnapshot {
    fun supported(): Boolean = BuildConfig.NATIVE_SYNC && NativeBridge.supportsSyncSnapshot()

    fun read(root: File, hashes: Boolean, job: Job?): Map<String, SyncEntry> {
        val raw = NativeBridge.runSyncSnapshot(root.path, hashes, Runnable { job?.ensureActive() })
        job?.ensureActive()
        return decode(raw, root.path, hashes)
    }

    internal fun decode(raw: ByteArray, root: String, hashes: Boolean): Map<String, SyncEntry> =
        DataInputStream(ByteArrayInputStream(raw)).use { input ->
            val status = input.readUnsignedByte()
            if (status != 0) throw IOException(when (status) {
                2 -> tr(R.string.sync_snapshot_changed, root)
                3 -> tr(R.string.sync_invalid_path, root)
                4 -> tr(R.string.sync_preview_limit)
                5 -> tr(R.string.sync_recovery_needed)
                else -> tr(R.string.sync_preview_unreadable, root)
            })
            val count = input.readInt()
            require(count in 0..SyncPlanner.MAX_ENTRIES)
            val rows = LinkedHashMap<String, SyncEntry>(count)
            var chars = 0L
            repeat(count) {
                val n = input.readInt()
                require(n in 1..4 * SyncPlanner.MAX_NAME)
                val path = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(ByteArray(n).also(input::readFully))).toString()
                chars += path.length
                require(SyncPlanner.validRelative(path) && chars <= SyncPlanner.MAX_PATH_CHARS)
                val kind = SyncKind.entries[input.readUnsignedByte()]
                val size = input.readLong()
                val modified = input.readLong()
                require(size >= 0)
                val sha = if (hashes && kind == SyncKind.FILE) ByteArray(32).also(input::readFully)
                    .joinToString("") { "%02x".format(it.toInt() and 255) } else null
                require(rows.put(path, SyncEntry(kind, size, modified, sha)) == null)
            }
            require(input.read() == -1)
            rows
        }
}

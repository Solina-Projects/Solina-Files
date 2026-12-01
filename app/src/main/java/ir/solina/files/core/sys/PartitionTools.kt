// Batch D: partition dumper / boot image helpers. Listing partitions from
// /proc/partitions works without root; dumping and flashing need root and
// are dangerous — the UI warns before any write and never writes without
// an explicit confirmation.
package ir.solina.files.core.sys

import ir.solina.files.core.root.RootCommands
import ir.solina.files.core.root.RootManager
import java.io.File

data class PartitionInfo(
    val name: String,
    val blockDevice: String,
    val sizeBytes: Long,
    val byName: Boolean,
)

data class PartitionOpResult(
    val ok: Boolean,
    val note: String? = null,
)

object PartitionTools {

    val dumpDir: File
        get() = File(android.os.Environment.getExternalStorageDirectory(), "Solina/Partitions").apply { mkdirs() }

    fun dumpFileFor(partition: PartitionInfo): File = File(dumpDir, partition.name + ".img")

    // Reads /proc/partitions (world-readable) and, with root, resolves
    // /dev/block/by-name so friendly names (boot, system, vendor, …)
    // map to their block devices.
    suspend fun list(): List<PartitionInfo> {
        val byName = linkedMapOf<String, String>()
        // Only resolve by-name when root is already granted; listing must
        // not pop a root prompt on its own.
        if (RootManager.isGranted) {
            val out = RootManager.exec(
                "ls -l /dev/block/by-name 2>/dev/null; ls -l /dev/block/bootdevice/by-name 2>/dev/null",
            )
            for (line in out.out) {
                // "lrwxrwxrwx 1 root root 20 … boot -> ../../mmcblk0p23"
                val arrow = line.indexOf(" -> ")
                if (arrow < 0) continue
                val name = line.substring(0, arrow).trim().split(Regex("\\s+")).lastOrNull() ?: continue
                val target = line.substring(arrow + 4).trim()
                val block = target.substringAfterLast('/')
                if (name.isNotEmpty() && block.isNotEmpty()) byName[name] = block
            }
        }
        val sizes = HashMap<String, Long>()
        runCatching {
            File("/proc/partitions").readLines().forEach { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 4) {
                    val blocks = parts[2].toLongOrNull()
                    val name = parts[3]
                    if (blocks != null) sizes[name] = blocks * 1024L
                }
            }
        }
        val out = ArrayList<PartitionInfo>()
        for ((name, block) in byName) {
            out += PartitionInfo(
                name = name,
                blockDevice = "/dev/block/$block",
                sizeBytes = sizes[block] ?: -1L,
                byName = true,
            )
        }
        // Plain block devices not covered by by-name (e.g. mmcblk0).
        for ((block, size) in sizes) {
            if (byName.values.none { it == block }) {
                out += PartitionInfo(
                    name = block,
                    blockDevice = "/dev/block/$block",
                    sizeBytes = size,
                    byName = false,
                )
            }
        }
        return out.sortedWith(compareBy({ !it.byName }, { it.name }))
    }

    suspend fun hasRoot(): Boolean = RootManager.isGranted || RootManager.request()

    // Dumps the whole partition to a file with dd. Returns false when
    // root is missing or dd fails; the caller checks the file size.
    suspend fun dump(partition: PartitionInfo, outFile: File): PartitionOpResult {
        if (!hasRoot()) return PartitionOpResult(false, "root")
        outFile.parentFile?.mkdirs()
        val result = RootManager.exec(
            "dd if=" + RootCommands.quote(partition.blockDevice) +
                " of=" + RootCommands.quote(outFile.path) + " bs=1048576",
            "sync",
        )
        if (!result.isSuccess || !outFile.exists() || outFile.length() == 0L) {
            return PartitionOpResult(false, result.err.joinToString("\n").ifBlank { "dd-failed" })
        }
        if (partition.sizeBytes > 0 && outFile.length() != partition.sizeBytes) {
            return PartitionOpResult(false, "size-mismatch")
        }
        return PartitionOpResult(true)
    }

    // Writes an image file onto the partition. Dangerous: a wrong image
    // can brick the device. The UI confirms twice before calling this.
    suspend fun flash(imageFile: File, partition: PartitionInfo): PartitionOpResult {
        if (!hasRoot()) return PartitionOpResult(false, "root")
        if (!imageFile.exists()) return PartitionOpResult(false, "no-file")
        if (partition.sizeBytes > 0 && imageFile.length() > partition.sizeBytes) {
            return PartitionOpResult(false, "too-large")
        }
        val result = RootManager.exec(
            "dd if=" + RootCommands.quote(imageFile.path) +
                " of=" + RootCommands.quote(partition.blockDevice) + " bs=1048576",
            "sync",
        )
        return if (result.isSuccess) PartitionOpResult(true)
        else PartitionOpResult(false, result.err.joinToString("\n").ifBlank { "dd-failed" })
    }

    // Best guess at the boot partition device, for the boot-image tools.
    suspend fun defaultBootDevice(): String? {
        val parts = list()
        val boot = parts.firstOrNull { it.name == "boot" || it.name == "boot_a" }
        return boot?.blockDevice
    }
}

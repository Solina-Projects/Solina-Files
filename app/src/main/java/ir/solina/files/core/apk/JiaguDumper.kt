package ir.solina.files.core.apk

import android.os.SystemClock
import ir.solina.files.R
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.root.RootCommands
import ir.solina.files.core.root.RootManager
import ir.solina.files.core.util.Formatters
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Root Jiagu dumper (MP Manager gap 12, dump half): launches a Jiagu-protected
 * app, waits for its stub to decrypt the real dexes into memory, then carves
 * every valid dex out of `/proc/<pid>/mem` through the root shell.
 *
 * Adapted to this app's root stack: libsu runs the shell as root already, so
 * commands are plain `dd`/`cat` (no `su -c` wrapper), and because libsu
 * captures stdout as text, binary reads go through `dd ... of=<file>` and
 * are read back from the file — never through the shell's text output.
 */
object JiaguDumper {

    private const val MAX_REGION = 2L * 1024 * 1024 * 1024
    private const val MAX_DEX = 200L * 1024 * 1024
    private const val CHUNK = 4 * 1024 * 1024
    private const val HEADER_SIZE = 112L

    private val MAPS_LINE = Regex("""([0-9a-f]+)-([0-9a-f]+) (\S+) (\S+) (\S+) (\S+)\s*(.*)""")

    data class DumpResult(val dir: File, val dexes: List<File>)

    private data class Region(val start: Long, val end: Long, val pgoff: Long, val path: String)

    /** `<outRoot>/jiagu_dump/<package>/<yyyyMMdd_HHmmss>/` */
    fun dumpRoot(outRoot: File, pkg: String): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(File(outRoot, "jiagu_dump/$pkg"), stamp)
    }

    /** Newest dump folder of a package that actually contains dexes. */
    fun latestDump(outRoot: File, pkg: String): File? {
        val base = File(outRoot, "jiagu_dump/$pkg")
        val runs = base.listFiles { f -> f.isDirectory } ?: return null
        return runs
            .filter { dir -> dir.listFiles()?.any { it.name.endsWith(".dex") } == true }
            .maxByOrNull { it.name }
    }

    fun isValidPackage(pkg: String): Boolean = pkg.matches(Regex("""[\w.]+"""))

    suspend fun dump(
        pkg: String,
        waitSec: Int,
        outRoot: File,
        log: BuildListener = BuildListener.NONE,
    ): DumpResult {
        require(isValidPackage(pkg)) { tr(R.string.b1_jiagu_bad_package, pkg) }
        if (!RootManager.request()) throw IOException(tr(R.string.b1_jiagu_root_needed))
        log.step(tr(R.string.b1_jiagu_dumping))
        log.info("== Jiagu dump: $pkg")
        RootManager.exec("monkey -p $pkg 1")
        var pid = 0L
        val deadline = SystemClock.elapsedRealtime() + waitSec.coerceIn(1, 300) * 1000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val res = RootManager.exec("pidof $pkg")
            val first = res.out.firstOrNull()?.trim()?.split(Regex("\\s+"))?.firstOrNull()
            pid = first?.toLongOrNull() ?: 0L
            if (pid > 0) break
            delay(1000)
        }
        if (pid <= 0) throw IOException(tr(R.string.b1_jiagu_no_process, pkg))
        log.info("pid=$pid")

        val mapsRes = RootManager.exec("cat /proc/$pid/maps")
        if (mapsRes.out.isEmpty()) throw IOException(tr(R.string.b1_jiagu_no_maps, pid.toString()))
        val regions = parseMaps(mapsRes.out)
        log.info(tr(R.string.b1_jiagu_regions, regions.size))

        val outDir = dumpRoot(outRoot, pkg)
        if (!outDir.mkdirs() && !outDir.isDirectory) throw IOException(tr(R.string.b1_jiagu_no_outdir, outDir.path))
        val tmpDir = File(outDir, ".tmp").apply { mkdirs() }
        val dexes = ArrayList<File>()
        val reportLines = ArrayList<String>()
        val startedAt = SystemClock.elapsedRealtime()
        try {
            for (region in regions) {
                scanRegion(pid, region, outDir, tmpDir, dexes, reportLines, log)
            }
        } finally {
            FsUtil.deleteRecursively(tmpDir)
        }
        val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000
        log.info(tr(R.string.b1_jiagu_scan_done, seconds.toString(), dexes.size.toString()))
        if (dexes.isEmpty()) {
            log.warn(tr(R.string.b1_jiagu_no_dexes))
        }
        File(outDir, "report.txt").writeText(reportLines.joinToString("\n"), Charsets.UTF_8)
        log.info(tr(R.string.b1_jiagu_dump_folder, outDir.path))
        return DumpResult(outDir, dexes)
    }

    private fun parseMaps(lines: List<String>): List<Region> {
        val out = ArrayList<Region>()
        for (line in lines) {
            val m = MAPS_LINE.matchEntire(line.trim()) ?: continue
            val start = m.groupValues[1].toLongOrNull(16) ?: continue
            val end = m.groupValues[2].toLongOrNull(16) ?: continue
            val pgoff = m.groupValues[4].toLongOrNull(16) ?: continue
            val perms = m.groupValues[3]
            val name = m.groupValues[7]
            if (!perms.contains('r')) continue
            val size = end - start
            if (size <= 0 || size > MAX_REGION) continue
            val lower = name.lowercase(Locale.US)
            val named = lower.contains("dalvik") || lower.contains("dex") ||
                lower.contains("app_cache") || lower.contains("jit") || lower.endsWith(".vdex")
            val anon = name.isEmpty() || lower.startsWith("[anon")
            if (named || anon) out += Region(start, end, pgoff, name)
        }
        return out
    }

    private suspend fun scanRegion(
        pid: Long,
        region: Region,
        outDir: File,
        tmpDir: File,
        dexes: MutableList<File>,
        reportLines: MutableList<String>,
        log: BuildListener,
    ) {
        val size = region.end - region.start
        val chunkFile = File(tmpDir, "chunk.bin")
        val headerFile = File(tmpDir, "header.bin")
        val hits = LinkedHashSet<Long>()
        var pos = 0L
        var tail = ByteArray(0)
        while (pos < size) {
            val read = minOf(CHUNK.toLong(), size - pos)
            val got = readMemToFile(pid, region.start + pos, read, chunkFile)
            if (got <= 0) break
            val chunk = chunkFile.readBytes().copyOf(minOf(got.toInt(), chunkFile.length().toInt()))
            val combined = tail + chunk
            val baseAbs = region.start + pos - tail.size
            var abs = alignedStart(baseAbs, region.start)
            while (abs + 8 <= baseAbs + combined.size) {
                val off = (abs - baseAbs).toInt()
                if (combined[off] == 'd'.code.toByte() && combined[off + 1] == 'e'.code.toByte() &&
                    combined[off + 2] == 'x'.code.toByte() && combined[off + 3] == '\n'.code.toByte() &&
                    combined[off + 4] == '0'.code.toByte() && combined[off + 5] == '3'.code.toByte() &&
                    combined[off + 7] == 0.toByte() && combined[off + 6].toInt() in '5'.code..'9'.code
                ) {
                    hits += abs
                }
                abs += 4
            }
            tail = if (combined.size >= 7) combined.copyOfRange(combined.size - 7, combined.size) else combined
            pos += got
            if (got < read) break
        }
        if (hits.isEmpty()) return
        log.info("Region ${region.start.toString(16)}-${region.end.toString(16)}: ${hits.size} dex header(s)")
        for (abs in hits) {
            val gotHeader = readMemToFile(pid, abs, HEADER_SIZE, headerFile)
            var fromFile = false
            var header = if (gotHeader >= HEADER_SIZE) headerFile.readBytes() else null
            if (header == null && region.path.isNotEmpty()) {
                val fileOff = region.pgoff + (abs - region.start)
                val gotFile = readFileToFile(region.path, fileOff, HEADER_SIZE, headerFile)
                if (gotFile >= HEADER_SIZE) {
                    header = headerFile.readBytes()
                    fromFile = true
                }
            }
            if (header == null || !isDexHeader(header)) continue
            val fileSize = u32le(header, 32)
            if (fileSize < HEADER_SIZE || fileSize > MAX_DEX) continue
            val index = dexes.size
            val out = File(outDir, "dump_%03d.dex".format(Locale.US, index))
            var copied = carveMemToFile(pid, abs, fileSize, out)
            if (copied != fileSize && region.path.isNotEmpty() && !fromFile) {
                val fileOff = region.pgoff + (abs - region.start)
                copied = carveFileToFile(region.path, fileOff, fileSize, out)
                fromFile = true
            }
            if (copied != fileSize) {
                log.warn(tr(R.string.b1_jiagu_truncated, abs.toString(16), copied.toString(), fileSize.toString()))
                out.delete()
                continue
            }
            dexes += out
            val version = (header[6].toInt() and 0xFF).toChar()
            val line = "${out.name} size=$fileSize @0x${abs.toString(16)}${if (fromFile) " (file)" else ""} ver=03$version"
            reportLines += line
            log.info("Carved ${out.name} (${Formatters.size(fileSize)})")
        }
    }

    /** First address >= [base] that is 4-byte aligned relative to [regionStart]. */
    private fun alignedStart(base: Long, regionStart: Long): Long {
        val delta = Math.floorMod(regionStart - base, 4L)
        return base + delta
    }

    private suspend fun readMemToFile(pid: Long, offset: Long, count: Long, out: File): Long {
        out.delete()
        RootManager.exec(
            "dd if=/proc/$pid/mem of=${RootCommands.quote(out.path)} bs=4096 " +
                "skip=$offset count=$count iflag=skip_bytes,count_bytes,fullblock 2>/dev/null",
        )
        return if (out.isFile) out.length() else 0L
    }

    private suspend fun carveMemToFile(pid: Long, offset: Long, size: Long, out: File): Long {
        out.delete()
        RootManager.exec(
            "dd if=/proc/$pid/mem of=${RootCommands.quote(out.path)} bs=4096 " +
                "skip=$offset count=$size iflag=skip_bytes,count_bytes,fullblock 2>/dev/null",
        )
        return if (out.isFile) out.length() else 0L
    }

    private suspend fun readFileToFile(path: String, offset: Long, count: Long, out: File): Long {
        out.delete()
        RootManager.exec(
            "dd if=${RootCommands.quote(path)} of=${RootCommands.quote(out.path)} bs=4096 " +
                "skip=$offset count=$count iflag=skip_bytes,count_bytes,fullblock 2>/dev/null",
        )
        return if (out.isFile) out.length() else 0L
    }

    private suspend fun carveFileToFile(path: String, offset: Long, size: Long, out: File): Long {
        out.delete()
        RootManager.exec(
            "dd if=${RootCommands.quote(path)} of=${RootCommands.quote(out.path)} bs=4096 " +
                "skip=$offset count=$size iflag=skip_bytes,count_bytes,fullblock 2>/dev/null",
        )
        return if (out.isFile) out.length() else 0L
    }

    fun isDexHeader(b: ByteArray): Boolean {
        if (b.size < HEADER_SIZE) return false
        if (b[0] != 'd'.code.toByte() || b[1] != 'e'.code.toByte() || b[2] != 'x'.code.toByte() ||
            b[3] != '\n'.code.toByte() || b[7] != 0.toByte()
        ) return false
        if (b[4] != '0'.code.toByte() || b[5] != '3'.code.toByte()) return false
        if (b[6].toInt() !in '5'.code..'9'.code) return false
        return u32le(b, 36) == HEADER_SIZE
    }

    private fun u32le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)
}

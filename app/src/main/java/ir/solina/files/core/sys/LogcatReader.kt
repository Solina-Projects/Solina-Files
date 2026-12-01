package ir.solina.files.core.sys

import android.os.Process
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

// Batch C: logcat reader. Honest limit: on modern Android READ_LOGS is
// only granted to system apps, so a normal app can reliably read its OWN
// logs. readAll() still tries the full buffer and reports whether lines
// from other processes actually showed up, so the UI never pretends.
data class LogLine(
    val time: String,
    val pid: Int,
    val tid: Int,
    val level: Char,
    val tag: String,
    val message: String,
    val raw: String,
)

object LogcatReader {

    private val threadTime = Pattern.compile(
        "^(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d+)\\s+(\\d+)\\s+(\\d+)\\s+([VDIWEF])\\s+(\\S+)\\s*:\\s?(.*)$",
    )

    fun readOwn(maxLines: Int = 2000): List<LogLine> {
        val pid = Process.myPid()
        val lines = runLogcat(arrayOf("logcat", "-d", "-v", "threadtime", "--pid=" + pid))
        val parsed = lines.mapNotNull { parse(it) }
        if (parsed.isNotEmpty()) return parsed.takeLast(maxLines)
        // Older logcat without --pid: filter by pid in the threadtime fields.
        return runLogcat(arrayOf("logcat", "-d", "-v", "threadtime"))
            .mapNotNull { parse(it) }
            .filter { it.pid == pid }
            .takeLast(maxLines)
    }

    // Returns the lines plus true when at least one line belongs to another
    // process, i.e. full-log access actually worked on this device.
    fun readAll(maxLines: Int = 2000): Pair<List<LogLine>, Boolean> {
        val ownPid = Process.myPid()
        val lines = runLogcat(arrayOf("logcat", "-d", "-v", "threadtime"))
            .mapNotNull { parse(it) }
            .takeLast(maxLines)
        return lines to lines.any { it.pid != ownPid }
    }

    private fun runLogcat(command: Array<String>): List<String> {
        return runCatching {
            val proc = ProcessBuilder(*command).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().use { it.readLines() }
            // Timed waitFor needs API 26; on older devices the plain
            // waitFor is fine here because readLines already saw EOF,
            // i.e. logcat -d has exited.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                proc.waitFor(10, TimeUnit.SECONDS)
            } else {
                proc.waitFor()
            }
            runCatching { proc.destroy() }
            out
        }.getOrDefault(emptyList())
    }

    private fun parse(raw: String): LogLine? {
        val m = threadTime.matcher(raw)
        if (!m.matches()) return LogLine("", -1, -1, '?', "", raw, raw)
        return LogLine(
            time = m.group(1).orEmpty(),
            pid = m.group(2)?.toIntOrNull() ?: -1,
            tid = m.group(3)?.toIntOrNull() ?: -1,
            level = m.group(4)?.firstOrNull() ?: '?',
            tag = m.group(5).orEmpty(),
            message = m.group(6).orEmpty(),
            raw = raw,
        )
    }
}

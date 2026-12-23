package ir.solina.files.core.docs

import ir.solina.files.core.nativebridge.NativeTooling

data class PathSeg(val cmd: Char, val pts: FloatArray)

internal object SvgPathCodec {
    private val TOKEN = Regex("[AaCcHhLlMmQqSsTtVvZz]|[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?")

    fun parse(d: String, warnings: MutableSet<String>, native: Boolean = true): List<PathSeg> {
        if (native && d.length <= 2 * 1024 * 1024 && NativeTooling.enabled) {
            val packet = NativeTooling.bytes(NativeTooling.SVG_PATH, d.toByteArray(Charsets.UTF_8))
            if (packet != null) {
                val decoded = runCatching {
                    val p = NativeTooling.packet(packet)
                    val count = p.int
                    require(count in 0..100_000 && count <= p.remaining())
                    val result = List(count) {
                        val cmd = p.get().toInt().toChar()
                        val n = when (cmd) { 'M', 'L' -> 2; 'C' -> 6; 'Q' -> 4; 'Z' -> 0; else -> error("Invalid segment") }
                        val points = FloatArray(n) { p.float.also { require(it.isFinite()) } }
                        PathSeg(cmd, points)
                    }
                    require(!p.hasRemaining())
                    result
                }.getOrNull()
                if (decoded != null) return decoded
            }
        }
        return parseJvm(d, warnings)
    }

    private fun parseJvm(d: String, warnings: MutableSet<String>): List<PathSeg> {
        require(d.length <= 2 * 1024 * 1024) { "SVG path too large" }
        val tokens = TOKEN.findAll(d).map { it.value }.toList()
        val segs = ArrayList<PathSeg>()
        var i = 0
        var cmd = ' '
        var cx = 0f
        var cy = 0f
        var startX = 0f
        var startY = 0f
        var prevCubicX = 0f
        var prevCubicY = 0f
        var prevQuadX = 0f
        var prevQuadY = 0f
        var prevCmd = ' '
        fun num(): Float {
            val v = tokens.getOrNull(i)?.toFloatOrNull()?.takeIf { it.isFinite() } ?: error("Invalid SVG path operand")
            i++
            return v
        }
        fun isNumberToken(): Boolean = i < tokens.size && tokens[i][0] != 'A' && tokens[i][0] !in 'a'..'z' && tokens[i][0] !in 'A'..'Z'
        while (i < tokens.size) {
            require(segs.size < 100_000) { "SVG path segment limit" }
            val token = tokens[i]
            if (token.length == 1 && token[0].isLetter()) {
                cmd = token[0]
                i++
            } else if (cmd == ' ') {
                i++
                continue
            }
            val relative = cmd.isLowerCase()
            when (cmd.uppercaseChar()) {
                'M' -> {
                    val x = num()
                    val y = num()
                    val ax = if (relative) cx + x else x
                    val ay = if (relative) cy + y else y
                    segs += PathSeg('M', floatArrayOf(ax, ay))
                    cx = ax
                    cy = ay
                    startX = ax
                    startY = ay
                    cmd = if (relative) 'l' else 'L'
                }
                'L' -> {
                    val x = num()
                    val y = num()
                    val ax = if (relative) cx + x else x
                    val ay = if (relative) cy + y else y
                    segs += PathSeg('L', floatArrayOf(ax, ay))
                    cx = ax
                    cy = ay
                }
                'H' -> {
                    val x = num()
                    val ax = if (relative) cx + x else x
                    segs += PathSeg('L', floatArrayOf(ax, cy))
                    cx = ax
                }
                'V' -> {
                    val y = num()
                    val ay = if (relative) cy + y else y
                    segs += PathSeg('L', floatArrayOf(cx, ay))
                    cy = ay
                }
                'C' -> {
                    val x1 = num(); val y1 = num(); val x2 = num(); val y2 = num(); val x = num(); val y = num()
                    val pts = if (relative) floatArrayOf(cx + x1, cy + y1, cx + x2, cy + y2, cx + x, cy + y)
                    else floatArrayOf(x1, y1, x2, y2, x, y)
                    segs += PathSeg('C', pts)
                    prevCubicX = pts[2]
                    prevCubicY = pts[3]
                    cx = pts[4]
                    cy = pts[5]
                }
                'S' -> {
                    val x2 = num(); val y2 = num(); val x = num(); val y = num()
                    val rx = if (prevCmd == 'C' || prevCmd == 'S') 2 * cx - prevCubicX else cx
                    val ry = if (prevCmd == 'C' || prevCmd == 'S') 2 * cy - prevCubicY else cy
                    val pts = if (relative) floatArrayOf(rx, ry, cx + x2, cy + y2, cx + x, cy + y)
                    else floatArrayOf(rx, ry, x2, y2, x, y)
                    segs += PathSeg('C', pts)
                    prevCubicX = pts[2]
                    prevCubicY = pts[3]
                    cx = pts[4]
                    cy = pts[5]
                }
                'Q' -> {
                    val x1 = num(); val y1 = num(); val x = num(); val y = num()
                    val pts = if (relative) floatArrayOf(cx + x1, cy + y1, cx + x, cy + y)
                    else floatArrayOf(x1, y1, x, y)
                    segs += PathSeg('Q', pts)
                    prevQuadX = pts[0]
                    prevQuadY = pts[1]
                    cx = pts[2]
                    cy = pts[3]
                }
                'T' -> {
                    val x = num(); val y = num()
                    val qx = if (prevCmd == 'Q' || prevCmd == 'T') 2 * cx - prevQuadX else cx
                    val qy = if (prevCmd == 'Q' || prevCmd == 'T') 2 * cy - prevQuadY else cy
                    val pts = if (relative) floatArrayOf(qx, qy, cx + x, cy + y) else floatArrayOf(qx, qy, x, y)
                    segs += PathSeg('Q', pts)
                    prevQuadX = pts[0]
                    prevQuadY = pts[1]
                    cx = pts[2]
                    cy = pts[3]
                }
                'A' -> {
                    warnings += "arc commands are drawn as straight lines"
                    num(); num(); num(); num(); num()
                    val x = num(); val y = num()
                    val ax = if (relative) cx + x else x
                    val ay = if (relative) cy + y else y
                    segs += PathSeg('L', floatArrayOf(ax, ay))
                    cx = ax
                    cy = ay
                }
                'Z' -> {
                    segs += PathSeg('Z', floatArrayOf())
                    cx = startX
                    cy = startY
                }
                else -> i++
            }
            require(segs.lastOrNull()?.pts?.all { it.isFinite() } != false) { "Invalid SVG coordinate" }
            prevCmd = cmd.uppercaseChar()
            if (!isNumberToken() && i < tokens.size && tokens[i].length == 1 && tokens[i][0].isLetter()) continue
            if (cmd.uppercaseChar() == 'Z') cmd = ' '
        }
        return segs
    }
}

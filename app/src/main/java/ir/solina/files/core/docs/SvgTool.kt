// Batch C: SVG parse, preview and VectorDrawable conversion (subset, stdlib only).
// No AndroidSVG dependency: the SVG is parsed with XmlPullParser and drawn
// with Canvas, and converted to Android VectorDrawable XML.
//
// COVERAGE (recorded honestly in the UI):
// Supported elements: svg, g, rect, circle, ellipse, line, polyline, polygon,
// path. Supported path commands: M L H V C S Q T Z (absolute and relative);
// A (arc) is replaced by a straight line to its end point.
// Supported attributes: viewBox, width, height, x, y, fill, fill-opacity,
// fill-rule, stroke, stroke-width, stroke-opacity, opacity, transform
// (translate, scale, rotate, matrix, skew), and the same properties inside
// style="". NOT supported: use, defs, gradients (url(#...) fills), patterns,
// masks, clip paths, filters, text, images, rounded rect corners (rx/ry are
// squared off). Those are listed as warnings, not silently dropped.
package ir.solina.files.core.docs

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import org.xmlpull.v1.XmlPullParser
import android.util.Xml
import java.io.StringReader
import kotlin.math.tan

data class PathSeg(val cmd: Char, val pts: FloatArray) {
    fun transformed(m: Matrix): PathSeg {
        if (cmd == 'Z') return this
        val out = pts.copyOf()
        m.mapPoints(out)
        return PathSeg(cmd, out)
    }
}

data class SvgShape(
    val segments: List<PathSeg>,
    val fill: Int?,
    val fillEvenOdd: Boolean,
    val fillAlpha: Float,
    val stroke: Int?,
    val strokeWidth: Float,
    val strokeAlpha: Float,
)

data class SvgDocument(
    val width: Float,
    val height: Float,
    val viewBox: FloatArray?,
    val shapes: List<SvgShape>,
    val warnings: List<String>,
)

object SvgTool {

    private val SUPPORTED = setOf("svg", "g", "rect", "circle", "ellipse", "line", "polyline", "polygon", "path")

    private val NAMED_COLORS = mapOf(
        "black" to 0xFF000000.toInt(), "white" to 0xFFFFFFFF.toInt(), "red" to 0xFFFF0000.toInt(),
        "green" to 0xFF008000.toInt(), "blue" to 0xFF0000FF.toInt(), "yellow" to 0xFFFFFF00.toInt(),
        "gray" to 0xFF808080.toInt(), "grey" to 0xFF808080.toInt(), "orange" to 0xFFFFA500.toInt(),
        "purple" to 0xFF800080.toInt(), "pink" to 0xFFFFC0CB.toInt(), "brown" to 0xFFA52A2A.toInt(),
        "cyan" to 0xFF00FFFF.toInt(), "magenta" to 0xFFFF00FF.toInt(), "lime" to 0xFF00FF00.toInt(),
        "navy" to 0xFF000080.toInt(), "teal" to 0xFF008080.toInt(), "silver" to 0xFFC0C0C0.toInt(),
        "maroon" to 0xFF800000.toInt(), "olive" to 0xFF808000.toInt(), "aqua" to 0xFF00FFFF.toInt(),
        "fuchsia" to 0xFFFF00FF.toInt(), "coral" to 0xFFFF7F50.toInt(), "gold" to 0xFFFFD700.toInt(),
        "salmon" to 0xFFFA8072.toInt(), "khaki" to 0xFFF0E68C.toInt(), "indigo" to 0xFF4B0082.toInt(),
        "violet" to 0xFFEE82EE.toInt(), "transparent" to 0x00000000,
    )

    fun parse(text: String): Result<SvgDocument> = runCatching {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(text))
        val shapes = ArrayList<SvgShape>()
        val warnings = LinkedHashSet<String>()
        var width = 0f
        var height = 0f
        var viewBox: FloatArray? = null
        val matrices = ArrayDeque<Matrix>()
        matrices.addLast(Matrix())
        var depth = 0
        var skipDepth = -1
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name
                    if (skipDepth >= 0) {
                        depth++
                    } else if (name !in SUPPORTED) {
                        warnings += "unsupported element <$name>"
                        skipDepth = depth
                        depth++
                    } else {
                        when (name) {
                            "svg" -> {
                                width = parseLength(parser.getAttributeValue(null, "width"))
                                height = parseLength(parser.getAttributeValue(null, "height"))
                                viewBox = parser.getAttributeValue(null, "viewBox")?.let { parseViewBox(it) }
                                if (viewBox == null && width > 0 && height > 0) viewBox = floatArrayOf(0f, 0f, width, height)
                            }
                            "g" -> {
                                val local = parseTransform(parser.getAttributeValue(null, "transform"), warnings)
                                val combined = Matrix(matrices.last())
                                combined.postConcat(local)
                                matrices.addLast(combined)
                            }
                            else -> parseShape(parser, matrices.last(), warnings)?.let { shapes += it }
                        }
                        depth++
                    }
                }
                XmlPullParser.END_TAG -> {
                    depth--
                    if (skipDepth >= 0 && depth <= skipDepth) skipDepth = -1
                    if (parser.name == "g" && skipDepth < 0 && matrices.size > 1) matrices.removeLast()
                }
            }
            event = parser.next()
        }
        if (viewBox == null) viewBox = floatArrayOf(0f, 0f, width.takeIf { it > 0 } ?: 100f, height.takeIf { it > 0 } ?: 100f)
        SvgDocument(width, height, viewBox, shapes, warnings.toList())
    }

    private fun parseViewBox(raw: String): FloatArray? {
        val parts = raw.trim().split(Regex("[,\\s]+")).mapNotNull { it.toFloatOrNull() }
        return if (parts.size == 4) floatArrayOf(parts[0], parts[1], parts[2], parts[3]) else null
    }

    private fun parseLength(raw: String?): Float {
        if (raw == null) return 0f
        val cleaned = raw.trim().removeSuffix("px").removeSuffix("pt")
        return cleaned.toFloatOrNull() ?: 0f
    }

    private fun parseTransform(raw: String?, warnings: MutableSet<String>): Matrix {
        val out = Matrix()
        if (raw.isNullOrBlank()) return out
        val fn = Regex("(\\w+)\\s*\\(([^)]*)\\)")
        for (m in fn.findAll(raw)) {
            val args = m.groupValues[2].split(Regex("[,\\s]+")).mapNotNull { it.toFloatOrNull() }
            val local = Matrix()
            when (m.groupValues[1]) {
                "translate" -> if (args.size >= 1) local.setTranslate(args[0], args.getOrNull(1) ?: 0f)
                "scale" -> if (args.size >= 1) local.setScale(args[0], args.getOrNull(1) ?: args[0])
                "rotate" -> if (args.size >= 1) {
                    if (args.size >= 3) {
                        local.setTranslate(args[1], args[2])
                        val r = Matrix()
                        r.setRotate(args[0])
                        local.postConcat(r)
                        val back = Matrix()
                        back.setTranslate(-args[1], -args[2])
                        local.postConcat(back)
                    } else {
                        local.setRotate(args[0])
                    }
                }
                "matrix" -> if (args.size == 6) local.setValues(floatArrayOf(args[0], args[1], args[2], args[3], args[4], args[5], 0f, 0f, 1f))
                "skewX" -> if (args.size >= 1) {
                    local.setValues(floatArrayOf(1f, tan(Math.toRadians(args[0].toDouble())).toFloat(), 0f, 0f, 1f, 0f, 0f, 0f, 1f))
                }
                "skewY" -> if (args.size >= 1) {
                    local.setValues(floatArrayOf(1f, 0f, 0f, tan(Math.toRadians(args[0].toDouble())).toFloat(), 1f, 0f, 0f, 0f, 1f))
                }
                else -> warnings += "unsupported transform ${m.groupValues[1]}"
            }
            out.postConcat(local)
        }
        return out
    }

    private class Style(val attrs: Map<String, String>) {
        fun get(parser: XmlPullParser, name: String): String? {
            attrs[name]?.let { return it }
            return parser.getAttributeValue(null, name)
        }
    }

    private fun readStyle(parser: XmlPullParser): Style {
        val map = HashMap<String, String>()
        parser.getAttributeValue(null, "style")?.split(';')?.forEach { part ->
            val kv = part.split(':', limit = 2)
            if (kv.size == 2) map[kv[0].trim().lowercase()] = kv[1].trim()
        }
        return Style(map)
    }

    private fun parseShape(parser: XmlPullParser, matrix: Matrix, warnings: MutableSet<String>): SvgShape? {
        val style = readStyle(parser)
        val display = style.get(parser, "display")
        if (display == "none") return null
        val visibility = style.get(parser, "visibility")
        if (visibility == "hidden" || visibility == "collapse") return null
        val opacity = style.get(parser, "opacity")?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
        val fillRaw = style.get(parser, "fill")
        val fill = if (fillRaw == null) 0xFF000000.toInt() else parseColor(fillRaw, warnings)
        val fillOpacity = style.get(parser, "fill-opacity")?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
        val fillRule = style.get(parser, "fill-rule") ?: style.get(parser, "clip-rule")
        val strokeRaw = style.get(parser, "stroke")
        val stroke = if (strokeRaw == null || strokeRaw == "none") null else parseColor(strokeRaw, warnings)
        val strokeWidth = style.get(parser, "stroke-width")?.let { parseLength(it) } ?: 1f
        val strokeOpacity = style.get(parser, "stroke-opacity")?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
        fun f(name: String): Float = style.get(parser, name)?.let { parseLength(it) } ?: 0f
        val segments: List<PathSeg> = when (parser.name) {
            "rect" -> {
                val rx = style.get(parser, "rx")?.let { parseLength(it) } ?: 0f
                val ry = style.get(parser, "ry")?.let { parseLength(it) } ?: 0f
                if (rx > 0f || ry > 0f) warnings += "rounded rect corners are squared off"
                val x = f("x")
                val y = f("y")
                val w = f("width")
                val h = f("height")
                listOf(
                    PathSeg('M', floatArrayOf(x, y)),
                    PathSeg('L', floatArrayOf(x + w, y)),
                    PathSeg('L', floatArrayOf(x + w, y + h)),
                    PathSeg('L', floatArrayOf(x, y + h)),
                    PathSeg('Z', floatArrayOf()),
                )
            }
            "circle" -> ellipseSegments(f("cx"), f("cy"), f("r"), f("r"))
            "ellipse" -> ellipseSegments(f("cx"), f("cy"), f("rx"), f("ry"))
            "line" -> listOf(
                PathSeg('M', floatArrayOf(f("x1"), f("y1"))),
                PathSeg('L', floatArrayOf(f("x2"), f("y2"))),
            )
            "polyline", "polygon" -> {
                val points = style.get(parser, "points").orEmpty().trim()
                    .split(Regex("[,\\s]+")).mapNotNull { it.toFloatOrNull() }
                if (points.size < 4) return null
                val segs = ArrayList<PathSeg>()
                segs += PathSeg('M', floatArrayOf(points[0], points[1]))
                var i = 2
                while (i + 1 < points.size) {
                    segs += PathSeg('L', floatArrayOf(points[i], points[i + 1]))
                    i += 2
                }
                if (parser.name == "polygon") segs += PathSeg('Z', floatArrayOf())
                segs
            }
            "path" -> {
                val d = style.get(parser, "d") ?: return null
                PathParser.parse(d, warnings)
            }
            else -> return null
        }
        val mapped = segments.map { it.transformed(matrix) }
        return SvgShape(
            segments = mapped,
            fill = fill,
            fillEvenOdd = fillRule == "evenodd",
            fillAlpha = fillOpacity * opacity,
            stroke = stroke,
            strokeWidth = strokeWidth,
            strokeAlpha = strokeOpacity * opacity,
        )
    }

    private fun ellipseSegments(cx: Float, cy: Float, rx: Float, ry: Float): List<PathSeg> {
        if (rx <= 0f || ry <= 0f) return emptyList()
        val k = 0.5522847498f
        val segs = ArrayList<PathSeg>()
        segs += PathSeg('M', floatArrayOf(cx + rx, cy))
        segs += PathSeg('C', floatArrayOf(cx + rx, cy + k * ry, cx + k * rx, cy + ry, cx, cy + ry))
        segs += PathSeg('C', floatArrayOf(cx - k * rx, cy + ry, cx - rx, cy + k * ry, cx - rx, cy))
        segs += PathSeg('C', floatArrayOf(cx - rx, cy - k * ry, cx - k * rx, cy - ry, cx, cy - ry))
        segs += PathSeg('C', floatArrayOf(cx + k * rx, cy - ry, cx + rx, cy - k * ry, cx + rx, cy))
        segs += PathSeg('Z', floatArrayOf())
        return segs
    }

    fun parseColor(raw: String, warnings: MutableSet<String>? = null): Int? {
        val value = raw.trim().lowercase()
        if (value == "none") return null
        if (value == "currentcolor") return 0xFF000000.toInt()
        if (value.startsWith("url(")) {
            warnings?.add("gradient/pattern fills are not supported")
            return null
        }
        NAMED_COLORS[value]?.let { return it }
        if (value.startsWith("#")) {
            val hex = value.removePrefix("#")
            return runCatching {
                when (hex.length) {
                    3 -> {
                        val r = hex[0].toString().repeat(2)
                        val g = hex[1].toString().repeat(2)
                        val b = hex[2].toString().repeat(2)
                        (0xFF shl 24) or (r.toInt(16) shl 16) or (g.toInt(16) shl 8) or b.toInt(16)
                    }
                    6 -> (0xFF shl 24) or hex.toInt(16)
                    8 -> {
                        val a = hex.substring(0, 2).toInt(16)
                        val rgb = hex.substring(2).toInt(16)
                        (a shl 24) or rgb
                    }
                    else -> null
                }
            }.getOrNull()
        }
        if (value.startsWith("rgb")) {
            val inner = value.substringAfter('(').substringBefore(')')
            val parts = inner.split(',').map { it.trim().removeSuffix("%") }
            val nums = parts.mapNotNull { it.toFloatOrNull() }
            if (nums.size >= 3) {
                val r = nums[0].toInt().coerceIn(0, 255)
                val g = nums[1].toInt().coerceIn(0, 255)
                val b = nums[2].toInt().coerceIn(0, 255)
                val a = if (nums.size >= 4) (nums[3].coerceIn(0f, 1f) * 255).toInt() else 255
                return (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        warnings?.add("unknown color $raw")
        return null
    }

    fun toVectorDrawable(doc: SvgDocument): String {
        val vb = doc.viewBox ?: floatArrayOf(0f, 0f, 100f, 100f)
        val vw = vb[2].takeIf { it > 0 } ?: 100f
        val vh = vb[3].takeIf { it > 0 } ?: 100f
        val widthDp = doc.width.takeIf { it > 0 } ?: vw
        val heightDp = doc.height.takeIf { it > 0 } ?: vh
        val out = StringBuilder()
        out.append("<vector xmlns:android=\"http://schemas.android.com/apk/res/android\"\n")
        out.append("    android:width=\"${fmt(widthDp)}dp\"\n")
        out.append("    android:height=\"${fmt(heightDp)}dp\"\n")
        out.append("    android:viewportWidth=\"${fmt(vw)}\"\n")
        out.append("    android:viewportHeight=\"${fmt(vh)}\">\n")
        for (shape in doc.shapes) {
            val data = pathData(shape.segments, vb[0], vb[1])
            if (data.isBlank()) continue
            out.append("    <path\n")
            out.append("        android:pathData=\"$data\"")
            shape.fill?.let {
                out.append("\n        android:fillColor=\"${colorHex(it)}\"")
                if (shape.fillAlpha < 1f) out.append("\n        android:fillAlpha=\"${fmt(shape.fillAlpha)}\"")
                if (shape.fillEvenOdd) out.append("\n        android:fillType=\"evenOdd\"")
            }
            shape.stroke?.let {
                out.append("\n        android:strokeColor=\"${colorHex(it)}\"")
                out.append("\n        android:strokeWidth=\"${fmt(shape.strokeWidth)}\"")
                if (shape.strokeAlpha < 1f) out.append("\n        android:strokeAlpha=\"${fmt(shape.strokeAlpha)}\"")
            }
            out.append(" />\n")
        }
        out.append("</vector>\n")
        return out.toString()
    }

    fun pathData(segments: List<PathSeg>, offsetX: Float = 0f, offsetY: Float = 0f): String {
        val out = StringBuilder()
        for (seg in segments) {
            when (seg.cmd) {
                'M', 'L' -> out.append(seg.cmd).append(fmt(seg.pts[0] - offsetX)).append(',').append(fmt(seg.pts[1] - offsetY))
                'C' -> {
                    out.append('C')
                    for (i in 0 until 6 step 2) {
                        if (i > 0) out.append(',')
                        out.append(fmt(seg.pts[i] - offsetX)).append(',').append(fmt(seg.pts[i + 1] - offsetY))
                    }
                }
                'Q' -> {
                    out.append('Q')
                    for (i in 0 until 4 step 2) {
                        if (i > 0) out.append(',')
                        out.append(fmt(seg.pts[i] - offsetX)).append(',').append(fmt(seg.pts[i + 1] - offsetY))
                    }
                }
                'Z' -> out.append('Z')
            }
        }
        return out.toString()
    }

    fun render(doc: SvgDocument, width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0x00000000)
        val vb = doc.viewBox ?: floatArrayOf(0f, 0f, 100f, 100f)
        val scale = minOf(width / vb[2], height / vb[3]).takeIf { it > 0 } ?: 1f
        val dx = (width - vb[2] * scale) / 2f - vb[0] * scale
        val dy = (height - vb[3] * scale) / 2f - vb[1] * scale
        val matrix = Matrix()
        matrix.setScale(scale, scale)
        matrix.postTranslate(dx, dy)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        for (shape in doc.shapes) {
            val path = toAndroidPath(shape.segments)
            path.transform(matrix)
            shape.fill?.let { color ->
                fillPaint.color = color
                fillPaint.alpha = (shape.fillAlpha * 255).toInt().coerceIn(0, 255)
                fillPaint.style = Paint.Style.FILL
                if (shape.fillEvenOdd) path.fillType = Path.FillType.EVEN_ODD
                canvas.drawPath(path, fillPaint)
            }
            shape.stroke?.let { color ->
                strokePaint.color = color
                strokePaint.alpha = (shape.strokeAlpha * 255).toInt().coerceIn(0, 255)
                strokePaint.strokeWidth = shape.strokeWidth * scale
                canvas.drawPath(path, strokePaint)
            }
        }
        return bitmap
    }

    fun toAndroidPath(segments: List<PathSeg>): Path {
        val path = Path()
        for (seg in segments) {
            when (seg.cmd) {
                'M' -> path.moveTo(seg.pts[0], seg.pts[1])
                'L' -> path.lineTo(seg.pts[0], seg.pts[1])
                'C' -> path.cubicTo(seg.pts[0], seg.pts[1], seg.pts[2], seg.pts[3], seg.pts[4], seg.pts[5])
                'Q' -> path.quadTo(seg.pts[0], seg.pts[1], seg.pts[2], seg.pts[3])
                'Z' -> path.close()
            }
        }
        return path
    }

    fun colorHex(color: Int): String = "#%08X".format(color)

    fun fmt(value: Float): String {
        if (value == value.toInt().toFloat()) return value.toInt().toString()
        val rounded = (value * 1000f).toInt() / 1000f
        return rounded.toString().trimEnd('0').trimEnd('.')
    }

    object PathParser {
        private val TOKEN = Regex("[AaCcHhLlMmQqSsTtVvZz]|-?\\d*\\.?\\d+(?:[eE][+-]?\\d+)?")

        fun parse(d: String, warnings: MutableSet<String>): List<PathSeg> {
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
                val v = tokens[i].toFloatOrNull() ?: 0f
                i++
                return v
            }
            fun isNumberToken(): Boolean = i < tokens.size && tokens[i][0] != 'A' && tokens[i][0] !in 'a'..'z' && tokens[i][0] !in 'A'..'Z'
            while (i < tokens.size) {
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
                prevCmd = cmd.uppercaseChar()
                if (!isNumberToken() && i < tokens.size && tokens[i].length == 1 && tokens[i][0].isLetter()) continue
                if (cmd.uppercaseChar() == 'Z') cmd = ' '
            }
            return segs
        }
    }
}

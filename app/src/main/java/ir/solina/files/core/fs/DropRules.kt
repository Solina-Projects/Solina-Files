package ir.solina.files.core.fs

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeBridge
import java.nio.ByteBuffer

enum class DropVerdict { MOVE, SAME_FOLDER, INTO_ITSELF }

enum class DropKind { FOLDER, PARENT, PANE }

data class DropSpot(
    val key: String,
    val dir: String,
    val kind: DropKind,
    val pane: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom

    val area: Float get() = (right - left) * (bottom - top)
}

object DropRules {

    fun verdict(sources: Collection<String>, target: String): DropVerdict {
        if (sources.size >= 16 && BuildConfig.NATIVE_TOOLING)
            nativeVerdict(sources,target)?.let { return it }
        return jvmVerdict(sources,target)
    }

    internal fun nativeVerdict(sources: Collection<String>, target: String): DropVerdict? {
        if (sources.size > 100_000) return null
        val units = sources.sumOf { it.length.toLong() } + target.length
        if (units > 4_000_000) return null
        val data = ByteBuffer.allocate(4*(sources.size+1)+2*units.toInt())
        fun path(value: String) {
            data.putInt(value.length)
            for (c in value) data.putChar(c)
        }
        path(target)
        sources.forEach(::path)
        val code = NativeBridge.tryToolBytes(64,data.array())?.singleOrNull() ?: return null
        return DropVerdict.entries.getOrNull(code.toInt())
    }

    internal fun jvmVerdict(sources: Collection<String>, target: String): DropVerdict {
        val dest = normalize(target)
        for (s in sources) {
            val src = normalize(s)
            if (dest == src || src == "/" && dest.startsWith("/") || dest.startsWith("$src/")) return DropVerdict.INTO_ITSELF
        }
        if (sources.isNotEmpty() && sources.all { parentOf(it) == dest }) return DropVerdict.SAME_FOLDER
        return DropVerdict.MOVE
    }

    fun parentOf(path: String): String {
        val p = normalize(path)
        val cut = p.lastIndexOf('/')
        return if (cut <= 0) "/" else p.substring(0, cut)
    }

    fun pick(spots: Collection<DropSpot>, x: Float, y: Float, sources: Collection<String>): DropSpot? {
        return candidate(spots,x,y)?.takeIf { verdict(sources,it.dir) == DropVerdict.MOVE }
    }

    internal fun candidate(spots: Collection<DropSpot>, x: Float, y: Float): DropSpot? {
        if (!x.isFinite() || !y.isFinite()) return null
        if (BuildConfig.NATIVE_TOOLING && spots.size in 32..8192) {
            val snapshot = spots.toList()
            nativeIndex(snapshot,x,y)?.let { return snapshot.getOrNull(it) }
        }
        return jvmCandidate(spots,x,y)
    }

    internal fun nativeIndex(spots: List<DropSpot>, x: Float, y: Float): Int? {
        if (spots.size > 8192) return null
        val bytes = ByteBuffer.allocate(8+24*spots.size).putFloat(x).putFloat(y)
        for (spot in spots) {
            bytes.putInt(spot.kind.ordinal).putInt(spot.pane)
            bytes.putFloat(spot.left).putFloat(spot.top).putFloat(spot.right).putFloat(spot.bottom)
        }
        val raw = NativeBridge.tryToolBytes(63,bytes.array()) ?: return null
        if (raw.size != 4) return null
        return ByteBuffer.wrap(raw).int.takeIf { it in -1 until spots.size }
    }

    internal fun jvmCandidate(spots: Collection<DropSpot>, x: Float, y: Float): DropSpot? {
        val panes = spots.filter { it.kind == DropKind.PANE }
        val hits = spots.filter { it.contains(x, y) }
        val row = hits
            .filter { it.kind != DropKind.PANE }
            .filter { spot -> panes.none { it.pane == spot.pane } || panes.any { it.pane == spot.pane && it.contains(x, y) } }
            .minByOrNull { it.area }
        return row ?: hits.firstOrNull { it.kind == DropKind.PANE }
    }

    private fun normalize(path: String): String = path.trimEnd('/').ifEmpty { "/" }
}

/** A session owns a fixed set of paths. Geometry may change while scrolling,
 * so only reuse the verdict for the most recent destination directory. */
internal class DragTargets(sources: Collection<String>) {
    val paths: Set<String> = sources.toSet()
    private var lastDir: String? = null
    private var allowed = false

    fun pick(spots: Collection<DropSpot>, x: Float, y: Float): DropSpot? {
        val target = DropRules.candidate(spots,x,y) ?: return null
        if (target.dir != lastDir) {
            allowed = DropRules.verdict(paths,target.dir) == DropVerdict.MOVE
            lastDir = target.dir
        }
        return target.takeIf { allowed }
    }
}

package ir.solina.files.feature.pdf

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import ir.solina.files.core.pdf.view.PdfDocument
import ir.solina.files.core.image.ImageLimits
import ir.solina.files.core.pdf.view.Pdfium
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

sealed interface ImageKey {
    val page: Int
}

data class WholeKey(override val page: Int, val width: Int) : ImageKey

data class TileKey(override val page: Int, val base: Int, val level: Float, val col: Int, val row: Int) : ImageKey

data class ThumbKey(override val page: Int, val width: Int) : ImageKey

class PageImages(private val doc: PdfDocument, scope: CoroutineScope, budget: Long) {

    private inner class Cache(bytes: Long) : LruCache<ImageKey, ImageBitmap>(bytes.coerceIn(1L shl 20, Int.MAX_VALUE.toLong()).toInt()) {
        override fun sizeOf(key: ImageKey, value: ImageBitmap): Int = value.width * value.height * 4

        override fun entryRemoved(evicted: Boolean, key: ImageKey, oldValue: ImageBitmap, newValue: ImageBitmap?) {
            if (key !is TileKey) best.remove(key.page, key)
        }
    }

    private val best = ConcurrentHashMap<Int, ImageKey>()
    private val wholes = Cache(budget / 2)
    private val tiles = Cache(budget * 7 / 20)
    private val thumbs = Cache(budget * 3 / 20)
    private val failed = LinkedHashSet<ImageKey>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    @Volatile
    private var wanted: List<ImageKey> = emptyList()

    @Volatile
    private var viewKeys: List<ImageKey> = emptyList()

    @Volatile
    private var thumbKeys: List<ImageKey> = emptyList()

    @Volatile
    private var running: ImageKey? = null

    @Volatile
    private var buffer: ByteBuffer? = null

    init {
        scope.launch(Pdfium.dispatcher) {
            while (isActive) {
                val next = wanted.firstOrNull { get(it) == null && synchronized(failed) { it !in failed } }
                if (next == null) {
                    signal.receive()
                    continue
                }
                running = next
                val outcome = runCatching { render(next) }.getOrElse { Outcome.Failed }
                running = null
                when (outcome) {
                    is Outcome.Done -> {
                        if (next !in wanted) continue
                        cache(next).put(next, outcome.image)
                        if (next !is TileKey) {
                            val previous = best[next.page]?.let { get(it) }
                            if (previous == null || previous.width <= outcome.image.width) best[next.page] = next
                        }
                        _version.value = _version.value + 1
                    }
                    Outcome.Failed -> synchronized(failed) {
                        failed += next
                        if (failed.size > 1024) failed.remove(failed.first())
                    }
                    Outcome.Cancelled -> Unit
                }
            }
        }
    }

    private fun cache(key: ImageKey): Cache = when (key) {
        is WholeKey -> wholes
        is TileKey -> tiles
        is ThumbKey -> thumbs
    }

    fun get(key: ImageKey): ImageBitmap? = cache(key).get(key)

    fun wantView(keys: List<ImageKey>) {
        viewKeys = keys
        update()
    }

    fun wantThumbs(keys: List<ImageKey>) {
        thumbKeys = keys
        update()
    }

    private fun update() {
        // Keep visible/nearby requests in priority order, but do not ask
        // the worker for more live images than each LRU can hold at once.
        // Otherwise it repeatedly evicts and re-renders its own results.
        val keys = ArrayList<ImageKey>()
        val used = HashMap<Cache, Long>()
        for (key in (viewKeys + thumbKeys).distinct().take(512)) {
            val (w, h) = size(key) ?: continue
            val cache = cache(key)
            val bytes = w.toLong() * h * 4
            val total = (used[cache] ?: 0L) + bytes
            if (total <= cache.maxSize()) {
                used[cache] = total
                keys += key
            }
        }
        wanted = keys
        synchronized(failed) { failed.retainAll(keys.toSet()) }
        val r = running
        if (r != null && r !in keys) Pdfium.cancelRender()
        signal.trySend(Unit)
    }

    fun bestWhole(page: Int): ImageBitmap? = best[page]?.let { get(it) }

    fun clear() {
        wanted = emptyList()
        if (running != null) Pdfium.cancelRender()
        synchronized(failed) { failed.clear() }
        viewKeys = emptyList()
        thumbKeys = emptyList()
        wholes.evictAll()
        tiles.evictAll()
        thumbs.evictAll()
        best.clear()
        buffer = null
    }

    private fun size(key: ImageKey): Triple<Int, Int, IntArray>? {
        if (key.page !in 0 until doc.pageCount) return null
        val pw = doc.pageWidth(key.page).toDouble()
        val ph = doc.pageHeight(key.page).toDouble()
        if (!pw.isFinite() || !ph.isFinite() || pw <= 0 || ph <= 0) return null
        return when (key) {
            is WholeKey, is ThumbKey -> {
                val requested = if (key is WholeKey) key.width else (key as ThumbKey).width
                val side = if (key is ThumbKey) ImageLimits.THUMB_SIDE else MAX_SIDE
                val width = requested.coerceIn(1, side).toDouble()
                // An entry larger than its LRU partition would be evicted
                // immediately and rendered again in an infinite loop.
                val bytesPerEntry = cache(key).maxSize().toLong() / if (key is WholeKey) 2 else 1
                val pixels = minOf(ImageLimits.PDF_PIXELS, bytesPerEntry / 4)
                val (w, h) = ImageLimits.fit(width, width * ph / pw, side, pixels) ?: return null
                Triple(w, h, intArrayOf(0, 0, w, h))
            }
            is TileKey -> {
                val fullWidth = key.base.toDouble() * key.level
                val fullHeight = fullWidth * ph / pw
                if (!fullWidth.isFinite() || !fullHeight.isFinite() || fullWidth !in 1.0..1_000_000.0 ||
                    fullHeight !in 1.0..1_000_000.0 || key.col < 0 || key.row < 0) return null
                val fullW = fullWidth.roundToInt()
                val fullH = fullHeight.roundToInt()
                val x = key.col.toLong() * TILE
                val y = key.row.toLong() * TILE
                if (x >= fullW || y >= fullH) return null
                val w = min(TILE, fullW - x.toInt())
                val h = min(TILE, fullH - y.toInt())
                Triple(w, h, intArrayOf(-x.toInt(), -y.toInt(), fullW, fullH))
            }
        }
    }

    private sealed interface Outcome {
        class Done(val image: ImageBitmap) : Outcome
        data object Cancelled : Outcome
        data object Failed : Outcome
    }

    private fun render(key: ImageKey): Outcome {
        val (w, h, area) = size(key) ?: return Outcome.Failed
        if (!ImageLimits.fits(w, h, MAX_SIDE, ImageLimits.PDF_PIXELS)) return Outcome.Failed
        val bytes = w * h * 4
        val buf = buffer?.takeIf { it.capacity() >= bytes } ?: ByteBuffer.allocateDirect(max(bytes, 1 shl 20)).also { buffer = it }
        buf.clear()
        when (doc.render(key.page, buf, w, h, area[0], area[1], area[2], area[3])) {
            PdfDocument.RenderResult.CANCELLED -> return Outcome.Cancelled
            PdfDocument.RenderResult.FAILED -> return Outcome.Failed
            PdfDocument.RenderResult.DONE -> Unit
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        buf.position(0)
        buf.limit(bytes)
        bitmap.copyPixelsFromBuffer(buf)
        bitmap.prepareToDraw()
        return Outcome.Done(bitmap.asImageBitmap())
    }

    companion object {
        const val TILE = 512
        const val MAX_SIDE = 4096
    }
}

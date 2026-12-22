package ir.solina.files.core.image

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import coil3.size.Dimension
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Only used for explorer previews. Playback and general video decoding are unchanged. */
internal data class VideoThumbnail(val path: String)

internal class VideoThumbnailFetcher(private val data: VideoThumbnail, private val options: Options) : Fetcher {
    override suspend fun fetch(): FetchResult? = gate.withPermit {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(data.path)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return@withPermit null
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return@withPermit null
            if (width !in 1..8192 || height !in 1..8192 ||
                width.toLong() * height > 32L * 1024 * 1024) return@withPermit null
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val (shownWidth, shownHeight) = if (rotation == 90 || rotation == 270) height to width else width to height
            val side = maxOf(
                (options.size.width as? Dimension.Pixels)?.px ?: ImageLimits.THUMB_SIDE,
                (options.size.height as? Dimension.Pixels)?.px ?: ImageLimits.THUMB_SIDE,
            ).coerceIn(1, ImageLimits.THUMB_SIDE)
            val (w, h) = ImageLimits.fit(shownWidth.toDouble(), shownHeight.toDouble(), side, side.toLong() * side) ?: return@withPermit null
            // API 24–26 has no scaled-frame API; only decode a known modest
            // source frame on these devices. Unknown/large videos keep the icon.
            val raw = if (Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
            } else {
                if (!ImageLimits.fits(width, height, 4096, 2L * 1024 * 1024)) return@withPermit null
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } ?: return@withPermit null
            if (!ImageLimits.fits(raw.width, raw.height, 4096, 2L * 1024 * 1024)) {
                raw.recycle(); return@withPermit null
            }
            val bitmap = if (ImageLimits.fits(raw.width, raw.height, side, side.toLong() * side)) raw else {
                try { BoundedImages.preview(raw, side) } finally { raw.recycle() }
            }
            ImageFetchResult(image = bitmap.asImage(), isSampled = bitmap.width < shownWidth || bitmap.height < shownHeight,
                dataSource = DataSource.DISK)
        } finally { retriever.release() }
    }

    class Factory : Fetcher.Factory<VideoThumbnail> {
        override fun create(data: VideoThumbnail, options: Options, imageLoader: ImageLoader): Fetcher =
            VideoThumbnailFetcher(data, options)
    }

    companion object {
        private val gate = Semaphore(1)
    }
}

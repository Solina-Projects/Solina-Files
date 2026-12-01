package ir.solina.files.core.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import java.io.File
import kotlin.math.min

// Batch C: video tools. No ffmpeg and no new native dependency: everything
// here is the Android framework (MediaExtractor, MediaMuxer, MediaCodec).
//
// Honest limits, also shown in the UI:
// - Trim and stream extraction copy compressed samples without re-encoding,
//   so they are fast and lossless, but the cut lands on the nearest video
//   keyframe, not on the exact millisecond.
// - Transcode re-encodes the video track to H.264 (AVC) at the chosen size;
//   the audio track is copied without re-encoding. It is slow on old phones
//   and it cannot change the container, rotate the video, or add filters.
// - Cast is NOT implemented: the app has no Cast dependency, and adding one
//   would need a Cast receiver app id plus the Play Services Cast SDK.

data class VideoInfo(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val videoMime: String?,
    val audioMime: String?,
    val bitrate: Int,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
) {
    val durationSeconds: Float get() = durationMs / 1000f
}

data class VideoOpResult(
    val outFile: File,
    val message: String,
)

object VideoToolsCore {

    const val MAX_TRIM_SECONDS = 3600f


    // MediaFormat.intOr(key, default) / getLong(key, default) need API 29;
    // the single-arg getters + containsKey work from API 16 (minSdk 24).
    private fun MediaFormat.intOr(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default

    private fun MediaFormat.longOr(key: String, default: Long): Long =
        if (containsKey(key)) getLong(key) else default


    // MediaExtractor sample flags and MediaCodec buffer flags share numeric
    // values but lint treats them as different constants — map explicitly.
    private fun sampleFlagsToBufferFlags(sampleFlags: Int): Int {
        var out = 0
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) out = out or MediaCodec.BUFFER_FLAG_KEY_FRAME
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) out = out or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) out = out or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        return out
    }

    fun probe(file: File): VideoInfo? {
        val extractor = MediaExtractor()
        return runCatching {
            extractor.setDataSource(file.path)
            var durationUs = 0L
            var width = 0
            var height = 0
            var videoMime: String? = null
            var audioMime: String? = null
            var bitrate = 0
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoMime == null) {
                    videoMime = mime
                    width = format.intOr(MediaFormat.KEY_WIDTH, 0)
                    height = format.intOr(MediaFormat.KEY_HEIGHT, 0)
                    bitrate = format.intOr(MediaFormat.KEY_BIT_RATE, bitrate)
                    durationUs = maxOf(durationUs, format.longOr(MediaFormat.KEY_DURATION, 0L))
                } else if (mime.startsWith("audio/") && audioMime == null) {
                    audioMime = mime
                    durationUs = maxOf(durationUs, format.longOr(MediaFormat.KEY_DURATION, 0L))
                }
            }
            if (videoMime == null && audioMime == null) return null
            VideoInfo(
                durationMs = durationUs / 1000L,
                width = width,
                height = height,
                videoMime = videoMime,
                audioMime = audioMime,
                bitrate = bitrate,
                hasVideo = videoMime != null,
                hasAudio = audioMime != null,
            )
        }.getOrNull().also { extractor.release() }
    }

    // Copies the samples between startUs and endUs without re-encoding.
    // The video cut is keyframe-aligned: the first video frame kept is the
    // closest sync frame at or after startUs.
    fun trim(src: File, dst: File, startUs: Long, endUs: Long): VideoOpResult? {
        val probeExtractor = MediaExtractor()
        val muxer = MediaMuxer(dst.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        return runCatching {
            probeExtractor.setDataSource(src.path)
            val trackFormats = ArrayList<Pair<Int, MediaFormat>>()
            for (i in 0 until probeExtractor.trackCount) {
                val format = probeExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                trackFormats.add(i to format)
            }
            if (trackFormats.isEmpty()) return null
            val trackMap = HashMap<Int, Int>()
            for ((sourceIndex, format) in trackFormats) {
                trackMap[sourceIndex] = muxer.addTrack(format)
            }
            muxer.start()
            val buffer = java.nio.ByteBuffer.allocate(1024 * 1024)
            for ((sourceIndex, muxerIndex) in trackMap) {
                // One extractor per track: a single extractor with several
                // selected tracks returns interleaved samples, which would
                // mix the tracks together in the output.
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(src.path)
                    extractor.selectTrack(sourceIndex)
                    extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    val info = android.media.MediaCodec.BufferInfo()
                    while (true) {
                        info.offset = 0
                        info.size = extractor.readSampleData(buffer, 0)
                        if (info.size < 0) break
                        val sampleTime = extractor.sampleTime
                        if (sampleTime > endUs) break
                        if (sampleTime < startUs) {
                            extractor.advance()
                            continue
                        }
                        info.presentationTimeUs = sampleTime - startUs
                        info.flags = sampleFlagsToBufferFlags(extractor.sampleFlags)
                        muxer.writeSampleData(muxerIndex, buffer, info)
                        extractor.advance()
                    }
                } finally {
                    extractor.release()
                }
            }
            VideoOpResult(dst, "trim")
        }.getOrNull().also {
            runCatching { muxer.stop() }
            runCatching { muxer.release() }
            probeExtractor.release()
        }
    }

    // Copies only the audio track (to .m4a) or only the video track (to .mp4).
    // No re-encoding: the stream is copied as-is.
    fun extractStream(src: File, dst: File, wantAudio: Boolean): VideoOpResult? {
        val extractor = MediaExtractor()
        val muxer = MediaMuxer(dst.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        return runCatching {
            extractor.setDataSource(src.path)
            val buffer = java.nio.ByteBuffer.allocate(1024 * 1024)
            var muxerIndex = -1
            var selected = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                val isAudio = mime.startsWith("audio/")
                if (isAudio == wantAudio) {
                    muxerIndex = muxer.addTrack(format)
                    selected = i
                    extractor.selectTrack(i)
                    break
                }
            }
            if (selected < 0) return null
            muxer.start()
            val info = android.media.MediaCodec.BufferInfo()
            while (true) {
                info.offset = 0
                info.size = extractor.readSampleData(buffer, 0)
                if (info.size < 0) break
                info.presentationTimeUs = extractor.sampleTime
                info.flags = sampleFlagsToBufferFlags(extractor.sampleFlags)
                muxer.writeSampleData(muxerIndex, buffer, info)
                extractor.advance()
            }
            VideoOpResult(dst, if (wantAudio) "audio" else "video")
        }.getOrNull().also {
            runCatching { muxer.stop() }
            runCatching { muxer.release() }
            extractor.release()
        }
    }

    // Re-encodes the video track to H.264 at the target size and bitrate.
    // The audio track is copied without re-encoding. Progress is reported
    // as 0..1 of the source duration. Throws on unsupported input.
    fun transcode(
        src: File,
        dst: File,
        targetWidth: Int,
        targetHeight: Int,
        targetBitrate: Int,
        onProgress: (Float) -> Unit,
    ): VideoOpResult {
        val info = probe(src) ?: throw IllegalStateException("probe failed")
        if (!info.hasVideo) throw IllegalStateException("no video track")
        val videoMime = info.videoMime ?: throw IllegalStateException("no video mime")
        val extractor = MediaExtractor()
        extractor.setDataSource(src.path)
        var videoTrack = -1
        var audioTrack = -1
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoTrack < 0) videoTrack = i
            if (mime.startsWith("audio/") && audioTrack < 0) audioTrack = i
        }
        if (videoTrack < 0) {
            extractor.release()
            throw IllegalStateException("no video track")
        }
        val srcFormat = extractor.getTrackFormat(videoTrack)
        val srcWidth = srcFormat.intOr(MediaFormat.KEY_WIDTH, 0)
        val srcHeight = srcFormat.intOr(MediaFormat.KEY_HEIGHT, 0)
        val outWidth = min(targetWidth, srcWidth)
        val outHeight = min(targetHeight, srcHeight)
        val width = if (outWidth % 2 == 0) outWidth else outWidth - 1
        val height = if (outHeight % 2 == 0) outHeight else outHeight - 1
        val frameRate = srcFormat.intOr(MediaFormat.KEY_FRAME_RATE, 30).coerceIn(1, 60)

        val encoderFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        encoderFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        encoderFormat.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
        encoderFormat.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
        encoderFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface: Surface = encoder.createInputSurface()
        encoder.start()

        val decoder = MediaCodec.createDecoderByType(videoMime)
        decoder.configure(srcFormat, inputSurface, null, 0)
        decoder.start()

        val muxer = MediaMuxer(dst.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerVideoTrack = -1
        var muxerAudioTrack = -1
        var muxerStarted = false
        val bufferInfo = MediaCodec.BufferInfo()
        val durationUs = maxOf(info.durationMs * 1000L, 1L)
        var decoderEos = false
        var encoderEos = false
        try {
            extractor.selectTrack(videoTrack)
            while (!encoderEos) {
                if (!decoderEos) {
                    val inIndex = decoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val sampleSize = extractor.readSampleData(decoder.getInputBuffer(inIndex)!!, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            decoderEos = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                            onProgress((extractor.sampleTime.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f))
                            extractor.advance()
                        }
                    }
                }
                val decoderStatus = decoder.dequeueOutputBuffer(bufferInfo, 10_000)
                if (decoderStatus >= 0) {
                    val render = bufferInfo.size > 0
                    decoder.releaseOutputBuffer(decoderStatus, render)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decoderEos = true
                }
                val encoderStatus = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                if (encoderStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (muxerVideoTrack < 0) {
                        muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                        if (audioTrack >= 0) {
                            muxerAudioTrack = muxer.addTrack(extractor.getTrackFormat(audioTrack))
                        }
                        muxer.start()
                        muxerStarted = true
                    }
                } else if (encoderStatus >= 0) {
                    if (bufferInfo.size > 0 && muxerStarted) {
                        muxer.writeSampleData(muxerVideoTrack, encoder.getOutputBuffer(encoderStatus)!!, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(encoderStatus, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderEos = true
                }
            }
            if (audioTrack >= 0 && muxerStarted) {
                copyAudioTrack(src, audioTrack, muxer, muxerAudioTrack)
            }
        } finally {
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { inputSurface.release() }
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
            extractor.release()
        }
        onProgress(1f)
        return VideoOpResult(dst, "transcode")
    }

    private fun copyAudioTrack(src: File, audioTrack: Int, muxer: MediaMuxer, muxerAudioTrack: Int) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(src.path)
            extractor.selectTrack(audioTrack)
            val buffer = java.nio.ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                info.offset = 0
                info.size = extractor.readSampleData(buffer, 0)
                if (info.size < 0) break
                info.presentationTimeUs = extractor.sampleTime
                info.flags = sampleFlagsToBufferFlags(extractor.sampleFlags)
                muxer.writeSampleData(muxerAudioTrack, buffer, info)
                extractor.advance()
            }
        } finally {
            extractor.release()
        }
    }

    fun uniqueOutFile(src: File, suffix: String, extension: String): File {
        val base = src.nameWithoutExtension
        var candidate = File(src.parentFile, base + suffix + extension)
        var n = 2
        while (candidate.exists()) {
            candidate = File(src.parentFile, base + suffix + "_" + n + extension)
            n++
        }
        return candidate
    }
}

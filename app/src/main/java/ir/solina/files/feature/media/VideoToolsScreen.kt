package ir.solina.files.feature.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.media.VideoInfo
import ir.solina.files.core.media.VideoToolsCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

// Batch C: video tools UI. Trim and stream extraction copy samples without
// re-encoding; transcode re-encodes video to H.264 via MediaCodec. Cast is
// not offered: the app has no Cast dependency.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoToolsScreen(path: String, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val file = remember(path) { File(path) }
    var info by remember { mutableStateOf<VideoInfo?>(null) }
    var startSec by remember { mutableFloatStateOf(0f) }
    var endSec by remember { mutableFloatStateOf(0f) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var status by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.cmedia_op_failed)
    val extractAudioLabel = stringResource(R.string.cmedia_extract_audio)
    val extractVideoLabel = stringResource(R.string.cmedia_extract_video)

    LaunchedEffect(path) {
        val probed = withContext(Dispatchers.IO) { VideoToolsCore.probe(file) }
        info = probed
        if (probed != null) endSec = probed.durationSeconds
    }

    fun runOp(label: String, work: suspend () -> String?) {
        busy = true
        progress = 0f
        status = null
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { work() } }
            busy = false
            status = result.getOrNull() ?: (label + ": " + (result.exceptionOrNull()?.message ?: failed))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.cmedia_video_tools_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
            )
        },
        modifier = Modifier.testTag("video-tools"),
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(file.name, style = MaterialTheme.typography.titleMedium)
            val v = info
            if (v == null) {
                Text(stringResource(R.string.common_loading), style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(stringResource(R.string.cmedia_video_duration) + ": " + formatSeconds(v.durationSeconds))
                if (v.hasVideo) {
                    Text(stringResource(R.string.cmedia_video_resolution) + ": " + v.width + " x " + v.height)
                }
                Text(
                    stringResource(R.string.cmedia_video_tracks) + ": " +
                        listOfNotNull(v.videoMime, v.audioMime).joinToString(", "),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (busy) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

            val duration = info?.durationSeconds ?: 0f
            val trimLabel = stringResource(R.string.cmedia_trim)
            Text(stringResource(R.string.cmedia_trim), style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.cmedia_trim_start), modifier = Modifier.weight(1f))
                Text(formatSeconds(startSec))
            }
            Slider(
                value = startSec,
                onValueChange = { startSec = it.coerceIn(0f, endSec) },
                valueRange = 0f..duration.coerceAtLeast(1f),
                enabled = !busy && duration > 0f,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.cmedia_trim_end), modifier = Modifier.weight(1f))
                Text(formatSeconds(endSec))
            }
            Slider(
                value = endSec,
                onValueChange = { endSec = it.coerceIn(startSec, duration) },
                valueRange = 0f..duration.coerceAtLeast(1f),
                enabled = !busy && duration > 0f,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(stringResource(R.string.cmedia_trim_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(
                onClick = {
                    val out = VideoToolsCore.uniqueOutFile(file, "_cut", ".mp4")
                    val startUs = (startSec * 1_000_000).toLong()
                    val endUs = (endSec * 1_000_000).toLong()
                    runOp(trimLabel) {
                        val result = VideoToolsCore.trim(file, out, startUs, endUs)
                        if (result == null) null else out.name
                    }
                },
                enabled = !busy && duration > 0f && endSec > startSec,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.ContentCut, contentDescription = null)
                Text(stringResource(R.string.cmedia_trim))
            }

            Text(stringResource(R.string.cmedia_extract_audio), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = {
                        val out = VideoToolsCore.uniqueOutFile(file, "_audio", ".m4a")
                        runOp(extractAudioLabel) {
                            val result = VideoToolsCore.extractStream(file, out, wantAudio = true)
                            if (result == null) null else out.name
                        }
                    },
                    enabled = !busy && (info?.hasAudio == true),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.MusicNote, contentDescription = null)
                    Text(stringResource(R.string.cmedia_extract_audio))
                }
                FilledTonalButton(
                    onClick = {
                        val out = VideoToolsCore.uniqueOutFile(file, "_video", ".mp4")
                        runOp(extractVideoLabel) {
                            val result = VideoToolsCore.extractStream(file, out, wantAudio = false)
                            if (result == null) null else out.name
                        }
                    },
                    enabled = !busy && (info?.hasVideo == true),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Movie, contentDescription = null)
                    Text(stringResource(R.string.cmedia_extract_video))
                }
            }

            Text(stringResource(R.string.cmedia_transcode), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.cmedia_transcode_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = {
                        val out = VideoToolsCore.uniqueOutFile(file, "_720p", ".mp4")
                        busy = true
                        progress = 0f
                        status = null
                        scope.launch {
                            val result = runCatching {
                                withContext(Dispatchers.IO) {
                                    VideoToolsCore.transcode(file, out, 1280, 720, 4_000_000) { p -> progress = p }
                                }
                            }
                            busy = false
                            status = result.getOrNull()?.outFile?.name ?: (failed + ": " + (result.exceptionOrNull()?.message.orEmpty()))
                        }
                    },
                    enabled = !busy && (info?.hasVideo == true),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Text(stringResource(R.string.cmedia_transcode_720))
                }
                FilledTonalButton(
                    onClick = {
                        val out = VideoToolsCore.uniqueOutFile(file, "_480p", ".mp4")
                        busy = true
                        progress = 0f
                        status = null
                        scope.launch {
                            val result = runCatching {
                                withContext(Dispatchers.IO) {
                                    VideoToolsCore.transcode(file, out, 854, 480, 2_000_000) { p -> progress = p }
                                }
                            }
                            busy = false
                            status = result.getOrNull()?.outFile?.name ?: (failed + ": " + (result.exceptionOrNull()?.message.orEmpty()))
                        }
                    },
                    enabled = !busy && (info?.hasVideo == true),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Text(stringResource(R.string.cmedia_transcode_480))
                }
            }
            Text(stringResource(R.string.cmedia_cast_unavailable), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun formatSeconds(seconds: Float): String {
    val total = seconds.roundToInt()
    val minutes = total / 60
    val secs = total % 60
    return if (minutes > 0) minutes.toString() + ":" + secs.toString().padStart(2, '0') else secs.toString() + "s"
}

package ir.solina.files.feature.media

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Straighten
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import ir.solina.files.R
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt

// Batch C: screen ruler + decibel meter. Kept small on purpose: these are
// toys, the lowest-value gap in the list.
//
// Ruler: drawn in Compose from the real display density (xdpi/ydpi), so a
// centimetre on screen is a real centimetre on devices that report their
// density correctly. Some devices report a rounded density, so the ruler
// can be off by a few percent; the note in the UI says so honestly.
// The two points are draggable and the distance between them is shown.
//
// Decibel meter: MediaRecorder mic input, maxAmplitude polled while it
// runs. The phone microphone is not calibrated, so the value is an
// estimate: 20 * log10(amplitude / 32767) + 90. Needs RECORD_AUDIO, asked
// for at runtime; without it the meter refuses to start.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeasureToolsScreen(onBack: () -> Unit) {
    var tab by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.cmedia_measure_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
            )
        },
        modifier = Modifier.testTag("measure-tools"),
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToolTab(0, tab, R.string.cmedia_ruler, Icons.Rounded.Straighten) { tab = 0 }
                ToolTab(1, tab, R.string.cmedia_sound, Icons.Rounded.GraphicEq) { tab = 1 }
            }
            if (tab == 0) RulerPane() else DecibelPane()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolTab(index: Int, selected: Int, labelRes: Int, icon: androidx.compose.ui.graphics.vector.ImageVector, onPick: () -> Unit) {
    FilterChip(
        selected = selected == index,
        onClick = onPick,
        label = { Text(stringResource(labelRes)) },
        leadingIcon = { Icon(icon, contentDescription = null) },
    )
}

@Composable
private fun RulerPane() {
    val metrics = androidx.compose.ui.platform.LocalResources.current.displayMetrics
    val xdpi = metrics.xdpi.takeIf { it > 0 } ?: metrics.densityDpi.toFloat()
    val ydpi = metrics.ydpi.takeIf { it > 0 } ?: metrics.densityDpi.toFloat()
    var useCm by remember { mutableStateOf(true) }
    var pointA by remember { mutableStateOf(Offset(200f, 500f)) }
    var pointB by remember { mutableStateOf(Offset(700f, 500f)) }
    val distancePx = hypot(pointB.x - pointA.x, pointB.y - pointA.y)
    val distanceText = if (useCm) {
        val cm = distancePx / xdpi * 2.54f
        "%.1f cm".format(cm)
    } else {
        val inch = distancePx / xdpi
        "%.2f in".format(inch)
    }
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { useCm = true }) { Text(stringResource(R.string.cmedia_unit_cm)) }
        OutlinedButton(onClick = { useCm = false }) { Text(stringResource(R.string.cmedia_unit_inch)) }
        Spacer(Modifier.weight(1f))
        Text(
            stringResource(R.string.cmedia_distance, distanceText),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
    }
    Text(stringResource(R.string.cmedia_ruler_hint), style = MaterialTheme.typography.bodyMedium)
    Box(
        Modifier
            .fillMaxWidth()
            .weight(1f)
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    val pos = change.position
                    val distA = hypot(pos.x - pointA.x, pos.y - pointA.y)
                    val distB = hypot(pos.x - pointB.x, pos.y - pointB.y)
                    if (distA <= distB) pointA += dragAmount else pointB += dragAmount
                    change.consume()
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val widthPx = size.width
            val heightPx = size.height
            val pxPerCmX = xdpi / 2.54f
            val pxPerInchX = xdpi
            val scheme = Color(0xFF7C4DFF)
            // Top ruler strip: centimetre ticks with numbers, inch ticks below.
            var x = 0f
            var cmIndex = 0
            while (x < widthPx) {
                val long = cmIndex % 5 == 0
                drawLine(
                    Color.Gray,
                    Offset(x, 0f),
                    Offset(x, if (long) 44f else 26f),
                    strokeWidth = 2f,
                )
                x += pxPerCmX
                cmIndex++
            }
            var xi = 0f
            var inIndex = 0
            while (xi < widthPx) {
                drawLine(
                    scheme,
                    Offset(xi, 56f),
                    Offset(xi, 84f),
                    strokeWidth = 3f,
                )
                xi += pxPerInchX
                inIndex++
            }
            // Vertical ruler strip on the left, centimetres.
            var y = 0f
            var cmY = 0
            while (y < heightPx) {
                val long = cmY % 5 == 0
                drawLine(
                    Color.Gray,
                    Offset(0f, y),
                    Offset(if (long) 44f else 26f, y),
                    strokeWidth = 2f,
                )
                y += ydpi / 2.54f
                cmY++
            }
            // Measure line between the two draggable points.
            drawLine(scheme, pointA, pointB, strokeWidth = 6f)
            drawCircle(scheme, radius = 34f, center = pointA)
            drawCircle(Color.White, radius = 34f, center = pointA, style = Stroke(width = 4f))
            drawCircle(scheme, radius = 34f, center = pointB)
            drawCircle(Color.White, radius = 34f, center = pointB, style = Stroke(width = 4f))
        }
    }
    }
}

@Composable
private fun DecibelPane() {
    val context = LocalContext.current
    var running by remember { mutableStateOf(false) }
    var db by remember { mutableFloatStateOf(0f) }
    var peak by remember { mutableFloatStateOf(0f) }
    var denied by remember { mutableStateOf(false) }
    var recorder by remember { mutableStateOf<MediaRecorder?>(null) }
    val needPermission = stringResource(R.string.cmedia_db_need_permission)
    val deniedText = stringResource(R.string.cmedia_db_denied)
    var status by remember { mutableStateOf(needPermission) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            denied = false
            startMeter(context, onRecorder = { recorder = it }, onStatus = { status = it }, onRunning = { running = it })
        } else {
            denied = true
            status = deniedText
        }
    }

    fun stopMeter() {
        val active = recorder ?: return
        recorder = null
        running = false
        runCatching { active.stop() }
        runCatching { active.release() }
        status = needPermission
    }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { stopMeter() }
    DisposableEffect(Unit) { onDispose { stopMeter() } }

    LaunchedEffect(running) {
        while (running) {
            delay(120)
            val amp = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
            val value = if (amp <= 0) 0f else (20f * log10(amp / 32767f) + 90f).coerceIn(0f, 130f)
            db = value
            if (value > peak) peak = value
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Mic, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(db.roundToInt().toString() + " dB", style = MaterialTheme.typography.displayMedium)
        }
        LinearProgressIndicator(
            progress = { (db / 130f).coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(12.dp),
        )
        Text(stringResource(R.string.cmedia_db_current) + ": " + db.roundToInt() + " dB")
        Text(stringResource(R.string.cmedia_db_peak) + ": " + peak.roundToInt() + " dB")
        Text(stringResource(R.string.cmedia_db_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (!hasPermission) {
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        startMeter(context, onRecorder = { recorder = it }, onStatus = { status = it }, onRunning = { running = it })
                    }
                },
                enabled = !running,
            ) { Text(stringResource(R.string.cmedia_db_start)) }
            OutlinedButton(
                onClick = { stopMeter() },
                enabled = running,
            ) { Text(stringResource(R.string.cmedia_db_stop)) }
        }
    }
}

// Starts a MediaRecorder that writes to a throwaway cache file; only its
// maxAmplitude is read, the recording itself is never kept. Returns through
// the callbacks so the composable owns the recorder lifecycle.
private fun startMeter(
    context: android.content.Context,
    onRecorder: (MediaRecorder?) -> Unit,
    onStatus: (String) -> Unit,
    onRunning: (Boolean) -> Unit,
) {
    var pending: MediaRecorder? = null
    try {
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
        pending = rec
        rec.setAudioSource(MediaRecorder.AudioSource.MIC)
        rec.setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
        rec.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
        // Keep only an open descriptor. No recording remains accessible by name.
        val temp = File.createTempFile("meter-", ".3gp", context.cacheDir)
        try {
            temp.outputStream().use { stream ->
                check(temp.delete())
                rec.setOutputFile(stream.fd)
                rec.prepare()
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
        rec.start()
        onRecorder(rec)
        onRunning(true)
        onStatus("")
    } catch (e: Exception) {
        runCatching { pending?.release() }
        Log.w("MeasureTools", "decibel meter failed to start", e)
        onRecorder(null)
        onRunning(false)
        onStatus(e.message ?: "error")
    }
}

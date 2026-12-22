package ir.solina.files.feature.media

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.RotateLeft
import androidx.compose.material.icons.rounded.RotateRight
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.media.CropPreset
import ir.solina.files.core.media.ExifInfo
import ir.solina.files.core.media.ImageEdit
import ir.solina.files.core.media.ImageEditorCore
import ir.solina.files.core.media.ImageFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

// Batch C: image editor + EXIF editing. Crop, rotate, flip and filters run
// on Bitmap with the Android framework only. EXIF read/write uses the
// androidx.exifinterface dependency the app already ships. Saving always
// writes a new file next to the original, so the original is never lost.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageEditorScreen(path: String, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val file = remember(path) { File(path) }
    var source by remember(path) { mutableStateOf<Bitmap?>(null) }
    var previewSource by remember(path) { mutableStateOf<Bitmap?>(null) }
    var originalSize by remember(path) { mutableStateOf<Pair<Int, Int>?>(null) }
    val previewDispatcher = remember { Dispatchers.Default.limitedParallelism(1) }
    var edit by remember { mutableStateOf(ImageEdit()) }
    var exif by remember { mutableStateOf<ExifInfo?>(null) }
    var showExif by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val saveFailed = stringResource(R.string.cmedia_save_failed)
    val saving = stringResource(R.string.cmedia_saving)
    val previewFailed = stringResource(R.string.cmedia_preview_failed)
    val savedTo = stringResource(R.string.cmedia_saved_to, "%1\$s")

    LaunchedEffect(path) {
        val (loaded, reduced) = withContext(Dispatchers.IO) {
            val info = runCatching { ImageEditorCore.loadForEdit(file) }.getOrNull()
            val reduced = info?.bitmap?.let { runCatching { ImageEditorCore.previewSource(it) }.getOrNull() }
            if (info != null && reduced == null) { info.bitmap.recycle(); null to null }
            else info to reduced
        }
        source = loaded?.bitmap
        previewSource = reduced
        originalSize = loaded?.let { it.originalWidth to it.originalHeight }
        if (loaded == null) status = previewFailed
        exif = withContext(Dispatchers.IO) { ImageEditorCore.readExif(file) }
    }

    val preview by produceState<ImageBitmap?>(null, previewSource, edit) {
        val src = previewSource
        value = if (src == null) {
            null
        } else {
            withContext(previewDispatcher) {
                runCatching { ImageEditorCore.applyEdit(src, edit).asImageBitmap() }.getOrNull()
            }.also { if (it == null) status = previewFailed }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.cmedia_image_editor_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = { edit = ImageEdit() }) {
                        Icon(Icons.Rounded.RestartAlt, contentDescription = stringResource(R.string.cmedia_reset))
                    }
                    IconButton(onClick = { showExif = true }) {
                        Icon(Icons.Rounded.Info, contentDescription = stringResource(R.string.cmedia_exif))
                    }
                    IconButton(
                        onClick = {
                            val src = source ?: return@IconButton
                            val currentEdit = edit
                            busy = true
                            status = saving
                            scope.launch {
                                val out = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val edited = ImageEditorCore.applyEdit(src, currentEdit)
                                        try { ImageEditorCore.saveEdited(file, edited) }
                                        finally { if (edited !== src) edited.recycle() }
                                    }.getOrNull()
                                }
                                busy = false
                                status = if (out != null) savedTo.format(out.name) else saveFailed
                            }
                        },
                        enabled = !busy && source != null,
                    ) {
                        Icon(Icons.Rounded.Save, contentDescription = stringResource(R.string.cmedia_save_copy))
                    }
                },
            )
        },
        modifier = Modifier.testTag("image-editor"),
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            val bmp = preview
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = file.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(320.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow),
                )
            }
            val stored = source
            val original = originalSize
            if (stored != null && original != null && (stored.width != original.first || stored.height != original.second)) {
                Text(stringResource(R.string.cmedia_edit_sampled, stored.width, stored.height),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                IconButton(onClick = { edit = edit.copy(rotationDegrees = edit.rotationDegrees - 90) }) {
                    Icon(Icons.Rounded.RotateLeft, contentDescription = stringResource(R.string.cmedia_rotate_left))
                }
                IconButton(onClick = { edit = edit.copy(rotationDegrees = edit.rotationDegrees + 90) }) {
                    Icon(Icons.Rounded.RotateRight, contentDescription = stringResource(R.string.cmedia_rotate_right))
                }
                IconButton(onClick = { edit = edit.copy(flipHorizontal = !edit.flipHorizontal) }) {
                    Icon(Icons.Rounded.Flip, contentDescription = stringResource(R.string.cmedia_flip_h))
                }
                IconButton(onClick = { edit = edit.copy(flipVertical = !edit.flipVertical) }) {
                    Icon(Icons.Rounded.Flip, contentDescription = stringResource(R.string.cmedia_flip_v))
                }
            }
            Text(stringResource(R.string.cmedia_crop), style = MaterialTheme.typography.titleSmall)
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CropChip(CropPreset.FREE, R.string.cmedia_crop_free, edit.crop, onPick = { edit = edit.copy(crop = it) })
                CropChip(CropPreset.SQUARE, R.string.cmedia_crop_square, edit.crop, onPick = { edit = edit.copy(crop = it) })
                CropChip(CropPreset.RATIO_4_3, R.string.cmedia_crop_free, edit.crop, onPick = { edit = edit.copy(crop = it) }, label = "4:3")
                CropChip(CropPreset.RATIO_16_9, R.string.cmedia_crop_free, edit.crop, onPick = { edit = edit.copy(crop = it) }, label = "16:9")
            }
            Text(stringResource(R.string.cmedia_filter), style = MaterialTheme.typography.titleSmall)
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChipItem(ImageFilter.NONE, R.string.cmedia_filter_none, edit.filter, onPick = { edit = edit.copy(filter = it) })
                FilterChipItem(ImageFilter.GRAY, R.string.cmedia_filter_gray, edit.filter, onPick = { edit = edit.copy(filter = it) })
                FilterChipItem(ImageFilter.SEPIA, R.string.cmedia_filter_sepia, edit.filter, onPick = { edit = edit.copy(filter = it) })
                FilterChipItem(ImageFilter.WARM, R.string.cmedia_filter_warm, edit.filter, onPick = { edit = edit.copy(filter = it) })
                FilterChipItem(ImageFilter.COOL, R.string.cmedia_filter_cool, edit.filter, onPick = { edit = edit.copy(filter = it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Tune, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.cmedia_brightness), modifier = Modifier.width(90.dp))
                Slider(
                    value = edit.brightness.toFloat(),
                    onValueChange = { edit = edit.copy(brightness = it.toInt()) },
                    valueRange = -100f..100f,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Crop, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.cmedia_contrast), modifier = Modifier.width(90.dp))
                Slider(
                    value = edit.contrast.toFloat(),
                    onValueChange = { edit = edit.copy(contrast = it.toInt()) },
                    valueRange = -100f..100f,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (showExif) {
        ExifDialog(
            info = exif,
            onDismiss = { showExif = false },
            onSaved = { updated ->
                exif = updated
                status = null
                showExif = false
            },
            onStatus = { status = it },
            file = file,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CropChip(preset: CropPreset, labelRes: Int, selected: CropPreset, onPick: (CropPreset) -> Unit, label: String? = null) {
    FilterChip(
        selected = selected == preset,
        onClick = { onPick(preset) },
        label = { Text(label ?: stringResource(labelRes)) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterChipItem(filter: ImageFilter, labelRes: Int, selected: ImageFilter, onPick: (ImageFilter) -> Unit) {
    FilterChip(
        selected = selected == filter,
        onClick = { onPick(filter) },
        label = { Text(stringResource(labelRes)) },
    )
}

@Composable
private fun ExifDialog(
    info: ExifInfo?,
    file: File,
    onDismiss: () -> Unit,
    onSaved: (ExifInfo) -> Unit,
    onStatus: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var description by remember(info) { mutableStateOf(info?.description.orEmpty()) }
    var artist by remember(info) { mutableStateOf(info?.artist.orEmpty()) }
    var date by remember(info) { mutableStateOf(info?.dateTime.orEmpty()) }
    var lat by remember(info) { mutableStateOf(info?.latitude?.toString().orEmpty()) }
    var lon by remember(info) { mutableStateOf(info?.longitude?.toString().orEmpty()) }
    val saved = stringResource(R.string.cmedia_exif_saved)
    val failed = stringResource(R.string.cmedia_save_failed)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cmedia_exif)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (info == null) {
                    Text(stringResource(R.string.cmedia_exif_none))
                } else {
                    Text(stringResource(R.string.cmedia_exif_camera) + ": " + listOfNotNull(info.make, info.model).joinToString(" ").ifBlank { stringResource(R.string.cmedia_exif_unknown) })
                    Text(stringResource(R.string.cmedia_exif_orientation) + ": " + ImageEditorCore.orientationLabel(info.orientation))
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { Text(stringResource(R.string.cmedia_exif_description)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = artist,
                        onValueChange = { artist = it },
                        label = { Text(stringResource(R.string.cmedia_exif_artist)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = date,
                        onValueChange = { date = it },
                        label = { Text(stringResource(R.string.cmedia_exif_date)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = lat,
                            onValueChange = { lat = it },
                            label = { Text(stringResource(R.string.cmedia_exif_lat)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = lon,
                            onValueChange = { lon = it },
                            label = { Text(stringResource(R.string.cmedia_exif_lon)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val current = info ?: return@TextButton
                    val newLat = lat.toDoubleOrNull()?.let(ImageEditorCore::clampLat)
                    val newLon = lon.toDoubleOrNull()?.let(ImageEditorCore::clampLon)
                    val updated = current.copy(
                        description = description.ifBlank { null },
                        artist = artist.ifBlank { null },
                        dateTime = date.ifBlank { null },
                        latitude = newLat,
                        longitude = newLon,
                    )
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { ImageEditorCore.writeExif(file, updated) }
                        onStatus(if (ok) saved else failed)
                        if (ok) onSaved(updated) else onDismiss()
                    }
                },
                enabled = info != null,
            ) { Text(stringResource(R.string.cmedia_exif_apply)) }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { ImageEditorCore.clearLocationAndNotes(file) }
                            onStatus(if (ok) saved else failed)
                            if (ok) {
                                val current = info
                                if (current != null) onSaved(current.copy(description = null, artist = null, latitude = null, longitude = null))
                            }
                            onDismiss()
                        }
                    },
                    enabled = info != null,
                ) { Text(stringResource(R.string.cmedia_exif_clear)) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
            }
        },
    )
}

package ir.solina.files.feature.apk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.apk.ApkManifestReader
import ir.solina.files.core.apk.JiaguDetector
import ir.solina.files.core.apk.JiaguDumper
import ir.solina.files.core.apk.JiaguUnpacker
import ir.solina.files.core.build.BuildListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Jiagu unpacker screen (Batch B1 gap 12). Opened from the APK dialog menu.
 * Two steps, following the MP Manager method: (1) dump the real dexes out of
 * the running protected app's memory (needs root), (2) rebuild the APK
 * offline from the original + the dump (NOP-patch the StubApp hooks, point
 * the manifest at the real Application class). The rebuilt APK is unsigned —
 * sign it from the APK menu before installing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JiaguScreen(
    path: String,
    onBack: () -> Unit,
    onLocate: (String, String?) -> Unit,
    onSignApk: (String) -> Unit,
) {
    val context = LocalContext.current
    val noDumpText = stringResource(R.string.b1_jiagu_no_dump)
    val file = remember(path) { File(path) }
    val info by produceState<JiaguDetector.Info?>(initialValue = null, path) {
        value = withContext(Dispatchers.IO) { runCatching { JiaguDetector.detect(file) }.getOrNull() }
    }
    val packagePrefill by produceState<String?>(initialValue = null, path) {
        value = withContext(Dispatchers.IO) {
            runCatching { ApkManifestReader(context.packageManager).read(path)?.packageName }.getOrNull()
        }
    }
    val outRoot = remember(context) { context.getExternalFilesDir(null) ?: context.filesDir }
    var pkg by remember { mutableStateOf("") }
    LaunchedEffect(packagePrefill) {
        if (pkg.isEmpty() && packagePrefill != null) pkg = packagePrefill!!
    }
    var waitSec by remember { mutableStateOf("15") }
    var dumpFolder by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var dumpResult by remember { mutableStateOf<JiaguDumper.DumpResult?>(null) }
    var unpackResult by remember { mutableStateOf<JiaguUnpacker.Result?>(null) }
    val logLines = remember { mutableStateListOf<String>() }
    val scope = rememberCoroutineScope()
    val listener = remember {
        object : BuildListener {
            override fun step(title: String) {
                logLines.add("▸ $title")
            }

            override fun info(text: String) {
                logLines.add(text)
            }

            override fun warn(text: String) {
                logLines.add("! $text")
            }

            override fun progress(done: Int, total: Int) = Unit
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
                title = { Text(stringResource(R.string.b1_jiagu_title)) },
            )
        },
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
            val detected = info
            when {
                detected == null -> Box(
                    Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }

                detected.isJiagu -> ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.b1_jiagu_detected), style = MaterialTheme.typography.titleMedium)
                        if (detected.evidence.isNotEmpty()) {
                            Text(
                                stringResource(R.string.b1_jiagu_evidence),
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                            detected.evidence.forEach {
                                Text(
                                    "• $it",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                        }
                    }
                }

                else -> ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            stringResource(R.string.b1_jiagu_not_detected),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            // Step 1: memory dump (root).
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.b1_jiagu_dumper_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.b1_jiagu_root_needed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = pkg,
                        onValueChange = { pkg = it },
                        label = { Text(stringResource(R.string.b1_jiagu_package)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = waitSec,
                        onValueChange = { waitSec = it.filter { c -> c.isDigit() }.take(3) },
                        label = { Text(stringResource(R.string.b1_jiagu_wait)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                error = null
                                dumpResult = null
                                try {
                                    val r = withContext(Dispatchers.IO) {
                                        JiaguDumper.dump(
                                            pkg.trim(),
                                            waitSec.toIntOrNull() ?: 15,
                                            outRoot,
                                            listener,
                                        )
                                    }
                                    dumpResult = r
                                    dumpFolder = r.dir.path
                                } catch (e: Exception) {
                                    error = e.message ?: e.javaClass.simpleName
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy && pkg.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.b1_jiagu_dump))
                    }
                    dumpResult?.let { r ->
                        Text(
                            stringResource(R.string.b1_jiagu_dump_done, r.dexes.size),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.b1_jiagu_dump_folder, r.dir.path),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            // Step 2: offline unpack.
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.b1_jiagu_unpacker_title), style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = dumpFolder,
                        onValueChange = { dumpFolder = it },
                        label = { Text(stringResource(R.string.b1_jiagu_dump_folder_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                JiaguDumper.latestDump(outRoot, pkg.trim())?.let { dumpFolder = it.path }
                            },
                            enabled = !busy && pkg.isNotBlank(),
                        ) {
                            Text(stringResource(R.string.b1_jiagu_latest_dump))
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                error = null
                                unpackResult = null
                                try {
                                    val folder = File(dumpFolder.trim())
                                    val dexes = folder.listFiles { f ->
                                        f.isFile && f.name.endsWith(".dex", ignoreCase = true)
                                    }?.sortedBy { it.name }.orEmpty()
                                    if (dexes.isEmpty()) {
                                        error = noDumpText
                                    } else {
                                        val outDir = file.parentFile ?: context.cacheDir
                                        val r = withContext(Dispatchers.IO) {
                                            JiaguUnpacker.unpack(file, dexes, outDir, listener)
                                        }
                                        unpackResult = r
                                    }
                                } catch (e: Exception) {
                                    error = e.message ?: e.javaClass.simpleName
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy && dumpFolder.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.b1_jiagu_unpack))
                    }
                }
            }

            error?.let {
                Text(
                    stringResource(R.string.b1_jiagu_failed, it),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            unpackResult?.let { r ->
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.b1_jiagu_unpack_done), style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(R.string.b1_jiagu_app_class, r.applicationClass),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            stringResource(R.string.b1_jiagu_dex_count, r.dexCount),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.b1_jiagu_nop_patched, r.nopPatched),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.b1_jiagu_output_apk, r.apk.name),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        Text(
                            stringResource(R.string.b1_jiagu_unsigned),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        ) {
                            FilledTonalButton(onClick = { onSignApk(r.apk.path) }) {
                                Text(stringResource(R.string.common_sign_apk))
                            }
                            OutlinedButton(onClick = { onLocate(r.apk.parent ?: "", r.apk.name) }) {
                                Text(stringResource(R.string.b1_il2cpp_open_folder))
                            }
                        }
                    }
                }
            }
            if (logLines.isNotEmpty()) {
                ElevatedCard(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.b1_log), style = MaterialTheme.typography.titleMedium)
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(top = 8.dp),
                        ) {
                            logLines.forEach {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

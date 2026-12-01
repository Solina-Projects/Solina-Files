package ir.solina.files.feature.apk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.apk.Il2CppDumper
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * IL2CPP dumper screen (Batch B1 gap 11). Opened from the APK dialog menu.
 * Dumps `global-metadata.dat` of a Unity IL2CPP game into a `dump.cs`-style
 * text file next to the APK.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Il2CppScreen(path: String, onBack: () -> Unit, onLocate: (String, String?) -> Unit) {
    val context = LocalContext.current
    val file = remember(path) { File(path) }
    val info by produceState<Il2CppDumper.Info?>(initialValue = null, path) {
        value = withContext(Dispatchers.IO) { runCatching { Il2CppDumper.detect(file) }.getOrNull() }
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<Il2CppDumper.DumpResult?>(null) }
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
                title = { Text(stringResource(R.string.b1_il2cpp_title)) },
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

                !detected.isIl2Cpp -> ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            stringResource(R.string.b1_il2cpp_not_il2cpp),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                else -> ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.b1_il2cpp_found), style = MaterialTheme.typography.titleMedium)
                        detected.metadataEntry?.let {
                            Text(
                                stringResource(R.string.b1_il2cpp_metadata_entry, it),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                        if (detected.libil2cppAbis.isNotEmpty()) {
                            Text(
                                "libil2cpp.so: " + detected.libil2cppAbis.joinToString(", "),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text(
                            stringResource(R.string.b1_il2cpp_limit),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        result = null
                        try {
                            val outDir = file.parentFile ?: context.cacheDir
                            val r = withContext(Dispatchers.IO) { Il2CppDumper.dump(file, outDir, listener) }
                            result = r
                        } catch (e: Exception) {
                            error = e.message ?: e.javaClass.simpleName
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && info?.metadataEntry != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.b1_il2cpp_dump))
            }
            error?.let {
                Text(
                    stringResource(R.string.b1_il2cpp_failed, it),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            result?.let { r ->
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.b1_il2cpp_done), style = MaterialTheme.typography.titleMedium)
                        val m = r.metadata
                        Text(
                            stringResource(R.string.b1_il2cpp_version, m.version),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Text(
                            stringResource(R.string.b1_il2cpp_images, Formatters.number(m.images.size.toLong())),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.b1_il2cpp_types, Formatters.number(m.typeCount.toLong())),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.b1_il2cpp_methods, Formatters.number(m.methodCount.toLong())),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.b1_il2cpp_fields, Formatters.number(m.fieldCount.toLong())),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.b1_il2cpp_string_literals, Formatters.number(m.stringLiteralCount.toLong())),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(R.string.b1_il2cpp_output, r.output.name),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        OutlinedButton(
                            onClick = { onLocate(r.output.parent ?: "", r.output.name) },
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        ) {
                            Text(stringResource(R.string.b1_il2cpp_open_folder))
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

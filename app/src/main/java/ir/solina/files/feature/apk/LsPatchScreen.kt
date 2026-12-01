package ir.solina.files.feature.apk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.apk.ApkManifestReader
import ir.solina.files.core.apk.LsPatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private data class LsPatchUi(
    val status: LsPatch.Status,
    val label: String,
    val packageName: String,
    val modules: List<LsPatch.XposedModule>,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LsPatchScreen(path: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val openFailedText = stringResource(R.string.b1_lspatch_open_failed)
    val handoffDoneText = stringResource(R.string.b1_lspatch_handoff_done)
    val notInstalledShortText = stringResource(R.string.b1_lspatch_not_installed_short)
    val state by produceState<LsPatchUi?>(initialValue = null, path) {
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val manifest = runCatching { ApkManifestReader(pm).read(path) }.getOrNull()
            LsPatchUi(
                status = LsPatch.status(pm),
                label = manifest?.label ?: File(path).name,
                packageName = manifest?.packageName ?: "",
                modules = LsPatch.listModules(pm),
            )
        }
    }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var message by remember { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) } },
                title = { Text(stringResource(R.string.b1_lspatch_title)) },
            )
        },
    ) { padding ->
        val ui = state
        if (ui == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Scaffold
        }
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (ui.status.installed) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = if (ui.status.installed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                        Text(
                            if (ui.status.installed) {
                                stringResource(R.string.b1_lspatch_installed, ui.status.versionName ?: "")
                            } else {
                                stringResource(R.string.b1_lspatch_not_installed)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                    Text(
                        stringResource(R.string.b1_lspatch_how),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!ui.status.deviceSupported) {
                        Text(
                            stringResource(R.string.b1_lspatch_needs_android9),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (!ui.status.installed) {
                        Button(onClick = {
                            if (!LsPatch.openReleases(context)) message = openFailedText
                        }) {
                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                            Text(stringResource(R.string.b1_lspatch_get))
                        }
                    }
                }
            }

            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(ui.label, style = MaterialTheme.typography.titleMedium)
                    if (ui.packageName.isNotBlank()) {
                        Text(ui.packageName, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(File(path).name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.b1_lspatch_modules), style = MaterialTheme.typography.titleMedium)
                    if (ui.modules.isEmpty()) {
                        Text(
                            stringResource(R.string.b1_lspatch_no_modules),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            stringResource(R.string.b1_lspatch_modules_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ui.modules.forEach { module ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Checkbox(
                                    checked = module.packageName in selected,
                                    onCheckedChange = { checked ->
                                        selected = if (checked) selected + module.packageName else selected - module.packageName
                                    },
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(module.label, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        module.packageName + (module.versionName?.let { " · $it" } ?: ""),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            message?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }

            FilledTonalButton(
                onClick = {
                    val apk = File(path)
                    val ok = LsPatch.handOffApk(context, apk)
                    message = if (ok) {
                        handoffDoneText
                    } else if (!ui.status.installed) {
                        notInstalledShortText
                    } else {
                        openFailedText
                    }
                },
                enabled = ui.status.deviceSupported,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Extension, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                Text(stringResource(R.string.b1_lspatch_patch_button))
            }
            OutlinedButton(
                onClick = {
                    if (!LsPatch.launchManager(context)) message = notInstalledShortText
                },
                enabled = ui.status.installed,
                modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
            ) {
                Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                Text(stringResource(R.string.b1_lspatch_open_manager))
            }
        }
    }
}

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
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.feature.build.BuildDialog

// Batch B2, gap 21 — APK obfuscation suite.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ObfuscateScreen(
    path: String,
    onBack: () -> Unit,
    vm: ObfuscateViewModel = viewModel(),
) {
    LaunchedEffect(path) { vm.load(path) }
    val s by vm.state.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) } },
                title = { Text(stringResource(R.string.b2_obfus_title)) },
            )
        },
    ) { padding ->
        when {
            s.loading -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            s.error != null && s.packageName.isEmpty() -> Box(Modifier.fillMaxSize().padding(padding).padding(16.dp), contentAlignment = Alignment.Center) {
                Text(s.error!!, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            else -> Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(s.label, style = MaterialTheme.typography.titleMedium)
                        if (s.packageName.isNotBlank()) {
                            Text(s.packageName, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            stringResource(R.string.b2_obfus_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }

                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OptionRow(
                            checked = s.optStrings,
                            onCheckedChange = vm::setOptStrings,
                            title = stringResource(R.string.b2_obfus_opt_strings),
                            desc = stringResource(R.string.b2_obfus_opt_strings_desc),
                        )
                        OptionRow(
                            checked = s.optFlow,
                            onCheckedChange = vm::setOptFlow,
                            title = stringResource(R.string.b2_obfus_opt_flow),
                            desc = stringResource(R.string.b2_obfus_opt_flow_desc),
                        )
                        OptionRow(
                            checked = s.optRename,
                            onCheckedChange = vm::setOptRename,
                            title = stringResource(R.string.b2_obfus_opt_rename),
                            desc = stringResource(R.string.b2_obfus_opt_rename_desc),
                        )
                    }
                }

                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.b2_obfus_limits), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                s.error?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }

                s.outputPath?.let {
                    Text(
                        stringResource(R.string.b2_output_saved, it),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                FilledTonalButton(
                    onClick = vm::run,
                    enabled = !s.running,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
                ) {
                    Icon(Icons.Rounded.Shield, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                    Text(stringResource(R.string.b2_obfus_apply))
                }
            }
        }
    }

    s.build?.let { BuildDialog(it, onClose = vm::closeBuild) }
}

@Composable
internal fun OptionRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit, title: String, desc: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

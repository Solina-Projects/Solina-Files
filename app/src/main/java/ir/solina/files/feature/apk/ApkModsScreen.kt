package ir.solina.files.feature.apk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.apk.ApkCloner
import ir.solina.files.feature.build.BuildDialog

// Batch B2, gap 22 — one-click APK mods.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApkModsScreen(
    path: String,
    onBack: () -> Unit,
    vm: ApkModsViewModel = viewModel(),
) {
    LaunchedEffect(path) { vm.load(path) }
    val s by vm.state.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) } },
                title = { Text(stringResource(R.string.b2_mods_title)) },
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
                            stringResource(R.string.b2_mods_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }

                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OptionRow(
                            checked = s.modXposed,
                            onCheckedChange = vm::setModXposed,
                            title = stringResource(R.string.b2_mods_opt_xposed),
                            desc = stringResource(R.string.b2_mods_opt_xposed_desc),
                        )
                        OptionRow(
                            checked = s.modPopup,
                            onCheckedChange = vm::setModPopup,
                            title = stringResource(R.string.b2_mods_opt_popup),
                            desc = stringResource(R.string.b2_mods_opt_popup_desc),
                        )
                        OptionRow(
                            checked = s.modLog,
                            onCheckedChange = vm::setModLog,
                            title = stringResource(R.string.b2_mods_opt_log),
                            desc = stringResource(R.string.b2_mods_opt_log_desc),
                        )
                        OptionRow(
                            checked = s.modSecure,
                            onCheckedChange = vm::setModSecure,
                            title = stringResource(R.string.b2_mods_opt_secure),
                            desc = stringResource(R.string.b2_mods_opt_secure_desc),
                        )
                        OptionRow(
                            checked = s.modCrash,
                            onCheckedChange = vm::setModCrash,
                            title = stringResource(R.string.b2_mods_opt_crash),
                            desc = stringResource(R.string.b2_mods_opt_crash_desc),
                        )
                        OptionRow(
                            checked = s.modRename,
                            onCheckedChange = vm::setModRename,
                            title = stringResource(R.string.b2_mods_opt_rename),
                            desc = stringResource(R.string.b2_mods_opt_rename_desc),
                        )
                        if (s.modRename) {
                            val problem = if (s.newPackage.isBlank()) null else ApkCloner.validatePackage(s.newPackage.trim())
                                ?: if (s.newPackage.trim() == s.packageName) stringResource(R.string.apk_clone_choose_different) else null
                            OutlinedTextField(
                                value = s.newPackage,
                                onValueChange = vm::setNewPackage,
                                label = { Text(stringResource(R.string.b2_mods_new_package)) },
                                singleLine = true,
                                isError = problem != null,
                                supportingText = { Text(problem ?: stringResource(R.string.b2_mods_rename_hint)) },
                                textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            )
                        }
                    }
                }

                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.b2_mods_limits), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    Icon(Icons.Rounded.Build, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                    Text(stringResource(R.string.b2_mods_apply))
                }
            }
        }
    }

    s.build?.let { BuildDialog(it, onClose = vm::closeBuild) }
}

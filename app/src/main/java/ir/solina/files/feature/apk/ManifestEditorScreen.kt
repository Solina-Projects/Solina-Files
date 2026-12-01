package ir.solina.files.feature.apk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManifestEditorScreen(
    path: String,
    onBack: () -> Unit,
    onSignApk: (String) -> Unit,
    vm: ManifestEditorViewModel = viewModel(),
) {
    LaunchedEffect(path) { vm.load(path) }
    val s by vm.state.collectAsStateWithLifecycle()
    var leaveAfterSign by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) } },
                title = { Text(stringResource(R.string.b1_manifest_title)) },
                actions = {
                    IconButton(
                        onClick = { vm.save(onSaved = { if (vm.state.value.apkNeedsSigning) leaveAfterSign = true else onBack() }) },
                        enabled = s.dirty && !s.saving && !s.loading,
                    ) {
                        Icon(Icons.Rounded.Save, contentDescription = stringResource(R.string.common_save))
                    }
                },
            )
        },
    ) { padding ->
        when {
            s.loading -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            s.error != null -> Box(Modifier.fillMaxSize().padding(padding).padding(16.dp), contentAlignment = Alignment.Center) {
                Text(s.error!!, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            else -> Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.b1_manifest_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                OutlinedTextField(
                    value = s.text,
                    onValueChange = vm::setText,
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(bottom = 16.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = Int.MAX_VALUE,
                )
            }
        }
    }

    s.build?.let { ir.solina.files.feature.build.BuildDialog(it, onClose = vm::closeBuild) }

    if (s.apkNeedsSigning && s.build == null) {
        AlertDialog(
            onDismissRequest = { vm.acknowledgeSigning(); if (leaveAfterSign) onBack() },
            title = { Text(stringResource(R.string.b1_manifest_saved_title)) },
            text = { Text(stringResource(R.string.b1_manifest_needs_sign)) },
            confirmButton = {
                TextButton(onClick = { vm.acknowledgeSigning(); onSignApk(vm.apkPath); if (leaveAfterSign) onBack() }) {
                    Text(stringResource(R.string.common_sign_apk))
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.acknowledgeSigning(); if (leaveAfterSign) onBack() }) {
                    Text(stringResource(R.string.common_close))
                }
            },
        )
    }
}

package ir.solina.files.feature.apk

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.apk.AppIntents
import ir.solina.files.core.apk.BundleKind
import ir.solina.files.core.apk.SplitApk
import ir.solina.files.core.apk.SplitKind
import ir.solina.files.core.apk.install.InstallFailure
import ir.solina.files.core.apk.install.InstallResult
import ir.solina.files.core.i18n.separator
import ir.solina.files.core.sound.UiSound
import ir.solina.files.core.util.Formatters
import ir.solina.files.ui.expressive.ArtTone
import ir.solina.files.ui.expressive.ExpressiveDialog
import ir.solina.files.ui.expressive.HeroShapes

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BundleConvertScreen(
    path: String,
    policy: InstallPolicy,
    onBack: () -> Unit,
    onLocate: (folder: String, reveal: String?) -> Unit,
    vm: BundleConvertViewModel = viewModel(),
) {
    LaunchedEffect(path) { vm.load(path) }
    val s by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val busy = s.busy || s.install is InstallPhase.Installing

    LaunchedEffect(s.message) { s.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() } }

    BackHandler { onBack() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.b2_convert_title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(s.fileName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            when {
                s.loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { LoadingIndicator() }
                s.error != null && s.info == null -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
                    Text(s.error!!, color = MaterialTheme.colorScheme.error)
                }
                else -> {
                    val info = s.info
                    if (info != null) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                kindLabel(info.kind),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            s.packageName?.let { pkg ->
                                Text(pkg, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                            }
                            val version = s.baseInfo?.let { stringResource(R.string.b2_convert_version, it.versionCode.toString()) }
                                ?: info.versionName?.let { stringResource(R.string.b2_convert_version, it) }
                            if (version != null) {
                                Text(version, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (info.hasToc) {
                                Text(stringResource(R.string.b2_convert_toc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            val obbs = info.bundle.obbEntries.size
                            if (obbs > 0) {
                                Text(stringResource(R.string.b2_convert_obb_note, obbs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (s.error != null) {
                                Text(s.error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        ) {
                            Text(
                                if (info.bundle.apks.size == 1) stringResource(R.string.b2_convert_single_note) else stringResource(R.string.b2_convert_merge_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                        Text(
                            stringResource(R.string.b2_convert_parts, info.bundle.apks.size),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                        LazyColumn(Modifier.weight(1f).testTag("convert_parts")) {
                            items(info.bundle.apks, key = { it.entry }) { split ->
                                val checked = split.entry in s.selected
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .toggleable(value = checked, enabled = !busy && split.kind != SplitKind.Base, role = Role.Checkbox, onValueChange = { vm.toggle(split.entry) })
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = checked, onCheckedChange = null, enabled = !busy && split.kind != SplitKind.Base)
                                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                        Text(split.fileName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${splitKindLabel(split.kind)} · ${Formatters.size(split.size.coerceAtLeast(0))}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                HorizontalDivider(Modifier.padding(start = 16.dp))
                            }
                        }
                        if (busy) {
                            LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp))
                        }
                        s.extractedSingle?.let { out ->
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(out.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                TextButton(onClick = { onLocate(out.parent ?: "", out.absolutePath) }) { Text(stringResource(R.string.common_show)) }
                            }
                        }
                        s.extractedDir?.let { dir ->
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    stringResource(R.string.b2_convert_extracted_all, s.extractedCount, dir.absolutePath),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(onClick = { onLocate(dir.absolutePath, null) }) { Text(stringResource(R.string.common_show)) }
                            }
                        }
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = vm::extractSingle,
                                    enabled = !busy && info.singleApk != null,
                                    modifier = Modifier.weight(1f),
                                ) { Text(stringResource(R.string.b2_convert_single_apk)) }
                                OutlinedButton(
                                    onClick = vm::extractAll,
                                    enabled = !busy && info.bundle.apks.isNotEmpty(),
                                    modifier = Modifier.weight(1f),
                                ) { Text(stringResource(R.string.b2_convert_extract_all)) }
                            }
                            Button(
                                onClick = { vm.install(policy) },
                                enabled = !busy && info.bundle.base != null && s.selected.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    stringResource(R.string.b2_convert_install_selected) +
                                        separator() + stringResource(R.string.apk_split_count, s.selected.size, info.bundle.apks.size),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val phase = s.install
    if (phase is InstallPhase.Done) {
        val pkg = s.packageName
        when (val r = phase.result) {
            is InstallResult.Success -> ExpressiveDialog(
                onDismissRequest = vm::resetInstall,
                title = stringResource(R.string.apk_install_success_title),
                icon = Icons.Rounded.Check,
                shapes = HeroShapes.happy,
                sound = UiSound.COMPLETE,
                text = {
                    Text(
                        if (s.obbCopied > 0) stringResource(R.string.apk_split_installed_apks_obb, s.selected.size, s.obbCopied)
                        else stringResource(R.string.b2_convert_installed, s.selected.size),
                    )
                },
                confirmButton = {
                    if (pkg != null) TextButton(onClick = { vm.resetInstall(); onBack(); AppIntents.launch(context, pkg) }) { Text(stringResource(R.string.apk_launch)) }
                },
                dismissButton = { TextButton(onClick = { vm.resetInstall(); onBack() }) { Text(stringResource(R.string.common_close)) } },
            )
            is InstallResult.Failure -> ExpressiveDialog(
                onDismissRequest = vm::resetInstall,
                title = stringResource(if (r.reason == InstallFailure.CANCELLED) R.string.apk_install_canceled_title else R.string.apk_install_failed_title),
                icon = if (r.reason == InstallFailure.CANCELLED) Icons.Rounded.Block else Icons.Rounded.ErrorOutline,
                tone = if (r.reason == InstallFailure.CANCELLED) ArtTone.SECONDARY else ArtTone.ERROR,
                shapes = HeroShapes.alert,
                sound = if (r.reason == InstallFailure.CANCELLED) null else UiSound.ERROR,
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(r.reason.message))
                        if (r.detail.isNotBlank()) {
                            Text(r.detail, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                },
                confirmButton = { TextButton(onClick = vm::resetInstall) { Text(stringResource(R.string.common_close)) } },
                dismissButton = {
                    val conflict = r.reason == InstallFailure.SIGNATURE_CONFLICT || r.reason == InstallFailure.DOWNGRADE
                    if (conflict && s.installed != null && pkg != null) {
                        TextButton(onClick = { vm.resetInstall(); AppIntents.uninstall(context, pkg) }) { Text(stringResource(R.string.common_uninstall)) }
                    }
                },
            )
        }
    }
}

@Composable
private fun kindLabel(kind: BundleKind): String = when (kind) {
    BundleKind.APKS -> stringResource(R.string.b2_convert_kind_apks)
    BundleKind.XAPK -> stringResource(R.string.b2_convert_kind_xapk)
    BundleKind.APKM -> stringResource(R.string.b2_convert_kind_apkm)
    BundleKind.ZIP_OF_APKS -> stringResource(R.string.b2_convert_kind_zip)
    BundleKind.UNKNOWN -> stringResource(R.string.b2_convert_kind_unknown)
}

@Composable
private fun splitKindLabel(kind: SplitKind): String = when (val k = kind) {
    SplitKind.Base -> stringResource(R.string.apk_split_base)
    is SplitKind.Abi -> stringResource(R.string.apk_split_cpu, k.abi.replace('_', '-'))
    is SplitKind.Density -> stringResource(R.string.apk_split_screen, k.density)
    is SplitKind.Language -> stringResource(R.string.apk_split_language, k.language)
    is SplitKind.Feature -> stringResource(R.string.apk_split_feature)
}

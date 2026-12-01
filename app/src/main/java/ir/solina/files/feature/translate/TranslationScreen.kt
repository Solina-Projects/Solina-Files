package ir.solina.files.feature.translate

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.i18n.separator
import ir.solina.files.core.res.ApkTranslator
import ir.solina.files.core.res.AxmlString
import ir.solina.files.core.res.TranslationRow
import ir.solina.files.core.sound.UiSound
import ir.solina.files.ui.expressive.ArtTone
import ir.solina.files.ui.expressive.ExpressiveDialog
import ir.solina.files.ui.expressive.HeroShapes

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TranslationScreen(
    path: String,
    entry: String?,
    rootEnabled: Boolean,
    onBack: () -> Unit,
    onSignApk: (String) -> Unit,
    vm: TranslationViewModel = viewModel(),
) {
    LaunchedEffect(path, entry) { vm.load(path, entry, rootEnabled) }
    val s by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var confirmLeave by remember { mutableStateOf(false) }
    var leaveAfterSign by remember { mutableStateOf(false) }

    LaunchedEffect(s.message) { s.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() } }

    fun leave() = if (s.dirty) confirmLeave = true else onBack()

    BackHandler { leave() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.b2_translate_title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val sub = listOfNotNull(s.fileName, s.packageName.ifEmpty { null }).joinToString(separator())
                        if (sub.isNotEmpty()) {
                            Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = ::leave) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (s.saving) {
                        LoadingIndicator(Modifier.size(36.dp).padding(end = 8.dp))
                    } else if (s.dirty && s.tab == TranslationTab.ARSC) {
                        Button(onClick = { vm.save() }, modifier = Modifier.padding(end = 8.dp).testTag("translate_save")) { Text(stringResource(R.string.common_save)) }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            when {
                s.loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { LoadingIndicator() }
                s.error != null -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
                    Text(s.error!!, color = MaterialTheme.colorScheme.error)
                }
                else -> {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = s.tab == TranslationTab.ARSC,
                            onClick = { vm.setTab(TranslationTab.ARSC) },
                            label = { Text(stringResource(R.string.b2_translate_arsc)) },
                        )
                        FilterChip(
                            selected = s.tab == TranslationTab.AXML,
                            onClick = { vm.setTab(TranslationTab.AXML) },
                            label = { Text(stringResource(R.string.b2_translate_axml)) },
                        )
                    }
                    if (s.tab == TranslationTab.ARSC) ArscTab(s, vm) else AxmlTab(s, vm)
                }
            }
        }
    }

    s.editing?.let { row ->
        EditTranslationDialog(
            row = row,
            targetLocale = s.targetLocale,
            onSave = { text, done ->
                vm.applyEdit(row, text) { error ->
                    done(error)
                    if (error == null) vm.openEdit(null)
                }
            },
            onDismiss = { vm.openEdit(null) },
        )
    }

    if (s.addLocaleOpen) {
        AddLocaleDialog(
            onAdd = { code -> vm.addLocale(code) },
            onDismiss = { vm.openAddLocale(false) },
        )
    }

    s.axmlEditing?.let { item ->
        EditAxmlDialog(
            item = item,
            onSave = { text, done ->
                vm.applyAxmlEdit(item, text) { error ->
                    done(error)
                    if (error == null) vm.openAxmlEdit(null)
                }
            },
            onDismiss = { vm.openAxmlEdit(null) },
        )
    }

    if (confirmLeave) {
        ExpressiveDialog(
            onDismissRequest = { confirmLeave = false },
            title = stringResource(R.string.common_unsaved_changes),
            icon = Icons.Rounded.EditNote,
            tone = ArtTone.TERTIARY,
            shapes = HeroShapes.alert,
            sound = UiSound.ATTENTION,
            text = { Text(stringResource(R.string.arsc_save_before_leaving, s.fileName)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmLeave = false
                    vm.save(onSaved = { if (vm.state.value.apkNeedsSigning) leaveAfterSign = true else onBack() })
                }) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { confirmLeave = false; onBack() }) { Text(stringResource(R.string.common_discard)) }
                    TextButton(onClick = { confirmLeave = false }) { Text(stringResource(R.string.common_cancel)) }
                }
            },
        )
    }

    s.build?.let { ir.solina.files.feature.build.BuildDialog(it, onClose = vm::closeBuild) }

    if (s.apkNeedsSigning && s.build == null) {
        AlertDialog(
            onDismissRequest = { vm.acknowledgeSigning(); if (leaveAfterSign) onBack() },
            title = { Text(stringResource(R.string.archive_apk_modified)) },
            text = { Text(stringResource(R.string.arsc_apk_changed, s.fileName)) },
            confirmButton = {
                TextButton(onClick = { vm.acknowledgeSigning(); onSignApk(vm.apkPath); if (leaveAfterSign) onBack() }) { Text(stringResource(R.string.arsc_sign)) }
            },
            dismissButton = { TextButton(onClick = { vm.acknowledgeSigning(); if (leaveAfterSign) onBack() }) { Text(stringResource(R.string.common_later)) } },
        )
    }
}

@Composable
private fun ArscTab(s: TranslationUiState, vm: TranslationViewModel) {
    Column(Modifier.fillMaxSize()) {
        Text(
            stringResource(R.string.b2_translate_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LocalePicker(
                label = stringResource(R.string.b2_translate_source),
                current = s.sourceLocale,
                options = s.locales,
                onPick = vm::setSource,
            )
            LocalePicker(
                label = stringResource(R.string.b2_translate_target),
                current = s.targetLocale,
                options = s.locales.filter { it != s.sourceLocale },
                onPick = vm::setTarget,
            )
            TextButton(onClick = { vm.openAddLocale(true) }) { Text(stringResource(R.string.b2_translate_new_locale)) }
        }
        OutlinedTextField(
            value = s.query,
            onValueChange = vm::setQuery,
            placeholder = { Text(stringResource(R.string.b2_translate_search)) },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = {
                if (s.query.isNotEmpty()) IconButton(onClick = { vm.setQuery("") }) { Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.common_clear)) }
            },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).testTag("translate_search"),
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            val countText = stringResource(R.string.b2_translate_count, s.rows.size, s.missingCount)
            Text(countText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FilterChip(
                selected = s.onlyMissing,
                onClick = { vm.setOnlyMissing(!s.onlyMissing) },
                label = { Text(stringResource(R.string.b2_translate_only_missing)) },
            )
        }
        if (s.sourceLocale == s.targetLocale) {
            Box(Modifier.fillMaxSize().padding(24.dp), Alignment.TopCenter) {
                Text(stringResource(R.string.b2_translate_new_locale_note), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return
        }
        if (s.rows.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), Alignment.TopCenter) {
                Text(
                    stringResource(if (s.locales.isEmpty()) R.string.b2_translate_no_strings else R.string.b2_translate_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return
        }
        LazyColumn(Modifier.fillMaxSize().testTag("translate_rows")) {
            items(s.rows, key = { it.id }) { row ->
                ListItem(
                    overlineContent = {
                        Text(row.hexId, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
                    },
                    content = { Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Column {
                            Text(row.sourceText ?: "", maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val target = row.targetText
                            if (target == null) {
                                Text(
                                    stringResource(R.string.b2_translate_missing),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            } else {
                                Text(target, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    },
                    modifier = Modifier.clickable { vm.openEdit(row) },
                )
                HorizontalDivider(Modifier.padding(start = 16.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AxmlTab(s: TranslationUiState, vm: TranslationViewModel) {
    Column(Modifier.fillMaxSize()) {
        Text(
            stringResource(R.string.b2_translate_axml_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        when {
            s.axmlLoading -> Box(Modifier.fillMaxSize(), Alignment.Center) { LoadingIndicator() }
            s.axmlFiles.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.TopCenter) {
                Text(stringResource(R.string.b2_translate_axml_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> LazyColumn(Modifier.fillMaxSize().testTag("translate_axml")) {
                for (file in s.axmlFiles) {
                    item(key = "head:${file.entry}") {
                        Text(
                            file.entry,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                    items(file.strings, key = { "${it.entry}:${it.line}:${it.attribute}" }) { item ->
                        ListItem(
                            content = { Text(item.value, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text("${item.attribute} · ${item.line}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.clickable { vm.openAxmlEdit(item) },
                        )
                        HorizontalDivider(Modifier.padding(start = 16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalePicker(label: String, current: String, options: List<String>, onPick: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp))
        Box {
            TextButton(onClick = { expanded = true }) {
                Text(ApkTranslator.displayName(current), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Rounded.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { loc ->
                    DropdownMenuItem(
                        text = { Text(ApkTranslator.displayName(loc)) },
                        onClick = { expanded = false; onPick(loc) },
                    )
                }
            }
        }
    }
}

@Composable
private fun EditTranslationDialog(
    row: TranslationRow,
    targetLocale: String,
    onSave: (text: String, done: (String?) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(row.targetText ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.b2_translate_source_text), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(row.sourceText ?: "", style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.b2_translate_target_text) + " · " + ApkTranslator.displayName(targetLocale),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; error = null },
                    minLines = 2,
                    isError = error != null,
                    supportingText = { error?.let { Text(it) } },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
                    modifier = Modifier.fillMaxWidth().testTag("translate_edit_field"),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    onSave(text) { e -> busy = false; error = e }
                },
            ) { Text(stringResource(R.string.common_apply)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun EditAxmlDialog(
    item: AxmlString,
    onSave: (text: String, done: (String?) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(item.value) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.entry.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${item.attribute} · ${item.line}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; error = null },
                    minLines = 2,
                    isError = error != null,
                    supportingText = { error?.let { Text(it) } },
                    modifier = Modifier.fillMaxWidth().testTag("translate_axml_field"),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    onSave(text) { e -> busy = false; error = e }
                },
            ) { Text(stringResource(R.string.common_apply)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun AddLocaleDialog(onAdd: (String) -> Unit, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.b2_translate_add_locale_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.trim() },
                    label = { Text(stringResource(R.string.b2_translate_locale_code)) },
                    supportingText = { Text(stringResource(R.string.b2_translate_locale_code_hint)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
                    modifier = Modifier.fillMaxWidth().testTag("translate_locale_code"),
                )
                Row(Modifier.fillMaxWidth().heightIn(max = 160.dp)) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(ApkTranslator.COMMON_LOCALES, key = { it }) { loc ->
                            FilterChip(
                                selected = code == loc,
                                onClick = { code = loc },
                                label = { Text(ApkTranslator.displayName(loc)) },
                            )
                        }
                    }
                }
                Text(stringResource(R.string.b2_translate_new_locale_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(enabled = code.isNotBlank(), onClick = { onAdd(code) }) { Text(stringResource(R.string.common_add)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

package ir.solina.files.feature.translate

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.i18n.trPlural
import ir.solina.files.core.res.ApkTranslator
import ir.solina.files.core.res.ArscDocument
import ir.solina.files.core.res.AxmlFileStrings
import ir.solina.files.core.res.AxmlString
import ir.solina.files.core.res.AxmlStrings
import ir.solina.files.core.res.TranslationRow
import ir.solina.files.core.res.qualifiersForLocale
import ir.solina.files.core.root.RootManager
import ir.solina.files.feature.build.runBuild
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class TranslationTab {
    ARSC,
    AXML,
}

data class TranslationUiState(
    val fileName: String = "",
    val packageName: String = "",
    val loading: Boolean = true,
    val error: String? = null,
    val locales: List<String> = emptyList(),
    val sourceLocale: String = "",
    val targetLocale: String = "",
    val query: String = "",
    val onlyMissing: Boolean = false,
    val rows: List<TranslationRow> = emptyList(),
    val missingCount: Int = 0,
    val editing: TranslationRow? = null,
    val addLocaleOpen: Boolean = false,
    val tab: TranslationTab = TranslationTab.ARSC,
    val axmlLoading: Boolean = false,
    val axmlLoaded: Boolean = false,
    val axmlFiles: List<AxmlFileStrings> = emptyList(),
    val axmlEditing: AxmlString? = null,
    val dirty: Boolean = false,
    val saving: Boolean = false,
    val apkNeedsSigning: Boolean = false,
    val build: BuildRun? = null,
    val message: String? = null,
)

class TranslationViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(TranslationUiState())
    val state: StateFlow<TranslationUiState> = _state.asStateFlow()

    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var doc: ArscDocument? = null
    private var path = ""
    private var entry: String? = null
    private var rootEnabled = false
    private var listJob: Job? = null
    private var axmlJob: Job? = null
    private val changed = HashSet<Int>()
    private val axmlTexts = HashMap<String, String>()

    fun load(path: String, entry: String?, rootEnabled: Boolean) {
        val same = this.path == path && this.entry == entry
        if (same && (doc != null || _state.value.loading)) return
        this.path = path
        this.entry = entry
        this.rootEnabled = rootEnabled
        doc = null
        axmlJob?.cancel()
        changed.clear()
        axmlTexts.clear()
        _state.value = TranslationUiState(fileName = File(path).name)
        viewModelScope.launch {
            val result = runCatching {
                withContext(io) {
                    val d = if (entry != null) {
                        ArscDocument.readFromZip(File(path), entry)
                    } else if (path.endsWith(".arsc", ignoreCase = true)) {
                        ArscDocument.read(readBytes(path))
                    } else {
                        ArscDocument.readFromZip(File(path))
                    }
                    doc = d
                    (d.packageNames.firstOrNull() ?: "") to d.stringLocales()
                }
            }
            result.onSuccess { (pkg, locales) ->
                val target = locales.firstOrNull { it.isNotEmpty() } ?: ""
                _state.update { it.copy(loading = false, packageName = pkg, locales = locales, sourceLocale = "", targetLocale = target) }
                refreshRows()
            }.onFailure { e ->
                _state.update { it.copy(loading = false, error = e.message ?: tr(R.string.b2_translate_cant_read)) }
            }
        }
    }

    fun setTab(tab: TranslationTab) {
        _state.update { it.copy(tab = tab) }
        if (tab == TranslationTab.AXML) loadAxml()
    }

    fun setSource(locale: String) {
        val s = _state.value
        if (locale == s.sourceLocale) return
        val target = if (locale == s.targetLocale) s.locales.firstOrNull { it != locale } ?: s.targetLocale else s.targetLocale
        _state.update { it.copy(sourceLocale = locale, targetLocale = target) }
        refreshRows()
    }

    fun setTarget(locale: String) {
        if (locale == _state.value.targetLocale) return
        _state.update { it.copy(targetLocale = locale) }
        refreshRows()
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
        refreshRows()
    }

    fun setOnlyMissing(only: Boolean) {
        _state.update { it.copy(onlyMissing = only) }
        refreshRows()
    }

    fun openAddLocale(open: Boolean) = _state.update { it.copy(addLocaleOpen = open) }

    fun addLocale(code: String) {
        val clean = code.trim()
        if (!ApkTranslator.isValidLocale(clean)) {
            _state.update { it.copy(message = tr(R.string.b2_translate_invalid_locale)) }
            return
        }
        if (clean in _state.value.locales) {
            _state.update { it.copy(message = tr(R.string.b2_translate_locale_exists)) }
            return
        }
        _state.update { it.copy(locales = it.locales + clean, targetLocale = clean, addLocaleOpen = false) }
        refreshRows()
    }

    fun openEdit(row: TranslationRow?) = _state.update { it.copy(editing = row) }

    fun applyEdit(row: TranslationRow, text: String, onDone: (String?) -> Unit) {
        val d = doc ?: return
        if (row.sourceText == null) {
            onDone(tr(R.string.b2_translate_no_source))
            return
        }
        viewModelScope.launch {
            val result = withContext(io) {
                ApkTranslator.applyEdits(d, _state.value.targetLocale, mapOf(row.id to text))
            }
            result.failed.firstOrNull()?.let { onDone(it); return@launch }
            changed += row.id
            _state.update { it.copy(dirty = changed.isNotEmpty(), editing = null) }
            refreshRows()
            onDone(null)
        }
    }

    fun save(onSaved: () -> Unit = {}) {
        val d = doc ?: return
        if (_state.value.saving) return
        _state.update { it.copy(saving = true) }
        val e = entry
        val target = File(path)
        val plan = if (e != null || !path.endsWith(".arsc", ignoreCase = true)) {
            listOf(ArscDocument.encodeStep(e ?: ArscDocument.RESOURCES_ARSC), ArscDocument.writeStep(target))
        } else {
            listOf(ArscDocument.encodeStep(target.name), tr(R.string.build_step_write, target.name))
        }
        viewModelScope.launch {
            val result = runBuild(
                tr(R.string.b2_translate_saving),
                (e ?: target.name) + " → " + target.name,
                plan,
                publish = { run -> _state.update { it.copy(build = run) } },
                summary = { _: Unit ->
                    changed.size.coerceAtLeast(1).let { n -> trPlural(R.plurals.arsc_saved_changes, n, BuildRun.number(n)) }
                },
            ) { log ->
                withContext(io) {
                    if (e != null || !path.endsWith(".arsc", ignoreCase = true)) {
                        d.writeInto(target, e ?: ArscDocument.RESOURCES_ARSC, File(getApplication<Application>().cacheDir, "arsc"), log)
                    } else {
                        log.step(plan[0])
                        val bytes = d.encode()
                        log.info(BuildRun.size(bytes.size.toLong()))
                        log.step(plan[1])
                        writeBytes(path, bytes)
                    }
                }
            }
            result.onSuccess {
                changed.clear()
                val intoApk = path.endsWith(".apk", ignoreCase = true)
                _state.update { it.copy(saving = false, dirty = false, apkNeedsSigning = intoApk) }
                onSaved()
            }.onFailure {
                _state.update { it.copy(saving = false) }
            }
        }
    }

    fun loadAxml() {
        if (_state.value.axmlLoaded || _state.value.axmlLoading) return
        if (!path.endsWith(".apk", ignoreCase = true)) {
            _state.update { it.copy(axmlLoaded = true) }
            return
        }
        _state.update { it.copy(axmlLoading = true) }
        axmlJob?.cancel()
        val selectedPath = path
        axmlJob = viewModelScope.launch {
            val result = withContext(io) { runCatching { AxmlStrings.scan(File(selectedPath)) } }
            if (selectedPath != path) return@launch
            result.onSuccess { files ->
                axmlTexts.clear()
                for (f in files) axmlTexts[f.entry] = f.text
                _state.update { it.copy(axmlLoading = false, axmlLoaded = true, axmlFiles = files) }
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                _state.update { it.copy(axmlLoading = false, axmlLoaded = false, message = error.message ?: tr(R.string.b2_translate_cant_read)) }
            }
        }
    }

    fun openAxmlEdit(item: AxmlString?) = _state.update { it.copy(axmlEditing = item) }

    fun applyAxmlEdit(item: AxmlString, newValue: String, onDone: (String?) -> Unit) {
        val current = axmlTexts[item.entry] ?: return
        val replaced = AxmlStrings.replaceValue(current, item, newValue)
        if (replaced == null) {
            onDone(tr(R.string.arsc_invalid_value_short))
            return
        }
        viewModelScope.launch {
            val result = runBuild(
                tr(R.string.b2_translate_saving),
                item.entry,
                listOf(tr(R.string.b1_manifest_step_encode), tr(R.string.dex_step_write_apk)),
                publish = { run -> _state.update { it.copy(build = run) } },
                summary = { _: Unit -> tr(R.string.b2_translate_axml_saved, File(item.entry).name) },
            ) { log ->
                withContext(io) {
                    AxmlStrings.save(File(path), item.entry, replaced, File(getApplication<Application>().cacheDir, "axml"), log, expectedText = current)
                }
            }
            result.onSuccess {
                axmlTexts[item.entry] = replaced
                val updated = AxmlStrings.parse(item.entry, replaced)
                _state.update { s ->
                    s.copy(
                        axmlEditing = null,
                        apkNeedsSigning = true,
                        axmlFiles = s.axmlFiles.map { if (it.entry == item.entry) updated else it }.filter { it.strings.isNotEmpty() },
                    )
                }
                onDone(null)
            }.onFailure { e -> onDone(e.message ?: tr(R.string.arsc_invalid_value_short)) }
        }
    }

    fun acknowledgeSigning() = _state.update { it.copy(apkNeedsSigning = false) }

    fun closeBuild() = _state.update { it.copy(build = null) }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    val apkPath: String get() = path

    val targetQualifiers: String get() = qualifiersForLocale(_state.value.targetLocale)

    private fun refreshRows() {
        val d = doc ?: return
        val s = _state.value
        listJob?.cancel()
        listJob = viewModelScope.launch {
            val list = withContext(io) {
                if (s.sourceLocale == s.targetLocale) emptyList()
                else ApkTranslator.rows(d, s.sourceLocale, s.targetLocale, s.query, s.onlyMissing)
            }
            _state.update { it.copy(rows = list, missingCount = list.count { it.missing }) }
        }
    }

    private suspend fun readBytes(path: String): ByteArray {
        val f = File(path)
        if (f.canRead()) return f.readBytes()
        val a = (if (rootEnabled) RootManager.access() else null) ?: LocalFileAccess
        return a.openInput(a.file(path)).use { it.readBytes() }
    }

    private suspend fun writeBytes(path: String, bytes: ByteArray) {
        val f = File(path)
        val a = if (f.canWrite() || !rootEnabled) LocalFileAccess else RootManager.access() ?: LocalFileAccess
        a.openOutput(a.file(path)).use { it.write(bytes) }
    }
}

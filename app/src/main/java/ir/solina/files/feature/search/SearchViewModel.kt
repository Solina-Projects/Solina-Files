package ir.solina.files.feature.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.core.search.NameMatchMode
import ir.solina.files.core.search.SearchEngine
import ir.solina.files.core.search.SearchEvent
import ir.solina.files.core.search.SearchQuery
import ir.solina.files.core.search.SearchResult
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class TypeFilter { ALL, FILES, DIRS }

data class SearchUiState(
    val root: String = "",
    val namePattern: String = "",
    val nameMode: NameMatchMode = NameMatchMode.GLOB,
    val content: String = "",
    val contentRegex: Boolean = false,
    val persianNames: Boolean = false,
    val ignoreZwnj: Boolean = false,
    val fuzzyNames: Boolean = false,
    val caseSensitive: Boolean = false,
    val includeSubdirs: Boolean = true,
    val includeHidden: Boolean = false,
    val typeFilter: TypeFilter = TypeFilter.ALL,
    /** Batch A1: also look inside archives (ZIP/7z/TAR/…). */
    val searchArchives: Boolean = false,
    val running: Boolean = false,
    val scanned: Int = 0,
    val results: List<SearchResult> = emptyList(),
    val finished: Boolean = false,
    val stoppedEarly: Boolean = false,
    val failed: Boolean = false,
)

class SearchViewModel : ViewModel() {

    private val _state = MutableStateFlow(SearchUiState())
    val state: StateFlow<SearchUiState> = _state.asStateFlow()

    private var job: Job? = null

    fun initRoot(root: String) {
        if (_state.value.root.isEmpty()) _state.update { it.copy(root = root) }
    }

    fun setNamePattern(v: String) = _state.update { it.copy(namePattern = v) }
    fun setNameMode(v: NameMatchMode) = _state.update { it.copy(nameMode = v) }
    fun setContent(v: String) = _state.update { it.copy(content = v) }
    fun setContentRegex(v: Boolean) = _state.update { it.copy(contentRegex = v) }
    fun setPersianNames(v: Boolean) = _state.update { it.copy(persianNames = v) }
    fun setIgnoreZwnj(v: Boolean) = _state.update { it.copy(ignoreZwnj = v) }
    fun setFuzzyNames(v: Boolean) = _state.update { it.copy(fuzzyNames = v) }
    fun setCaseSensitive(v: Boolean) = _state.update { it.copy(caseSensitive = v) }
    fun setIncludeSubdirs(v: Boolean) = _state.update { it.copy(includeSubdirs = v) }
    fun setIncludeHidden(v: Boolean) = _state.update { it.copy(includeHidden = v) }
    fun setTypeFilter(v: TypeFilter) = _state.update { it.copy(typeFilter = v) }
    fun setSearchArchives(v: Boolean) = _state.update { it.copy(searchArchives = v) }

    fun start() {
        val s = _state.value
        if (s.root.isEmpty()) return
        job?.cancel()
        val query = SearchQuery(
            root = s.root,
            namePattern = s.namePattern.trim(),
            nameMode = s.nameMode,
            persianNames = s.persianNames,
            ignoreZwnj = s.ignoreZwnj,
            fuzzyNames = s.fuzzyNames,
            caseSensitive = s.caseSensitive,
            includeSubdirs = s.includeSubdirs,
            includeHidden = s.includeHidden,
            onlyFiles = s.typeFilter == TypeFilter.FILES,
            onlyDirs = s.typeFilter == TypeFilter.DIRS,
            content = s.content,
            contentRegex = s.contentRegex,
            searchArchives = s.searchArchives,
        )
        _state.update { it.copy(running = true, results = emptyList(), scanned = 0, finished = false, stoppedEarly = false, failed = false) }
        job = viewModelScope.launch {
            val acc = ArrayList<SearchResult>()
            SearchEngine.search(query).catch { error ->
                // Keep already delivered results, but never mark a failed cursor
                // as an empty or complete search. Cancellation is not failure.
                if (error !is IOException && error !is SecurityException) throw error
                _state.update { it.copy(results = acc.toList(), running = false, finished = true, failed = true) }
            }.collect { event ->
                when (event) {
                    is SearchEvent.Progress -> _state.update { it.copy(scanned = event.scanned) }
                    is SearchEvent.Found -> {
                        acc.add(event.result)
                        if (acc.size <= 20 || acc.size % 20 == 0) {
                            _state.update { it.copy(results = acc.toList()) }
                        }
                    }
                    is SearchEvent.Finished -> _state.update {
                        it.copy(results = acc.toList(), running = false, finished = true, stoppedEarly = event.stoppedEarly)
                    }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        _state.update { it.copy(running = false, finished = true) }
    }

    override fun onCleared() {
        job?.cancel()
    }
}

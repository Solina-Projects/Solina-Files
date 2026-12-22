// Batch C, gap 28 — downloads list ViewModel.
package ir.solina.files.feature.download

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.download.DownloadEngine
import ir.solina.files.core.download.DownloadItem
import ir.solina.files.core.i18n.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DownloadsViewModel(app: Application) : AndroidViewModel(app) {

    val items: StateFlow<List<DownloadItem>> = DownloadEngine.items

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    init {
        DownloadEngine.init(app)
        if (!DownloadEngine.storageReady) _message.value = tr(R.string.c2_dl_storage_error)
    }

    fun add(url: String) {
        val clean = url.trim()
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
            _message.value = tr(R.string.c2_dl_bad_url)
            return
        }
        val item = DownloadEngine.enqueue(getApplication(), clean)
        _message.value = when {
            !DownloadEngine.storageReady -> tr(R.string.c2_dl_storage_error)
            item == null -> tr(R.string.c2_dl_bad_url)
            else -> tr(R.string.c2_dl_started)
        }
    }

    fun cancel(item: DownloadItem) = DownloadEngine.cancel(item)

    fun retry(item: DownloadItem) {
        _message.value = null
        DownloadEngine.retry(item)
    }

    fun restart(item: DownloadItem) {
        _message.value = null
        DownloadEngine.restart(item)
    }

    fun remove(item: DownloadItem) {
        DownloadEngine.remove(getApplication(), item)
    }

    fun clearMessage() {
        _message.value = null
    }
}

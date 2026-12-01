// Batch C, gap 28 — in-app browser history (SharedPreferences JSON).
package ir.solina.files.feature.browser

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

class BrowserViewModel(app: Application) : AndroidViewModel(app) {

    data class HistoryEntry(val url: String, val title: String, val time: Long)

    private val prefs = app.getSharedPreferences("c2_browser", Context.MODE_PRIVATE)

    private val _history = MutableStateFlow<List<HistoryEntry>>(loadHistory())
    val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    fun addHistory(url: String, title: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        _history.update { list ->
            val next = (listOf(HistoryEntry(url, title.ifBlank { url }, System.currentTimeMillis())) + list)
                .distinctBy { it.url }
                .take(MAX_HISTORY)
            persist(next)
            next
        }
    }

    fun clearHistory() {
        _history.value = emptyList()
        prefs.edit().remove(KEY_HISTORY).apply()
    }

    private fun loadHistory(): List<HistoryEntry> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val out = ArrayList<HistoryEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                out += HistoryEntry(
                    url = obj.optString("url"),
                    title = obj.optString("title"),
                    time = obj.optLong("time"),
                )
            }
            out.filter { it.url.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    private fun persist(list: List<HistoryEntry>) {
        runCatching {
            val array = JSONArray()
            for (entry in list) {
                val obj = JSONObject()
                obj.put("url", entry.url)
                obj.put("title", entry.title)
                obj.put("time", entry.time)
                array.put(obj)
            }
            prefs.edit().putString(KEY_HISTORY, array.toString()).apply()
        }
    }

    private companion object {
        const val KEY_HISTORY = "history"
        const val MAX_HISTORY = 100
    }
}

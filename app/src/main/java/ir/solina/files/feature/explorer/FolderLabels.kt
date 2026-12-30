package ir.solina.files.feature.explorer

import android.content.Context
import android.content.SharedPreferences
import ir.solina.files.core.util.FileKind
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object FolderLabels {
    private lateinit var preferences: SharedPreferences
    private val data = MutableStateFlow<Map<String, FileKind>>(emptyMap())
    val labels = data.asStateFlow()
    val choices = listOf(FileKind.IMAGE, FileKind.AUDIO, FileKind.VIDEO, FileKind.CODE, FileKind.DOCUMENT)

    private var loaded = false

    fun init(context: Context) {
        preferences = context.getSharedPreferences("folder_labels", Context.MODE_PRIVATE)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { load() }
    }

    @Synchronized
    private fun load() {
        if (loaded) return
        data.value = preferences.all.mapNotNull { (path, name) ->
            choices.find { it.name == name }?.let { path to it }
        }.toMap()
        loaded = true
    }

    @Synchronized
    fun set(path: String, kind: FileKind?) {
        load()
        val updated = data.value.toMutableMap()
        if (kind == null) updated.remove(path) else updated[path] = kind
        preferences.edit().putString(path, kind?.name).apply()
        data.value = updated
    }

    @Synchronized
    fun rename(old: String, new: String) {
        load()
        if (old == new) return
        val changed = data.value.filterKeys { it == old || it.startsWith("$old/") }
        if (changed.isEmpty()) return
        val updated = data.value.toMutableMap()
        val editor = preferences.edit()
        changed.forEach { (key, kind) ->
            updated.remove(key)
            val target = new + key.removePrefix(old)
            updated[target] = kind
            editor.remove(key).putString(target, kind.name)
        }
        editor.apply()
        data.value = updated
    }
}

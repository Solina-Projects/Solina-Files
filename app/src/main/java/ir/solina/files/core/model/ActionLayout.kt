package ir.solina.files.core.model

import androidx.annotation.StringRes
import ir.solina.files.R

enum class BrowseAction(@StringRes val label: Int) {
    BACK(R.string.model_browse_back),
    FORWARD(R.string.model_browse_forward),
    NEW(R.string.model_browse_new),
    PASTE(R.string.model_browse_paste),
    SWAP(R.string.model_browse_swap),
    UP(R.string.model_browse_up),
    HOME(R.string.model_browse_home),
    REFRESH(R.string.model_browse_refresh),
    BOOKMARKS(R.string.model_browse_bookmarks),
    BOOKMARK_FOLDER(R.string.model_browse_bookmark_folder),
    SELECT_ALL(R.string.model_browse_select_all),
    RUN_PROJECT(R.string.model_browse_run_project),
    TERMINAL(R.string.model_browse_terminal),
    FILTER(R.string.model_browse_filter),
    SEARCH(R.string.model_browse_search),
    SORT(R.string.model_browse_sort),
    JUMP(R.string.model_browse_jump),
    HIDDEN_FILES(R.string.model_browse_hidden_files),
    VIEW_LAYOUT(R.string.settings_entry_view_mode),
    PANE_MODE(R.string.settings_two_panes),
    ORIENTATION(R.string.model_browse_orientation),
    SWAP_PANES(R.string.model_browse_swap_panes),
}

enum class SelectionAction(@StringRes val label: Int, val asks: Boolean = false) {
    COPY(R.string.model_selection_copy),
    MOVE(R.string.model_selection_move),
    DELETE(R.string.model_selection_delete),
    RENAME(R.string.model_selection_rename),
    BATCH_RENAME(R.string.model_selection_batch_rename, asks = true),
    COPY_CLIPBOARD(R.string.model_selection_copy_clipboard),
    CUT_CLIPBOARD(R.string.model_selection_cut_clipboard),
    COMPRESS(R.string.model_selection_compress, asks = true),
    MERGE(R.string.model_selection_merge, asks = true),
    COMPARE(R.string.model_selection_compare, asks = true),
    SMALI_TO_DEX(R.string.model_smali_to_dex),
    JAR_TO_DEX(R.string.model_jar_to_dex),
    BOOKMARK(R.string.model_add_bookmark),
    LINKS(R.string.model_selection_links, asks = true),
    VAULT(R.string.model_move_to_vault),
    RESTORE(R.string.model_restore),
    SHARE(R.string.model_selection_share),
    PROPERTIES(R.string.model_selection_properties),
    SELECT_ALL(R.string.model_browse_select_all),
    INVERT(R.string.model_selection_invert),
}

enum class SheetGroup(@StringRes val title: Int) {
    OPEN(R.string.model_group_open),
    TOOLS(R.string.model_group_tools),
    ORGANIZE(R.string.model_group_organize),
}

enum class SheetAction(@StringRes val label: Int, val group: SheetGroup) {
    OPEN(R.string.model_sheet_open, SheetGroup.OPEN),
    OPEN_WITH(R.string.model_sheet_open_with, SheetGroup.OPEN),
    SHARE(R.string.model_selection_share, SheetGroup.ORGANIZE),
    RENAME(R.string.model_selection_rename, SheetGroup.ORGANIZE),
    OPEN_AS_TEXT(R.string.model_sheet_open_as_text, SheetGroup.OPEN),
    HEX(R.string.model_sheet_hex, SheetGroup.OPEN),
    VIEW(R.string.model_sheet_view, SheetGroup.OPEN),
    APK_INFO(R.string.model_sheet_apk_info, SheetGroup.OPEN),
    EXTRACT(R.string.model_sheet_extract, SheetGroup.TOOLS),
    COMPRESS(R.string.model_sheet_compress, SheetGroup.TOOLS),
    SIGN_APK(R.string.model_sheet_sign_apk, SheetGroup.TOOLS),
    SMALI_TO_DEX(R.string.model_smali_to_dex, SheetGroup.TOOLS),
    JAR_TO_DEX(R.string.model_jar_to_dex, SheetGroup.TOOLS),
    CHECKSUM(R.string.model_sheet_checksum, SheetGroup.TOOLS),
    SPLIT(R.string.model_sheet_split, SheetGroup.TOOLS),
    CIPHER(R.string.model_sheet_cipher, SheetGroup.TOOLS),
    SELECT(R.string.model_sheet_select, SheetGroup.ORGANIZE),
    BOOKMARK(R.string.model_add_bookmark, SheetGroup.ORGANIZE),
    LINK(R.string.model_sheet_link, SheetGroup.ORGANIZE),
    VAULT(R.string.model_move_to_vault, SheetGroup.ORGANIZE),
    RESTORE(R.string.model_restore, SheetGroup.ORGANIZE),
    PROPERTIES(R.string.model_selection_properties, SheetGroup.ORGANIZE),
}

data class BrowseContext(val clipboard: Boolean, val termux: Boolean, val project: Boolean)

data class SelectionContext(
    val count: Int,
    val files: Int,
    val dual: Boolean,
    val remote: Boolean,
    val smaliFolder: Boolean,
    val jarFile: Boolean,
    val vault: Boolean = false,
)

data class SheetContext(
    val file: Boolean,
    val local: Boolean,
    val textEditable: Boolean,
    val archiveViewable: Boolean,
    val extractable: Boolean,
    val apk: Boolean,
    val jar: Boolean,
    val smaliFolder: Boolean,
    val symlink: Boolean,
    val vault: Boolean = false,
)

@get:StringRes
val BrowseAction.hint: Int?
    get() = when (this) {
        BrowseAction.PASTE -> R.string.model_hint_after_copy
        BrowseAction.RUN_PROJECT -> R.string.model_hint_project
        BrowseAction.TERMINAL -> R.string.model_hint_terminal
        else -> null
    }

@get:StringRes
val SelectionAction.hint: Int?
    get() = when (this) {
        SelectionAction.RENAME -> R.string.model_hint_one_item
        SelectionAction.COPY_CLIPBOARD, SelectionAction.CUT_CLIPBOARD -> R.string.model_hint_two_panes
        SelectionAction.MERGE -> R.string.model_hint_two_files
        SelectionAction.COMPARE -> R.string.model_hint_exactly_two
        SelectionAction.SMALI_TO_DEX -> R.string.model_hint_smali_folder
        SelectionAction.JAR_TO_DEX -> R.string.model_hint_jar_file
        SelectionAction.BATCH_RENAME, SelectionAction.COMPRESS, SelectionAction.LINKS, SelectionAction.SHARE,
        SelectionAction.PROPERTIES, SelectionAction.VAULT -> R.string.model_hint_local_folders
        SelectionAction.RESTORE -> R.string.model_hint_in_vault
        else -> null
    }

@get:StringRes
val SheetAction.hint: Int?
    get() = when (this) {
        SheetAction.OPEN_WITH, SheetAction.SHARE, SheetAction.HEX, SheetAction.CHECKSUM -> R.string.model_hint_files
        SheetAction.OPEN_AS_TEXT -> R.string.model_hint_not_text
        SheetAction.VIEW -> R.string.model_hint_archives
        SheetAction.APK_INFO -> R.string.model_hint_apks
        SheetAction.EXTRACT -> R.string.model_hint_local_archives
        SheetAction.COMPRESS, SheetAction.BOOKMARK, SheetAction.LINK, SheetAction.PROPERTIES -> R.string.model_hint_local_items
        SheetAction.SIGN_APK -> R.string.model_hint_local_apks
        SheetAction.SMALI_TO_DEX -> R.string.model_hint_local_smali
        SheetAction.JAR_TO_DEX -> R.string.model_hint_local_jars
        SheetAction.SPLIT, SheetAction.CIPHER -> R.string.model_hint_local_files
        SheetAction.VAULT -> R.string.model_hint_local_not_links
        SheetAction.RESTORE -> R.string.model_hint_in_vault
        else -> null
    }

fun <T : Enum<T>> Zoned<T>.spilledBy(item: T, after: Zoned<T>): List<T> =
    zones.firstOrNull().orEmpty().filter { it != item && after.zoneOf(it) > 0 }

fun BrowseAction.available(c: BrowseContext): Boolean = when (this) {
    BrowseAction.PASTE -> c.clipboard
    BrowseAction.TERMINAL -> c.termux
    BrowseAction.RUN_PROJECT -> c.project
    else -> true
}

fun SelectionAction.available(c: SelectionContext): Boolean = when (this) {
    SelectionAction.COPY, SelectionAction.MOVE, SelectionAction.DELETE, SelectionAction.BOOKMARK,
    SelectionAction.SELECT_ALL, SelectionAction.INVERT -> true
    SelectionAction.RENAME -> c.count == 1
    SelectionAction.BATCH_RENAME, SelectionAction.COMPRESS, SelectionAction.LINKS, SelectionAction.SHARE,
    SelectionAction.PROPERTIES -> !c.remote
    SelectionAction.COPY_CLIPBOARD, SelectionAction.CUT_CLIPBOARD -> c.dual
    SelectionAction.MERGE -> !c.remote && c.files >= 2
    SelectionAction.COMPARE -> !c.remote && c.count == 2 && c.files == 2
    SelectionAction.SMALI_TO_DEX -> !c.remote && c.count == 1 && c.smaliFolder
    SelectionAction.JAR_TO_DEX -> !c.remote && c.count == 1 && c.jarFile
    SelectionAction.VAULT -> !c.remote
    SelectionAction.RESTORE -> c.vault
}

fun SheetAction.available(c: SheetContext): Boolean = when (this) {
    SheetAction.OPEN, SheetAction.RENAME, SheetAction.SELECT -> true
    SheetAction.OPEN_WITH, SheetAction.SHARE, SheetAction.HEX, SheetAction.CHECKSUM -> c.file
    SheetAction.OPEN_AS_TEXT -> c.file && !c.textEditable
    SheetAction.VIEW -> c.file && c.archiveViewable
    SheetAction.APK_INFO -> c.apk
    SheetAction.EXTRACT -> c.local && c.file && c.extractable
    SheetAction.COMPRESS, SheetAction.BOOKMARK, SheetAction.LINK, SheetAction.PROPERTIES -> c.local
    SheetAction.SIGN_APK -> c.local && c.apk
    SheetAction.SMALI_TO_DEX -> c.local && !c.file && c.smaliFolder
    SheetAction.JAR_TO_DEX -> c.local && c.file && c.jar
    SheetAction.SPLIT, SheetAction.CIPHER -> c.local && c.file && !c.symlink
    SheetAction.VAULT -> c.local && !c.symlink
    SheetAction.RESTORE -> c.vault
}

sealed interface ZoneSlot<out T> {
    data class Header(val zone: Int) : ZoneSlot<Nothing>
    data class Item<T>(val value: T, val zone: Int) : ZoneSlot<T>
}

data class Zoned<T : Enum<T>>(val zones: List<List<T>>) {

    fun zoneOf(item: T): Int = zones.indexOfFirst { item in it }

    fun encode(): String = zones.joinToString(";") { zone -> zone.joinToString(",") { it.name } }

    fun flat(): List<ZoneSlot<T>> = buildList {
        zones.forEachIndexed { i, zone ->
            add(ZoneSlot.Header(i))
            zone.forEach { add(ZoneSlot.Item(it, i)) }
        }
    }

    fun moveTo(item: T, zone: Int, index: Int, caps: List<Int>): Zoned<T> {
        val lists = zones.map { it.toMutableList() }
        lists.forEach { it.remove(item) }
        val z = zone.coerceIn(0, lists.lastIndex)
        lists[z].add(index.coerceIn(0, lists[z].size), item)
        return Zoned(spill(lists, caps, item))
    }

    fun dropAt(item: T, flatIndex: Int, caps: List<Int>): Zoned<T> {
        val rest = flat().filterNot { it is ZoneSlot.Item && it.value == item }.toMutableList()
        rest.add(flatIndex.coerceIn(1, rest.size), ZoneSlot.Item(item, -1))
        val lists = List(zones.size) { mutableListOf<T>() }
        var current = 0
        for (slot in rest) {
            when (slot) {
                is ZoneSlot.Header -> current = slot.zone
                is ZoneSlot.Item -> lists[current] += slot.value
            }
        }
        return Zoned(spill(lists, caps, item))
    }

    companion object {

        fun <T : Enum<T>> decode(text: String?, all: List<T>, defaults: Zoned<T>, caps: List<Int>): Zoned<T> {
            if (text.isNullOrBlank()) return defaults
            val byName = all.associateBy { it.name }
            val seen = HashSet<T>()
            val parts = text.split(';')
            val lists = List(defaults.zones.size) { i ->
                val part = parts.getOrNull(i).orEmpty()
                part.split(',').mapNotNull { byName[it.trim()] }.filter { seen.add(it) }.toMutableList()
            }
            for (item in all) {
                if (item !in seen) {
                    val home = defaults.zoneOf(item).takeIf { it >= 0 }?.coerceAtLeast(1)?.coerceAtMost(lists.lastIndex) ?: lists.lastIndex
                    lists[home] += item
                }
            }
            return Zoned(spill(lists, caps, null))
        }

        private fun <T> spill(lists: List<MutableList<T>>, caps: List<Int>, keep: T?): List<List<T>> {
            for (z in 0 until lists.lastIndex) {
                val cap = caps.getOrElse(z) { Int.MAX_VALUE }
                while (lists[z].size > cap) {
                    val zone = lists[z]
                    val victim = if (zone.last() == keep && zone.size >= 2) zone.removeAt(zone.lastIndex - 1) else zone.removeAt(zone.lastIndex)
                    lists[z + 1].add(0, victim)
                }
            }
            return lists.map { it.toList() }
        }
    }
}

enum class FloatingAction(@StringRes val label: Int) {
    CREATE(R.string.model_browse_new),
    PANE_MODE(R.string.settings_two_panes),
    ORIENTATION(R.string.model_browse_orientation),
    VIEW_LAYOUT(R.string.settings_entry_view_mode),
    HOME(R.string.model_browse_home),
    REFRESH(R.string.model_browse_refresh),
    SWAP_PANES(R.string.model_browse_swap_panes),
    BOOKMARKS(R.string.model_browse_bookmarks),
}

/**
 * Actions that moved elsewhere (path header / mode bar) and are no longer
 * drawn as floating buttons. Settings and the explorer both skip them.
 */
val FloatingAction.retired: Boolean
    get() = this == FloatingAction.VIEW_LAYOUT || this == FloatingAction.PANE_MODE

data class ActionLayout(
    val browse: Zoned<BrowseAction> = DEFAULT_BROWSE,
    val selection: Zoned<SelectionAction> = DEFAULT_SELECTION,
    val sheet: Zoned<SheetAction> = DEFAULT_SHEET,
    val floating: Zoned<FloatingAction> = DEFAULT_FLOATING,
) {

    fun encode(): String = "b=${browse.encode()}|s=${selection.encode()}|q=${sheet.encode()}|f=${floating.encode()}"

    companion object {
        const val BROWSE_SLOTS = 6
        const val SELECTION_SLOTS = 5
        const val QUICK_SLOTS = 4

        val BROWSE_CAPS = listOf(BROWSE_SLOTS, Int.MAX_VALUE, Int.MAX_VALUE)
        val SELECTION_CAPS = listOf(SELECTION_SLOTS, Int.MAX_VALUE, Int.MAX_VALUE)
        val SHEET_CAPS = listOf(QUICK_SLOTS, Int.MAX_VALUE, Int.MAX_VALUE)
        val FLOATING_CAPS = listOf(6, Int.MAX_VALUE, Int.MAX_VALUE)

        val DEFAULT_BROWSE = Zoned(
            listOf(
                listOf(BrowseAction.BACK, BrowseAction.FORWARD, BrowseAction.PASTE),
                listOf(
                    BrowseAction.NEW, BrowseAction.HOME, BrowseAction.REFRESH, BrowseAction.BOOKMARKS,
                    BrowseAction.BOOKMARK_FOLDER, BrowseAction.ORIENTATION, BrowseAction.SWAP_PANES,
                    BrowseAction.RUN_PROJECT, BrowseAction.TERMINAL,
                ),
                listOf(BrowseAction.FILTER, BrowseAction.SEARCH, BrowseAction.SORT, BrowseAction.JUMP, BrowseAction.HIDDEN_FILES),
            ),
        )

        val DEFAULT_SELECTION = Zoned(
            listOf(
                listOf(SelectionAction.COPY, SelectionAction.MOVE, SelectionAction.DELETE, SelectionAction.RESTORE),
                listOf(
                    SelectionAction.RENAME, SelectionAction.BATCH_RENAME, SelectionAction.COPY_CLIPBOARD, SelectionAction.CUT_CLIPBOARD,
                    SelectionAction.COMPRESS, SelectionAction.MERGE, SelectionAction.COMPARE, SelectionAction.SMALI_TO_DEX,
                    SelectionAction.JAR_TO_DEX, SelectionAction.BOOKMARK, SelectionAction.LINKS, SelectionAction.VAULT, SelectionAction.SHARE,
                    SelectionAction.PROPERTIES, SelectionAction.SELECT_ALL, SelectionAction.INVERT,
                ),
                emptyList(),
            ),
        )

        val DEFAULT_FLOATING = Zoned<FloatingAction>(
            listOf(
                listOf(FloatingAction.VIEW_LAYOUT, FloatingAction.ORIENTATION, FloatingAction.SWAP_PANES, FloatingAction.CREATE),
                listOf(FloatingAction.HOME, FloatingAction.REFRESH, FloatingAction.BOOKMARKS),
                emptyList(),
            ),
        )

        val DEFAULT_SHEET = Zoned(
            listOf(
                listOf(SheetAction.OPEN, SheetAction.OPEN_WITH, SheetAction.SHARE, SheetAction.RENAME),
                listOf(
                    SheetAction.RESTORE, SheetAction.OPEN_AS_TEXT, SheetAction.HEX, SheetAction.VIEW, SheetAction.APK_INFO, SheetAction.EXTRACT,
                    SheetAction.COMPRESS, SheetAction.SIGN_APK, SheetAction.SMALI_TO_DEX, SheetAction.JAR_TO_DEX, SheetAction.CHECKSUM,
                    SheetAction.SPLIT, SheetAction.CIPHER, SheetAction.SELECT, SheetAction.BOOKMARK,
                    SheetAction.LINK, SheetAction.VAULT, SheetAction.PROPERTIES,
                ),
                emptyList(),
            ),
        )

        fun decode(text: String?): ActionLayout {
            if (text.isNullOrBlank()) return ActionLayout()
            val parts = text.split('|').mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
            }.toMap()
            val floatingText = parts["f"]
            val floating = if (floatingText.isNullOrBlank() || floatingText.split(';').all { it.isBlank() }) {
                DEFAULT_FLOATING
            } else {
                Zoned.decode<FloatingAction>(floatingText, FloatingAction.entries, DEFAULT_FLOATING, FLOATING_CAPS)
            }
            return ActionLayout(
                browse = Zoned.decode(parts["b"], BrowseAction.entries, DEFAULT_BROWSE, BROWSE_CAPS),
                selection = Zoned.decode(parts["s"], SelectionAction.entries, DEFAULT_SELECTION, SELECTION_CAPS),
                sheet = Zoned.decode(parts["q"], SheetAction.entries, DEFAULT_SHEET, SHEET_CAPS),
                floating = floating,
            )
        }
    }
}

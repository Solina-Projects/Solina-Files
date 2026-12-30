package ir.solina.files.core.model

import androidx.annotation.StringRes
import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.nativebridge.NativeBridge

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
    ActionLayoutNative.spilledBy(this, item, after)
        ?: zones.firstOrNull().orEmpty().filter { it != item && after.zoneOfJvm(it) > 0 }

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

    // Every operation tries the Rust engine (tool op 99) first and falls
    // back to the JVM body below on any mismatch, so behaviour is unchanged
    // when native tooling is off or unavailable.
    fun zoneOf(item: T): Int = ActionLayoutNative.zoneOf(this, item) ?: zoneOfJvm(item)

    internal fun zoneOfJvm(item: T): Int = zones.indexOfFirst { item in it }

    fun encode(): String = ActionLayoutNative.encode(this)
        ?: zones.joinToString(";") { zone -> zone.joinToString(",") { it.name } }

    internal fun encodeJvm(): String =
        zones.joinToString(";") { zone -> zone.joinToString(",") { it.name } }

    fun flat(): List<ZoneSlot<T>> = ActionLayoutNative.flat(this) ?: buildList {
        zones.forEachIndexed { i, zone ->
            add(ZoneSlot.Header(i))
            zone.forEach { add(ZoneSlot.Item(it, i)) }
        }
    }

    fun moveTo(item: T, zone: Int, index: Int, caps: List<Int>): Zoned<T> =
        ActionLayoutNative.moveTo(this, item, zone, index, caps) ?: moveToJvm(item, zone, index, caps)

    private fun moveToJvm(item: T, zone: Int, index: Int, caps: List<Int>): Zoned<T> {
        val lists = zones.map { it.toMutableList() }
        lists.forEach { it.remove(item) }
        val z = zone.coerceIn(0, lists.lastIndex)
        lists[z].add(index.coerceIn(0, lists[z].size), item)
        return Zoned(spill(lists, caps, item))
    }

    fun dropAt(item: T, flatIndex: Int, caps: List<Int>): Zoned<T> =
        ActionLayoutNative.dropAt(this, item, flatIndex, caps) ?: dropAtJvm(item, flatIndex, caps)

    private fun dropAtJvm(item: T, flatIndex: Int, caps: List<Int>): Zoned<T> {
        val rest = flatJvm().filterNot { it is ZoneSlot.Item && it.value == item }.toMutableList()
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

    private fun flatJvm(): List<ZoneSlot<T>> = buildList {
        zones.forEachIndexed { i, zone ->
            add(ZoneSlot.Header(i))
            zone.forEach { add(ZoneSlot.Item(it, i)) }
        }
    }

    companion object {

        fun <T : Enum<T>> decode(text: String?, all: List<T>, defaults: Zoned<T>, caps: List<Int>): Zoned<T> =
            ActionLayoutNative.decode(text, all, defaults, caps) ?: decodeJvm(text, all, defaults, caps)

        internal fun <T : Enum<T>> decodeJvm(text: String?, all: List<T>, defaults: Zoned<T>, caps: List<Int>): Zoned<T> {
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

    fun encode(): String = ActionLayoutNative.encodeLayout(this)
        ?: "b=${browse.encodeJvm()}|s=${selection.encodeJvm()}|q=${sheet.encodeJvm()}|f=${floating.encodeJvm()}"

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
                listOf(FloatingAction.CREATE),
                listOf(FloatingAction.HOME, FloatingAction.REFRESH, FloatingAction.BOOKMARKS, FloatingAction.ORIENTATION, FloatingAction.SWAP_PANES, FloatingAction.VIEW_LAYOUT),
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

        fun decode(text: String?): ActionLayout =
            ActionLayoutNative.decodeLayout(text) ?: decodeJvm(text)

        private fun decodeJvm(text: String?): ActionLayout {
            if (text.isNullOrBlank()) return ActionLayout()
            val parts = text.split('|').mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
            }.toMap()
            val floatingText = parts["f"]
            val floating = if (floatingText.isNullOrBlank() || floatingText.split(';').all { it.isBlank() }) {
                DEFAULT_FLOATING
            } else {
                Zoned.decodeJvm<FloatingAction>(floatingText, FloatingAction.entries, DEFAULT_FLOATING, FLOATING_CAPS)
            }
            return ActionLayout(
                browse = Zoned.decodeJvm(parts["b"], BrowseAction.entries, DEFAULT_BROWSE, BROWSE_CAPS),
                selection = Zoned.decodeJvm(parts["s"], SelectionAction.entries, DEFAULT_SELECTION, SELECTION_CAPS),
                sheet = Zoned.decodeJvm(parts["q"], SheetAction.entries, DEFAULT_SHEET, SHEET_CAPS),
                floating = floating,
            )
        }
    }
}

/**
 * Rust zoned-layout engine (tool op 99, native/src/action_layout.rs).
 * Enum values cross as ordinal indices; names, defaults and caps are
 * supplied from here so the layout tables have a single source. Every
 * function returns null on any mismatch and the caller runs the original
 * JVM body, so behaviour (including its exceptions for empty zone lists
 * and negative caps) is unchanged when native tooling is off.
 *
 * Single-action availability stays in the Kotlin `available()` branches:
 * a JNI call per row would cost more than the when. The mask functions
 * below evaluate a whole enum in one call for list rendering; Rust
 * verifies the supplied names against its tables before answering, so a
 * reordered enum falls back instead of mislabelling actions.
 */
internal object ActionLayoutNative {

    private const val OP = ir.solina.files.core.nativebridge.NativeTooling.ACTION_LAYOUT
    private const val MAX_PACKET = 4 * 1024 * 1024
    private const val MAX_TEXT = 262_144

    private class BadPacket : Exception()

    private class Writer {
        val buffer = java.io.ByteArrayOutputStream()
        val out = java.io.DataOutputStream(buffer)
        fun byte(value: Int) = out.writeByte(value)
        fun short(value: Int) = out.writeShort(value)
        fun int(value: Int) = out.writeInt(value)
        fun text(value: String) {
            out.writeInt(value.length)
            out.writeChars(value)
        }
        fun <T : Enum<T>> names(entries: List<T>) {
            short(entries.size)
            entries.forEach { text(it.name) }
        }
        fun <T : Enum<T>> zoned(zoned: Zoned<T>) {
            short(zoned.zones.size)
            for (zone in zoned.zones) {
                short(zone.size)
                zone.forEach { short(it.ordinal) }
            }
        }
        fun caps(caps: List<Int>) {
            short(caps.size)
            caps.forEach { out.writeInt(it) }
        }
        fun bytes(): ByteArray = buffer.toByteArray()
    }

    private class Reader(bytes: ByteArray) {
        val input = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
        fun available(): Int = input.available()
        fun byte(): Int = input.readUnsignedByte()
        fun short(): Int = input.readUnsignedShort()
        fun int(): Int = input.readInt()
        fun text(): String {
            val length = input.readInt()
            if (length < 0 || length > MAX_TEXT || length > input.available() / 2) throw BadPacket()
            val chars = CharArray(length)
            for (i in chars.indices) chars[i] = input.readChar()
            return String(chars)
        }
        fun <T : Enum<T>> zoned(entries: List<T>, expectedZones: Int): Zoned<T> {
            if (short() != expectedZones) throw BadPacket()
            return Zoned(List(expectedZones) {
                val count = short()
                if (count > 4096) throw BadPacket()
                List(count) { entries.getOrNull(short()) ?: throw BadPacket() }
            })
        }
    }

    private fun call(writer: Writer): ByteArray? {
        val packet = writer.bytes()
        if (packet.size > MAX_PACKET) return null
        return NativeBridge.tryToolBytes(OP, packet)
    }

    private fun <R> parse(bytes: ByteArray?, block: (Reader) -> R): R? {
        if (bytes == null) return null
        val reader = Reader(bytes)
        return try {
            val value = block(reader)
            if (reader.available() != 0) null else value
        } catch (e: Exception) {
            null
        }
    }

    private fun <T : Enum<T>> entriesOf(item: T): List<T>? {
        val constants = item.javaClass.enumConstants ?: return null
        val entries = constants.toList()
        return if (entries.getOrNull(item.ordinal) == item) entries else null
    }

    private fun <T : Enum<T>> entriesOf(zoned: Zoned<T>): List<T>? =
        zoned.zones.firstNotNullOfOrNull { it.firstOrNull() }?.let { entriesOf(it) }

    private fun fits(zoned: Zoned<*>): Boolean =
        zoned.zones.size <= 64 && zoned.zones.all { it.size <= 4096 } &&
            zoned.zones.sumOf { it.size } <= 4096

    private fun <T : Enum<T>> complete(zoned: Zoned<T>, entries: List<T>): Boolean =
        zoned.zones.flatten().map { it.ordinal }.sorted() == entries.indices.toList()

    fun <T : Enum<T>> zoneOf(zoned: Zoned<T>, item: T): Int? {
        if (!BuildConfig.NATIVE_TOOLING || !fits(zoned)) return null
        val entries = entriesOf(item) ?: return null
        val writer = Writer()
        writer.byte(3)
        writer.short(entries.size)
        writer.zoned(zoned)
        writer.short(item.ordinal)
        return parse(call(writer)) { reader ->
            val zone = reader.int()
            if (zone < -1 || zone >= zoned.zones.size) throw BadPacket()
            zone
        }
    }

    fun <T : Enum<T>> encode(zoned: Zoned<T>): String? {
        if (!BuildConfig.NATIVE_TOOLING || !fits(zoned)) return null
        val entries = entriesOf(zoned) ?: return null
        val writer = Writer()
        writer.byte(5)
        writer.names(entries)
        writer.zoned(zoned)
        return parse(call(writer)) { it.text() }
    }

    fun <T : Enum<T>> flat(zoned: Zoned<T>): List<ZoneSlot<T>>? {
        if (!BuildConfig.NATIVE_TOOLING || !fits(zoned)) return null
        val entries = entriesOf(zoned) ?: return null
        val writer = Writer()
        writer.byte(2)
        writer.short(entries.size)
        writer.zoned(zoned)
        return parse(call(writer)) { reader ->
            val count = reader.short()
            if (count != zoned.zones.size + zoned.zones.sumOf { it.size }) throw BadPacket()
            List(count) {
                val kind = reader.byte()
                val a = reader.short()
                val b = reader.short()
                when (kind) {
                    0 -> {
                        if (a != b || a >= zoned.zones.size) throw BadPacket()
                        ZoneSlot.Header(a)
                    }
                    1 -> {
                        if (b >= zoned.zones.size) throw BadPacket()
                        ZoneSlot.Item(entries.getOrNull(a) ?: throw BadPacket(), b)
                    }
                    else -> throw BadPacket()
                }
            }
        }
    }

    fun <T : Enum<T>> moveTo(zoned: Zoned<T>, item: T, zone: Int, index: Int, caps: List<Int>): Zoned<T>? {
        if (!BuildConfig.NATIVE_TOOLING || !fits(zoned) || caps.size > 64) return null
        val entries = entriesOf(item) ?: return null
        val writer = Writer()
        writer.byte(0)
        writer.short(entries.size)
        writer.zoned(zoned)
        writer.caps(caps)
        writer.short(item.ordinal)
        writer.int(zone)
        writer.int(index)
        return parse(call(writer)) { it.zoned(entries, zoned.zones.size) }
    }

    fun <T : Enum<T>> dropAt(zoned: Zoned<T>, item: T, flatIndex: Int, caps: List<Int>): Zoned<T>? {
        if (!BuildConfig.NATIVE_TOOLING || !fits(zoned) || caps.size > 64) return null
        val entries = entriesOf(item) ?: return null
        val writer = Writer()
        writer.byte(1)
        writer.short(entries.size)
        writer.zoned(zoned)
        writer.caps(caps)
        writer.short(item.ordinal)
        writer.int(flatIndex)
        return parse(call(writer)) { it.zoned(entries, zoned.zones.size) }
    }

    fun <T : Enum<T>> spilledBy(zoned: Zoned<T>, item: T, after: Zoned<T>): List<T>? {
        if (!BuildConfig.NATIVE_TOOLING || !fits(zoned) || !fits(after)) return null
        val entries = entriesOf(item) ?: return null
        val writer = Writer()
        writer.byte(4)
        writer.short(entries.size)
        writer.zoned(zoned)
        writer.zoned(after)
        writer.short(item.ordinal)
        return parse(call(writer)) { reader ->
            val count = reader.short()
            if (count > 4096) throw BadPacket()
            List(count) { entries.getOrNull(reader.short()) ?: throw BadPacket() }
        }
    }

    fun <T : Enum<T>> decode(text: String?, all: List<T>, defaults: Zoned<T>, caps: List<Int>): Zoned<T>? {
        if (!BuildConfig.NATIVE_TOOLING || !fits(defaults) || caps.size > 64) return null
        if (all.size > 1024 || (text != null && text.length > MAX_TEXT)) return null
        // Indices in the packet are positions in `all`; only the entries
        // order (position == ordinal) is supported, anything else is JVM.
        if (all.withIndex().any { (index, entry) -> entry.ordinal != index }) return null
        if (defaults.zones.flatten().any { it.ordinal >= all.size }) return null
        val writer = Writer()
        writer.byte(6)
        writer.names(all)
        writer.zoned(defaults)
        writer.caps(caps)
        writer.byte(if (text == null) 0 else 1)
        if (text != null) writer.text(text)
        val decoded = parse(call(writer)) { it.zoned(all, defaults.zones.size) } ?: return null
        return decoded.takeIf { complete(it, all) }
    }

    fun encodeLayout(layout: ActionLayout): String? {
        if (!BuildConfig.NATIVE_TOOLING) return null
        if (!fits(layout.browse) || !fits(layout.selection) || !fits(layout.sheet) || !fits(layout.floating)) {
            return null
        }
        val writer = Writer()
        writer.byte(7)
        fun <T : Enum<T>> section(entries: List<T>, zoned: Zoned<T>) {
            writer.names(entries)
            writer.zoned(zoned)
        }
        section(BrowseAction.entries, layout.browse)
        section(SelectionAction.entries, layout.selection)
        section(SheetAction.entries, layout.sheet)
        section(FloatingAction.entries, layout.floating)
        return parse(call(writer)) { it.text() }
    }

    fun decodeLayout(text: String?): ActionLayout? {
        if (!BuildConfig.NATIVE_TOOLING || (text != null && text.length > MAX_TEXT)) return null
        val writer = Writer()
        writer.byte(8)
        writer.byte(if (text == null) 0 else 1)
        if (text != null) writer.text(text)
        fun <T : Enum<T>> section(entries: List<T>, defaults: Zoned<T>, caps: List<Int>) {
            writer.names(entries)
            writer.zoned(defaults)
            writer.caps(caps)
        }
        section(BrowseAction.entries, ActionLayout.DEFAULT_BROWSE, ActionLayout.BROWSE_CAPS)
        section(SelectionAction.entries, ActionLayout.DEFAULT_SELECTION, ActionLayout.SELECTION_CAPS)
        section(SheetAction.entries, ActionLayout.DEFAULT_SHEET, ActionLayout.SHEET_CAPS)
        section(FloatingAction.entries, ActionLayout.DEFAULT_FLOATING, ActionLayout.FLOATING_CAPS)
        val layout = parse(call(writer)) { reader ->
            ActionLayout(
                browse = reader.zoned(BrowseAction.entries, ActionLayout.DEFAULT_BROWSE.zones.size),
                selection = reader.zoned(SelectionAction.entries, ActionLayout.DEFAULT_SELECTION.zones.size),
                sheet = reader.zoned(SheetAction.entries, ActionLayout.DEFAULT_SHEET.zones.size),
                floating = reader.zoned(FloatingAction.entries, ActionLayout.DEFAULT_FLOATING.zones.size),
            )
        } ?: return null
        val valid = complete(layout.browse, BrowseAction.entries) &&
            complete(layout.selection, SelectionAction.entries) &&
            complete(layout.sheet, SheetAction.entries) &&
            complete(layout.floating, FloatingAction.entries)
        return layout.takeIf { valid }
    }
}

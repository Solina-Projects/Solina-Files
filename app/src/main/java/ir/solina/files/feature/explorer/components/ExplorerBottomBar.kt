package ir.solina.files.feature.explorer.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material.icons.rounded.North
import androidx.compose.material.icons.rounded.South
import androidx.compose.material.icons.rounded.East
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.West
import androidx.compose.material.icons.rounded.LayersClear
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.ViewList
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.ViewColumn
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FlexibleBottomAppBar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconButtonShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.model.BrowseAction
import ir.solina.files.core.model.BrowseContext
import ir.solina.files.core.model.SelectionAction
import ir.solina.files.core.model.SelectionContext
import ir.solina.files.core.model.Zoned
import ir.solina.files.core.model.available
import ir.solina.files.core.util.Formatters
import ir.solina.files.feature.settings.ToolbarTab
import ir.solina.files.ui.expressive.ExpressiveMenu
import ir.solina.files.ui.expressive.MenuEntry
import ir.solina.files.ui.icon

// Perf item 7: @Immutable so receivers can skip when the instance is reused;
// the single instance is created once with remember at the call site.
@Immutable
class BottomBarActions(
    val onBack: () -> Unit,
    val onForward: () -> Unit,
    val onUp: () -> Unit,
    val onHome: () -> Unit,
    val onSwap: () -> Unit,
    val onNewFolder: () -> Unit,
    val onNewFile: () -> Unit,
    val onRefresh: () -> Unit,
    val onPaste: () -> Unit,
    val onCancelClipboard: () -> Unit,
    val onSelectAll: () -> Unit,
    val onClearSelection: () -> Unit,
    val onCopyToOther: () -> Unit,
    val onMoveToOther: () -> Unit,
    val onCopyToClipboard: () -> Unit,
    val onCutToClipboard: () -> Unit,
    val onDelete: () -> Unit,
    val onRename: () -> Unit,
    val onCompress: () -> Unit,
    val onShare: () -> Unit,
    val onProperties: () -> Unit,
    val onInvert: () -> Unit,
    val onBookmarks: () -> Unit,
    val onBookmarkFolder: () -> Unit,
    val onBookmarkSelection: () -> Unit,
    val onBatchRename: () -> Unit,
    val onCreateLinks: () -> Unit,
    val onMerge: () -> Unit,
    val onCompare: () -> Unit,
    val onNewProject: () -> Unit = {},
    val onOpenTerminal: () -> Unit = {},
    val onRunProject: () -> Unit = {},
    val onSmaliToDex: () -> Unit = {},
    val onJarToDex: () -> Unit = {},
    val onFilter: () -> Unit = {},
    val onSearch: () -> Unit = {},
    val onSort: () -> Unit = {},
    val onJump: () -> Unit = {},
    val onToggleHidden: () -> Unit = {},
    val onCustomize: (ToolbarTab) -> Unit = {},
    val onMoveToVault: () -> Unit = {},
    val onRestore: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExplorerBottomBar(
    selectionCount: Int,
    canBack: Boolean,
    canForward: Boolean,
    activeIsLeft: Boolean,
    dual: Boolean,
    clipboardCount: Int,
    clipboardIsMove: Boolean,
    actions: BottomBarActions,
    selectedFiles: Int = 0,
    remote: Boolean = false,
    projectLabel: String? = null,
    smaliFolder: Boolean = false,
    jarFile: Boolean = false,
    vault: Boolean = false,
    browse: Zoned<BrowseAction> = ir.solina.files.core.model.ActionLayout.DEFAULT_BROWSE,
    selection: Zoned<SelectionAction> = ir.solina.files.core.model.ActionLayout.DEFAULT_SELECTION,
    showHidden: Boolean = false,
    horizontalSplit: Boolean = false,
    onToggleOrientation: () -> Unit = {},
    gridView: Boolean = false,
    onToggleViewLayout: () -> Unit = {},
    onTogglePaneMode: () -> Unit = {},
    onSwapPane: () -> Unit = {},
) {
    val motion = MaterialTheme.motionScheme
    val threshold = with(LocalDensity.current) { 48.dp.toPx() }
    val current by rememberUpdatedState(actions)
    FlexibleBottomAppBar(
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier.testTag("bottom-bar").pointerInput(Unit) {
            var dragged = 0f
            detectVerticalDragGestures(
                onDragStart = { dragged = 0f },
                onVerticalDrag = { change, dy ->
                    dragged += dy
                    change.consume()
                },
                onDragEnd = { if (dragged < -threshold) current.onBookmarks() },
            )
        },
    ) {
        AnimatedContent(
            targetState = selectionCount > 0,
            transitionSpec = {
                (slideInVertically(motion.defaultSpatialSpec()) { it / 2 } + fadeIn(motion.defaultEffectsSpec()))
                    .togetherWith(slideOutVertically(motion.defaultSpatialSpec()) { -it / 2 } + fadeOut(motion.fastEffectsSpec()))
            },
            label = "bottomBarMode",
            modifier = Modifier.fillMaxWidth(),
        ) { selecting ->
            if (selecting) {
                val context = SelectionContext(selectionCount, selectedFiles, dual, remote, smaliFolder, jarFile, vault)
                SelectionActions(selectionCount, context, activeIsLeft, horizontalSplit, selection, actions)
            } else {
                val context = BrowseContext(clipboard = clipboardCount > 0, termux = !remote, project = projectLabel != null)
                BrowseActions(canBack, canForward, clipboardCount, clipboardIsMove, context, projectLabel, browse, showHidden, dual, horizontalSplit, onToggleOrientation, activeIsLeft, gridView, onToggleViewLayout, onTogglePaneMode, onSwapPane, actions)
            }
        }
    }
}

// Perf item 14: one stable button-shapes instance per button, instead of
// rebuilding IconButtonDefaults.shapes() on every recomposition. shapes()
// is @Composable (it reads the theme), so the call itself stays in
// composition; remember keyed on its result keeps the instance stable
// (and follows a theme change, since a new theme yields a new value).
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun rememberButtonShapes(): IconButtonShapes {
    val shapes = IconButtonDefaults.shapes()
    return remember(shapes) { shapes }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BarButton(icon: ImageVector, description: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, shapes = rememberButtonShapes()) {
        Icon(icon, contentDescription = description)
    }
}

@Composable
private fun BrowseAction.text(clipboardIsMove: Boolean, showHidden: Boolean, projectLabel: String?): String = when (this) {
    BrowseAction.PASTE -> stringResource(if (clipboardIsMove) R.string.explorer_move_here else R.string.explorer_paste_here)
    BrowseAction.HIDDEN_FILES -> stringResource(if (showHidden) R.string.common_hide_hidden else R.string.common_show_hidden)
    BrowseAction.RUN_PROJECT -> if (projectLabel != null) stringResource(R.string.explorer_run_project_kind, projectLabel) else stringResource(label)
    BrowseAction.JUMP -> stringResource(R.string.explorer_jump_to_path_more)
    else -> stringResource(label)
}

private fun BrowseAction.run(a: BottomBarActions) = when (this) {
    BrowseAction.BACK -> a.onBack()
    BrowseAction.FORWARD -> a.onForward()
    BrowseAction.NEW -> a.onNewFolder()
    BrowseAction.PASTE -> a.onPaste()
    BrowseAction.SWAP -> a.onSwap()
    BrowseAction.UP -> a.onUp()
    BrowseAction.HOME -> a.onHome()
    BrowseAction.REFRESH -> a.onRefresh()
    BrowseAction.BOOKMARKS -> a.onBookmarks()
    BrowseAction.BOOKMARK_FOLDER -> a.onBookmarkFolder()
    BrowseAction.SELECT_ALL -> a.onSelectAll()
    BrowseAction.RUN_PROJECT -> a.onRunProject()
    BrowseAction.TERMINAL -> a.onOpenTerminal()
    BrowseAction.FILTER -> a.onFilter()
    BrowseAction.SEARCH -> a.onSearch()
    BrowseAction.SORT -> a.onSort()
    BrowseAction.JUMP -> a.onJump()
    BrowseAction.HIDDEN_FILES -> a.onToggleHidden()
    BrowseAction.VIEW_LAYOUT, BrowseAction.PANE_MODE, BrowseAction.ORIENTATION, BrowseAction.SWAP_PANES -> Unit
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BrowseActions(
    canBack: Boolean,
    canForward: Boolean,
    clipboardCount: Int,
    clipboardIsMove: Boolean,
    context: BrowseContext,
    projectLabel: String?,
    browse: Zoned<BrowseAction>,
    showHidden: Boolean,
    dual: Boolean,
    horizontalSplit: Boolean,
    onToggleOrientation: () -> Unit,
    activeIsLeft: Boolean,
    gridView: Boolean,
    onToggleViewLayout: () -> Unit,
    onTogglePaneMode: () -> Unit,
    onSwapPane: () -> Unit,
    a: BottomBarActions,
) {
    val motion = MaterialTheme.motionScheme
    var newMenu by remember { mutableStateOf(false) }
    var layoutMenu by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    fun enabled(action: BrowseAction) = when (action) {
        BrowseAction.BACK -> canBack
        BrowseAction.FORWARD -> canForward
        BrowseAction.ORIENTATION, BrowseAction.SWAP_PANES -> dual
        else -> true
    }
    @Composable
    fun actionText(action: BrowseAction): String =
        action.text(clipboardIsMove, showHidden, projectLabel)
    fun actionIcon(action: BrowseAction): ImageVector = when {
        action == BrowseAction.SWAP || action == BrowseAction.SWAP_PANES -> Icons.Rounded.SwapHoriz
        action == BrowseAction.HIDDEN_FILES && showHidden -> Icons.Rounded.VisibilityOff
        else -> action.icon
    }
    fun runAction(action: BrowseAction) = action.run(a)
    // Perf item 14: the "new" menu entries are only built while the new-item
    // menu or the overflow menu (which can include them) is open.
    val newEntries: List<MenuEntry> = if (newMenu || more) buildList {
        add(MenuEntry(stringResource(R.string.common_new_folder), Icons.Rounded.CreateNewFolder) { newMenu = false; more = false; a.onNewFolder() })
        add(MenuEntry(stringResource(R.string.common_new_file), Icons.AutoMirrored.Rounded.NoteAdd) { newMenu = false; more = false; a.onNewFile() })
        if (context.termux) add(MenuEntry(stringResource(R.string.explorer_new_project), Icons.Rounded.Code) { newMenu = false; more = false; a.onNewProject() })
    } else emptyList()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        for (action in browse.zones[0]) {
            if (!action.available(context)) continue
            when (action) {
                BrowseAction.PASTE -> AnimatedVisibility(
                    visible = clipboardCount > 0,
                    enter = scaleIn(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
                    exit = scaleOut(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                ) {
                    IconButton(onClick = a.onPaste, shapes = rememberButtonShapes()) {
                        BadgedBox(badge = { Badge { Text(Formatters.number(clipboardCount.toLong())) } }) {
                            Icon(action.icon, contentDescription = action.text(clipboardIsMove, showHidden, projectLabel))
                        }
                    }
                }
                BrowseAction.NEW -> Box {
                    BarButton(action.icon, stringResource(action.label)) { newMenu = true }
                    ExpressiveMenu(expanded = newMenu, onDismiss = { newMenu = false }, groups = listOf(newEntries))
                }
                BrowseAction.VIEW_LAYOUT -> Box {
                    BarButton(actionIcon(action), actionText(action)) { layoutMenu = true }
                    // Perf item 14: the layout menu entries are only built
                    // while the layout menu is open.
                    val layoutEntries: List<MenuEntry> = if (layoutMenu) buildList {
                        if (!dual) add(MenuEntry(stringResource(R.string.explorer_view_grid), Icons.Rounded.GridView) { layoutMenu = false; if (!gridView) onToggleViewLayout() })
                        add(MenuEntry(stringResource(R.string.explorer_view_list), Icons.Rounded.ViewList) { layoutMenu = false; if (gridView) onToggleViewLayout() })
                        add(MenuEntry(stringResource(R.string.explorer_customize_bar), Icons.Rounded.DashboardCustomize) { layoutMenu = false; a.onCustomize(ToolbarTab.BROWSE) })
                    } else emptyList()
                    ExpressiveMenu(
                        expanded = layoutMenu,
                        onDismiss = { layoutMenu = false },
                        groups = listOf(layoutEntries),
                    )
                }
                // Redesign v2: the pane switch lives in the new mode bar now —
                // no pane button in the bottom bar.
                BrowseAction.PANE_MODE -> Unit
                BrowseAction.ORIENTATION -> if (dual) BarButton(
                    icon = if (horizontalSplit) Icons.Rounded.ViewColumn else Icons.Rounded.ViewAgenda,
                    description = stringResource(if (horizontalSplit) R.string.explorer_orient_side_by_side else R.string.explorer_orient_stacked),
                ) { onToggleOrientation() }
                BrowseAction.SWAP_PANES -> if (dual) BarButton(
                    icon = Icons.Rounded.SwapHoriz,
                    description = stringResource(if (activeIsLeft) R.string.explorer_activate_right_pane else R.string.explorer_activate_left_pane),
                ) { onSwapPane() }
                BrowseAction.SWAP -> BarButton(
                    icon = actionIcon(action),
                    description = actionText(action),
                    enabled = enabled(action),
                ) { runAction(action) }
                else -> BarButton(
                    icon = actionIcon(action),
                    description = actionText(action),
                    enabled = enabled(action),
                ) { runAction(action) }
            }
        }
        Box {
            BarButton(Icons.Rounded.Apps, stringResource(R.string.common_more)) { more = true }
            // Perf item 14: the overflow entries are only built while the
            // overflow menu is open.
            val entries: List<MenuEntry> = if (more) buildList {
                for (action in browse.zones[1]) {
                    if (!action.available(context)) continue
                    when (action) {
                        BrowseAction.NEW -> addAll(newEntries)
                        // Redesign v2: no layout menu in dual-pane, and the pane
                        // switch lives in the new mode bar now.
                        BrowseAction.VIEW_LAYOUT -> if (!dual) add(MenuEntry(actionText(action), actionIcon(action)) { more = false; layoutMenu = true })
                        BrowseAction.PANE_MODE -> Unit
                        BrowseAction.ORIENTATION -> add(MenuEntry(actionText(action), actionIcon(action), enabled = dual) { more = false; if (dual) onToggleOrientation() })
                        BrowseAction.SWAP_PANES -> add(MenuEntry(actionText(action), actionIcon(action), enabled = dual) { more = false; if (dual) onSwapPane() })
                        else -> add(
                            MenuEntry(
                                text = actionText(action),
                                icon = actionIcon(action),
                                enabled = enabled(action),
                            ) { more = false; runAction(action) },
                        )
                    }
                }
            } else emptyList()
            val tools: List<MenuEntry> = if (more) buildList {
                if (clipboardCount > 0) add(MenuEntry(stringResource(R.string.explorer_clear_clipboard), Icons.Rounded.LayersClear) { more = false; a.onCancelClipboard() })
                add(MenuEntry(stringResource(R.string.explorer_customize_bar), Icons.Rounded.DashboardCustomize) { more = false; a.onCustomize(ToolbarTab.BROWSE) })
            } else emptyList()
            ExpressiveMenu(expanded = more, onDismiss = { more = false }, groups = listOf(entries, tools))
        }
    }
}

// Batch D, MTExplorer gap: in dual-pane mode the copy/move labels name the
// on-screen direction with an arrow (Copy -> / <- Copy). The old labels
// said "copy to the other pane" for both directions, so the two actions
// were indistinguishable. The bottom bar itself stays icon-only (a text
// label would not fit next to the other selection buttons); the direction
// is shown there by the arrow badge on the icon, and these arrow labels
// are what the overflow menu and the accessibility description show.
@Composable
private fun SelectionAction.text(dual: Boolean, activeIsLeft: Boolean, stacked: Boolean): String = when (this) {
    SelectionAction.COPY -> stringResource(
        when {
            !dual -> R.string.common_copy
            stacked -> if (activeIsLeft) R.string.d_copy_down else R.string.d_copy_up
            copyGoesRightOnScreen(activeIsLeft) -> R.string.d_copy_arrow_right
            else -> R.string.d_copy_arrow_left
        },
    )
    SelectionAction.MOVE -> stringResource(
        when {
            !dual -> R.string.explorer_cut
            stacked -> if (activeIsLeft) R.string.d_move_down else R.string.d_move_up
            copyGoesRightOnScreen(activeIsLeft) -> R.string.d_move_arrow_right
            else -> R.string.d_move_arrow_left
        },
    )
    else -> if (asks) stringResource(R.string.explorer_action_asks, stringResource(label)) else stringResource(label)
}

// The target pane is the inactive one. In an RTL layout the left pane is
// drawn on the right side of the screen, so the on-screen direction is
// the logical direction flipped by the layout direction.
@Composable
private fun copyGoesRightOnScreen(activeIsLeft: Boolean): Boolean =
    activeIsLeft != (LocalLayoutDirection.current == LayoutDirection.Rtl)

private fun SelectionAction.run(a: BottomBarActions, dual: Boolean) = when (this) {
    SelectionAction.COPY -> if (dual) a.onCopyToOther() else a.onCopyToClipboard()
    SelectionAction.MOVE -> if (dual) a.onMoveToOther() else a.onCutToClipboard()
    SelectionAction.DELETE -> a.onDelete()
    SelectionAction.RENAME -> a.onRename()
    SelectionAction.BATCH_RENAME -> a.onBatchRename()
    SelectionAction.COPY_CLIPBOARD -> a.onCopyToClipboard()
    SelectionAction.CUT_CLIPBOARD -> a.onCutToClipboard()
    SelectionAction.COMPRESS -> a.onCompress()
    SelectionAction.MERGE -> a.onMerge()
    SelectionAction.COMPARE -> a.onCompare()
    SelectionAction.SMALI_TO_DEX -> a.onSmaliToDex()
    SelectionAction.JAR_TO_DEX -> a.onJarToDex()
    SelectionAction.BOOKMARK -> a.onBookmarkSelection()
    SelectionAction.LINKS -> a.onCreateLinks()
    SelectionAction.VAULT -> a.onMoveToVault()
    SelectionAction.RESTORE -> a.onRestore()
    SelectionAction.SHARE -> a.onShare()
    SelectionAction.PROPERTIES -> a.onProperties()
    SelectionAction.SELECT_ALL -> a.onSelectAll()
    SelectionAction.INVERT -> a.onInvert()
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SelectionActions(
    count: Int,
    context: SelectionContext,
    activeIsLeft: Boolean,
    stacked: Boolean,
    selection: Zoned<SelectionAction>,
    a: BottomBarActions,
) {
    var more by remember { mutableStateOf(false) }
    val dual = context.dual
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        BarButton(Icons.Rounded.Close, stringResource(R.string.common_clear_selection), onClick = a.onClearSelection)
        Text(Formatters.number(count.toLong()), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 2.dp))
        for (action in selection.zones[0]) {
            if (!action.available(context)) continue
            if (dual && (action == SelectionAction.COPY || action == SelectionAction.MOVE)) {
                DirectionalAction(action.icon, toRight = activeIsLeft, stacked = stacked, description = action.text(true, activeIsLeft, stacked)) { action.run(a, true) }
            } else {
                BarButton(action.icon, action.text(dual, activeIsLeft, stacked)) { action.run(a, dual) }
            }
        }
        Box {
            BarButton(Icons.Rounded.MoreVert, stringResource(R.string.explorer_more_actions)) { more = true }
            // Perf item 14: the selection overflow entries are only built
            // while the overflow menu is open.
            val entries: List<MenuEntry> = if (more) selection.zones[1].filter { it.available(context) }.map { action ->
                MenuEntry(action.text(dual, activeIsLeft, stacked), action.icon) { more = false; action.run(a, dual) }
            } else emptyList()
            val tools: List<MenuEntry> = if (more) listOf(MenuEntry(stringResource(R.string.explorer_customize_bar), Icons.Rounded.DashboardCustomize) { more = false; a.onCustomize(ToolbarTab.SELECTION) }) else emptyList()
            ExpressiveMenu(expanded = more, onDismiss = { more = false }, groups = listOf(entries, tools))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DirectionalAction(icon: ImageVector, toRight: Boolean, stacked: Boolean, description: String, onClick: () -> Unit) {
    val rightOnScreen = toRight != (LocalLayoutDirection.current == LayoutDirection.Rtl)
    IconButton(onClick = onClick, shapes = rememberButtonShapes()) {
        Box {
            Icon(icon, contentDescription = description)
            Icon(
                when {
                    stacked -> if (toRight) Icons.Rounded.South else Icons.Rounded.North
                    rightOnScreen -> Icons.Rounded.East
                    else -> Icons.Rounded.West
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .size(14.dp)
                    .align(Alignment.BottomEnd)
                    .offset(x = 6.dp, y = 4.dp),
            )
        }
    }
}

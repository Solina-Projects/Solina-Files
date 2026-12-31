package ir.solina.files.feature.explorer.components

import ir.solina.files.ui.asPath
import ir.solina.files.ui.isolated
import ir.solina.files.ui.LocalUiDensity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.FolderOff
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.ViewList
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.fs.DropKind
import ir.solina.files.core.fs.DropRules
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.model.ViewMode
import ir.solina.files.feature.explorer.Pane
import ir.solina.files.feature.explorer.dnd.DragSession
import ir.solina.files.feature.explorer.dnd.DropHalo
import ir.solina.files.feature.explorer.dnd.DropLook
import ir.solina.files.feature.explorer.dnd.FileDragState
import ir.solina.files.feature.explorer.dnd.LocalFileDrag
import ir.solina.files.feature.explorer.dnd.PaneScroller
import ir.solina.files.feature.explorer.dnd.dropAnchor
import ir.solina.files.feature.explorer.dnd.dropHaloBehind
import ir.solina.files.feature.explorer.dnd.dropSpot
import ir.solina.files.feature.explorer.dnd.rememberDropAnimation
import ir.solina.files.ui.LocalSettings
import ir.solina.files.core.remote.RemoteUri
import ir.solina.files.feature.explorer.NavDirection
import ir.solina.files.feature.explorer.PaneState
import ir.solina.files.ui.expressive.Art
import ir.solina.files.ui.expressive.ArtTone
import ir.solina.files.ui.expressive.ExpressiveEmptyState
import ir.solina.files.ui.expressive.HeroShapes
import kotlinx.coroutines.delay

private const val MAX_SCROLL_MEMORY_ENTRIES = 50

/**
 * Scroll-position memory for visited folders. Capped so a long session
 * can't grow it without bound: keeps only the most recently used entries
 * and evicts the oldest once the cap is reached.
 */
private class BoundedScrollMemory :
    LinkedHashMap<String, Pair<Int, Int>>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Int, Int>>?): Boolean =
        size > MAX_SCROLL_MEMORY_ENTRIES
}

private data class FolderPage(
    val path: String,
    val items: List<FileItem>,
    val direction: NavDirection,
    val cameFrom: String?,
    val error: String?,
    val viaRoot: Boolean,
    val reveal: Set<String>,
    val revealSeq: Int,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PaneColumn(
    state: PaneState,
    visible: List<FileItem>,
    isActive: Boolean,
    showActive: Boolean,
    rootPath: String,
    onActivate: () -> Unit,
    onUp: () -> Unit,
    onOpen: (FileItem) -> Unit,
    onToggleSelect: (FileItem) -> Unit,
    onItemMenu: (FileItem) -> Unit,
    onJumpTo: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    displayPath: String? = null,
    pane: Pane = Pane.LEFT,
    horizontalItems: Boolean = false,
    singlePane: Boolean = false,
    // Redesign v2: the grid/layout toggle moved here from the floating
    // buttons, into the path header's end corner.
    onLayoutClick: (() -> Unit)? = null,
    isGrid: Boolean = false,
    // Slack under the last row: lets the list scroll clear of the floating
    // buttons, whose stack height depends on how many the user enabled.
    bottomInset: Dp = 88.dp,
) {
    val motion = MaterialTheme.motionScheme
    val activate by rememberUpdatedState(onActivate)
    val scrollMemory = remember { BoundedScrollMemory() }
    val drag = LocalFileDrag.current
    val paneKey = "pane:${pane.ordinal}"
    val paneHover = drag?.hover?.key == paneKey
    val paneGlow by animateFloatAsState(if (paneHover) 1f else 0f, motion.defaultSpatialSpec(), label = "paneGlow")
    val glowColor = MaterialTheme.colorScheme.primary

    Box(
        modifier
            .dropSpot(drag, paneKey, state.path, DropKind.PANE, pane.ordinal)
            .drawWithContent {
                drawContent()
                if (paneGlow > 0.01f) {
                    drawRoundRect(
                        color = glowColor,
                        alpha = paneGlow,
                        cornerRadius = CornerRadius(22.dp.toPx()),
                        style = Stroke(width = 2.5.dp.toPx()),
                    )
                }
            },
    ) {
    Column(Modifier.fillMaxSize()) {
        PathHeader(
            path = state.path,
            display = displayPath,
            singlePane = singlePane,
            rootPath = rootPath,
            highlighted = isActive && showActive,
            loading = state.loading,
            viaRoot = state.viaRoot,
            readOnly = state.readOnly,
            onClick = if (singlePane || isActive) onJumpTo else onActivate,
            onLongPress = {
                if (!singlePane && !isActive) onActivate()
                onJumpTo()
            },
            onLayoutClick = onLayoutClick,
            isGrid = isGrid,
        )

        val page = FolderPage(
            path = state.path,
            items = visible,
            direction = state.direction,
            cameFrom = state.cameFrom,
            error = state.error,
            viaRoot = state.viaRoot,
            reveal = state.reveal,
            revealSeq = state.revealSeq,
        )
        // Perf (audit 2, item 1): the folder list used to sit inside an
        // AnimatedContent that slid + faded the whole list on every navigation,
        // composing, measuring and drawing both the old and the new list at
        // once while comparing the full item list on every recomposition.
        // A short fade on navigation is enough. The outgoing pane's scroll
        // position is still saved to scrollMemory when its list leaves
        // composition (FolderList's DisposableEffect), so back navigation
        // restores it exactly as before.
        key(page.path) {
            // Direction-aware entrance: going into a folder the new list arrives from the
            // trailing side, going up from the leading side. Only the incoming list animates
            // (a small graphicsLayer-cheap slide + fade), so the old list is never kept alive.
            val dirSign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
            val slide = when (page.direction) {
                NavDirection.FORWARD -> dirSign
                NavDirection.BACK -> -dirSign
                else -> 0
            }
            // MutableTransitionState(false -> true) so the entrance really plays on first
            // composition; `visible = true` alone would show the list without animating.
            val shown = remember { MutableTransitionState(false).apply { targetState = true } }
            AnimatedVisibility(
                visibleState = shown,
                enter = if (slide == 0) {
                    fadeIn(motion.defaultEffectsSpec())
                } else {
                    fadeIn(motion.defaultEffectsSpec()) +
                        slideInHorizontally(motion.defaultSpatialSpec()) { w -> slide * w / 10 }
                },
                label = "folderFade",
                // Only list touches activate on down. The header decides on click,
                // so selecting a pane cannot also open its path dialog.
                modifier = Modifier.fillMaxSize().clipToBounds().pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        activate()
                    }
                },
            ) {
                FolderList(
                    folder = page,
                    folderStats = state.folderStats,
                    selected = state.selected,
                    scrollMemory = scrollMemory,
                    refreshing = state.loading,
                    onRefresh = onRefresh,
                    onUp = onUp,
                    onOpen = onOpen,
                    onToggleSelect = onToggleSelect,
                    onItemMenu = onItemMenu,
                    pane = pane,
                    drag = drag,
                    horizontalItems = horizontalItems,
                    singlePane = singlePane,
                    bottomInset = bottomInset,
                )
            }
        }
    }
    AnimatedVisibility(
        visible = paneHover,
        enter = scaleIn(motion.fastSpatialSpec(), initialScale = 0.7f) + fadeIn(motion.fastEffectsSpec()),
        exit = scaleOut(motion.fastSpatialSpec(), targetScale = 0.7f) + fadeOut(motion.fastEffectsSpec()),
        modifier = Modifier.align(Alignment.TopCenter).padding(top = 58.dp),
    ) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, shadowElevation = 6.dp) {
            Text(
                stringResource(R.string.explorer_move_here),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
    }
}

private const val PARENT_KEY = ".."

private data class Flash(val paths: Set<String>, val seq: Int, val pulses: Int) {
    companion object {
        val NONE = Flash(emptySet(), 0, 0)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun FolderList(
    folder: FolderPage,
    selected: Set<String>,
    scrollMemory: MutableMap<String, Pair<Int, Int>>,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onUp: () -> Unit,
    onOpen: (FileItem) -> Unit,
    onToggleSelect: (FileItem) -> Unit,
    onItemMenu: (FileItem) -> Unit,
    pane: Pane,
    drag: FileDragState?,
    horizontalItems: Boolean = false,
    singlePane: Boolean = false,
    folderStats: Map<String, Pair<Long, Int>> = emptyMap(),
    bottomInset: Dp = 88.dp,
) {
    if (horizontalItems) {
        FolderHorizontalList(folder, selected, scrollMemory, refreshing, onRefresh, onUp, onOpen, onToggleSelect, onItemMenu, pane, drag)
        return
    }
    if (LocalSettings.current.list.viewMode == ViewMode.GRID) {
        FolderGrid(folder, selected, scrollMemory, refreshing, onRefresh, onUp, onOpen, onToggleSelect, onItemMenu, pane, drag, singlePane, bottomInset)
        return
    }
    val motion = MaterialTheme.motionScheme
    val hasParent = folder.path != "/"
    val offset = if (hasParent) 1 else 0
    val saved = scrollMemory[folder.path]
    // FolderPage is rebuilt by its parent on state updates; memoize this O(n)
    // lookup so stats/selection/progress changes don't rescan the whole folder.
    val cameFromIndex = remember(folder.items, folder.cameFrom) {
        folder.cameFrom?.let { from -> folder.items.indexOfFirst { it.path == from } } ?: -1
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = saved?.first ?: (cameFromIndex + offset - 2).coerceAtLeast(0),
        initialFirstVisibleItemScrollOffset = saved?.second ?: 0,
    )
    DisposableEffect(folder.path) {
        onDispose { scrollMemory[folder.path] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
    }

    var flash by remember(folder.path) {
        mutableStateOf(if (folder.cameFrom != null) Flash(setOf(folder.cameFrom), seq = 1, pulses = 1) else Flash.NONE)
    }
    val items by rememberUpdatedState(folder.items)

    LaunchedEffect(folder.path, folder.revealSeq) {
        val targets = folder.reveal
        if (targets.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        val snapshot = items
        val index = if (snapshot.size >= 512 && targets.size >= 32) {
            val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                ir.solina.files.core.nativebridge.ExplorerSets.firstVisible(snapshot, targets)
            }
            if (items === snapshot) found else items.indexOfFirst { it.path in targets }
        } else items.indexOfFirst { it.path in targets }
        if (index >= 0) {
            val row = index + offset
            val layout = listState.layoutInfo
            val fullyVisible = layout.visibleItemsInfo.any {
                it.index == row && it.offset >= layout.viewportStartOffset && it.offset + it.size <= layout.viewportEndOffset
            }
            if (!fullyVisible) {
                val shown = layout.visibleItemsInfo.size.coerceAtLeast(1)
                listState.animateScrollToItem((row - shown / 2).coerceAtLeast(0))
            }
        }
        flash = Flash(targets, seq = flash.seq + 1, pulses = FLASH_PULSES)
        delay(flashDurationMs(FLASH_PULSES))
        flash = Flash(emptySet(), flash.seq, FLASH_PULSES)
    }
    LaunchedEffect(folder.path) {
        if (folder.cameFrom != null && folder.reveal.isEmpty()) {
            delay(flashDurationMs(1))
            flash = Flash(emptySet(), flash.seq, 1)
        }
    }

    val selecting = selected.isNotEmpty()

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize(),
    ) {
    val links = rememberDragLinks(drag, pane, folder, selected)
    DisposableEffect(drag, listState) {
        onDispose { if (drag?.scrollers?.get(pane.ordinal)?.owner === listState) drag.scrollers.remove(pane.ordinal) }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .then(if (drag != null) Modifier.onGloballyPositioned { drag.scrollers[pane.ordinal] = PaneScroller(it.boundsInRoot(), listState) { d -> listState.scrollBy(d) } } else Modifier),
        // Bottom inset: the last rows scroll up clear of the floating buttons.
        // Side gutter: pane container 6dp + row padding 6dp = 12dp, the same
        // margin as the header, tabs and path bar.
        contentPadding = PaddingValues(start = 0.dp, top = 4.dp, end = 0.dp, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (hasParent) {
            item(key = PARENT_KEY, contentType = PARENT_KEY) {
                ParentRow(onClick = onUp, look = links.parent(), singlePane = singlePane)
            }
        }
        if (folder.items.isEmpty()) {
            item(key = "empty", contentType = "empty") { EmptyFolder(folder.error) }
        }
        items(folder.items, key = { it.path }, contentType = { "file" }) { item ->
            // Batch D, MTExplorer gap: swipe-to-select. A horizontal swipe
            // past the threshold toggles the row's selection and the row
            // snaps back; the swipe never dismisses the row. Swiping is
            // off while a file drag is in progress, so a drag cannot also
            // flip the selection.
            val toggle by rememberUpdatedState(onToggleSelect)
            val swipeState = rememberSwipeToDismissBoxState(
                confirmValueChange = { value ->
                    if (value != SwipeToDismissBoxValue.Settled) toggle(item)
                    false
                },
            )
            SwipeToDismissBox(
                state = swipeState,
                backgroundContent = { SwipeSelectBackground(swipeState.targetValue) },
                enableDismissFromStartToEnd = drag == null,
                enableDismissFromEndToStart = drag == null,
                modifier = Modifier.animateItem(
                    fadeInSpec = motion.defaultEffectsSpec(),
                    placementSpec = motion.defaultSpatialSpec(),
                    fadeOutSpec = motion.fastEffectsSpec(),
                ),
            ) {
                FileRow(
                    item = item,
                    selected = item.path in selected,
                    flashKey = if (item.path in flash.paths) flash.seq else 0,
                    flashPulses = flash.pulses,
                    showThumbnail = !folder.viaRoot && !RemoteUri.isRemote(folder.path),
                    onClick = { if (selecting) onToggleSelect(item) else onOpen(item) },
                    onLongClick = { onItemMenu(item) },
                    onIconClick = { onToggleSelect(item) },
                    drop = links.look(item),
                    onDragStart = links.start(item),
                    singlePane = singlePane,
                    showSelectionCheckbox = false,
                    folderStats = folderStats[item.path],
                )
            }
        }
    }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FolderHorizontalList(
    folder: FolderPage,
    selected: Set<String>,
    scrollMemory: MutableMap<String, Pair<Int, Int>>,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onUp: () -> Unit,
    onOpen: (FileItem) -> Unit,
    onToggleSelect: (FileItem) -> Unit,
    onItemMenu: (FileItem) -> Unit,
    pane: Pane,
    drag: FileDragState?,
) {
    val saved = scrollMemory[folder.path]
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = saved?.first ?: 0, initialFirstVisibleItemScrollOffset = saved?.second ?: 0)
    DisposableEffect(folder.path) {
        onDispose { scrollMemory[folder.path] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
    }
    val selecting = selected.isNotEmpty()
    val links = rememberDragLinks(drag, pane, folder, selected)
    DisposableEffect(drag, listState) {
        onDispose { if (drag?.scrollers?.get(pane.ordinal)?.owner === listState) drag.scrollers.remove(pane.ordinal) }
    }
    Box(Modifier.fillMaxSize()) {
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
            LazyRow(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = if (folder.path != "/") 42.dp else 0.dp)
                    .then(
                        if (drag != null) Modifier.onGloballyPositioned {
                            drag.scrollers[pane.ordinal] = PaneScroller(it.boundsInRoot(), listState) { d -> listState.scrollBy(d) }
                        } else Modifier
                    ),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (folder.items.isEmpty()) {
                    item(key = "empty", contentType = "empty") { Box(Modifier.width(220.dp)) { EmptyFolder(folder.error) } }
                }
                items(folder.items, key = { it.path }, contentType = { "file" }) { item ->
                    FileTile(
                        item = item,
                        selected = item.path in selected,
                        selecting = selecting,
                        flashKey = 0,
                        flashPulses = 0,
                        showThumbnail = !folder.viaRoot && !RemoteUri.isRemote(folder.path),
                        onClick = { if (selecting) onToggleSelect(item) else onOpen(item) },
                        onLongClick = { onItemMenu(item) },
                        onIconClick = { onToggleSelect(item) },
                        modifier = Modifier.width(116.dp),
                        horizontalPane = true,
                        drop = links.look(item),
                        onDragStart = links.start(item),
                    )
                }
            }
        }
        if (folder.path != "/") {
            Box(
                Modifier.align(Alignment.TopStart).fillMaxWidth(0.45f).padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                ParentRow(onClick = onUp, look = links.parent(), compactSlot = true)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FolderGrid(
    folder: FolderPage,
    selected: Set<String>,
    scrollMemory: MutableMap<String, Pair<Int, Int>>,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onUp: () -> Unit,
    onOpen: (FileItem) -> Unit,
    onToggleSelect: (FileItem) -> Unit,
    onItemMenu: (FileItem) -> Unit,
    pane: Pane,
    drag: FileDragState?,
    singlePane: Boolean = false,
    bottomInset: Dp = 88.dp,
) {
    val motion = MaterialTheme.motionScheme
    val hasParent = folder.path != "/"
    val offset = if (hasParent) 1 else 0
    val saved = scrollMemory[folder.path]
    // FolderPage is rebuilt by its parent on state updates; memoize this O(n)
    // lookup so stats/selection/progress changes don't rescan the whole folder.
    val cameFromIndex = remember(folder.items, folder.cameFrom) {
        folder.cameFrom?.let { from -> folder.items.indexOfFirst { it.path == from } } ?: -1
    }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = saved?.first ?: (cameFromIndex + offset - 2).coerceAtLeast(0),
        initialFirstVisibleItemScrollOffset = saved?.second ?: 0,
    )
    DisposableEffect(folder.path) {
        onDispose { scrollMemory[folder.path] = gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }
    }
    var flash by remember(folder.path) {
        mutableStateOf(if (folder.cameFrom != null) Flash(setOf(folder.cameFrom), seq = 1, pulses = 1) else Flash.NONE)
    }
    val items by rememberUpdatedState(folder.items)
    LaunchedEffect(folder.path, folder.revealSeq) {
        val targets = folder.reveal
        if (targets.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        val snapshot = items
        val index = if (snapshot.size >= 512 && targets.size >= 32) {
            val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                ir.solina.files.core.nativebridge.ExplorerSets.firstVisible(snapshot, targets)
            }
            if (items === snapshot) found else items.indexOfFirst { it.path in targets }
        } else items.indexOfFirst { it.path in targets }
        if (index >= 0) {
            val cell = index + offset
            val layout = gridState.layoutInfo
            val fullyVisible = layout.visibleItemsInfo.any {
                it.index == cell && it.offset.y >= layout.viewportStartOffset && it.offset.y + it.size.height <= layout.viewportEndOffset
            }
            if (!fullyVisible) gridState.animateScrollToItem(cell)
        }
        flash = Flash(targets, seq = flash.seq + 1, pulses = FLASH_PULSES)
        delay(flashDurationMs(FLASH_PULSES))
        flash = Flash(emptySet(), flash.seq, FLASH_PULSES)
    }
    LaunchedEffect(folder.path) {
        if (folder.cameFrom != null && folder.reveal.isEmpty()) {
            delay(flashDurationMs(1))
            flash = Flash(emptySet(), flash.seq, 1)
        }
    }
    val selecting = selected.isNotEmpty()
    val links = rememberDragLinks(drag, pane, folder, selected)
    DisposableEffect(drag, gridState) {
        onDispose { if (drag?.scrollers?.get(pane.ordinal)?.owner === gridState) drag.scrollers.remove(pane.ordinal) }
    }
    PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(if (singlePane) when (LocalUiDensity.current) { ir.solina.files.core.model.UiDensity.COMPACT -> 4; ir.solina.files.core.model.UiDensity.COMFORTABLE -> 3; ir.solina.files.core.model.UiDensity.LARGE -> 2 } else 2),
            state = gridState,
            modifier = Modifier
                .fillMaxSize()
                .testTag("file-grid")
                .then(if (drag != null) Modifier.onGloballyPositioned { drag.scrollers[pane.ordinal] = PaneScroller(it.boundsInRoot(), gridState) { d -> gridState.scrollBy(d) } } else Modifier),
            contentPadding = PaddingValues(start = 0.dp, top = 4.dp, end = 0.dp, bottom = bottomInset),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (hasParent) {
                item(key = PARENT_KEY, contentType = PARENT_KEY) { ParentTile(onClick = onUp, look = links.parent()) }
            }
            if (folder.items.isEmpty()) {
                item(key = "empty", contentType = "empty", span = { GridItemSpan(maxLineSpan) }) { EmptyFolder(folder.error) }
            }
            items(folder.items, key = { it.path }, contentType = { "file" }) { item ->
                FileTile(
                    item = item,
                    selected = item.path in selected,
                    selecting = selecting,
                    flashKey = if (item.path in flash.paths) flash.seq else 0,
                    flashPulses = flash.pulses,
                    showThumbnail = !folder.viaRoot && !RemoteUri.isRemote(folder.path),
                    onClick = { if (selecting) onToggleSelect(item) else onOpen(item) },
                    onLongClick = { onItemMenu(item) },
                    onIconClick = { onToggleSelect(item) },
                    modifier = Modifier.animateItem(
                        fadeInSpec = motion.defaultEffectsSpec(),
                        placementSpec = motion.defaultSpatialSpec(),
                        fadeOutSpec = motion.fastEffectsSpec(),
                    ),
                    drop = links.look(item),
                    onDragStart = links.start(item),
                    singlePane = singlePane,
                )
            }
        }
    }
}

@Composable
private fun ParentTile(onClick: () -> Unit, look: DropLook = DropLook.NONE) {
    val colors = MaterialTheme.colorScheme
    val anim = rememberDropAnimation(look)
    Column(
        Modifier
            .then(look.spot)
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(if (look.hovered) colors.primaryContainer else colors.surfaceContainerLow)
            .clickable(onClickLabel = stringResource(R.string.explorer_parent_folder), onClick = onClick)
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).then(look.anchor).dropHaloBehind(anim, reach = 0.72f), contentAlignment = Alignment.Center) {
            Box(Modifier.size(56.dp).clip(MaterialTheme.shapes.large).background(colors.surfaceVariant), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.ArrowUpward, contentDescription = null, tint = colors.onSurfaceVariant)
            }
        }
        Text("..", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun ParentRow(
    onClick: () -> Unit,
    look: DropLook = DropLook.NONE,
    singlePane: Boolean = false,
    // The strip over the horizontal tile pane has no file-icon column to
    // line up with, so it keeps a compact slot.
    compactSlot: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val rowGeo = rowGeometry(singlePane, LocalUiDensity.current)
    val geo = if (compactSlot) RowGeometry(iconSize = 40.dp, gap = 12.dp) else rowGeo
    val anim = rememberDropAnimation(look)
    Row(
        Modifier
            .then(look.spot)
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (look.hovered) colors.primaryContainer.copy(alpha = 0.6f) else Color.Transparent)
            .clickable(onClickLabel = stringResource(R.string.explorer_parent_folder), onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Slim parent row (~36dp instead of ~52dp): it sits above every
        // file, so each dp here is a dp less list on screen.
        // The slot is as wide as a file row's icon box (same centre line as the
        // file icons) but only 32dp tall, so the row stays slim.
        DropHalo(anim, look.anchor) {
            Box(Modifier.width(geo.iconSize).height(32.dp), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(colors.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.ArrowUpward, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                }
            }
        }
        Text(
            "..",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = geo.gap),
        )
    }
}

// Batch D: the swipe-to-select background. A check mark on the side the
// row is being swiped towards; nothing is shown while the row is settled.
@Composable
private fun SwipeSelectBackground(target: SwipeToDismissBoxValue) {
    if (target == SwipeToDismissBoxValue.Settled) return
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = if (target == SwipeToDismissBoxValue.StartToEnd) Alignment.CenterStart else Alignment.CenterEnd,
    ) {
        Icon(
            Icons.Rounded.Check,
            contentDescription = stringResource(R.string.common_select),
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
    }
}

// Breadcrumb summary: show at most maxSegments trailing segments of an
// absolute path; earlier segments collapse to "…". The current folder
// (last segment) is always visible. Non-absolute paths show as-is.
private fun summarizePath(path: String, maxSegments: Int): String {
    if (!path.startsWith("/")) return path
    val segments = path.split("/").filter { it.isNotEmpty() }
    if (segments.size <= maxSegments) return path
    return "…/" + segments.takeLast(maxSegments).joinToString("/")
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PathHeader(
    path: String,
    display: String?,
    singlePane: Boolean = false,
    rootPath: String,
    highlighted: Boolean,
    loading: Boolean,
    viaRoot: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    readOnly: Boolean = false,
    onLayoutClick: (() -> Unit)? = null,
    isGrid: Boolean = false,
) {
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val container by animateColorAsState(
        if (highlighted) colors.primaryContainer else colors.surfaceContainerHigh,
        motion.defaultEffectsSpec(),
        label = "headerColor",
    )
    val content by animateColorAsState(
        if (highlighted) colors.onPrimaryContainer else colors.onSurfaceVariant,
        motion.defaultEffectsSpec(),
        label = "headerContent",
    )
    // No bold folder name: it duplicated the last path segment
    // ("Download • /sdcard/Download"). The bar shows only the path;
    // "/" stays "/".
    val internalStorage = stringResource(R.string.explorer_internal_storage)
    val root = listOf(rootPath, "/sdcard").firstOrNull { path == it || path.startsWith("$it/") }
    val rawShownPath = display ?: if (root != null) internalStorage + path.removePrefix(root) else path
    val maxSegments = if (singlePane) 3 else 2
    // A localized storage root does not start with "/": summarize it as if it did.
    val shownPath = if (rawShownPath.startsWith(internalStorage)) {
        summarizePath("/$rawShownPath", maxSegments).removePrefix("/")
    } else summarizePath(rawShownPath, maxSegments)

    // Header redesign fix: the address bar is FULL width again (the 40%
    // width truncated the folder name) but SLIM — about half its old
    // height. It shows only the path on ONE single line (the bold folder
    // name + dot duplicated the last segment), truncated with an
    // ellipsis only if still too long; deep paths are breadcrumb-
    // summarized to the last 3 segments (single pane) or 2 (dual pane).
    // The small folder mark, badges and layout toggle are shrunk to
    // fit the slim bar; the purple highlighted-primaryContainer logic is
    // unchanged.
    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            // 6dp here + 6dp pane container = the shared 12dp side gutter.
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .then(if (highlighted) Modifier.border(2.dp, colors.primary, RoundedCornerShape(12.dp)) else Modifier)
            .combinedClickable(onClick = onClick, onLongClick = onLongPress, onLongClickLabel = stringResource(R.string.explorer_jump_to_path)),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
            // Redesign v2: a storage mark up front so the bar reads as a
            // designed header. Still slim (~36dp), but the mark, text and
            // badges are large enough to read without shrinking hacks.
            Box(
                Modifier.size(24.dp).clip(RoundedCornerShape(8.dp)).background(colors.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Folder, contentDescription = null, tint = colors.onPrimaryContainer, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                isolated(shownPath),
                style = MaterialTheme.typography.titleSmall.asPath(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            AnimatedVisibility(visible = viaRoot, enter = fadeIn(motion.fastEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
                Text(
                    stringResource(R.string.explorer_badge_root),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = colors.onTertiary,
                    maxLines = 1,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.tertiary)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            AnimatedVisibility(visible = readOnly, enter = fadeIn(motion.fastEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
                Text(
                    stringResource(R.string.explorer_badge_read_only),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSecondaryContainer,
                    maxLines = 1,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.secondaryContainer)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                        .testTag("read-only-badge"),
                )
            }
            AnimatedVisibility(visible = loading, enter = fadeIn(motion.fastEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
                CircularProgressIndicator(Modifier.padding(start = 8.dp).size(14.dp), strokeWidth = 2.dp)
            }
            // Redesign v2: the grid/list layout toggle lives here now, in the
            // header's end corner — it used to float over the file list.
            if (onLayoutClick != null) {
                // 48x32dp touch target around the 28dp visual, so the
                // bar stays slim while the button is easy to tap.
                Box(
                    Modifier.padding(start = 8.dp).size(48.dp, 32.dp).clip(CircleShape).clickable { onLayoutClick() },
                    contentAlignment = Alignment.Center,
                ) {
                    // Redesign v2: the button has its own ground (surface + outline),
                    // separate from the storage bar's primary container.
                    Surface(
                        shape = CircleShape,
                        color = colors.surfaceContainerHighest,
                        contentColor = colors.onSurfaceVariant,
                        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.size(28.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            androidx.compose.animation.AnimatedContent(
                                targetState = isGrid,
                                transitionSpec = { (fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.92f)).togetherWith(fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.92f)) },
                                label = "header-layout-icon",
                            ) { grid ->
                                Icon(
                                    if (grid) Icons.Rounded.GridView else Icons.Rounded.ViewList,
                                    contentDescription = stringResource(R.string.settings_entry_view_mode),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyFolder(error: String?) {
    val modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 32.dp)
    if (error != null) {
        ExpressiveEmptyState(error, modifier, icon = Icons.Rounded.FolderOff, tone = ArtTone.ERROR, maxHero = 120.dp, shapes = HeroShapes.alert)
    } else {
        ExpressiveEmptyState(stringResource(R.string.explorer_empty_folder), modifier, art = Art.EMPTY_FOLDER, maxHero = 148.dp)
    }
}

private class DragLinks(val drag: FileDragState?, val pane: Pane, val folder: FolderPage, val selected: Set<String>) {
    private val paths = drag?.paths ?: emptySet()
    private val hoverKey = drag?.hover?.key
    private val gulp = drag?.gulp

    @Composable
    fun look(item: FileItem): DropLook {
        val d = drag ?: return DropLook.NONE
        val key = "${pane.ordinal}:${item.path}"
        val target = item.isDirectory
        return DropLook(
            hovered = target && hoverKey == key,
            ghosted = item.path in paths,
            gulp = if (gulp?.first == key) gulp.second else 0,
            onSpringOpen = if (target) {
                { d.spots[key]?.let(d::spring) }
            } else {
                null
            },
            spot = if (target) Modifier.dropSpot(d, key, item.path, DropKind.FOLDER, pane.ordinal) else Modifier,
            anchor = if (target) Modifier.dropAnchor(d, key) else Modifier,
        )
    }

    @Composable
    fun parent(): DropLook {
        val d = drag ?: return DropLook.NONE
        val dir = DropRules.parentOf(folder.path)
        if (!dir.startsWith("/") && !RemoteUri.isRemote(dir)) return DropLook.NONE
        val key = "${pane.ordinal}:.."
        return DropLook(
            hovered = hoverKey == key,
            ghosted = false,
            gulp = if (gulp?.first == key) gulp.second else 0,
            onSpringOpen = null,
            spot = Modifier.dropSpot(d, key, dir, DropKind.PARENT, pane.ordinal),
            anchor = Modifier.dropAnchor(d, key),
        )
    }

    fun start(item: FileItem): ((Offset, PointerId) -> Boolean)? {
        val d = drag ?: return null
        return { at, id ->
            val items = if (item.path in selected) folder.items.filter { it.path in selected } else listOf(item)
            d.begin(DragSession(pane, items, item, id, Rect(at, at)), at)
            true
        }
    }
}

@Composable
private fun rememberDragLinks(drag: FileDragState?, pane: Pane, folder: FolderPage, selected: Set<String>): DragLinks =
    DragLinks(drag, pane, folder, selected)

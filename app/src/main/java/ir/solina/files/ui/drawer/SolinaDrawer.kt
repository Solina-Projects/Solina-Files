package ir.solina.files.ui.drawer

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.EnhancedEncryption
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.res.stringResource
import ir.solina.files.R
import ir.solina.files.core.vault.Vault
import ir.solina.files.core.vault.VaultStore
import android.os.StatFs
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOutBack
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ManageAccounts
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SettingsSuggest
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Straighten
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.ButtonShapes
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ir.solina.files.core.bookmarks.Bookmark
import ir.solina.files.core.model.MotionStyle
import ir.solina.files.core.remote.RemoteConnection
import ir.solina.files.core.util.Formatters
import ir.solina.files.ui.theme.LocalAppearance
import androidx.compose.foundation.isSystemInDarkTheme
import ir.solina.files.core.util.FileKind
import ir.solina.files.ui.theme.KindPalette
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

// Perf item 7: @Immutable so receivers can skip when the instance is reused;
// the single instance is created once with remember at the call site.
@Immutable
class DrawerActions(
    val onShortcut: (String) -> Unit,
    val onBookmark: (Bookmark) -> Unit,
    val onRecycleBin: () -> Unit,
    val onApps: () -> Unit,
    val onNetwork: () -> Unit,
    val onStorage: (RemoteConnection) -> Unit,
    val onLanguages: () -> Unit,
    val onSettings: () -> Unit,
    val onShare: () -> Unit,
    val onColorPicker: () -> Unit,
    val onMeasureTools: () -> Unit = {},
    val onSigningKeys: () -> Unit,
    val onPlugins: () -> Unit,
    val onVault: () -> Unit = {},
    val onTerminal: () -> Unit = {},
    val onDownloads: () -> Unit = {},
    val onBrowser: () -> Unit = {},
    val onLogcat: () -> Unit = {},
    val onProcesses: () -> Unit = {},
    val onBatchOps: () -> Unit = {},
    val onPartition: () -> Unit = {},
    val onSetEdit: () -> Unit = {},
    val onAppOps: () -> Unit = {},
    val onTextTools: () -> Unit = {},
)

// Redesign v2: one shape for every place tile, colour by file kind.
// The old tiles each had a random morph shape (arrow, flower, cookie…)
// and an analogous palette — no system behind it.
private class Place(@StringRes val label: Int, val icon: ImageVector, val folder: String, val kind: FileKind)

private class DrawerLink(val label: String, val icon: ImageVector, val onClick: () -> Unit)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SolinaDrawerContent(
    root: String,
    rootMode: Boolean,
    bookmarks: List<Bookmark>,
    storages: List<RemoteConnection>,
    open: Boolean,
    closed: Boolean,
    actions: DrawerActions,
) {
    val reduced = LocalAppearance.current.motion == MotionStyle.REDUCED
    val entrance = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(open, closed, reduced) {
        when {
            reduced -> entrance.snapTo(1f)
            open -> entrance.animateTo(1f, tween(260, easing = LinearEasing))
            closed -> entrance.snapTo(0f)
        }
    }
    var section = 0
    fun Modifier.stagger(): Modifier {
        val index = section++
        return graphicsLayer {
            val local = ((entrance.value - index * 0.04f) / 0.4f).coerceIn(0f, 1f)
            val eased = EaseOutBack.transform(local)
            alpha = local
            translationY = (1f - eased) * 20.dp.toPx()
            val s = 0.94f + 0.06f * eased
            scaleX = s
            scaleY = s
        }
    }

    // Perf item 13: the drawer sits off-screen most of the time, so none of its
    // sections are composed while it is closed and settled. `closed` is only
    // true once the drawer has finished closing, so the content is still
    // composed through the whole open/close animation, and the entrance
    // stagger and logo animation are untouched.
    if (!closed) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(top = 18.dp, bottom = 20.dp)
                .testTag("solina-files-drawer"),
        ) {
            Brand(reduced, open, Modifier.stagger())
            StorageSolina(root, !closed, reduced, Modifier.stagger().padding(top = 16.dp)) { actions.onShortcut(root) }

            SectionTitle(stringResource(R.string.drawer_places), Modifier.stagger())
            val places = remember(root) {
                listOf(
                    Place(R.string.drawer_downloads, Icons.Rounded.Download, "$root/Download", FileKind.FOLDER),
                    Place(R.string.drawer_images, Icons.Rounded.Image, "$root/Pictures", FileKind.IMAGE),
                    Place(R.string.drawer_camera, Icons.Rounded.CameraAlt, "$root/DCIM", FileKind.IMAGE),
                    Place(R.string.drawer_movies, Icons.Rounded.Movie, "$root/Movies", FileKind.VIDEO),
                    Place(R.string.drawer_music, Icons.Rounded.Audiotrack, "$root/Music", FileKind.AUDIO),
                    Place(R.string.drawer_documents, Icons.Rounded.Description, "$root/Documents", FileKind.DOCUMENT),
                )
            }
            val scheme = MaterialTheme.colorScheme
            val dark = isSystemInDarkTheme()
            places.chunked(3).forEachIndexed { row, three ->
                Row(Modifier.fillMaxWidth().stagger().padding(top = if (row == 0) 0.dp else 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    three.forEach { place ->
                        val colors = KindPalette.colors(place.kind, colorful = true, scheme = scheme, dark = dark)
                        PlaceTile(place, colors.container, colors.content, reduced, Modifier.weight(1f)) { actions.onShortcut(place.folder) }
                    }
                }
            }

            if (bookmarks.isNotEmpty()) {
                SectionTitle(stringResource(R.string.common_bookmarks), Modifier.stagger())
                LazyRow(
                    modifier = Modifier.fillMaxWidth().stagger(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(end = 8.dp),
                ) {
                    items(bookmarks, key = { it.path }) { b -> BookmarkChip(b) { actions.onBookmark(b) } }
                }
            }

            SectionTitle(stringResource(R.string.remote_title), Modifier.stagger())
            val manageLabel = stringResource(R.string.drawer_manage_storages)
            val sharingLabel = stringResource(R.string.drawer_wifi_sharing)
            DrawerGroup(
                buildList {
                    add(DrawerLink(manageLabel, Icons.Rounded.Cloud, actions.onNetwork))
                    storages.forEach { c -> add(DrawerLink(c.name.ifBlank { c.host }, Icons.Rounded.CloudQueue) { actions.onStorage(c) }) }
                    add(DrawerLink(sharingLabel, Icons.Rounded.Wifi, actions.onShare))
                },
                Modifier.stagger(),
            )

            VaultCard(actions.onVault, Modifier.stagger().padding(top = 16.dp))
            SectionTitle(stringResource(R.string.common_tools), Modifier.stagger())
            DrawerGroup(
                listOf(
                    DrawerLink(stringResource(R.string.apps_title), Icons.Rounded.Apps, actions.onApps),
                    DrawerLink(stringResource(R.string.color_picker_title), Icons.Rounded.Palette, actions.onColorPicker),
                    DrawerLink(stringResource(R.string.cmedia_measure_title), Icons.Rounded.Straighten, actions.onMeasureTools),
                    DrawerLink(stringResource(R.string.c2_drawer_downloads), Icons.Rounded.Download, actions.onDownloads),
                    DrawerLink(stringResource(R.string.c2_drawer_browser), Icons.Rounded.Public, actions.onBrowser),
                    DrawerLink(stringResource(R.string.c_docs_text_tools), Icons.Rounded.TextFields, actions.onTextTools),
                ),
                Modifier.stagger(),
            )
            val tools = listOf(
                "drawer_languages" to DrawerLink(stringResource(R.string.drawer_languages), Icons.Rounded.Terminal, actions.onLanguages),
                "keys_title" to DrawerLink(stringResource(R.string.keys_title), Icons.Rounded.Key, actions.onSigningKeys),
                "plugin_title" to DrawerLink(stringResource(R.string.plugin_title), Icons.Rounded.Extension, actions.onPlugins),
                "c2_drawer_terminal" to DrawerLink(stringResource(R.string.c2_drawer_terminal), Icons.Rounded.Terminal, actions.onTerminal),
                "c_sys_logcat_title" to DrawerLink(stringResource(R.string.c_sys_logcat_title), Icons.Rounded.BugReport, actions.onLogcat),
                "c_sys_proc_title" to DrawerLink(stringResource(R.string.c_sys_proc_title), Icons.Rounded.Memory, actions.onProcesses),
                "c_sys_batch_title" to DrawerLink(stringResource(R.string.c_sys_batch_title), Icons.Rounded.ManageAccounts, actions.onBatchOps),
                "d_sys_part_title" to DrawerLink(stringResource(R.string.d_sys_part_title), Icons.Rounded.Storage, actions.onPartition),
                "d_sys_setedit_title" to DrawerLink(stringResource(R.string.d_sys_setedit_title), Icons.Rounded.SettingsSuggest, actions.onSetEdit),
                "d_sys_appops_title" to DrawerLink(stringResource(R.string.d_sys_appops_title), Icons.Rounded.AdminPanelSettings, actions.onAppOps),
            )
            val context = androidx.compose.ui.platform.LocalContext.current
            val prefs = remember(context) { context.getSharedPreferences("drawer_tools", 0) }
            val pins = remember(prefs) {
                androidx.compose.runtime.mutableStateOf(prefs.getStringSet("pins", emptySet()).orEmpty().toSet())
            }
            val pinned = tools.filter { it.first in pins.value }.map { it.second }
            if (pinned.isNotEmpty()) DrawerGroup(pinned, Modifier.stagger().padding(top = 8.dp))
            val expanded = androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(prefs.getBoolean("expanded", rootMode)) }
            androidx.compose.material3.TextButton(
                onClick = {
                    expanded.value = !expanded.value
                    prefs.edit().putBoolean("expanded", expanded.value).apply()
                },
                modifier = Modifier.fillMaxWidth().stagger(),
            ) {
                Text(stringResource(R.string.tools_advanced_group) + if (expanded.value) "  −" else "  +")
            }
            if (expanded.value) {
                tools.forEach { (id, tool) ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        DrawerGroup(listOf(tool), Modifier.weight(1f))
                        androidx.compose.material3.IconToggleButton(
                            checked = id in pins.value,
                            onCheckedChange = { checked ->
                                val next = if (checked) pins.value + id else pins.value - id
                                prefs.edit().putStringSet("pins", next).apply()
                                pins.value = next
                            },
                        ) {
                            Text(if (id in pins.value) "★" else "☆", style = MaterialTheme.typography.headlineSmall)
                        }
                    }
                }
                SectionTitle(stringResource(R.string.drawer_system), Modifier.stagger())
                val rootLabel = stringResource(R.string.drawer_root)
                val dataLabel = stringResource(R.string.drawer_data)
                val systemLabel = stringResource(R.string.drawer_system_folder)
                DrawerGroup(
                    buildList {
                        add(DrawerLink(rootLabel, Icons.Rounded.Folder) { actions.onShortcut("/") })
                        if (rootMode) {
                            add(DrawerLink(dataLabel, Icons.Rounded.Storage) { actions.onShortcut("/data") })
                            add(DrawerLink(systemLabel, Icons.Rounded.Memory) { actions.onShortcut("/system") })
                        }
                    },
                    Modifier.stagger(),
                )

            }

            Row(
                Modifier.fillMaxWidth().stagger().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                FooterButton(stringResource(R.string.common_recycle_bin), Icons.Rounded.DeleteSweep, leading = true, modifier = Modifier.weight(1f), onClick = actions.onRecycleBin)
                FooterButton(stringResource(R.string.common_settings), Icons.Rounded.Settings, leading = false, modifier = Modifier.weight(1f), onClick = actions.onSettings)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Brand(reduced: Boolean, animate: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        SolinaMark(reduced, animate, Modifier.size(40.dp))
        Column(Modifier.padding(start = 12.dp)) {
            Text("Solina Files", style = MaterialTheme.typography.headlineSmallEmphasized, color = colors.onSurface)
            Text(stringResource(R.string.drawer_tagline), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun SolinaMark(reduced: Boolean, animate: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val layers = listOf(colors.secondary, colors.tertiary, colors.primary)
    // Perf item 5: the logo drift runs ONLY while the drawer is open. An
    // Animatable driven from LaunchedEffect reproduces the same 3200 ms reverse
    // cycle, gated on `animate`; when closed (or reduced motion) the mark rests
    // at drift 0, exactly as before. (The drawer content is not composed at
    // all while closed — perf item 13 — so this gate is belt and braces.)
    val driftAnim = remember { Animatable(0f) }
    LaunchedEffect(animate, reduced) {
        driftAnim.snapTo(0f)
        // Two sways, then rest: nothing keeps drawing while the drawer sits open.
        if (!reduced) driftAnim.animateTo(2f, tween(1800, easing = FastOutSlowInEasing))
    }
    val drift = driftAnim.value
    Canvas(modifier) {
        val h = size.height / 4.2f
        val gap = (size.height - 3 * h) / 2f
        layers.forEachIndexed { i, c ->
            val shift = sin((drift + i * 0.33f) * 2f * PI.toFloat()) * size.width * 0.14f
            val inset = size.width * (0.16f - i * 0.05f)
            drawRoundRect(
                color = c,
                topLeft = Offset(inset + shift, i * (h + gap)),
                size = Size(size.width - inset * 2f, h),
                cornerRadius = CornerRadius(h / 2f),
            )
        }
    }
}

@Composable
private fun StorageSolina(path: String, open: Boolean, reduced: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val usage = remember(path) { runCatching { StatFs(path).let { it.availableBytes to it.totalBytes } }.getOrNull() }
    val free = usage?.first ?: 0L
    val total = usage?.second ?: 0L
    val used = if (total > 0L) ((total - free).toFloat() / total).coerceIn(0f, 1f) else 0f
    val fill by animateFloatAsState(
        targetValue = if (open || reduced) used else 0f,
        animationSpec = if (reduced) snap() else if (open) tween(900, delayMillis = 180, easing = FastOutSlowInEasing) else tween(240),
        label = "drawer-storage-usage",
    )
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(22.dp),
        color = colors.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth().testTag("drawer-storage"),
    ) {
        Column(
            Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(13.dp)).background(colors.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Storage, contentDescription = null, tint = colors.onPrimaryContainer)
                }
                Column(
                    Modifier.weight(1f).padding(start = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(stringResource(R.string.model_start_home), style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (total > 0L) stringResource(R.string.drawer_free_of, Formatters.size(free), Formatters.size(total))
                        else stringResource(R.string.drawer_tagline),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    stringResource(R.string.ui_percent, (used * 100).roundToInt()),
                    style = MaterialTheme.typography.labelLarge,
                    color = when {
                        used >= 0.9f -> colors.error
                        used >= 0.75f -> colors.tertiary
                        else -> colors.primary
                    },
                )
            }
            Box(
                Modifier.fillMaxWidth().height(10.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceContainerHighest),
            ) {
                Box(
                    Modifier.fillMaxWidth(fill).height(10.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                used >= 0.9f -> colors.error
                                used >= 0.75f -> colors.tertiary
                                else -> colors.primary
                            },
                        ),
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.drawer_used), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                Text(
                    if (total > 0L) Formatters.size((total - free).coerceAtLeast(0L)) else "—",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurface,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PlaceTile(place: Place, container: Color, content: Color, reduced: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(
        if (pressed) 1f else 0f,
        if (reduced) snap() else spring(dampingRatio = 0.45f, stiffness = 520f),
    )
    Column(
        modifier
            .clip(RoundedCornerShape(24.dp))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(58.dp)
                .graphicsLayer {
                    val s = 1f - 0.08f * press
                    scaleX = s
                    scaleY = s
                    rotationZ = 18f * press
                }
                .clip(RoundedCornerShape(20.dp))
                .background(container),
            contentAlignment = Alignment.Center,
        ) {
            Icon(place.icon, contentDescription = null, tint = content, modifier = Modifier.size(26.dp).graphicsLayer { rotationZ = -18f * press })
        }
        Text(
            stringResource(place.label),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BookmarkChip(bookmark: Bookmark, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onClick, shape = CircleShape, color = colors.surfaceContainerHigh) {
        Row(Modifier.padding(start = 6.dp, end = 16.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(32.dp).clip(MaterialShapes.Cookie4Sided.toShape()).background(colors.tertiaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    bookmark.name.take(1).uppercase(),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onTertiaryContainer,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(bookmark.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SectionTitle(text: String, modifier: Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmallEmphasized,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 8.dp, top = 22.dp, bottom = 10.dp).semantics { heading() },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DrawerGroup(links: List<DrawerLink>, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        links.forEachIndexed { i, link ->
            SegmentedListItem(
                onClick = link.onClick,
                shapes = ListItemDefaults.segmentedShapes(i, links.size),
                colors = ListItemDefaults.segmentedColors(containerColor = colors.surfaceBright),
                leadingContent = {
                    Box(
                        Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(colors.secondaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(link.icon, contentDescription = null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
                    }
                },
            ) {
                Text(link.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun VaultCard(onClick: () -> Unit, modifier: Modifier) {
    val state by remember { if (Vault.ready) Vault.store.state else kotlinx.coroutines.flow.MutableStateFlow(VaultStore.State.NONE) }.collectAsState()
    val open = state == VaultStore.State.UNLOCKED
    val turn by animateFloatAsState(if (open) 1f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec())
    val shape = remember { RoundedCornerShape(28.dp) }
    Surface(
        onClick = onClick,
        shape = shape,
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        modifier = modifier.fillMaxWidth().testTag("drawer-vault"),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(44.dp)
                    .graphicsLayer { rotationZ = turn * 45f }
                    .clip(MaterialShapes.Cookie7Sided.toShape())
                    .background(MaterialTheme.colorScheme.tertiary),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (open) Icons.Rounded.LockOpen else Icons.Rounded.EnhancedEncryption,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onTertiary,
                    modifier = Modifier.size(22.dp).graphicsLayer { rotationZ = -turn * 45f },
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.vault_drawer), style = MaterialTheme.typography.titleMediumEmphasized)
                Text(
                    stringResource(
                        when (state) {
                            VaultStore.State.NONE -> R.string.vault_drawer_none
                            VaultStore.State.LOCKED -> R.string.vault_status_locked
                            VaultStore.State.UNLOCKED -> R.string.vault_status_open
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.8f),
                )
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FooterButton(label: String, icon: ImageVector, leading: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val outer = 28.dp
    val inner = 8.dp
    val shape = if (leading) {
        RoundedCornerShape(topStart = outer, bottomStart = outer, topEnd = inner, bottomEnd = inner)
    } else {
        RoundedCornerShape(topStart = inner, bottomStart = inner, topEnd = outer, bottomEnd = outer)
    }
    FilledTonalButton(
        onClick = onClick,
        shapes = ButtonShapes(shape = shape, pressedShape = RoundedCornerShape(16.dp)),
        modifier = modifier.heightIn(min = 60.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

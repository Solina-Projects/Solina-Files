package ir.solina.files.ui

import android.app.Application
import android.net.Uri
import android.os.Environment
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animate
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.core.bookmarks.Bookmark
import ir.solina.files.core.bookmarks.Bookmarks
import ir.solina.files.core.data.SettingsRepository
import ir.solina.files.core.model.ThemeMode
import ir.solina.files.core.data.SolinaSettings
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.open.OpenResolver
import ir.solina.files.core.open.OpenTarget
import ir.solina.files.core.open.Opener
import ir.solina.files.core.permission.rememberStorageAccessState
import ir.solina.files.core.remote.RemoteConnection
import ir.solina.files.core.remote.RemoteUri
import ir.solina.files.core.root.RootManager
import ir.solina.files.core.util.Formatters
import ir.solina.files.core.util.IntentUtils
import ir.solina.files.feature.apk.ApkDialog
import ir.solina.files.feature.apk.ApkDialogActions
import ir.solina.files.feature.apk.ApkInfoScreen
import ir.solina.files.feature.apk.ApkModsScreen
import ir.solina.files.feature.apk.BundleConvertScreen
import ir.solina.files.feature.apk.Il2CppScreen
import ir.solina.files.feature.apk.JiaguScreen
import ir.solina.files.feature.apk.LsPatchScreen
import ir.solina.files.feature.apk.ManifestEditorScreen
import ir.solina.files.feature.apk.InstallPolicy
import ir.solina.files.feature.apk.ObfuscateScreen
import ir.solina.files.feature.apk.SignApkDialog
import ir.solina.files.feature.apk.SplitInstallDialog
import ir.solina.files.feature.apps.AppsActions
import ir.solina.files.feature.apps.AppsScreen
import ir.solina.files.feature.archive.ArchiveActions
import ir.solina.files.feature.archive.ArchiveScreen
import ir.solina.files.feature.browser.BrowserScreen
import ir.solina.files.feature.arsc.ArscEditorScreen
import ir.solina.files.feature.color.ColorPickerScreen
import ir.solina.files.feature.compare.CompareScreen
import ir.solina.files.feature.payload.PayloadScreen
import ir.solina.files.feature.dex.DexScreen
import ir.solina.files.feature.discovery.DiscoveryScreen
import ir.solina.files.feature.download.DownloadsScreen
import ir.solina.files.feature.editor.TextEditorScreen
import ir.solina.files.feature.explorer.ExplorerScreen
import ir.solina.files.feature.explorer.ExplorerViewModel
import ir.solina.files.feature.hex.HexEditorScreen
import ir.solina.files.feature.home.HomeScreen
import ir.solina.files.feature.keys.ImportKeyDialog
import ir.solina.files.feature.keys.SigningKeysScreen
import ir.solina.files.feature.plugin.PluginsScreen
import ir.solina.files.feature.markdown.MarkdownScreen
import ir.solina.files.feature.translate.TranslationScreen
import ir.solina.files.feature.media.FontViewerScreen
import ir.solina.files.feature.pdf.PdfReaderScreen
import ir.solina.files.feature.pdf.ReaderSource
import ir.solina.files.feature.media.ImageEditorScreen
import ir.solina.files.feature.media.ImageViewerScreen
import ir.solina.files.feature.media.MeasureToolsScreen
import ir.solina.files.feature.media.MusicPlayerSheet
import ir.solina.files.feature.media.VideoPlayerScreen
import ir.solina.files.feature.media.VideoToolsScreen
import ir.solina.files.feature.ninepatch.NinePatchScreen
import ir.solina.files.feature.native.SoPatcherScreen
import ir.solina.files.feature.native.DisassemblerScreen
import ir.solina.files.feature.open.OpenWithDialog
import ir.solina.files.feature.remote.RemoteScreen
import ir.solina.files.feature.search.SearchScreen
import ir.solina.files.feature.settings.SettingsPage
import ir.solina.files.feature.settings.SettingsScreen
import ir.solina.files.feature.settings.ToolbarTab
import ir.solina.files.feature.share.ShareScreen
import ir.solina.files.feature.sync.FolderSyncScreen
import ir.solina.files.feature.sqlite.SqliteScreen
import ir.solina.files.feature.docs.JsonScreen
import ir.solina.files.feature.docs.OfficePreviewScreen
import ir.solina.files.feature.docs.SvgScreen
import ir.solina.files.feature.docs.TextBatchScreen
import ir.solina.files.feature.logcat.LogcatScreen
import ir.solina.files.feature.process.ProcessScreen
import ir.solina.files.feature.appops.AppOpsScreen
import ir.solina.files.feature.batchops.BatchOpsScreen
import ir.solina.files.feature.partition.PartitionScreen
import ir.solina.files.feature.setedit.SetEditScreen
import ir.solina.files.feature.termux.LanguagesScreen
import ir.solina.files.feature.terminal.TerminalScreen
import ir.solina.files.feature.trash.RecycleBinScreen
import ir.solina.files.ui.drawer.DrawerActions
import ir.solina.files.ui.drawer.SolinaDrawerContent
import java.io.File
import ir.solina.files.ui.expressive.Art
import ir.solina.files.ui.expressive.ExpressiveHero
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

sealed interface Route {
    data object Home : Route
    data object Files : Route
    data object Settings : Route
    data class Customize(val tab: ToolbarTab) : Route
    data object RecycleBin : Route
    data class Editor(val path: String) : Route
    data class Markdown(val path: String) : Route
    data class NinePatch(val path: String) : Route
    data class Hex(val path: String) : Route
    data class Search(val root: String) : Route
    data class ApkInfo(val path: String) : Route
    data class Archive(val path: String) : Route
    data class Image(val path: String) : Route
    data class Video(val path: String) : Route
    /** Batch C: image editor + EXIF editing. */
    data class ImageEditor(val path: String) : Route
    /** Batch C: video tools (trim / stream extract / transcode). */
    data class VideoTools(val path: String) : Route
    /** Batch C: screen ruler + decibel meter. */
    data object MeasureTools : Route
    data class Font(val path: String) : Route
    data class Pdf(val path: String?, val uri: String?, val external: Boolean = false) : Route
    data object Apps : Route
    data object Remote : Route
    data object Discovery : Route
    data object FolderSync : Route
    data object Languages : Route
    data object ColorPicker : Route
    data object SigningKeys : Route
    data object Plugins : Route
    data object Share : Route
    data class Dex(val path: String) : Route
    /** Batch B1: IL2CPP metadata dumper. */
    data class Il2Cpp(val path: String) : Route
    /** Batch B1: Jiagu unpacker (root memory dump + offline rebuild). */
    data class Jiagu(val path: String) : Route
    data class LsPatch(val path: String) : Route
    data class Manifest(val path: String) : Route
    data class SoPatcher(val path: String) : Route
    /** Batch C: ARM64 disassembler (gap 16). */
    data class Disassembler(val path: String, val lib: String?) : Route
    /** Batch C: built-in terminal (gap 27). */
    data object Terminal : Route
    /** Batch C: built-in downloader + browser (gap 28). */
    data object Downloads : Route
    data object Browser : Route
    data class Compare(val left: String, val right: String) : Route
    /** Batch B1: OTA payload.bin viewer. */
    data class Payload(val path: String) : Route
    data class Arsc(val path: String, val entry: String?) : Route
    /** Batch B2: APK translation mode. */
    data class Translate(val path: String, val entry: String?) : Route
    /** Batch B2: APKS / XAPK conversion. */
    data class BundleConvert(val path: String) : Route
    /** Batch B2: APK obfuscation suite. */
    data class Obfuscate(val path: String) : Route
    /** Batch B2: one-click APK mods. */
    data class ApkMods(val path: String) : Route
    /** Batch C: SQLite editor, logcat reader, process manager, batch app ops. */
    data class Sqlite(val path: String) : Route
    /** Batch C-4: JSON viewer, SVG viewer, Office preview, text batch tools. */
    data class Json(val path: String) : Route
    data class Svg(val path: String) : Route
    data class Office(val path: String) : Route
    data object TextBatch : Route
    data object Logcat : Route
    data object Processes : Route
    data object BatchOps : Route
    /** Batch D: partition dumper / boot image tools (gap 17). */
    data object Partition : Route
    /** Batch D: SetEdit + Smart App Ops (gap 18). */
    data object SetEdit : Route
    data object AppOps : Route
}

private sealed interface OpenDialog {
    data class Apk(val path: String) : OpenDialog
    data class SplitInstall(val path: String) : OpenDialog
    data class OpenWith(val item: FileItem) : OpenDialog
    data class SignApk(val item: FileItem) : OpenDialog
    data class Music(val path: String) : OpenDialog
    data class ImportKey(val path: String) : OpenDialog
}

// Perf item 7: @Immutable so receivers can skip when the instance is reused;
// the single instance is created once with remember below, keyed on the
// values the callbacks depend on.
@Immutable
private class ShellActions(
    val push: (Route) -> Unit,
    val pop: () -> Unit,
    val replace: (Route) -> Unit,
    val openFile: (FileItem) -> Unit,
    val openWith: (FileItem) -> Unit,
    val openWithOpener: (FileItem, Opener) -> Unit,
    val signApk: (FileItem) -> Unit,
    val locate: (folder: String, reveal: String?) -> Unit,
    val finish: () -> Unit,
    val openVault: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppShell(
    settings: SolinaSettings,
    settingsRepo: SettingsRepository,
    startPath: String? = null,
    startPathOther: String? = null,
    incoming: ReaderSource? = null,
    incomingFile: Uri? = null,
    onIncomingDone: () -> Unit = {},
) {
    val access = rememberStorageAccessState()
    if (!access.granted) {
        if (incoming?.uri != null) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                PdfReaderScreen(source = incoming, rootEnabled = false, onBack = onIncomingDone, onOpenWith = null)
            }
            return
        }
        PermissionScreen(onGrant = access.request)
        return
    }

    val context = LocalContext.current
    val app = context.applicationContext as Application
    val vm: ExplorerViewModel = viewModel(factory = ExplorerViewModel.factory(app))
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val stack = remember { RouteStack(app) }
    val route = stack.route
    var visitedOtherRoute by remember { mutableStateOf(false) }
    var openDialog by remember { mutableStateOf<OpenDialog?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val saveable = rememberSaveableStateHolder()
    val motion = MaterialTheme.motionScheme
    val side = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1

    val root = remember { Environment.getExternalStorageDirectory()?.absolutePath ?: "/storage/emulated/0" }
    val sidebarBookmarks by remember(vm) {
        vm.state.map { s -> Bookmarks.inGroup(s.bookmarks, Bookmarks.DEFAULT_GROUP) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(emptyList())
    val storages by remember(vm) {
        vm.state.map { it.storages }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(emptyList())

    LaunchedEffect(incoming) {
        incoming?.let { stack.push(Route.Pdf(it.path, it.uri, external = true)) }
    }

    LaunchedEffect(startPath, startPathOther) {
        startPath?.let { vm.openPath(vm.state.value.active, it) }
        startPathOther?.let { vm.openPath(vm.state.value.inactive, it) }
    }

    LaunchedEffect(incomingFile) {
        incomingFile?.let { vm.locateIncoming(it) }
    }

    LaunchedEffect(route) {
        if (route == Route.Files) {
            if (visitedOtherRoute) {
                vm.refreshAll()
                vm.checkRemoteEdits()
            }
        } else {
            visitedOtherRoute = true
        }
    }

    fun message(text: String) {
        scope.launch { snackbar.showSnackbar(text) }
    }

    fun openWith(item: FileItem, opener: Opener) {
        when (opener) {
            Opener.APK_VIEWER -> openDialog = OpenDialog.Apk(item.path)
            Opener.SPLIT_APK_INSTALLER -> openDialog = OpenDialog.SplitInstall(item.path)
            Opener.ARCHIVE_VIEWER -> stack.push(Route.Archive(item.path))
            Opener.TEXT_EDITOR -> stack.push(Route.Editor(item.path))
            Opener.MARKDOWN_VIEWER -> stack.push(Route.Markdown(item.path))
            Opener.NINE_PATCH_EDITOR -> stack.push(Route.NinePatch(item.path))
            Opener.SIGNING_KEY -> openDialog = OpenDialog.ImportKey(item.path)
            Opener.HEX_EDITOR -> stack.push(Route.Hex(item.path))
            Opener.IMAGE_VIEWER -> stack.push(Route.Image(item.path))
            Opener.VIDEO_PLAYER -> stack.push(Route.Video(item.path))
            Opener.MUSIC_PLAYER -> openDialog = OpenDialog.Music(item.path)
            Opener.FONT_VIEWER -> stack.push(Route.Font(item.path))
            Opener.PDF_READER -> stack.push(Route.Pdf(item.path, null))
            Opener.DEX_EDITOR -> stack.push(Route.Dex(item.path))
            Opener.ARSC_EDITOR -> stack.push(Route.Arsc(item.path, null))
            Opener.PAYLOAD_VIEWER -> stack.push(Route.Payload(item.path))
            Opener.SQLITE_EDITOR -> stack.push(Route.Sqlite(item.path))
            Opener.JSON_VIEWER -> stack.push(Route.Json(item.path))
            Opener.SVG_VIEWER -> stack.push(Route.Svg(item.path))
            Opener.OFFICE_PREVIEW -> stack.push(Route.Office(item.path))
        }
    }

    fun openFile(item: FileItem) {
        when (val target = OpenResolver.resolve(item, settings.openDefaults)) {
            null -> openDialog = OpenDialog.OpenWith(item)
            is OpenTarget.BuiltIn -> openWith(item, target.opener)
            is OpenTarget.App ->
                if (!IntentUtils.openIn(context, item, target.packageName, target.activity)) openDialog = OpenDialog.OpenWith(item)
        }
    }

    fun locate(folder: String, reveal: String?) {
        stack.clear()
        openDialog = null
        vm.showInFolder(vm.state.value.active, folder, reveal)
    }

    // Perf item 7: one remembered instance (keyed on the values the
    // callbacks read) so every Screen() receiver can skip when it is reused.
    val actions = remember(stack, vm, settings, onIncomingDone) {
        ShellActions(
            push = { stack.push(it) },
            pop = { stack.pop() },
            replace = { stack.replace(it) },
            openFile = { openFile(it) },
            openWith = { openDialog = OpenDialog.OpenWith(it) },
            openWithOpener = { item, opener -> openWith(item, opener) },
            signApk = { openDialog = OpenDialog.SignApk(it) },
            locate = { folder, reveal -> locate(folder, reveal) },
            finish = onIncomingDone,
            openVault = {
                stack.clear()
                vm.openVault()
            },
        )
    }

    BackHandler(enabled = drawerState.isOpen) { scope.launch { drawerState.close() } }
    // Predictive back: while the gesture is dragged the top screen shrinks and shifts
    // away with the finger (read in graphicsLayer, so no recomposition). Releasing
    // completes the pop (AnimatedContent then finishes the exit); cancelling springs back.
    var backProgress by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler(
        enabled = route == Route.Settings || route is Route.Customize || route == Route.RecycleBin || route is Route.Search || route is Route.ApkInfo ||
            route is Route.LsPatch || route is Route.Manifest || route is Route.SoPatcher ||
            route is Route.Translate || route is Route.BundleConvert ||
            route is Route.Obfuscate || route is Route.ApkMods ||
            route == Route.ColorPicker ||
            route is Route.Sqlite || route == Route.Logcat || route == Route.Processes || route == Route.BatchOps ||
            route == Route.Partition || route == Route.SetEdit || route == Route.AppOps ||
            route is Route.Json || route is Route.Svg || route is Route.Office || route == Route.TextBatch ||
            route is Route.Disassembler || route == Route.Terminal ||
            route == Route.Downloads || route == Route.Browser,
    ) { events ->
        try {
            events.collect { backProgress = it.progress }
            stack.pop()
            scope.launch {
                delay(400)
                backProgress = 0f
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                animate(backProgress, 0f, animationSpec = spring(dampingRatio = 0.8f, stiffness = 500f)) { v, _ -> backProgress = v }
            }
            throw e
        }
    }

    fun go(path: String) {
        vm.openPath(vm.state.value.active, path)
        scope.launch { drawerState.close() }
        stack.clear()
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = route == Route.Files,
        drawerContent = {
            ModalDrawerSheet(
                drawerShape = RoundedCornerShape(topEnd = 40.dp, bottomEnd = 40.dp),
                drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                fun push(r: Route) {
                    scope.launch { drawerState.close() }
                    stack.push(r)
                }
                // Perf item 7: one remembered instance — every callback here
                // only reads stable values (vm, scope, drawerState, stack)
                // or vm.state at call time, so the instance never goes stale.
                val drawerActions = remember {
                    DrawerActions(
                        onShortcut = ::go,
                        onBookmark = { b ->
                            vm.openBookmark(vm.state.value.active, b)
                            scope.launch { drawerState.close() }
                            stack.clear()
                        },
                        onRecycleBin = { push(Route.RecycleBin) },
                        onApps = { push(Route.Apps) },
                        onNetwork = { push(Route.Remote) },
                        onStorage = { c ->
                            vm.openPath(vm.state.value.active, RemoteUri.of(c.id, c.initialPath))
                            scope.launch { drawerState.close() }
                            stack.clear()
                        },
                        onLanguages = { push(Route.Languages) },
                        onSettings = { push(Route.Settings) },
                        onShare = { push(Route.Share) },
                        onColorPicker = { push(Route.ColorPicker) },
                        onMeasureTools = { push(Route.MeasureTools) },
                        onSigningKeys = { push(Route.SigningKeys) },
                        onPlugins = { push(Route.Plugins) },
                        onTerminal = { push(Route.Terminal) },
                        onDownloads = { push(Route.Downloads) },
                        onBrowser = { push(Route.Browser) },
                        onLogcat = { push(Route.Logcat) },
                        onProcesses = { push(Route.Processes) },
                        onBatchOps = { push(Route.BatchOps) },
                        onPartition = { push(Route.Partition) },
                        onSetEdit = { push(Route.SetEdit) },
                        onAppOps = { push(Route.AppOps) },
                        onTextTools = { push(Route.TextBatch) },
                        onVault = {
                            vm.openVault()
                            scope.launch { drawerState.close() }
                            stack.clear()
                        },
                    )
                }
                SolinaDrawerContent(
                    root = root,
                    rootMode = settings.rootAccess,
                    bookmarks = sidebarBookmarks,
                    storages = storages,
                    open = drawerState.targetValue == DrawerValue.Open,
                    closed = drawerState.currentValue == DrawerValue.Closed && drawerState.targetValue == DrawerValue.Closed,
                    actions = drawerActions,
                )
            }
        },
    ) {
        Box(Modifier.fillMaxSize()) {
            // Perf item 4: ExplorerScreen is composed only on the Files route.
            // The ViewModel stays hoisted above (created at the top of
            // AppShell), so its state survives; only the UI leaves the tree.
            if (route == Route.Files) {
                ExplorerScreen(
                    vm = vm,
                    onOpenFile = { openFile(it) },
                    onOpenWithOpener = { item, opener -> openWith(item, opener) },
                    onOpenWith = { openDialog = OpenDialog.OpenWith(it) },
                    onCompare = { a, b -> stack.push(Route.Compare(a.path, b.path)) },
                    onOpenSearch = { stack.push(Route.Search(it)) },
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    onCustomize = { tab -> stack.push(Route.Customize(tab)) },
                    drawerOpen = drawerState.isOpen,
                )
            }
            AnimatedContent(
                targetState = stack.top,
                contentKey = { it?.key },
                transitionSpec = {
                    val entering = (targetState?.key ?: -1L) > (initialState?.key ?: -1L)
                    if (entering) {
                        (slideInHorizontally(motion.defaultSpatialSpec()) { w -> side * w / 3 } + fadeIn(motion.defaultEffectsSpec()))
                            .togetherWith(fadeOut(motion.fastEffectsSpec()))
                    } else {
                        fadeIn(motion.fastEffectsSpec())
                            .togetherWith(slideOutHorizontally(motion.defaultSpatialSpec()) { w -> side * w / 3 } + fadeOut(motion.defaultEffectsSpec()))
                    }
                },
            ) { entry ->
                if (entry != null) {
                    DisposableEffect(entry) {
                        onDispose {
                            if (!stack.contains(entry)) {
                                entry.viewModelStore.clear()
                                saveable.removeState(entry.key)
                            }
                        }
                    }
                    saveable.SaveableStateProvider(entry.key) {
                        CompositionLocalProvider(LocalViewModelStoreOwner provides entry) {
                            Surface(
                                Modifier.fillMaxSize().graphicsLayer {
                                    val p = backProgress
                                    val k = 1f - 0.08f * p
                                    scaleX = k
                                    scaleY = k
                                    translationX = side * size.width * 0.06f * p
                                },
                                color = MaterialTheme.colorScheme.background,
                            ) {
                                Screen(entry.route, settings, settingsRepo, vm, actions)
                            }
                        }
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
        }
    }

    val policy = InstallPolicy(
        rootMode = settings.rootAccess,
        installWithRoot = settings.installWithRoot,
        verifyFirst = settings.verifyBeforeInstall,
    )
    when (val d = openDialog) {
        null -> Unit
        is OpenDialog.Apk -> ApkDialog(
            path = d.path,
            policy = policy,
            actions = ApkDialogActions(
                onView = { stack.push(Route.Archive(d.path)) },
                onSign = { openDialog = OpenDialog.SignApk(FileItem.of(File(d.path))) },
                onDetails = { openDialog = null; stack.push(Route.ApkInfo(d.path)) },
                onDexTools = { openDialog = null; stack.push(Route.Dex(d.path)) },
                onIl2Cpp = { openDialog = null; stack.push(Route.Il2Cpp(d.path)) },
                onJiagu = { openDialog = null; stack.push(Route.Jiagu(d.path)) },
                onLsPatch = { openDialog = null; stack.push(Route.LsPatch(d.path)) },
                onManifest = { openDialog = null; stack.push(Route.Manifest(d.path)) },
                onSoPatcher = { openDialog = null; stack.push(Route.SoPatcher(d.path)) },
                onTranslate = { openDialog = null; stack.push(Route.Translate(d.path, null)) },
                onObfuscate = { openDialog = null; stack.push(Route.Obfuscate(d.path)) },
                onApkMods = { openDialog = null; stack.push(Route.ApkMods(d.path)) },
                onGoTo = { folder, reveal -> locate(folder, reveal) },
                onMessage = ::message,
            ),
            onDismiss = { openDialog = null },
        )
        is OpenDialog.SplitInstall -> SplitInstallDialog(
            path = d.path,
            policy = policy,
            onView = { stack.push(Route.Archive(d.path)) },
            onDismiss = { openDialog = null },
            onConvert = { openDialog = null; stack.push(Route.BundleConvert(d.path)) },
        )
        is OpenDialog.OpenWith -> OpenWithDialog(
            item = d.item,
            onBuiltIn = { opener -> openDialog = null; openWith(d.item, opener) },
            onApp = { target, mime ->
                openDialog = null
                if (!IntentUtils.openIn(context, d.item, target.packageName, target.activity, mime)) message(tr(R.string.ui_open_in_app_failed))
            },
            onSetDefault = { target ->
                val ext = d.item.extension
                scope.launch { settingsRepo.setOpenDefault(ext, target) }
                message(if (ext.isEmpty()) tr(R.string.ui_default_no_extension) else tr(R.string.ui_default_for_ext, ext))
                openDialog = null
                when (target) {
                    is OpenTarget.BuiltIn -> openWith(d.item, target.opener)
                    is OpenTarget.App -> IntentUtils.openIn(context, d.item, target.packageName, target.activity)
                }
            },
            onDismiss = { openDialog = null },
        )
        is OpenDialog.Music -> MusicPlayerSheet(
            path = d.path,
            showHidden = settings.showHidden,
            onDismiss = { openDialog = null },
        )
        is OpenDialog.SignApk -> SignApkDialog(
            item = d.item,
            onConfirm = { request -> vm.signApk(d.item, request); openDialog = null },
            onDismiss = { openDialog = null },
        )
        is OpenDialog.ImportKey -> ImportKeyDialog(d.path) { result ->
            openDialog = null
            result?.let(::message)
        }
    }
}

@Composable
private fun Screen(
    r: Route,
    settings: SolinaSettings,
    settingsRepo: SettingsRepository,
    vm: ExplorerViewModel,
    actions: ShellActions,
) {
    when (r) {
        Route.Home -> {
            val scope = rememberCoroutineScope()
            HomeScreen(
                dualPanePreferred = settings.dualPanePreferred,
                onBrowse = { dual ->
                    scope.launch { settingsRepo.setDualPanePreferred(dual) }
                    actions.pop()
                },
                onOpenFolder = { path -> actions.locate(path, null) },
                onSearch = { actions.push(Route.Search(vm.state.value.activePane.path)) },
                onSettings = { actions.push(Route.Settings) },
                isDarkTheme = settings.appearance.themeMode == ThemeMode.DARK,
                onToggleTheme = {
                    scope.launch {
                        settingsRepo.editAppearance {
                            it.copy(themeMode = if (settings.appearance.themeMode == ThemeMode.DARK) ThemeMode.LIGHT else ThemeMode.DARK)
                        }
                    }
                },
            )
        }
        Route.Files -> Unit
        Route.Settings -> {
            val s = rememberCoroutineScope()
            val rootState by RootManager.state.collectAsStateWithLifecycle()
            // Perf item 16: select only the active folder path instead of
            // subscribing to the whole explorer state, so explorer list and
            // selection changes do not recompose this screen.
            val activeFolder by remember(vm) { vm.selectState { it.activePane.path } }.collectAsStateWithLifecycle()
            SettingsScreen(
                settings = settings,
                repo = settingsRepo,
                rootState = rootState,
                onRootAccess = { v -> s.launch { settingsRepo.setRootAccess(v && RootManager.request()) } },
                onOpenRecycleBin = { actions.push(Route.RecycleBin) },
                activeFolder = activeFolder,
                onBack = actions.pop,
                onOpenVault = actions.openVault,
            )
        }
        is Route.Customize -> {
            val s = rememberCoroutineScope()
            val rootState by RootManager.state.collectAsStateWithLifecycle()
            // Perf item 16: select only the active folder path instead of
            // subscribing to the whole explorer state, so explorer list and
            // selection changes do not recompose this screen.
            val activeFolder by remember(vm) { vm.selectState { it.activePane.path } }.collectAsStateWithLifecycle()
            SettingsScreen(
                settings = settings,
                repo = settingsRepo,
                rootState = rootState,
                onRootAccess = { v -> s.launch { settingsRepo.setRootAccess(v && RootManager.request()) } },
                onOpenRecycleBin = { actions.push(Route.RecycleBin) },
                activeFolder = activeFolder,
                onBack = actions.pop,
                startPage = SettingsPage.TOOLBAR,
                startTab = r.tab,
            )
        }
        Route.RecycleBin -> RecycleBinScreen(
            onBack = actions.pop,
            onChanged = { vm.refreshAll() },
        )
        is Route.Editor -> {
            val s = rememberCoroutineScope()
            TextEditorScreen(
                path = r.path,
                onBack = actions.pop,
                rootEnabled = settings.rootAccess,
                prefs = settings.editor,
                onPrefs = { p -> s.launch { settingsRepo.setEditorPrefs(p) } },
                onOpenHex = { actions.replace(Route.Hex(r.path)) },
                onPreview = if (File(r.path).extension.lowercase() in OpenResolver.markdown) ({ actions.push(Route.Markdown(r.path)) }) else null,
            )
        }
        is Route.NinePatch -> NinePatchScreen(path = r.path, rootEnabled = settings.rootAccess, onBack = actions.pop)
        is Route.Markdown -> MarkdownScreen(
            path = r.path,
            rootEnabled = settings.rootAccess,
            onBack = actions.pop,
            onEdit = { actions.push(Route.Editor(r.path)) },
            onOpenLocal = { p ->
                if (File(p).extension.lowercase() in OpenResolver.markdown) actions.push(Route.Markdown(p)) else actions.openFile(FileItem.of(File(p)))
            },
        )
        is Route.Hex -> HexEditorScreen(path = r.path, onBack = actions.pop, rootEnabled = settings.rootAccess)
        is Route.ApkInfo -> ApkInfoScreen(
            path = r.path,
            onBack = actions.pop,
            onSign = { actions.signApk(FileItem.of(File(r.path))) },
            onLsPatch = { actions.push(Route.LsPatch(r.path)) },
            onManifest = { actions.push(Route.Manifest(r.path)) },
            onSoPatcher = { actions.push(Route.SoPatcher(r.path)) },
            onObfuscate = { actions.push(Route.Obfuscate(r.path)) },
            onApkMods = { actions.push(Route.ApkMods(r.path)) },
        )
        is Route.LsPatch -> LsPatchScreen(path = r.path, onBack = actions.pop)
        is Route.Manifest -> ManifestEditorScreen(
            path = r.path,
            onBack = actions.pop,
            onSignApk = { p -> actions.signApk(FileItem.of(File(p))) },
        )
        is Route.SoPatcher -> SoPatcherScreen(
            path = r.path,
            onBack = actions.pop,
            onSignApk = { p -> actions.signApk(FileItem.of(File(p))) },
            onDisassemble = { lib -> actions.push(Route.Disassembler(r.path, lib)) },
        )
        is Route.Disassembler -> DisassemblerScreen(
            path = r.path,
            lib = r.lib,
            onBack = actions.pop,
            onOpenHex = { actions.replace(Route.Hex(it)) },
        )
        Route.Terminal -> TerminalScreen(onBack = actions.pop)
        Route.Downloads -> DownloadsScreen(
            onBack = actions.pop,
            onLocate = actions.locate,
        )
        Route.Browser -> BrowserScreen(
            onBack = actions.pop,
            onOpenDownloads = { actions.push(Route.Downloads) },
        )
        is Route.Obfuscate -> ObfuscateScreen(path = r.path, onBack = actions.pop)
        is Route.ApkMods -> ApkModsScreen(path = r.path, onBack = actions.pop)
        is Route.Sqlite -> SqliteScreen(path = r.path, onBack = actions.pop)
        Route.Logcat -> LogcatScreen(onBack = actions.pop)
        Route.Processes -> ProcessScreen(onBack = actions.pop)
        Route.BatchOps -> BatchOpsScreen(onBack = actions.pop)
        Route.Partition -> PartitionScreen(onBack = actions.pop)
        Route.SetEdit -> SetEditScreen(onBack = actions.pop)
        Route.AppOps -> AppOpsScreen(onBack = actions.pop)
        is Route.Json -> JsonScreen(path = r.path, onBack = actions.pop)
        is Route.Svg -> SvgScreen(path = r.path, onBack = actions.pop)
        is Route.Office -> OfficePreviewScreen(path = r.path, onBack = actions.pop)
        Route.TextBatch -> TextBatchScreen(onBack = actions.pop)
        is Route.Archive -> {
            // Perf item 16: select only the inactive pane path instead of
            // reading the whole explorer state, so explorer changes do not
            // recompose the archive screen.
            val otherPaneDir by remember(vm) { vm.selectState { it.pane(it.inactive).path } }.collectAsStateWithLifecycle()
            ArchiveScreen(
                path = r.path,
                otherPaneDir = otherPaneDir,
                actions = ArchiveActions(
                    onBack = actions.pop,
                    onOpenFile = { file -> actions.openFile(FileItem.of(file)) },
                    onSignApk = { p -> actions.signApk(FileItem.of(File(p))) },
                    onLocate = actions.locate,
                    onOpenArsc = { archive, entry -> actions.push(Route.Arsc(archive, entry)) },
                ),
            )
        }
        is Route.Image -> ImageViewerScreen(
            path = r.path,
            showHidden = settings.showHidden,
            onBack = actions.pop,
            onOpenWith = actions.openWith,
            onEdit = { actions.push(Route.ImageEditor(it)) },
        )
        is Route.Video -> VideoPlayerScreen(
            path = r.path,
            showHidden = settings.showHidden,
            onBack = actions.pop,
            onTools = { actions.push(Route.VideoTools(r.path)) },
        )
        is Route.ImageEditor -> ImageEditorScreen(path = r.path, onBack = actions.pop)
        is Route.VideoTools -> VideoToolsScreen(path = r.path, onBack = actions.pop)
        Route.MeasureTools -> MeasureToolsScreen(onBack = actions.pop)
        is Route.Font -> FontViewerScreen(path = r.path, onBack = actions.pop)
        is Route.Pdf -> PdfReaderScreen(
            source = ReaderSource(r.path, r.uri),
            rootEnabled = settings.rootAccess,
            onBack = if (r.external) actions.finish else actions.pop,
            onOpenWith = r.path?.let { p -> { actions.openWith(FileItem.of(File(p))) } },
        )
        is Route.Dex -> DexScreen(
            path = r.path,
            onBack = actions.pop,
            onLocate = actions.locate,
            onSignApk = { p -> actions.signApk(FileItem.of(File(p))) },
        )
        is Route.Il2Cpp -> Il2CppScreen(
            path = r.path,
            onBack = actions.pop,
            onLocate = actions.locate,
        )
        is Route.Jiagu -> JiaguScreen(
            path = r.path,
            onBack = actions.pop,
            onLocate = actions.locate,
            onSignApk = { p -> actions.signApk(FileItem.of(File(p))) },
        )
        is Route.Arsc -> ArscEditorScreen(
            path = r.path,
            entry = r.entry,
            rootEnabled = settings.rootAccess,
            onBack = actions.pop,
            onSignApk = { p -> actions.signApk(FileItem.of(File(p))) },
            onTranslate = { p, e -> actions.push(Route.Translate(p, e)) },
        )
        is Route.Translate -> TranslationScreen(
            path = r.path,
            entry = r.entry,
            rootEnabled = settings.rootAccess,
            onBack = actions.pop,
            onSignApk = { p -> actions.signApk(FileItem.of(File(p))) },
        )
        is Route.BundleConvert -> BundleConvertScreen(
            path = r.path,
            policy = InstallPolicy(settings.rootAccess, settings.installWithRoot, settings.verifyBeforeInstall),
            onBack = actions.pop,
            onLocate = actions.locate,
        )
        is Route.Compare -> CompareScreen(
            leftPath = r.left,
            rightPath = r.right,
            rootEnabled = settings.rootAccess,
            onBack = actions.pop,
        )
        is Route.Payload -> PayloadScreen(
            path = r.path,
            onBack = actions.pop,
        )
        Route.Languages -> LanguagesScreen(onBack = actions.pop)
        Route.ColorPicker -> ColorPickerScreen(onBack = actions.pop)
        Route.Share -> {
            // Perf item 16: select only the active pane path instead of
            // reading the whole explorer state.
            val currentFolder by remember(vm) { vm.selectState { it.pane(it.active).path } }.collectAsStateWithLifecycle()
            ShareScreen(
                currentFolder = currentFolder.takeUnless { RemoteUri.isRemote(it) }
                    ?: android.os.Environment.getExternalStorageDirectory().path,
                onBack = actions.pop,
            )
        }
        Route.SigningKeys -> {
            // Perf item 16: select only the active pane path instead of
            // reading the whole explorer state.
            val exportDir by remember(vm) { vm.selectState { it.pane(it.active).path } }.collectAsStateWithLifecycle()
            SigningKeysScreen(
                exportDir = exportDir.takeUnless { RemoteUri.isRemote(it) }
                    ?: android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).path,
                onBack = actions.pop,
                onLocate = actions.locate,
            )
        }
        Route.Plugins -> PluginsScreen(onBack = actions.pop)
        Route.Remote -> {
            // Perf item 16: select only the active pane path instead of
            // reading the whole explorer state.
            val localDir by remember(vm) { vm.selectState { it.pane(it.active).path } }.collectAsStateWithLifecycle()
            RemoteScreen(
                onBack = actions.pop,
                onOpenLocalFile = { actions.openFile(FileItem.of(File(it))) },
                onLocate = actions.locate,
                localDir = localDir,
                onDiscover = { actions.push(Route.Discovery) },
                onFolderSync = { actions.push(Route.FolderSync) },
            )
        }
        Route.Discovery -> DiscoveryScreen(onBack = actions.pop)
        Route.FolderSync -> {
            // Perf item 16: select only the active pane path instead of
            // reading the whole explorer state.
            val currentFolder by remember(vm) { vm.selectState { it.pane(it.active).path } }.collectAsStateWithLifecycle()
            FolderSyncScreen(
                onBack = actions.pop,
                localDir = currentFolder.takeUnless { RemoteUri.isRemote(it) },
            )
        }
        Route.Apps -> {
            val s = rememberCoroutineScope()
            AppsScreen(
                extractDir = settings.apkExtractDir,
                namePattern = settings.apkNamePattern,
                actions = AppsActions(
                    onBack = actions.pop,
                    onOpenApk = { p -> actions.openWithOpener(FileItem.of(File(p)), Opener.APK_VIEWER) },
                    onLocate = actions.locate,
                    onExtractSettings = { d, p -> s.launch { settingsRepo.setApkExtraction(d, p) } },
                ),
            )
        }
        is Route.Search -> SearchScreen(
            root = r.root,
            onBack = actions.pop,
            onOpenItem = { item ->
                if (item.isDirectory) actions.locate(item.path, null) else actions.openFile(item)
            },
        )
    }
}

@Composable
private fun PermissionScreen(onGrant: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ExpressiveHero(art = Art.WELCOME, size = 200.dp)
            Text(
                stringResource(R.string.ui_storage_title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Text(
                stringResource(R.string.ui_storage_body),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onGrant) { Text(stringResource(R.string.ui_storage_grant)) }
        }
    }
}

@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package ir.solina.files.feature.explorer

import ir.solina.files.core.i18n.separator
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.i18n.trPlural
import ir.solina.files.core.vault.Vault
import ir.solina.files.core.vault.VaultLockedException
import ir.solina.files.core.vault.VaultStore
import ir.solina.files.core.vault.VaultTransfers
import android.app.Application
import android.net.Uri
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import ir.solina.files.core.apk.ApkSigning
import ir.solina.files.core.apk.KeyStoreFactory
import ir.solina.files.core.apk.KeystoreFile
import ir.solina.files.core.apk.KeystoreFormat
import ir.solina.files.core.apk.SavedKeys
import ir.solina.files.core.apk.SigningKey
import ir.solina.files.core.apk.SigningKeys
import ir.solina.files.core.archive.ArchiveCreator
import ir.solina.files.core.archive.ArchiveManager
import ir.solina.files.core.archive.ArchiveOptions
import ir.solina.files.core.archive.PasswordRequiredException
import ir.solina.files.core.archive.WrongPasswordException
import ir.solina.files.core.bookmarks.Bookmark
import ir.solina.files.core.bookmarks.BookmarkRepository
import ir.solina.files.core.bookmarks.Bookmarks
import ir.solina.files.core.crypto.FileCipher
import ir.solina.files.core.crypto.IncorrectPasswordException
import ir.solina.files.core.data.SavedTab
import ir.solina.files.core.data.SettingsRepository
import ir.solina.files.core.data.SolinaSettings
import ir.solina.files.core.data.StartFolders
import ir.solina.files.core.nativebridge.ExplorerSets
import ir.solina.files.core.nativebridge.NativeTooling
import ir.solina.files.core.fs.DropRules
import ir.solina.files.core.fs.DropVerdict
import ir.solina.files.core.fs.TopLevel
import ir.solina.files.core.fs.QueueJournal
import ir.solina.files.core.fs.TransferRequest
import ir.solina.files.core.fs.TransferQueue
import ir.solina.files.core.fs.TransferMeter
import ir.solina.files.core.fs.Conflict
import ir.solina.files.core.fs.DirectoryLister
import ir.solina.files.core.dex.DexConvert
import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.FileOperations
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.LinkRequest
import ir.solina.files.core.fs.Listing
import ir.solina.files.core.fs.Mounts
import ir.solina.files.core.fs.MountEntry
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.model.ConflictChoice
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.pdf.PdfMerger
import ir.solina.files.core.model.SortOrder
import ir.solina.files.core.model.ViewMode
import ir.solina.files.core.model.UiDensity
import ir.solina.files.core.open.IncomingFiles
import ir.solina.files.core.open.IncomingPaths
import ir.solina.files.core.plugin.PluginFiles
import ir.solina.files.core.remote.Place
import ir.solina.files.core.remote.RemoteConnection
import ir.solina.files.core.remote.RemoteConnectionRepository
import ir.solina.files.core.remote.RemoteHostKeyChangedException
import ir.solina.files.core.remote.RemotePasswordNeededException
import ir.solina.files.core.remote.RemoteSessions
import ir.solina.files.core.remote.RemoteTransfers
import ir.solina.files.core.remote.RemoteUri
import ir.solina.files.core.rename.AndroidRenameInfo
import ir.solina.files.core.rename.BatchRename
import ir.solina.files.core.rename.RenameOrder
import ir.solina.files.core.rename.RenamePlan
import ir.solina.files.core.rename.RenameRule
import ir.solina.files.core.root.RootManager
import ir.solina.files.core.dhizuku.DhizukuManager
import ir.solina.files.core.shizuku.ShizukuManager
import ir.solina.files.core.root.RootPaths
import ir.solina.files.core.sound.UiSound
import ir.solina.files.core.sound.UiSounds
import ir.solina.files.core.tools.FileSplitter
import ir.solina.files.core.tools.SplitMethod
import ir.solina.files.core.trash.RecycleBin
import java.io.File
import java.io.IOException
import java.io.InputStream
import ir.solina.files.BuildConfig
import ir.solina.files.core.fs.LocalReads
import ir.solina.files.core.nativebridge.ScanBatches
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ExplorerViewModel(
    app: Application,
    private val settingsRepo: SettingsRepository = SettingsRepository(app),
    private val bookmarkRepo: BookmarkRepository = BookmarkRepository(app),
    private val remoteRepo: RemoteConnectionRepository = RemoteConnectionRepository(app),
) : AndroidViewModel(app) {

    val rootPath: String = Environment.getExternalStorageDirectory()?.absolutePath ?: "/storage/emulated/0"

    val recycleBin: RecycleBin = RecycleBin.forStorage(rootPath)

    private val sessions = RemoteSessions(
        lookup = { id -> if (id == Vault.ID) Vault.connection() else remoteRepo.connections.first().firstOrNull { it.id == id } },
        onTrusted = { c -> remoteRepo.save(c) },
    )

    private val remoteOpened = LinkedHashMap<String, RemoteOpened>()
    private val maxRemoteOpened = 100

    private data class RemoteOpened(val uri: String, val stamp: Long, val length: Long)

    // Perf: remoteOpened used to grow without bound (one entry per remotely
    // opened file). Cap it at 100 entries, evicting the oldest first.
    private fun trackRemoteOpened(path: String, opened: RemoteOpened) {
        remoteOpened[path] = opened
        while (remoteOpened.size > maxRemoteOpened) {
            remoteOpened.keys.firstOrNull()?.let { remoteOpened.remove(it) } ?: break
        }
    }

    private val lister = DirectoryLister(
        storageRoot = rootPath,
        // Perf: never request child counts here. File rows no longer read
        // childCount (they use folderStats), so the extra file.list() per
        // subfolder was pure overhead on every navigation. Pass false
        // explicitly so this still compiles if FileItem.of keeps its
        // calculateChildCount parameter.
        local = { p ->
            withContext(Dispatchers.IO) {
                File(p).takeIf { it.isDirectory }?.let { dir ->
                    LocalReads.list(dir, BuildConfig.NATIVE_LISTING)
                }
            }
        },
        root = { p -> privilegedAccess()?.let { a -> withContext(Dispatchers.IO) { a.list(p) } } },
        missing = { p -> isMissing(p) },
        fallback = { p -> if (p == "/") withContext(Dispatchers.IO) { TopLevel.probe() } else null },
        remote = { uri -> listRemote(uri) },
    )

    private val _state = MutableStateFlow(
        ExplorerUiState(left = PaneState(path = rootPath), right = PaneState(path = rootPath)),
    )
    val state: StateFlow<ExplorerUiState> = _state.asStateFlow()

    /**
     * Exposes a narrow, eagerly shared StateFlow for Compose consumers.
     * The initial snapshot is read here in the ViewModel, not during
     * composition; this also avoids rebuilding a mapped Flow on recomposition.
     */
    fun <T> selectState(
        sampleMillis: Long = 0L,
        selector: (ExplorerUiState) -> T,
    ): StateFlow<T> {
        val selected = state.map(selector).distinctUntilChanged()
        val updates = if (sampleMillis > 0L) selected.sample(sampleMillis) else selected
        return updates.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), selector(state.value))
    }

    private val navJobs = mutableMapOf<Pane, Job>()

    // Scroll-lag fix: folder size/count used to be computed inside every
    // visible FileRow (a full recursive walk per folder, re-run each time
    // the row scrolled back into view). Now it is computed once per
    // directory visit, sequentially on IO, and cached in PaneState; the
    // rows only read the cache. Navigating away cancels the job and clears
    // the cache, so re-entering recomputes it fully.
    private val statsJobs = mutableMapOf<Pane, Job>()
    // Clears a finished task's "done" overlay after a short beat. A new
    // task cancels it, so a stale clear can never wipe a live task.
    private var doneClearJob: Job? = null
    val operationLog = OperationLog()
    private val transferControl = ir.solina.files.core.fs.TransferControl()
    val paused = transferControl.paused.asStateFlow()
    private var taskJob: Job? = null

    private val meter = TransferMeter()
    private var userCancelled = false
    private val queue = TransferQueue(
        viewModelScope, QueueJournal(File(app.noBackupFilesDir, "local-transfers")),
        wake = ::startNextTransfer, error = { postMessage(tr(R.string.queue_error)) },
    )
    internal val waitingTransfers = queue.waiting
    internal val interruptedTransfers = queue.recovery

    fun pauseOrResume() {
        meter.reset()
        transferControl.paused.update { !it }
        _state.update { it.copy(task = it.task?.copy(bytesPerSecond = 0, remainingSeconds = null)) }
    }

    fun cancelTransferTask() {
        if (_state.value.task?.controllable != true) return
        userCancelled = true
        taskJob?.cancel()
    }

    fun cancelWaiting(id: String) = queue.cancel(id)

    internal fun resolveTransfer(request: TransferRequest, resume: Boolean) {
        queue.resolve(request, resume, { count -> postMessage(tr(R.string.queue_skipped, count)) }) {
            refreshAllRevealing(request.destination, it.created)
        }
    }

    private fun startNextTransfer() {
        if (taskJob != null || _state.value.task?.done == false) return
        val entry = queue.take() ?: return
        val r = entry.request
        val title = tr(if (r.move) R.string.explorer_task_moving else R.string.explorer_task_copying)
        runTask(title, {
            val from = if (r.recovered) LocalFileAccess else access(r.source, write = r.move, viaRoot = r.fromRoot)
            val to = if (r.recovered) LocalFileAccess else access(r.destination, write = true, viaRoot = r.toRoot)
            if (r.recovered && r.recoverable().size != r.items.size) throw IOException(tr(R.string.queue_changed))
            if (r.move) FileOperations.move(r.items, r.destination, r.conflict, from, to)
            else FileOperations.copy(r.items, r.destination, r.conflict, from, to, r.keepTime)
        }, sound = UiSound.LAND, request = r, onDone = entry.done)
    }

    private fun folderStatsApplicable(settings: SolinaSettings): Boolean =
        !settings.dualPanePreferred && settings.list.viewMode == ViewMode.LIST

    /** Last known folder stats per directory: shown at once, then refreshed. */
    private val statsCache = object : LinkedHashMap<String, Map<String, Pair<Long, Int>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, Pair<Long, Int>>>?) = size > 64
    }

    private fun startFolderStats(pane: Pane, dirPath: String, items: List<FileItem>) {
        statsJobs[pane]?.cancel()
        if (!folderStatsApplicable(_state.value.settings)) return
        statsJobs[pane] = viewModelScope.launch {
            ScanBatches.run(
                items = ExplorerLogicNative.statsEligible(items)?.asSequence()
                    ?: items.asSequence().filter { it.isDirectory && it.canRead && "://" !in it.path },
                scan = { directories ->
                    LocalReads.stats(dirPath, directories, BuildConfig.NATIVE_STATS)
                },
                publish = { batch ->
                    val current = _state.value.pane(pane).path == dirPath
                    if (current) {
                        updatePane(pane) { state ->
                            if (state.path != dirPath) return@updatePane state
                            val stats = state.folderStats + batch
                            statsCache[dirPath] = stats
                            state.copy(folderStats = stats)
                        }
                    }
                    current
                },
            )
        }
    }

    private val rootEnabled: Boolean get() = _state.value.settings.rootAccess
    private val shizukuEnabled: Boolean get() = _state.value.settings.shizukuAccess
    private val dhizukuEnabled: Boolean get() = _state.value.settings.dhizukuAccess

    private suspend fun privilegedAccess(prompt: Boolean = true): ir.solina.files.core.root.RootFileAccess? {
        if (rootEnabled) RootManager.access()?.let { return it }
        if (shizukuEnabled) {
            if (prompt || ShizukuManager.isReady) ShizukuManager.access()?.let { return it }
        }
        return dhizukuAccess(prompt)
    }

    private suspend fun dhizukuAccess(prompt: Boolean): ir.solina.files.core.root.RootFileAccess? {
        if (!dhizukuEnabled) return null
        if (!prompt && !DhizukuManager.isReady) return null
        return DhizukuManager.access()
    }

    private val privilegedAvailable: Boolean get() = rootEnabled || (shizukuEnabled && ShizukuManager.isReady) || (dhizukuEnabled && DhizukuManager.isReady)

    private val renameInfo = AndroidRenameInfo(app)

    init {
        viewModelScope.launch {
            var previousRoot: Boolean? = null
            var previousStats: Boolean? = null
            settingsRepo.settings.collect { s ->
                _state.update { it.copy(settings = s) }
                if (previousRoot != null && previousRoot != s.rootAccess) onRootModeChanged(s.rootAccess)
                previousRoot = s.rootAccess
                val applicable = folderStatsApplicable(s)
                if (previousStats != null && previousStats != applicable) {
                    if (applicable) {
                        listOf(Pane.LEFT, Pane.RIGHT).forEach { pane ->
                            val state = _state.value.pane(pane)
                            startFolderStats(pane, state.path, state.items)
                        }
                    } else {
                        listOf(Pane.LEFT, Pane.RIGHT).forEach { pane ->
                            statsJobs[pane]?.cancel()
                            updatePane(pane) { it.copy(folderStats = emptyMap()) }
                        }
                    }
                }
                previousStats = applicable
            }
        }
        viewModelScope.launch { bookmarkRepo.bookmarks.collect { b -> _state.update { it.copy(bookmarks = b) } } }
        viewModelScope.launch {
            var previous = emptyMap<String, RemoteConnection>()
            remoteRepo.connections.collect { c ->
                _state.update { it.copy(storages = c) }
                val now = c.associateBy { it.id }
                previous.forEach { (id, old) ->
                    val new = now[id]
                    if (new == null || new.copy(hostKey = "") != old.copy(hostKey = "")) sessions.forget(id)
                }
                previous = now
            }
        }
        viewModelScope.launch { settingsRepo.renameHistory.collect { h -> _state.update { it.copy(renameHistory = h) } } }
        if (Vault.ready) {
            viewModelScope.launch {
                Vault.store.state.collect { s ->
                    if (s != VaultStore.State.UNLOCKED) leaveVault(s == VaultStore.State.LOCKED)
                }
            }
        }
        viewModelScope.launch {
            settingsRepo.settings.map { it.trashAutoCleanDays }.distinctUntilChanged().collect { days ->
                if (days > 0) {
                    val purged = withContext(Dispatchers.IO) { recycleBin.purgeOlderThan(days * 86_400_000L) }
                    if (purged > 0) postMessage(tr(R.string.explorer_trash_cleaned, purged))
                }
            }
        }
        viewModelScope.launch {
            val s = settingsRepo.settings.first()
            val last = settingsRepo.lastFolders.first()
            val (left, right) = StartFolders.resolve(s.behavior, last, rootPath)
            // Header redesign fix: restore the persisted tabs (see
            // SettingsRepository.saveTabs) so tabs survive app restarts.
            // A tab whose folder is gone falls back to the storage root
            // via navigate()'s fallbacks. No saved tabs: start as before.
            val (saved, savedActive) = settingsRepo.savedTabs.first()
            val restored = saved.take(32).mapNotNull { t ->
                runCatching {
                    ExplorerTab(
                        id = t.id,
                        left = PaneState(path = t.left),
                        right = PaneState(path = t.right),
                        active = Pane.valueOf(t.active),
                    )
                }.getOrNull()
            }
            if (restored.isNotEmpty()) {
                val index = savedActive.coerceIn(0, restored.lastIndex)
                val target = restored[index]
                _state.update { it.copy(tabs = restored, activeTab = index, left = target.left, right = target.right, active = target.active) }
                if (navJobs[Pane.LEFT] == null) navigate(Pane.LEFT, target.left.path, initial = true, history = HistoryOp.NONE, fallbacks = listOf(rootPath))
                if (navJobs[Pane.RIGHT] == null) navigate(Pane.RIGHT, target.right.path, initial = true, history = HistoryOp.NONE, fallbacks = listOf(rootPath))
            } else {
                if (navJobs[Pane.LEFT] == null) navigate(Pane.LEFT, left, initial = true, history = HistoryOp.NONE, fallbacks = listOf(rootPath))
                if (navJobs[Pane.RIGHT] == null) navigate(Pane.RIGHT, right, initial = true, history = HistoryOp.NONE, fallbacks = listOf(rootPath))
            }
            navJobs[Pane.LEFT]?.join()
            navJobs[Pane.RIGHT]?.join()
            // Only now may tabs be written back: persisting earlier would
            // overwrite the saved tabs with the fresh root-path state.
            tabsRestored = true
            _state.map { it.left.path to it.right.path }.distinctUntilChanged().debounce(800).collect { (l, r) ->
                if (!RemoteUri.isRemote(l) && !RemoteUri.isRemote(r)) settingsRepo.setLastFolders(l, r)
            }
        }
        // Persist tabs whenever the live panes move (navigation changes the
        // active tab's folders): same debounce pattern as the last folders.
        // The key is path-only so folder-stat ticks never trigger a write.
        viewModelScope.launch {
            _state.map { s ->
                (s.tabs.map { listOf(it.id, it.left.path, it.right.path, it.active.name) } to s.activeTab) to
                    (s.left.path to s.right.path to s.active.name)
            }.distinctUntilChanged().debounce(800).collect { persistTabsNow() }
        }
    }

    private fun conflictPolicy(): Conflict? = when (_state.value.settings.operations.conflict) {
        ConflictChoice.ASK -> null
        ConflictChoice.KEEP_BOTH -> Conflict.KEEP_BOTH
        ConflictChoice.OVERWRITE -> Conflict.OVERWRITE
        ConflictChoice.SKIP -> Conflict.SKIP
    }

    private val keepTime: Boolean get() = _state.value.settings.operations.keepModifiedTime

    private suspend fun conflictsIn(dst: PaneState, names: List<String>): List<String> = conflictsAt(dst.path, dst.viaRoot, names)

    private suspend fun conflictsAt(path: String, viaRoot: Boolean, names: List<String>): List<String> = withContext(Dispatchers.IO) {
        if (RemoteUri.isRemote(path)) {
            val taken = runCatching {
                sessions.read(RemoteUri.id(path)) { fs -> fs.list(RemoteUri.path(path)).mapTo(HashSet()) { it.name } }
            }.getOrDefault(emptySet())
            return@withContext ExplorerSets.conflicts(names, taken)
        }
        val to = runCatching { access(path, write = true, viaRoot = viaRoot) }.getOrNull() ?: return@withContext emptyList<String>()
        val destFile = to.file(path)
        val unique = ExplorerLogicNative.dedupeIndices(names)
        if (unique == null) {
            names.filter { FsUtil.exists(to.child(destFile, it), to) }
        } else {
            // Same result, duplicates included; each distinct name is
            // stat-ed once instead of once per occurrence.
            val taken = HashSet<String>()
            for (index in unique) {
                val name = names[index]
                if (FsUtil.exists(to.child(destFile, name), to)) taken.add(name)
            }
            names.filter { it in taken }
        }
    }

    fun setActive(pane: Pane) {
        if (_state.value.active != pane) _state.update { it.copy(active = pane) }
    }

    fun open(pane: Pane, item: FileItem) {
        if (item.isDirectory) navigate(pane, item.path)
    }

    fun openPath(pane: Pane, path: String) {
        val clean = path.trim().let { if (it.length > 1) it.trimEnd('/') else it }
        if (clean.isEmpty()) return
        if (RemoteUri.isRemote(clean)) return navigate(pane, clean)
        navigate(pane, if (clean.startsWith("/")) clean else File(_state.value.pane(pane).path, clean).path)
    }

    fun navigateUp(pane: Pane) {
        val current = _state.value.pane(pane).path
        if (RemoteUri.isRemote(current)) {
            RemoteUri.parent(current)?.let { return navigate(pane, it) }
            val places = ExplorerLogicNative.outsideStorages(
                _state.value.pane(pane).history.back, rootPath,
            ) ?: _state.value.pane(pane).history.outsideStorages(rootPath)
            navigate(pane, places.first(), fallbacks = places.drop(1))
            return
        }
        val ancestors = generateSequence(File(_state.value.pane(pane).path).parentFile) { it.parentFile }.map { it.path }.toList()
        if (ancestors.isEmpty()) return
        navigate(pane, ancestors.first(), fallbacks = ancestors.drop(1))
    }

    fun goHome(pane: Pane) = navigate(pane, rootPath)

    fun goBack(pane: Pane) {
        val target = _state.value.pane(pane).history.back.lastOrNull() ?: return
        navigate(pane, target, history = HistoryOp.BACK)
    }

    fun goForward(pane: Pane) {
        val target = _state.value.pane(pane).history.forward.lastOrNull() ?: return
        navigate(pane, target, history = HistoryOp.FORWARD)
    }

    fun refresh(pane: Pane, reveal: Collection<String> = emptyList()) =
        navigate(pane, _state.value.pane(pane).path, refresh = true, history = HistoryOp.NONE, reveal = reveal)

    // Perf: used to re-list BOTH panes after every create/rename/delete/
    // move even when only one pane changed. Pass the changed pane when it
    // is known so only that pane re-lists; null keeps the old both-panes
    // behaviour for callers where both panes can change (layout-mode
    // change, vault moves touching source + vault, generic task errors)
    // or where the affected pane is not known.
    fun refreshAll(changedPane: Pane? = null) {
        if (changedPane != null) {
            refresh(changedPane)
        } else {
            refresh(Pane.LEFT)
            refresh(Pane.RIGHT)
        }
    }

    private fun navigate(
        pane: Pane,
        path: String,
        refresh: Boolean = false,
        initial: Boolean = false,
        history: HistoryOp = HistoryOp.VISIT,
        reveal: Collection<String> = emptyList(),
        fallbacks: List<String> = emptyList(),
    ) {
        navJobs[pane]?.cancel()
        statsJobs[pane]?.cancel()
        updatePane(pane) { it.copy(loading = true, folderStats = emptyMap()) }
        val cachedStats = statsCache[path].orEmpty()
        navJobs[pane] = viewModelScope.launch {
            var opened = path
            val listing = try {
                listFirst(listOf(path) + fallbacks) { opened = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updatePane(pane) { it.copy(loading = false, error = if (initial) e.message else it.error) }
                if (!initial && !askAboutStorage(pane, path, e)) {
                    val shown = if (RemoteUri.isRemote(path)) _state.value.displayPath(path) else File(path).name.ifEmpty { path }
                    postMessage(tr(R.string.explorer_cannot_open, shown, e.message ?: tr(R.string.explorer_permission_denied)))
                }
                return@launch
            }
            val items = listing.items
            val previous = _state.value.pane(pane)
            val retained = if (previous.path == opened && previous.selected.isNotEmpty()) {
                withContext(Dispatchers.Default) { ExplorerSets.retain(items, previous.selected) }
            } else emptySet()
            // A re-list means a directory's contents may have changed, so
            // the per-folder hasSmali cache (see hasSmali) is stale now.
            smaliCache.clear()
            val nav = ExplorerLogicNative.navTransition(
                previous.path, opened, history, initial, refresh, previous.history,
            )
            updatePane(pane) { p ->
                val samePath = p.path == opened
                val dir = directionOf(p.path, opened)
                val decided = if (p === previous) nav else null
                p.copy(
                    path = opened,
                    items = items,
                    loading = false,
                    error = null,
                    viaRoot = listing.viaRoot,
                    selected = when {
                        !samePath -> emptySet()
                        p.selected === previous.selected -> retained
                        else -> ExplorerSets.retain(items, p.selected)
                    },
                    direction = decided?.first
                        ?: if (initial || refresh || samePath) NavDirection.NONE else dir,
                    cameFrom = if (decided != null) decided.second
                        else if (!samePath && dir == NavDirection.BACK) childTowards(opened, p.path) else null,
                    history = decided?.third ?: if (samePath) p.history else when (history) {
                        HistoryOp.VISIT -> p.history.visit(p.path, opened)
                        HistoryOp.BACK -> p.history.afterBack(p.path)
                        HistoryOp.FORWARD -> p.history.afterForward(p.path)
                        HistoryOp.NONE -> p.history
                    },
                    reveal = reveal.toSet(),
                    revealSeq = if (reveal.isEmpty()) p.revealSeq else p.revealSeq + 1,
                )
            }
            refreshMountState(pane, opened, listing.viaRoot)
            if (opened == path && folderStatsApplicable(_state.value.settings)) updatePane(pane) { it.copy(folderStats = cachedStats) }
            startFolderStats(pane, opened, items)
        }
    }

    private var mountsCache: Pair<Long, List<MountEntry>>? = null

    private suspend fun mounts(force: Boolean = false): List<MountEntry> {
        val now = android.os.SystemClock.elapsedRealtime()
        mountsCache?.let { (t, m) -> if (!force && now - t < 3_000) return m }
        val text = withContext(Dispatchers.IO) {
            (if (rootEnabled) runCatching { RootManager.exec("cat /proc/self/mounts").out.joinToString("\n") }.getOrNull() else null)
                ?: runCatching { File("/proc/self/mounts").readText() }.getOrDefault("")
        }
        return Mounts.parse(text).also { mountsCache = now to it }
    }

    private fun refreshMountState(pane: Pane, path: String, viaRoot: Boolean) {
        if (RemoteUri.isRemote(path)) {
            updatePane(pane) { if (it.path == path) it.copy(mount = null, readOnly = false) else it }
            return
        }
        viewModelScope.launch {
            val table = mounts()
            val (m, ro) = withContext(Dispatchers.IO) { Mounts.mountOf(File(path), table) to Mounts.readOnly(File(path), table, viaRoot) }
            updatePane(pane) { if (it.path == path) it.copy(mount = m, readOnly = ro) else it }
        }
    }

    fun remount(pane: Pane, writable: Boolean) = viewModelScope.launch {
        val m = _state.value.pane(pane).mount ?: return@launch
        if (writable && Mounts.isReadOnlyType(m)) {
            postMessage(tr(R.string.explorer_remount_ro_fs, m.point, m.type.uppercase()))
            return@launch
        }
        val r = runCatching { RootManager.exec(Mounts.remountCommand(m, writable) + " 2>&1") }.getOrNull()
        val detail = r?.out?.joinToString(" ")?.trim().orEmpty()
        postMessage(
            when {
                r == null -> tr(R.string.explorer_root_unavailable)
                r.isSuccess -> tr(if (writable) R.string.explorer_mounted_rw else R.string.explorer_mounted_ro, m.point)
                detail.isNotEmpty() -> tr(R.string.explorer_remount_failed_detail, m.point, detail)
                else -> tr(R.string.explorer_remount_failed, m.point)
            },
        )
        mounts(force = true)
        refresh(pane)
    }

    private suspend fun listFirst(paths: List<String>, opened: (String) -> Unit): Listing {
        var first: Exception? = null
        for (p in paths) {
            try {
                return lister.list(p, privilegedAvailable).also { opened(p) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (first == null) first = e
            }
        }
        throw first ?: IOException("nothing to open")
    }

    private suspend fun isMissing(path: String): Boolean = withContext(Dispatchers.IO) {
        val f = File(path)
        if (f.exists()) return@withContext false
        f.parentFile?.list()?.let { siblings -> return@withContext f.name !in siblings }
        val priv = privilegedAccess(prompt = false)?.file(path) ?: return@withContext false
        !priv.exists()
    }

    private fun onRootModeChanged(enabled: Boolean) {
        for (p in Pane.entries) {
            if (!enabled && _state.value.pane(p).viaRoot) navigate(p, rootPath) else refresh(p)
        }
    }

    fun toggleSelect(pane: Pane, item: FileItem, sound: Boolean = true) {
        if (sound && _state.value.pane(pane).selected.isEmpty()) UiSounds.play(UiSound.SELECT)
        val before = _state.value.pane(pane).selected
        val toggled = ExplorerLogicNative.toggle(before, item.path)
        updatePane(pane) {
            if (toggled != null && it.selected === before) {
                it.copy(selected = toggled)
            } else {
                val next = it.selected.toMutableSet()
                if (!next.add(item.path)) next.remove(item.path)
                it.copy(selected = next)
            }
        }
    }

    fun selectAll(pane: Pane, visiblePaths: List<String>) =
        updatePane(pane) { it.copy(selected = ExplorerSets.selectAll(visiblePaths)) }

    fun invertSelection(pane: Pane, visiblePaths: List<String>) = updatePane(pane) {
        it.copy(selected = ExplorerSets.invert(visiblePaths, it.selected))
    }

    fun clearSelection(pane: Pane) = updatePane(pane) { it.copy(selected = emptySet()) }

    private fun selectedItems(pane: Pane): List<FileItem> {
        val ps = _state.value.pane(pane)
        return ExplorerSets.items(ps.items, ps.selected)
    }

    fun selectionOf(pane: Pane): List<FileItem> = selectedItems(pane)

    fun setSort(order: SortOrder) = viewModelScope.launch { settingsRepo.setSortOrder(order) }

    fun setFolderSort(path: String, order: SortOrder?) = viewModelScope.launch { settingsRepo.setFolderSort(path, order) }
    fun setShowHidden(value: Boolean) = viewModelScope.launch { settingsRepo.setShowHidden(value) }
    fun setDualPanePreferred(value: Boolean) = viewModelScope.launch {
        if (value) settingsRepo.editList { it.copy(viewMode = ViewMode.LIST) }
        settingsRepo.setDualPanePreferred(value)
        // Re-list both panes so child counts match the newly selected layout mode.
        refreshAll()
    }
    fun toggleViewMode() = viewModelScope.launch {
        val next = if (_state.value.settings.list.viewMode == ViewMode.LIST) ViewMode.GRID else ViewMode.LIST
        settingsRepo.editList { it.copy(viewMode = next) }
    }
    fun setItemDensity(value: UiDensity) = viewModelScope.launch { settingsRepo.setUiDensity(value) }

    fun setSearchActive(active: Boolean) = _state.update {
        it.copy(searchActive = active, query = if (active) it.query else "")
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q) }

    fun newFolder(pane: Pane, name: String) {
        if (_state.value.isRemote(pane)) remoteCreate(pane, name, folder = true)
        else create(pane) { dir, access -> FileOperations.mkdir(dir, name, access) }
    }

    fun newFile(pane: Pane, name: String) {
        if (_state.value.isRemote(pane)) remoteCreate(pane, name, folder = false)
        else create(pane) { dir, access -> FileOperations.newFile(dir, name, access) }
    }

    private fun create(pane: Pane, op: suspend (String, FileAccess) -> Result<FileItem>) = viewModelScope.launch {
        val ps = _state.value.pane(pane)
        val result = try {
            op(ps.path, access(ps.path, write = true, viaRoot = ps.viaRoot))
        } catch (e: IOException) {
            Result.failure(e)
        }
        result
            .onSuccess { created -> refreshAllRevealing(ps.path, listOf(created.path)) }
            .onFailure { postMessage(it.message) }
    }

    fun rename(pane: Pane, item: FileItem, newName: String) = viewModelScope.launch {
        if (RemoteUri.isRemote(item.path)) return@launch remoteRename(item, newName)
        val ps = _state.value.pane(pane)
        val dir = item.parentPath ?: return@launch
        val result = try {
            FileOperations.rename(item, newName, access(dir, write = true, viaRoot = ps.viaRoot))
        } catch (e: IOException) {
            Result.failure(e)
        }
        result
            .onSuccess { renamed ->
                if (item.isDirectory) FolderLabels.rename(item.path, renamed.path)
                refreshAllRevealing(dir, listOf(renamed.path))
            }
            .onFailure { postMessage(it.message) }
    }

    fun canRecycle(pane: Pane): Boolean {
        if (_state.value.isRemote(pane)) return false
        val ps = _state.value.pane(pane)
        return !ps.viaRoot && !RootPaths.needsRoot(File(ps.path), rootPath, write = true)
    }

    fun deleteSelection(pane: Pane, toRecycleBin: Boolean) {
        val items = selectedItems(pane)
        if (items.isEmpty()) return
        val ps = _state.value.pane(pane)
        // A lost permission must not turn a recycle request into permanent deletion.
        if (toRecycleBin && !canRecycle(pane)) return postMessage(tr(R.string.trash_unavailable))
        if (RemoteUri.isRemote(ps.path)) {
            runTask(tr(R.string.explorer_task_deleting), { RemoteTransfers.delete(items, sessions) }, sound = UiSound.TRASH) {
                clearSelection(pane)
                refreshAll(pane)
            }
            return
        }
        val useBin = toRecycleBin
        runTask(tr(if (useBin) R.string.explorer_task_to_bin else R.string.explorer_task_deleting), {
            if (useBin) recycleBin.moveToTrash(items) else FileOperations.delete(items, access(ps.path, write = true, viaRoot = ps.viaRoot))
        }, sound = UiSound.TRASH) {
            clearSelection(pane)
            refreshAll(pane)
        }
    }

    fun copySelectionToClipboard(pane: Pane, move: Boolean) {
        val items = selectedItems(pane)
        if (items.isEmpty()) return
        val ps = _state.value.pane(pane)
        _state.update { it.copy(clipboard = ClipboardState(items, move, sourceDir = ps.path, viaRoot = ps.viaRoot)) }
        UiSounds.play(UiSound.POP)
        clearSelection(pane)
        postMessage(trPlural(if (move) R.plurals.explorer_clip_cut else R.plurals.explorer_clip_copied, items.size, items.size))
    }

    fun clearClipboard() = _state.update { it.copy(clipboard = null) }

    fun paste(pane: Pane) {
        val clip = _state.value.clipboard ?: return
        val dst = _state.value.pane(pane)
        val policy = conflictPolicy()
        if (policy != null || dst.path == clip.sourceDir) return pasteWith(pane, policy ?: Conflict.KEEP_BOTH)
        viewModelScope.launch {
            val conflicts = conflictsIn(dst, clip.items.map { it.name })
            if (conflicts.isNotEmpty()) UiSounds.play(UiSound.ATTENTION)
            _state.update { state ->
                if (state.clipboard != clip || state.pane(pane).path != dst.path) state else
                    state.copy(transferPrompt = TransferPrompt(clip.move, clip.items.size, dst.path, conflicts, pastePane = pane, items = clip.items))
            }
        }
    }

    private fun finishPaste(clip: ClipboardState, done: OpProgress.Finished) {
        val remaining = ExplorerSets.items(clip.items, done.completedSources, exclude = true)
        _state.update { state ->
            if (state.clipboard != clip) state else state.copy(
                clipboard = if (remaining.isEmpty()) null else clip.copy(items = remaining),
            )
        }
    }

    private fun finishTransfer(pane: Pane, done: OpProgress.Finished) {
        val before = _state.value.pane(pane).selected
        val reduced = ExplorerLogicNative.minus(before, done.completedSources)
        updatePane(pane) { state ->
            state.copy(
                selected = if (reduced != null && state.selected === before) reduced
                else state.selected - done.completedSources,
            )
        }
    }

    private fun pasteWith(pane: Pane, conflict: Conflict) {
        val clip = _state.value.clipboard ?: return
        val dst = _state.value.pane(pane)
        val title = tr(if (clip.move) R.string.explorer_task_moving else R.string.explorer_task_copying)
        if (RemoteUri.isRemote(clip.sourceDir) || RemoteUri.isRemote(dst.path)) {
            runTask(title, {
                RemoteTransfers.transfer(clip.items, Place.of(dst.path), clip.move, conflict, sessions, transferTemp())
            }, sound = UiSound.LAND) { done ->
                finishPaste(clip, done)
                refreshAllRevealing(dst.path, done.created)
            }
            return
        }
        queue.add(TransferRequest(clip.items, clip.sourceDir, dst.path, clip.move, conflict, keepTime,
            clip.viaRoot, dst.viaRoot)) { done ->
            finishPaste(clip, done)
            refreshAllRevealing(dst.path, done.created)
        }
    }

    internal fun applyPanelComparison(
        source: Pane, from: PaneState, to: PaneState, rows: List<ir.solina.files.core.compare.PanelRow>,
        move: Boolean?, conflict: Conflict,
    ) {
        val state = _state.value
        val rowDecision = ExplorerLogicNative.panelPaths(rows, move)
        val paths = rowDecision?.second ?: rows.mapNotNull { it.source?.path }
        val rowsInvalid = rowDecision?.let { !it.first }
            ?: (paths.isEmpty() || rows.any { !it.selectable || (move != null && !it.transferable) })
        if (!state.settings.dualPanePreferred || state.task != null || state.transferPrompt != null ||
            state.pane(source).path != from.path || state.pane(source.other).path != to.path ||
            state.pane(source).items != from.items || state.pane(source.other).items != to.items ||
            rowsInvalid ||
            (move != null && (to.readOnly || (move && from.readOnly) ||
                DropRules.verdict(paths, to.path) != DropVerdict.MOVE))
        ) {
            postMessage(tr(R.string.panes_stale))
            return
        }
        setActive(source)
        selectAll(source, paths)
        // The comparison dialog always asks for the conflict policy before transfer.
        if (move != null) transferToOther(move, conflict)
    }

    fun beginTransfer(move: Boolean) {
        val s = _state.value
        val items = selectedItems(s.active)
        if (items.isEmpty()) return
        val dst = s.pane(s.active.other)
        conflictPolicy()?.let { return transferToOther(move, it) }
        viewModelScope.launch {
            val conflicts = conflictsIn(dst, items.map { it.name })
            if (conflicts.isNotEmpty()) UiSounds.play(UiSound.ATTENTION)
            _state.update { state ->
                if (state.active != s.active || state.pane(s.active.other).path != dst.path ||
                    state.pane(s.active).selected != s.pane(s.active).selected
                ) state else state.copy(transferPrompt = TransferPrompt(move, items.size, dst.path, conflicts, items = items, sourcePane = s.active))
            }
        }
    }

    fun cancelTransfer() = _state.update { it.copy(transferPrompt = null) }

    fun confirmTransfer(conflict: Conflict) {
        val prompt = _state.value.transferPrompt ?: return
        _state.update { it.copy(transferPrompt = null) }
        prompt.drop?.let { return moveDropped(it.pane, it.items, it.destination, conflict) }
        val pane = prompt.pastePane
        val state = _state.value
        if (pane != null) {
            if (state.pane(pane).path == prompt.destination && state.clipboard?.items == prompt.items) pasteWith(pane, conflict)
        } else if (state.active == prompt.sourcePane && state.pane(state.active.other).path == prompt.destination &&
            selectedItems(state.active) == prompt.items
        ) transferToOther(prompt.move, conflict)
    }

    fun dropInto(fromPane: Pane, items: List<FileItem>, destination: String) {
        if (items.isEmpty()) return
        if (DropRules.verdict(items.map { it.path }, destination) != DropVerdict.MOVE) return
        conflictPolicy()?.let { return moveDropped(fromPane, items, destination, it) }
        viewModelScope.launch {
            val viaRoot = viaRootFor(destination) || _state.value.pane(fromPane).viaRoot
            val conflicts = conflictsAt(destination, viaRoot, items.map { it.name })
            if (conflicts.isEmpty()) {
                moveDropped(fromPane, items, destination, Conflict.KEEP_BOTH)
            } else {
                UiSounds.play(UiSound.ATTENTION)
                _state.update {
                    it.copy(transferPrompt = TransferPrompt(true, items.size, destination, conflicts, drop = DropRequest(fromPane, items, destination)))
                }
            }
        }
    }

    private fun moveDropped(fromPane: Pane, items: List<FileItem>, destination: String, conflict: Conflict) {
        val src = _state.value.pane(fromPane)
        val sourceDir = items.first().parentPath ?: src.path
        if (RemoteUri.isRemote(sourceDir) || RemoteUri.isRemote(destination)) {
            runTask(tr(R.string.explorer_task_moving), {
                RemoteTransfers.transfer(items, Place.of(destination), true, conflict, sessions, transferTemp())
            }, sound = UiSound.LAND) { done ->
                finishTransfer(fromPane, done)
                refreshAllRevealing(destination, done.created)
            }
            return
        }
        queue.add(TransferRequest(items, sourceDir, destination, true, conflict, true,
            src.viaRoot, viaRootFor(destination) || src.viaRoot)) { done ->
            finishTransfer(fromPane, done)
            refreshAllRevealing(destination, done.created)
            // Moving a merged directory back would also move unrelated destination files.
            if (done.replacedExisting) _state.update { it.copy(undo = null) }
            if (!done.replacedExisting && done.created.isNotEmpty()) {
                val name = File(destination).name.ifEmpty { destination }
                val count = done.created.size
                val message = if (count == 1) {
                    tr(R.string.explorer_moved_one, File(done.created.first()).name, name)
                } else {
                    trPlural(R.plurals.explorer_moved_many, count, count, name)
                }
                _state.update { it.copy(undo = MoveUndo(message, done.created, sourceDir, (it.undo?.seq ?: 0) + 1)) }
            }
        }
    }

    fun undoMove(undo: MoveUndo) {
        _state.update { it.copy(undo = null) }
        runTask(tr(R.string.explorer_task_moving), {
            val viaRoot = viaRootFor(undo.backTo)
            val firstDir = File(undo.moved.first()).parent ?: undo.backTo
            val from = access(firstDir, write = true, viaRoot = viaRoot)
            val to = access(undo.backTo, write = true, viaRoot = viaRoot)
            val items = undo.moved.map { FileOperations.itemOf(from.file(it), from) }
            FileOperations.move(items, undo.backTo, Conflict.KEEP_BOTH, from, to)
        }, sound = UiSound.LAND) { done -> refreshAllRevealing(undo.backTo, done.created) }
    }

    fun consumeUndo(seq: Int) = _state.update { if (it.undo?.seq == seq) it.copy(undo = null) else it }

    fun transferToOther(move: Boolean, conflict: Conflict = Conflict.KEEP_BOTH) {
        val s = _state.value
        val fromPane = s.active
        val items = selectedItems(fromPane)
        if (items.isEmpty()) return
        val src = s.pane(fromPane)
        val dst = s.pane(fromPane.other)
        val title = tr(if (move) R.string.explorer_task_moving else R.string.explorer_task_copying)
        if (RemoteUri.isRemote(src.path) || RemoteUri.isRemote(dst.path)) {
            runTask(title, {
                RemoteTransfers.transfer(items, Place.of(dst.path), move, conflict, sessions, transferTemp())
            }, sound = UiSound.LAND) { done ->
                finishTransfer(fromPane, done)
                refreshAllRevealing(dst.path, done.created)
            }
            return
        }
        queue.add(TransferRequest(items, src.path, dst.path, move, conflict, keepTime,
            src.viaRoot, dst.viaRoot)) { done ->
            finishTransfer(fromPane, done)
            refreshAllRevealing(dst.path, done.created)
        }
    }

    fun extractArchive(pane: Pane, item: FileItem, password: CharArray? = null) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        val ps = _state.value.pane(pane)
        val destParent = ps.path
        runTask(tr(R.string.explorer_task_extracting), {
            val from = access(item.parentPath ?: destParent, write = false, viaRoot = ps.viaRoot)
            val to = access(destParent, write = true, viaRoot = ps.viaRoot)
            val folder = to.child(to.file(destParent), ArchiveManager.extractionFolderName(item.name))
            val dest = FsUtil.uniqueSibling(folder, isDirectory = true, access = to)
            ArchiveManager.extract(item.path, dest.absolutePath, from, to, password)
        }, onError = { e ->
            when (e) {
                is PasswordRequiredException -> true.also { askPassword(pane, item, PasswordPurpose.EXTRACT, wrong = false) }
                is WrongPasswordException -> true.also { askPassword(pane, item, PasswordPurpose.EXTRACT, wrong = true) }
                else -> false
            }
        }, onFinally = { password?.fill('\u0000') }, sound = UiSound.LAND) { done -> refreshAllRevealing(destParent, done.created) }
    }

    fun createArchive(pane: Pane, items: List<FileItem>, name: String, options: ArchiveOptions, independent: Boolean) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        if (items.isEmpty()) return
        val ps = _state.value.pane(pane)
        val fileName = options.format.fileName(name)
        if (!independent) {
            FileOperations.validateName(fileName)?.let {
                postMessage(it)
                return
            }
        }
        runTask(tr(R.string.explorer_task_compressing), {
            val from = access(ps.path, write = false, viaRoot = ps.viaRoot)
            val to = access(ps.path, write = true, viaRoot = ps.viaRoot)
            if (independent) {
                ArchiveCreator.createEach(items, ps.path, options, from, to)
            } else {
                val dest = FsUtil.uniqueSibling(to.child(to.file(ps.path), fileName), isDirectory = false, access = to)
                ArchiveCreator.create(items, dest.absolutePath, options, from, to)
            }
        }, onFinally = { options.password?.fill('\u0000') }, sound = UiSound.SUCCESS) { done ->
            clearSelection(pane)
            refreshAllRevealing(ps.path, done.created)
        }
    }

    fun signApk(item: FileItem, request: ir.solina.files.feature.apk.SignRequest) {
        if (RemoteUri.isRemote(item.path)) return notOnStorage()
        val dir = item.parentPath ?: return
        val keyStep = tr(
            when (request) {
                is ir.solina.files.feature.apk.SignRequest.Quick -> R.string.explorer_step_default_key
                is ir.solina.files.feature.apk.SignRequest.SavedKey -> R.string.explorer_step_saved_key
                is ir.solina.files.feature.apk.SignRequest.NewKey -> R.string.explorer_step_new_key
                is ir.solina.files.feature.apk.SignRequest.ExistingKeystore -> R.string.explorer_step_keystore
            },
        )
        var keptMessage: String? = null
        if (_state.value.build?.finished == false) return
        viewModelScope.launch {
            try {
                val result = ir.solina.files.feature.build.runBuild(
                    tr(R.string.explorer_signing_title),
                    item.name,
                    listOf(keyStep, ApkSigning.STEP_SIGN, ApkSigning.STEP_VERIFY),
                    publish = { run -> _state.update { it.copy(build = run) } },
                    summary = { out: File -> tr(R.string.explorer_signed_as, out.name) },
                ) { log ->
                    log.step(keyStep)
                    val key: SigningKey = when (request) {
                        is ir.solina.files.feature.apk.SignRequest.Quick -> defaultSigningKey()
                        is ir.solina.files.feature.apk.SignRequest.SavedKey ->
                            SavedKeys(File(getApplication<Application>().filesDir, "keystores")).load(request.id)
                        is ir.solina.files.feature.apk.SignRequest.NewKey -> {
                            val key = KeyStoreFactory.generateKey(request.identity)
                            SavedKeys(File(getApplication<Application>().filesDir, "keystores")).save(request.alias, key)
                            log.info(tr(R.string.explorer_kept_as, request.alias))
                            keptMessage = tr(R.string.explorer_signed_kept)
                            if (request.jksCopy) {
                                val jks = FsUtil.uniqueSibling(File(dir, "${request.alias}.jks"), isDirectory = false)
                                jks.writeBytes(KeystoreFile.export(KeystoreFormat.JKS, listOf(request.alias to key), request.storePassword, request.keyPassword))
                                log.info(tr(R.string.explorer_saved_file, jks.name))
                                keptMessage = tr(R.string.explorer_signed_kept_jks, jks.name)
                            }
                            key
                        }
                        is ir.solina.files.feature.apk.SignRequest.ExistingKeystore -> KeyStoreFactory.load(request.spec)
                    }
                    key.certificates.firstOrNull()?.let { log.info(it.subjectX500Principal.name) }
                    val out = FsUtil.uniqueSibling(File(dir, signedApkName(item.name)), isDirectory = false)
                    ApkSigning.sign(File(item.path), out, key, request.options, log = log)
                    out
                }
                result.onSuccess { out ->
                    keptMessage?.let { postMessage(it) }
                    refreshAllRevealing(dir, listOf(out.absolutePath))
                }
            } finally {
                request.wipe()
            }
        }
    }

    suspend fun openInput(item: FileItem): InputStream {
        val dir = item.parentPath ?: throw IOException(tr(R.string.explorer_no_folder))
        val access = access(dir, write = false, viaRoot = viaRootFor(dir))
        return withContext(Dispatchers.IO) { access.openInput(access.file(item.path)) }
    }

    fun savePluginResult(item: FileItem, result: File, name: String?, replace: Boolean, onFinally: () -> Unit) {
        val dir = item.parentPath ?: return onFinally()
        runTask(tr(R.string.explorer_task_saving), {
            flow {
                emit(OpProgress.Running(item.name, 0, 1, 0, 1))
                val access = access(dir, write = true, viaRoot = viaRootFor(dir))
                val out = PluginFiles.save(result, access.file(item.path), name, replace, access)
                emit(OpProgress.Finished(1, emptyList(), created = listOf(out.absolutePath)))
            }
        }, onFinally = onFinally, sound = UiSound.SUCCESS) { done ->
            postMessage(if (replace) tr(R.string.explorer_replaced, item.name) else tr(R.string.explorer_saved_as, File(done.created.first()).name))
            refreshAllRevealing(dir, done.created)
        }
    }

    private fun signedApkName(name: String): String =
        if (name.endsWith(".apk", ignoreCase = true)) name.dropLast(4) + "-signed.apk" else "$name-signed.apk"

    private fun defaultSigningKey(): SigningKey = SigningKeys.default(getApplication<Application>().filesDir)

    fun dismissPasswordPrompt() = _state.update { it.copy(passwordPrompt = null) }

    fun submitPassword(password: CharArray) {
        val prompt = _state.value.passwordPrompt ?: return
        dismissPasswordPrompt()
        when (prompt.purpose) {
            PasswordPurpose.EXTRACT -> extractArchive(prompt.pane, prompt.item, password)
            PasswordPurpose.DECRYPT -> decryptFile(prompt.pane, prompt.item, password)
        }
    }

    private fun askPassword(pane: Pane, item: FileItem, purpose: PasswordPurpose, wrong: Boolean) =
        _state.update { it.copy(passwordPrompt = PasswordPrompt(pane, item, purpose, wrong)) }

    fun encryptFile(pane: Pane, item: FileItem, password: CharArray) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        val ps = _state.value.pane(pane)
        val dir = item.parentPath ?: return
        runTask(tr(R.string.explorer_task_encrypting), {
            val from = access(dir, write = false, viaRoot = ps.viaRoot)
            val to = access(dir, write = true, viaRoot = ps.viaRoot)
            val out = FsUtil.uniqueSibling(to.child(to.file(dir), FileCipher.encryptedName(item.name)), isDirectory = false, access = to)
            FileCipher.encrypt(item.path, out.absolutePath, password, from, to)
        }, onFinally = { password.fill('\u0000') }, sound = UiSound.LOCK) { done -> refreshAllRevealing(dir, done.created) }
    }

    fun decryptFile(pane: Pane, item: FileItem, password: CharArray) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        val ps = _state.value.pane(pane)
        val dir = item.parentPath ?: return
        runTask(tr(R.string.explorer_task_decrypting), {
            val from = access(dir, write = false, viaRoot = ps.viaRoot)
            val to = access(dir, write = true, viaRoot = ps.viaRoot)
            val out = FsUtil.uniqueSibling(to.child(to.file(dir), FileCipher.decryptedName(item.name)), isDirectory = false, access = to)
            FileCipher.decrypt(item.path, out.absolutePath, password, from, to)
        }, onError = { e ->
            (e is IncorrectPasswordException).also { wrong -> if (wrong) askPassword(pane, item, PasswordPurpose.DECRYPT, wrong = true) }
        }, onFinally = { password.fill('\u0000') }, sound = UiSound.UNLOCK) { done -> refreshAllRevealing(dir, done.created) }
    }

    fun splitFile(pane: Pane, item: FileItem, method: SplitMethod, pattern: String) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        val ps = _state.value.pane(pane)
        val dir = item.parentPath ?: return
        runTask(tr(R.string.explorer_task_splitting), {
            val from = access(dir, write = false, viaRoot = ps.viaRoot)
            val to = access(dir, write = true, viaRoot = ps.viaRoot)
            FileSplitter.split(item.path, dir, method, pattern, from, to)
        }, sound = UiSound.SUCCESS) { done -> refreshAllRevealing(dir, done.created) }
    }

    fun mergeFiles(pane: Pane, parts: List<FileItem>, outputName: String, pdf: Boolean = false) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        FileOperations.validateName(outputName)?.let {
            postMessage(it)
            return
        }
        val ps = _state.value.pane(pane)
        runTask(tr(R.string.explorer_task_merging), {
            val from = access(ps.path, write = false, viaRoot = ps.viaRoot)
            val to = access(ps.path, write = true, viaRoot = ps.viaRoot)
            val output = to.child(to.file(ps.path), outputName).absolutePath
            if (pdf) PdfMerger.merge(parts.map { it.path }, output, from, to) else FileSplitter.merge(parts.map { it.path }, output, from, to)
        }, sound = UiSound.SUCCESS) { done ->
            clearSelection(pane)
            refreshAllRevealing(ps.path, done.created)
        }
    }

    // Perf: hasSmali re-ran a folder scan with IO on every selection
    // change, with no cache. Cache the result per folder path; the cache
    // is cleared in navigate() whenever a directory is re-listed, i.e.
    // whenever that folder's contents may have changed.
    private val smaliCache = LinkedHashMap<String, Boolean>()
    private val maxSmaliCache = 64

    suspend fun hasSmali(pane: Pane, folder: FileItem): Boolean {
        if (!folder.isDirectory || _state.value.isRemote(pane)) return false
        smaliCache[folder.path]?.let { return it }
        val ps = _state.value.pane(pane)
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val from = access(ps.path, write = false, viaRoot = ps.viaRoot)
                DexConvert.containsSmali(from.file(folder.path), from)
            }.getOrDefault(false)
        }
        if (smaliCache.size >= maxSmaliCache) {
            smaliCache.keys.firstOrNull()?.let { smaliCache.remove(it) }
        }
        smaliCache[folder.path] = result
        return result
    }

    fun smaliToDex(pane: Pane, folder: FileItem) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        val ps = _state.value.pane(pane)
        build("Smali → Dex", folder.name, listOf(DexConvert.STEP_COLLECT), pane, ps.path) { log ->
            val from = access(ps.path, write = false, viaRoot = ps.viaRoot)
            val to = access(ps.path, write = true, viaRoot = ps.viaRoot)
            DexConvert.smaliToDex(folder.path, from, to, log)
        }
    }

    fun jarToDex(pane: Pane, jar: FileItem) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        val ps = _state.value.pane(pane)
        build("Jar → Dex", jar.name, listOf(DexConvert.STEP_READ_JAR, DexConvert.STEP_D8), pane, ps.path) { log ->
            val from = access(ps.path, write = false, viaRoot = ps.viaRoot)
            val to = access(ps.path, write = true, viaRoot = ps.viaRoot)
            DexConvert.jarToDex(jar.path, from, to, log = log)
        }
    }

    private fun build(title: String, subject: String, plan: List<String>, pane: Pane?, dir: String, onDone: (File) -> Unit = {}, work: suspend (ir.solina.files.core.build.BuildListener) -> File) {
        if (_state.value.build?.finished == false) return
        viewModelScope.launch {
            val result = ir.solina.files.feature.build.runBuild(
                title,
                subject,
                plan,
                publish = { run -> _state.update { it.copy(build = run) } },
                summary = { out: File -> tr(R.string.explorer_wrote, out.name) },
                work = work,
            )
            result.onSuccess { out ->
                pane?.let { clearSelection(it) }
                refreshAllRevealing(dir, listOf(out.absolutePath))
                onDone(out)
            }.onFailure { if (pane != null) refreshAll(pane) else refreshAll() }
        }
    }

    fun closeBuild() = _state.update { it.copy(build = null) }

    fun createLinks(pane: Pane, destDir: String, requests: List<LinkRequest>) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        if (requests.isEmpty()) return
        val dest = destDir.trim().let { if (it.length > 1) it.trimEnd('/') else it }
        runTask(tr(R.string.explorer_task_linking), {
            FileOperations.createLinks(dest, requests, access(dest, write = true, viaRoot = viaRootFor(dest)), keepBoth = true)
        }, sound = UiSound.SUCCESS) { done ->
            clearSelection(pane)
            refreshAllRevealing(dest, done.created)
        }
    }

    suspend fun previewRename(pane: Pane, items: List<FileItem>, rule: RenameRule, order: RenameOrder, descending: Boolean): RenamePlan {
        val ps = _state.value.pane(pane)
        return withContext(Dispatchers.IO) {
            val live = if (ps.viaRoot) null else try { File(ps.path).list() } catch (_: SecurityException) { null }
            val existing = live?.asList() ?: ps.items.map { it.name }
            BatchRename.plan(BatchRename.ordered(items, order, descending), rule, existing, renameInfo)
        }
    }

    fun applyRename(pane: Pane, plan: RenamePlan, rule: RenameRule) {
        if (_state.value.isRemote(pane)) return notOnStorage()
        if (!plan.canApply) return
        val ps = _state.value.pane(pane)
        val changes = plan.changes
        val mismatches = ExplorerLogicNative.renameMismatchCount(ps.path, changes)
        if (mismatches?.let { it > 0 }
                ?: changes.any { it.item.parentPath != ps.path }
        ) return postMessage(tr(R.string.files_rename_failed))
        viewModelScope.launch { settingsRepo.pushRenameHistory(rule) }
        runTask(tr(R.string.explorer_task_renaming), { BatchRename.apply(plan, access(ps.path, write = true, viaRoot = ps.viaRoot)) }, sound = UiSound.SUCCESS) { done ->
            if (done.failed.isEmpty()) clearSelection(pane) else finishTransfer(pane, done)
            refreshAllRevealing(ps.path, done.created)
        }
    }

    fun addBookmarks(paths: List<String>) = viewModelScope.launch {
        var added = 0
        bookmarkRepo.edit { list -> Bookmarks.add(list, paths).also { added = it.second }.first }
        postMessage(
            when (added) {
                0 -> tr(R.string.explorer_bookmark_exists)
                1 -> tr(R.string.explorer_bookmark_added)
                else -> trPlural(R.plurals.explorer_bookmarks_added, added, added)
            },
        )
    }

    fun addSelectionToBookmarks(pane: Pane) {
        val paths = selectedItems(pane).map { it.path }
        if (paths.isEmpty()) return
        addBookmarks(paths)
        clearSelection(pane)
    }

    fun updateBookmark(path: String, edited: Bookmark) = viewModelScope.launch {
        var error: String? = null
        bookmarkRepo.edit { list -> Bookmarks.update(list, path, edited).getOrElse { e -> error = e.message; list } }
        postMessage(error)
    }

    fun removeBookmark(path: String) = viewModelScope.launch { bookmarkRepo.edit { Bookmarks.remove(it, listOf(path)) } }

    fun moveBookmark(path: String, offset: Int) = viewModelScope.launch { bookmarkRepo.edit { Bookmarks.move(it, path, offset) } }

    fun deleteBookmarkGroup(group: String) = viewModelScope.launch { bookmarkRepo.edit { Bookmarks.deleteGroup(it, group) } }

    fun renameBookmarkGroup(from: String, to: String) = viewModelScope.launch { bookmarkRepo.edit { Bookmarks.renameGroup(it, from, to) } }

    fun openBookmark(pane: Pane, bookmark: Bookmark) = viewModelScope.launch {
        setActive(pane)
        val path = bookmark.path
        when (kindOf(path)) {
            PathKind.FOLDER -> navigate(pane, path)
            PathKind.FILE -> navigate(pane, File(path).parent ?: "/", reveal = listOf(path))
            PathKind.MISSING -> postMessage(tr(R.string.explorer_bookmark_missing, bookmark.name, bookmark.path))
        }
    }

    fun showInFolder(pane: Pane, folder: String, reveal: String? = null) {
        setActive(pane)
        navigate(pane, folder, reveal = listOfNotNull(reveal))
    }

    fun locateIncoming(uri: Uri) = viewModelScope.launch {
        val app = getApplication<Application>()
        val pane = _state.value.active
        val path = withContext(Dispatchers.IO) { IncomingFiles.locate(app, uri) }
        val kind = if (path == null) PathKind.MISSING else kindOf(path)
        when {
            path != null && kind == PathKind.FILE -> showInFolder(pane, File(path).parent ?: "/", path)
            path != null && kind == PathKind.FOLDER -> showInFolder(pane, path)
            else -> {
                val name = withContext(Dispatchers.IO) { IncomingPaths.safeName(IncomingFiles.displayName(app, uri)) }
                _state.update { it.copy(incoming = IncomingCopy(uri.toString(), name, (it.incoming?.seq ?: 0) + 1)) }
            }
        }
    }

    fun consumeIncoming(seq: Int) = _state.update { if (it.incoming?.seq == seq) it.copy(incoming = null) else it }

    fun saveIncomingCopy(copy: IncomingCopy) {
        consumeIncoming(copy.seq)
        val app = getApplication<Application>()
        val uri = Uri.parse(copy.uri)
        val dir = File(rootPath, Environment.DIRECTORY_DOWNLOADS).path
        runTask(tr(R.string.explorer_task_saving), work = {
            flow {
                val to = access(dir, write = true, viaRoot = false)
                val target = FsUtil.uniqueSibling(to.child(to.file(dir), copy.name), false, to)
                val total = IncomingFiles.size(app, uri)
                val input = app.contentResolver.openInputStream(uri) ?: throw IOException(tr(R.string.explorer_incoming_unreadable))
                try {
                    input.use { i ->
                        to.openOutput(target).use { o ->
                            val buffer = ByteArray(256 * 1024)
                            var done = 0L
                            var shown = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = i.read(buffer)
                                if (n < 0) break
                                o.write(buffer, 0, n)
                                done += n
                                val now = System.nanoTime()
                                if (now - shown > 100_000_000L) {
                                    shown = now
                                    emit(OpProgress.Running(copy.name, done, total, 0, if (total > 0) 1 else 0))
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    runCatching { target.delete() }
                    throw e
                }
                emit(OpProgress.Finished(okCount = 1, failed = emptyList(), created = listOf(target.path)))
            }.flowOn(Dispatchers.IO)
        }, sound = UiSound.LAND) { done ->
            done.created.firstOrNull()?.let { showInFolder(_state.value.active, dir, it) }
        }
    }

    private enum class PathKind { FOLDER, FILE, MISSING }

    private suspend fun kindOf(path: String): PathKind = withContext(Dispatchers.IO) {
        val f = File(path)
        when {
            f.isDirectory -> PathKind.FOLDER
            f.exists() -> PathKind.FILE
            else -> {
                val root = privilegedAccess(prompt = false)?.file(path)
                when {
                    root?.isDirectory == true -> PathKind.FOLDER
                    root?.exists() == true -> PathKind.FILE
                    runCatching { lister.list(path, privilegedAvailable) }.isSuccess -> PathKind.FOLDER
                    else -> PathKind.MISSING
                }
            }
        }
    }

    private var nextTabId = 1L

    // Header redesign fix: set only after the saved tabs have been
    // restored in init; until then no tab write may run (it would wipe
    // the saved tabs with the fresh root-path state).
    private var tabsRestored = false

    /**
     * Writes the current tabs to DataStore. The live panes are folded into
     * the active tab (or form the single implicit tab when the list is
     * empty), so a restart reopens exactly the folders the user left.
     */
    private fun persistTabsNow() {
        if (!tabsRestored) return
        val s = _state.value
        val effective = if (s.tabs.isEmpty()) {
            listOf(ExplorerTab(id = 0L, left = s.left, right = s.right, active = s.active))
        } else {
            val index = s.activeTab.coerceIn(0, s.tabs.lastIndex)
            s.tabs.toMutableList().also { it[index] = it[index].copy(left = s.left, right = s.right, active = s.active) }
        }
        val activeTab = if (s.tabs.isEmpty()) 0 else s.activeTab.coerceIn(0, s.tabs.lastIndex)
        viewModelScope.launch {
            settingsRepo.saveTabs(
                effective.map { SavedTab(it.id, it.left.path, it.right.path, it.active.name) },
                activeTab,
            )
        }
    }

    /** Opens a new tab holding a copy of the current panes. */
    fun newTab() {
        val s = _state.value
        val snapshot = ExplorerTab(
            id = if (s.tabs.isEmpty()) 0L else s.tabs[s.activeTab].id,
            left = s.left, right = s.right, active = s.active,
        )
        val base = if (s.tabs.isEmpty()) listOf(snapshot) else s.tabs.toMutableList().also { it[s.activeTab] = snapshot }
        // Restored tabs keep their saved ids, so never reuse one: advance
        // past the highest id in use (nextTabId restarts at 1 per launch).
        val usedMax = (base.map { it.id } + snapshot.id).maxOrNull() ?: 0L
        if (nextTabId <= usedMax) nextTabId = usedMax + 1
        val fresh = ExplorerTab(id = nextTabId++, left = s.left, right = s.right, active = s.active)
        _state.update { it.copy(tabs = base + fresh, activeTab = base.size) }
        persistTabsNow()
        refreshAll()
    }

    /** Closes a tab; closing the last explicit tab returns to the implicit single tab. */
    fun closeTab(index: Int) {
        val s = _state.value
        if (s.tabs.isEmpty() || index !in s.tabs.indices) return
        if (s.tabs.size == 1) {
            _state.update { it.copy(tabs = emptyList(), activeTab = 0) }
            persistTabsNow()
            return
        }
        val tabs = s.tabs.toMutableList().also { it.removeAt(index) }
        when {
            index < s.activeTab -> _state.update { it.copy(tabs = tabs, activeTab = s.activeTab - 1) }
            index == s.activeTab -> {
                val next = (index - 1).coerceAtLeast(0)
                val target = tabs[next]
                _state.update { it.copy(tabs = tabs, activeTab = next, left = target.left, right = target.right, active = target.active) }
                refresh(Pane.LEFT)
                refresh(Pane.RIGHT)
            }
            else -> _state.update { it.copy(tabs = tabs) }
        }
        persistTabsNow()
    }

    /** Switches to a tab, saving the current panes into the tab being left. */
    fun switchTab(index: Int) {
        val s = _state.value
        if (s.tabs.isEmpty() || index !in s.tabs.indices || index == s.activeTab) return
        val snapshot = s.tabs[s.activeTab].copy(left = s.left, right = s.right, active = s.active)
        val tabs = s.tabs.toMutableList().also { it[s.activeTab] = snapshot }
        val target = tabs[index]
        _state.update { it.copy(tabs = tabs, activeTab = index, left = target.left, right = target.right, active = target.active) }
        persistTabsNow()
        refresh(Pane.LEFT)
        refresh(Pane.RIGHT)
    }

    fun swapPanes() = _state.update {
        it.copy(left = it.right.copy(direction = NavDirection.NONE), right = it.left.copy(direction = NavDirection.NONE), active = it.inactive)
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    private suspend fun access(dir: String, write: Boolean, viaRoot: Boolean): FileAccess {
        val needsPrivileged = viaRoot || withContext(Dispatchers.IO) { RootPaths.needsRoot(File(dir), rootPath, write) }
        if (!needsPrivileged) return LocalFileAccess
        return privilegedAccess() ?: LocalFileAccess
    }

    private fun viaRootFor(dir: String): Boolean =
        Pane.entries.map { _state.value.pane(it) }.firstOrNull { it.path.trimEnd('/') == dir.trimEnd('/') }?.viaRoot ?: false

    fun revealCreated(dir: String, path: String) = refreshAllRevealing(dir, listOf(path))

    private fun refreshAllRevealing(dir: String, paths: Collection<String>) {
        val target = dir.trimEnd('/')
        for (p in Pane.entries) {
            val showing = _state.value.pane(p).path.trimEnd('/') == target
            refresh(p, reveal = if (showing) paths else emptyList())
        }
    }

    private fun runTask(
        title: String,
        work: suspend () -> Flow<OpProgress>,
        onError: (Exception) -> Boolean = { false },
        onFinally: () -> Unit = {},
        sound: UiSound? = null,
        request: TransferRequest? = null,
        onDone: (OpProgress.Finished) -> Unit,
    ) {
        if (taskJob != null) {
            postMessage(tr(R.string.operation_busy))
            onFinally()
            return
        }
        transferControl.paused.value = false
        val localTransfer = request != null
        transferControl.beforeItem = request?.let { queue.cursor(it.id, it.originalIndices) }
        meter.reset()
        userCancelled = false
        val job = viewModelScope.launch(transferControl, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            // A new task cancels a stale "done" clear, so the previous
            // task's overlay never lingers over the new one.
            doneClearJob?.cancel()
            _state.update { it.copy(task = TaskState(title = title, indeterminate = true, controllable = localTransfer)) }
            try {
                withContext(Dispatchers.IO) { work() }.collect { p ->
                    when (p) {
                        is OpProgress.Running -> {
                            val rate = if (localTransfer && !paused.value) meter.sample(p.doneBytes) else 0L
                            val eta = if (rate > 0) meter.eta(p.totalBytes - p.doneBytes) else null
                            _state.update { it.copy(task = taskState(title, p).copy(
                                controllable = localTransfer, bytesPerSecond = rate, remainingSeconds = eta,
                            )) }
                        }
                        is OpProgress.Finished -> {
                            // The overlay morphs into a checkmark instead of
                            // vanishing at once; it clears itself below.
                            operationLog.record(title, p)
                            _state.update { it.copy(task = if (p.failed.isEmpty() && p.skipped.isEmpty())
                                TaskState(title = title, fraction = 1f, done = true) else null) }
                            if (sound == null) {
                                UiSounds.forTask(title, failed = p.failed.isNotEmpty(), okCount = p.okCount)
                            } else if (p.failed.isNotEmpty()) {
                                UiSounds.play(UiSound.ERROR)
                            } else if (p.okCount > 0) {
                                UiSounds.play(sound)
                            }
                            val parts = buildList {
                                if (p.failed.isNotEmpty()) add(tr(R.string.explorer_task_failed, p.failed.size, p.failed.first()))
                                if (p.skipped.isNotEmpty()) add(tr(R.string.explorer_task_skipped, p.skipped.size))
                            }
                            if (parts.isNotEmpty()) postMessage(parts.joinToString(separator()))
                            onDone(p)
                            doneClearJob = viewModelScope.launch {
                                delay(900)
                                _state.update { cur ->
                                    if (cur.task?.done == true && cur.task?.title == title) cur.copy(task = null) else cur
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (localTransfer) refreshAll()
                throw e
            } catch (e: Exception) {
                operationLog.record(title, OpProgress.Finished(0, listOf(title)))
                if (!onError(e)) {
                    UiSounds.play(UiSound.ERROR)
                    postMessage(tr(R.string.explorer_task_error, title, e.message ?: e.javaClass.simpleName))
                }
                refreshAll()
            } finally {
                // Errors and cancellation clear immediately; a finished
                // task keeps its "done" state until the clear job runs.
                _state.update { cur -> if (cur.task?.done == true) cur else cur.copy(task = null) }
                onFinally()
            }
        }
        taskJob = job
        job.invokeOnCompletion { cause ->
            viewModelScope.launch {
                if (taskJob !== job) return@launch
                taskJob = null
                transferControl.beforeItem = null
                if (request != null && (cause !is CancellationException || userCancelled)) queue.finish(request.id)
                startNextTransfer()
            }
        }
        job.start()
    }

    private suspend fun listRemote(uri: String): List<FileItem> = withContext(Dispatchers.IO) {
        val (id, path) = RemoteUri.parse(uri) ?: throw IOException(tr(R.string.explorer_not_network))
        sessions.read(id) { fs ->
            fs.list(path).map { e ->
                FileItem(e.name, RemoteUri.of(id, e.path), e.isDirectory, e.size, e.modified, e.name.startsWith("."), canRead = true, isSymlink = e.isSymlink)
            }
        }
    }

    private fun remoteCreate(pane: Pane, name: String, folder: Boolean) = viewModelScope.launch {
        val dir = _state.value.pane(pane).path
        val clean = name.trim()
        if (clean.isEmpty() || '/' in clean) return@launch postMessage(tr(R.string.common_invalid_name))
        val target = RemoteUri.child(dir, clean)
        runCatching {
            withContext(Dispatchers.IO) {
                sessions.use(RemoteUri.id(dir)) { fs ->
                    val path = RemoteUri.path(target)
                    if (fs.stat(path) != null) throw IOException(tr(R.string.common_already_exists, clean))
                    if (folder) fs.mkdir(path) else fs.upload(ByteArray(0).inputStream(), path)
                }
            }
        }.onSuccess { refreshAllRevealing(dir, listOf(target)) }.onFailure { postMessage(it.message ?: tr(R.string.explorer_couldnt_create, clean)) }
    }

    private suspend fun remoteRename(item: FileItem, newName: String) {
        val dir = RemoteUri.parent(item.path) ?: return
        val clean = newName.trim()
        if (clean.isEmpty() || '/' in clean) return postMessage(tr(R.string.common_invalid_name))
        val target = RemoteUri.child(dir, clean)
        runCatching {
            withContext(Dispatchers.IO) {
                sessions.use(RemoteUri.id(dir)) { fs -> fs.rename(RemoteUri.path(item.path), RemoteUri.path(target)) }
            }
        }.onSuccess { refreshAllRevealing(dir, listOf(target)) }.onFailure { postMessage(it.message ?: tr(R.string.files_rename_failed)) }
    }

    fun openRemote(item: FileItem, onReady: (FileItem) -> Unit) {
        if (taskJob != null) return postMessage(tr(R.string.operation_busy))
        val (id, path) = RemoteUri.parse(item.path) ?: return
        viewModelScope.launch {
            _state.update { it.copy(task = TaskState(tr(R.string.explorer_opening, item.name), indeterminate = true)) }
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val local = File(File(getApplication<Application>().cacheDir, "remote-panes/$id"), path.removePrefix("/"))
                    local.parentFile?.mkdirs()
                    sessions.use(id) { fs -> local.outputStream().use { out -> fs.download(path, out) } }
                    trackRemoteOpened(local.path, RemoteOpened(item.path, local.lastModified(), local.length()))
                    if (id == Vault.ID) Vault.store.trackOpened(local, path)
                    local
                }
            }
            _state.update { it.copy(task = null) }
            startNextTransfer()
            result.onSuccess { onReady(FileItem.of(it)) }.onFailure { postMessage(tr(R.string.explorer_couldnt_open, item.name, it.message ?: it.javaClass.simpleName)) }
        }
    }

    fun checkRemoteEdits() {
        remoteOpened.keys.filter { !File(it).exists() }.forEach { remoteOpened.remove(it) }
        val edited = remoteOpened.filter { (copy, o) -> File(copy).let { it.exists() && (it.lastModified() != o.stamp || it.length() != o.length) } }
        _state.update { it.copy(remoteEdits = edited.map { (copy, o) -> RemoteEdit(copy, o.uri) }) }
    }

    fun uploadRemoteEdits() {
        if (taskJob != null) return postMessage(tr(R.string.operation_busy))
        val edits = _state.value.remoteEdits
        if (edits.isEmpty()) return
        _state.update { it.copy(remoteEdits = emptyList()) }
        viewModelScope.launch {
            _state.update { it.copy(task = TaskState(tr(R.string.explorer_task_uploading), indeterminate = true)) }
            val failed = ArrayList<String>()
            withContext(Dispatchers.IO) {
                for (e in edits) {
                    val (id, path) = RemoteUri.parse(e.uri) ?: continue
                    runCatching { sessions.use(id) { fs -> File(e.copy).inputStream().use { fs.upload(it, path) } } }
                        .onSuccess {
                            File(e.copy).let { f ->
                                trackRemoteOpened(e.copy, RemoteOpened(e.uri, f.lastModified(), f.length()))
                                if (id == Vault.ID) Vault.store.trackOpened(f, path)
                            }
                        }
                        .onFailure { failed += "${RemoteUri.name(e.uri)}: ${it.message}" }
                }
            }
            _state.update { it.copy(task = null) }
            startNextTransfer()
            postMessage(if (failed.isEmpty()) trPlural(R.plurals.explorer_uploaded, edits.size, edits.size) else tr(R.string.explorer_upload_failed, failed.first()))
            refreshAll()
        }
    }

    fun keepRemoteEdits() {
        _state.value.remoteEdits.forEach { e ->
            remoteOpened[e.copy]?.let { o -> File(e.copy).let { f -> remoteOpened[e.copy] = o.copy(stamp = f.lastModified(), length = f.length()) } }
        }
        _state.update { it.copy(remoteEdits = emptyList()) }
    }

    private fun askAboutStorage(pane: Pane, path: String, e: Exception): Boolean {
        val id = RemoteUri.parse(path)?.first ?: return false
        if (id == Vault.ID) {
            if (e !is VaultLockedException || !Vault.ready) return false
            _state.update { it.copy(storagePrompt = StoragePrompt.Vault(pane, path, Vault.connection(), setup = !Vault.store.exists)) }
            return true
        }
        val connection = _state.value.storages.firstOrNull { it.id == id } ?: return false
        val prompt = when {
            e is RemotePasswordNeededException -> StoragePrompt.Password(pane, path, connection)
            e is RemoteHostKeyChangedException && e.presented != null -> StoragePrompt.HostKey(pane, path, connection, e.presented)
            else -> return false
        }
        _state.update { it.copy(storagePrompt = prompt) }
        return true
    }

    fun unlockStorage(password: String) {
        val prompt = _state.value.storagePrompt as? StoragePrompt.Password ?: return
        _state.update { it.copy(storagePrompt = null) }
        viewModelScope.launch {
            sessions.unlock(prompt.connection.id, password)
            navigate(prompt.pane, prompt.path)
        }
    }

    fun trustStorageKey() {
        val prompt = _state.value.storagePrompt as? StoragePrompt.HostKey ?: return
        _state.update { it.copy(storagePrompt = null) }
        viewModelScope.launch {
            remoteRepo.save(prompt.connection.copy(hostKey = prompt.presented))
            sessions.trust(prompt.connection.id, prompt.presented)
            navigate(prompt.pane, prompt.path)
        }
    }

    fun dismissStoragePrompt() = _state.update { it.copy(storagePrompt = null) }

    fun openVault(pane: Pane = _state.value.active) {
        if (!Vault.ready) return postMessage(tr(R.string.vault_err_unavailable))
        val store = Vault.store
        if (store.isUnlocked) return navigate(pane, Vault.root)
        _state.update { it.copy(storagePrompt = StoragePrompt.Vault(pane, Vault.root, Vault.connection(), setup = !store.exists)) }
    }

    fun vaultReady() {
        val prompt = _state.value.storagePrompt as? StoragePrompt.Vault ?: return
        _state.update { it.copy(storagePrompt = null) }
        if (prompt.moving.isNotEmpty()) runVaultMove(prompt.pane, prompt.moving) else navigate(prompt.pane, prompt.path)
    }

    fun moveToVault(pane: Pane, items: List<FileItem>) {
        if (items.isEmpty()) return
        if (items.any { RemoteUri.isRemote(it.path) }) return notOnStorage()
        if (!Vault.ready) return postMessage(tr(R.string.vault_err_unavailable))
        val store = Vault.store
        if (!store.isUnlocked) {
            _state.update { it.copy(storagePrompt = StoragePrompt.Vault(pane, Vault.root, Vault.connection(), setup = !store.exists, moving = items)) }
            return
        }
        runVaultMove(pane, items)
    }

    fun moveSelectionToVault(pane: Pane) = moveToVault(pane, selectedItems(pane))

    private fun runVaultMove(pane: Pane, items: List<FileItem>) {
        clearSelection(pane)
        val conflict = conflictPolicy() ?: Conflict.KEEP_BOTH
        runTask(tr(R.string.vault_task_moving), { VaultTransfers.moveIn(items, Vault.store, "/", conflict) }, sound = UiSound.LOCK) { done ->
            if (done.okCount > 0) postMessage(trPlural(R.plurals.vault_moved, done.okCount, done.okCount))
            refreshAll()
        }
    }

    fun restoreFromVault(pane: Pane, items: List<FileItem> = selectedItems(pane)) {
        val paths = items.mapNotNull { RemoteUri.parse(it.path)?.takeIf { (id, _) -> id == Vault.ID }?.second }
        if (paths.isEmpty() || !Vault.ready) return
        clearSelection(pane)
        val other = _state.value.pane(pane.other).path
        val fallback = if (!RemoteUri.isRemote(other)) File(other) else File(rootPath, Environment.DIRECTORY_DOWNLOADS)
        val conflict = conflictPolicy() ?: Conflict.KEEP_BOTH
        runTask(tr(R.string.vault_task_restoring), { VaultTransfers.restore(paths, Vault.store, fallback, conflict) }, sound = UiSound.UNLOCK) { done ->
            if (done.created.isNotEmpty()) postMessage(trPlural(R.plurals.vault_restored, done.created.size, done.created.size))
            refreshAll()
        }
    }

    fun lockVault() = viewModelScope.launch {
        withContext(Dispatchers.IO) { if (Vault.ready) Vault.store.lock() }
        UiSounds.play(UiSound.LOCK)
    }

    private fun leaveVault(locked: Boolean) {
        var left = false
        for (pane in Pane.entries) {
            if (!Vault.isVault(_state.value.pane(pane).path)) continue
            left = true
            val back = _state.value.pane(pane).history.back.lastOrNull { !Vault.isVault(it) } ?: rootPath
            updatePane(pane) { it.copy(items = emptyList(), selected = emptySet()) }
            navigate(pane, back, history = HistoryOp.NONE)
        }
        remoteOpened.keys.filter { it.contains("/remote-panes/${Vault.ID}/") }.forEach { remoteOpened.remove(it) }
        if (left && locked) postMessage(tr(R.string.vault_locked_message))
    }

    private fun transferTemp(): File = File(getApplication<Application>().cacheDir, "transfers").apply { mkdirs() }

    private fun notOnStorage() = postMessage(tr(R.string.explorer_not_on_storage))


    override fun onCleared() {
        sessions.closeAll()
    }

    private fun postMessage(msg: String?) {
        if (msg != null) _state.update { it.copy(message = msg) }
    }

    private inline fun updatePane(pane: Pane, crossinline block: (PaneState) -> PaneState) =
        _state.update {
            if (pane == Pane.LEFT) it.copy(left = block(it.left)) else it.copy(right = block(it.right))
        }

    companion object {
        fun factory(app: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                ExplorerViewModel(app) as T
        }
    }
}

/**
 * Native explorer decisions (tooling op 102, native/src/explorer_logic.rs):
 * the batch-sized pure decisions of this ViewModel that ExplorerOrder and
 * ExplorerSets do not already cover. Every function returns null below its
 * threshold, when native tooling is unavailable, over the packet caps, or
 * when the reply does not validate; the caller then runs the original
 * Kotlin logic unchanged. Packets are fixed-width little-endian records
 * plus UTF-16 code-unit strings, so Persian names, ZWNJ and lone
 * surrogates survive exactly. Thresholds: 512 rows (the ExplorerSets
 * batch size; below it packing costs more than the Kotlin loop), 32 for
 * history stacks, whose entries are whole paths.
 */
private object ExplorerLogicNative {
    private const val OP = ir.solina.files.core.nativebridge.NativeTooling.EXPLORER_LOGIC
    private const val MIN_ROWS = 512
    private const val MIN_HISTORY = 32
    private const val MAX_ROWS = 250_000
    private const val MAX_UNITS = 8_000_000
    private const val MAX_STRING = 65_535
    private const val MAX_HISTORY = 128

    private class Packet(ints: Int, flagBytes: Int, strings: Int, units: Long) {
        val bytes = ByteArray(ints * 4 + flagBytes + strings * 4 + (units * 2).toInt())
        val buf = NativeTooling.packet(bytes)

        fun int(value: Int) {
            buf.putInt(value)
        }

        fun byte(value: Int) {
            buf.put(value.toByte())
        }

        fun str(value: String) {
            buf.putInt(value.length)
            for (unit in value) buf.putChar(unit)
        }

        fun list(values: Collection<String>) {
            buf.putInt(values.size)
            for (value in values) str(value)
        }
    }

    /** Total UTF-16 units, or null over the per-string/total caps. */
    private fun unitsOf(values: Collection<String>): Long? {
        var units = 0L
        for (value in values) {
            if (value.length > MAX_STRING) return null
            units += value.length
            if (units > MAX_UNITS) return null
        }
        return units
    }

    /** Strictly increasing indices, exactly consuming the rest of [buf]. */
    private fun readIndices(buf: java.nio.ByteBuffer, limit: Int): IntArray? {
        if (buf.remaining() < 4) return null
        val count = buf.int
        if (count < 0 || count > limit || buf.remaining() != count * 4) return null
        val out = IntArray(count)
        var previous = -1
        for (i in 0 until count) {
            val value = buf.int
            if (value <= previous || value >= limit) return null
            previous = value
            out[i] = value
        }
        return out
    }

    private fun readString(buf: java.nio.ByteBuffer, length: Int): String? {
        if (length < 0 || length > MAX_STRING || buf.remaining() < length * 2) return null
        return String(CharArray(length) { buf.char })
    }

    /** Mode 1: `selected - completedSources`, selection order kept. */
    fun minus(selected: Set<String>, completed: Set<String>): Set<String>? {
        if (!NativeTooling.enabled || selected.size < MIN_ROWS || completed.size < 32 ||
            selected.size > MAX_ROWS || completed.size > MAX_ROWS
        ) return null
        val units = unitsOf(selected)?.plus(unitsOf(completed) ?: return null) ?: return null
        if (units > MAX_UNITS) return null
        val packet = Packet(ints = 2, flagBytes = 0, strings = selected.size + completed.size, units = units)
        packet.list(selected)
        packet.list(completed)
        val raw = NativeTooling.bytes(OP, packet.bytes, 1) ?: return null
        val indices = readIndices(NativeTooling.packet(raw), selected.size) ?: return null
        val ordered = selected.toList()
        return indices.mapTo(LinkedHashSet()) { ordered[it] }
    }

    /** Mode 6: toggle one path in the selection set. */
    fun toggle(selected: Set<String>, path: String): Set<String>? {
        if (!NativeTooling.enabled || selected.size < MIN_ROWS || selected.size > MAX_ROWS) return null
        val units = unitsOf(selected)?.plus(unitsOf(listOf(path)) ?: return null) ?: return null
        if (units > MAX_UNITS) return null
        val packet = Packet(ints = 1, flagBytes = 0, strings = selected.size + 1, units = units)
        packet.list(selected)
        packet.str(path)
        val raw = NativeTooling.bytes(OP, packet.bytes, 6) ?: return null
        val buf = NativeTooling.packet(raw)
        if (buf.remaining() < 4) return null
        val found = buf.int
        if (found !in 0..1) return null
        val indices = readIndices(buf, selected.size) ?: return null
        // A set toggle removes exactly one entry or keeps them all.
        if (indices.size != selected.size - found) return null
        val ordered = selected.toList()
        val next = indices.mapTo(LinkedHashSet()) { ordered[it] }
        if (found == 0) next.add(path)
        return next
    }

    /** Mode 2: folder-stats eligibility (dir, readable, not remote). */
    fun statsEligible(items: List<FileItem>): List<FileItem>? {
        if (!NativeTooling.enabled || items.size < MIN_ROWS || items.size > MAX_ROWS) return null
        val candidatePaths = ArrayList<String>()
        for (item in items) {
            if (item.isDirectory && item.canRead) candidatePaths.add(item.path)
        }
        val units = unitsOf(candidatePaths) ?: return null
        val packet = Packet(
            ints = 2, flagBytes = items.size, strings = candidatePaths.size, units = units,
        )
        packet.int(items.size)
        for (item in items) {
            packet.byte((if (item.isDirectory) 1 else 0) or (if (item.canRead) 2 else 0))
        }
        packet.list(candidatePaths)
        val raw = NativeTooling.bytes(OP, packet.bytes, 2) ?: return null
        val indices = readIndices(NativeTooling.packet(raw), items.size) ?: return null
        val eligible = ArrayList<FileItem>(indices.size)
        for (index in indices) {
            val item = items[index]
            if (!item.isDirectory || !item.canRead) return null
            eligible.add(item)
        }
        return eligible
    }

    /** Mode 3: panel-comparison row validation plus source paths. */
    fun panelPaths(
        rows: List<ir.solina.files.core.compare.PanelRow>,
        move: Boolean?,
    ): Pair<Boolean, List<String>>? {
        if (!NativeTooling.enabled || rows.size < MIN_ROWS || rows.size > MAX_ROWS) return null
        val packet = Packet(ints = 1, flagBytes = rows.size, strings = 0, units = 0)
        packet.int(rows.size)
        for (row in rows) {
            packet.byte(
                (if (row.source != null) 1 else 0) or
                    (if (row.selectable) 2 else 0) or
                    (if (row.transferable) 4 else 0),
            )
        }
        val moveCode = when (move) {
            null -> 0
            false -> 1
            true -> 2
        }
        val raw = NativeTooling.bytes(OP, packet.bytes, 3, moveCode) ?: return null
        val buf = NativeTooling.packet(raw)
        if (buf.remaining() < 4) return null
        val valid = buf.int
        if (valid !in 0..1) return null
        val indices = readIndices(buf, rows.size) ?: return null
        val paths = ArrayList<String>(indices.size)
        for (index in indices) {
            paths.add(rows[index].source?.path ?: return null)
        }
        if (valid == 1 && paths.isEmpty()) return null
        return (valid == 1) to paths
    }

    /** Mode 4: how many rename changes sit outside [targetDir]. */
    fun renameMismatchCount(
        targetDir: String,
        changes: List<ir.solina.files.core.rename.RenamePreview>,
    ): Int? {
        if (!NativeTooling.enabled || changes.size < MIN_ROWS || changes.size > MAX_ROWS) return null
        val paths = changes.map { it.item.path }
        val units = unitsOf(paths)?.plus(unitsOf(listOf(targetDir)) ?: return null) ?: return null
        if (units > MAX_UNITS) return null
        val packet = Packet(ints = 1, flagBytes = 0, strings = paths.size + 1, units = units)
        packet.str(targetDir)
        packet.list(paths)
        val raw = NativeTooling.bytes(OP, packet.bytes, 4) ?: return null
        if (raw.size != 8) return null
        val buf = NativeTooling.packet(raw)
        val mismatches = buf.int
        val first = buf.int
        if (mismatches !in 0..changes.size) return null
        if (mismatches == 0 && first != -1) return null
        if (mismatches > 0 && first !in changes.indices) return null
        return mismatches
    }

    /** Mode 5: first-occurrence indices of [names]. */
    fun dedupeIndices(names: List<String>): IntArray? {
        if (!NativeTooling.enabled || names.size < MIN_ROWS || names.size > MAX_ROWS) return null
        val units = unitsOf(names) ?: return null
        val packet = Packet(ints = 1, flagBytes = 0, strings = names.size, units = units)
        packet.list(names)
        val raw = NativeTooling.bytes(OP, packet.bytes, 5) ?: return null
        val indices = readIndices(NativeTooling.packet(raw), names.size) ?: return null
        if (indices.isEmpty() || indices[0] != 0) return null
        return indices
    }

    /** Mode 7: navigate()'s direction, cameFrom and history transition. */
    fun navTransition(
        from: String,
        to: String,
        op: HistoryOp,
        initial: Boolean,
        refresh: Boolean,
        history: NavHistory,
    ): Triple<NavDirection, String?, NavHistory>? {
        if (!NativeTooling.enabled ||
            history.back.size + history.forward.size < MIN_HISTORY ||
            history.back.size > MAX_HISTORY || history.forward.size > MAX_HISTORY
        ) return null
        val units = unitsOf(listOf(from, to) + history.back + history.forward) ?: return null
        val packet = Packet(
            ints = 2, flagBytes = 2,
            strings = 2 + history.back.size + history.forward.size, units = units,
        )
        packet.str(from)
        packet.str(to)
        packet.byte(
            when (op) {
                HistoryOp.VISIT -> 0
                HistoryOp.BACK -> 1
                HistoryOp.FORWARD -> 2
                HistoryOp.NONE -> 3
            },
        )
        packet.byte((if (initial) 1 else 0) or (if (refresh) 2 else 0))
        packet.list(history.back)
        packet.list(history.forward)
        val raw = NativeTooling.bytes(OP, packet.bytes, 7) ?: return null
        val buf = NativeTooling.packet(raw)
        if (buf.remaining() < 5) return null
        val direction = buf.get().toInt()
        if (direction !in 0..3) return null
        val cameLength = buf.int
        val cameFrom = if (cameLength == -1) null else readString(buf, cameLength) ?: return null
        fun readStack(): List<String>? {
            if (buf.remaining() < 4) return null
            val count = buf.int
            if (count !in 0..64) return null
            val stack = ArrayList<String>(count)
            repeat(count) {
                if (buf.remaining() < 4) return null
                stack.add(readString(buf, buf.int) ?: return null)
            }
            return stack
        }
        val back = readStack() ?: return null
        val forward = readStack() ?: return null
        if (buf.hasRemaining()) return null
        return Triple(NavDirection.entries[direction], cameFrom, NavHistory(back, forward))
    }

    /** Mode 8: NavHistory.outsideStorages(home) over [back]. */
    fun outsideStorages(back: List<String>, home: String): List<String>? {
        if (!NativeTooling.enabled || back.size < MIN_HISTORY || back.size > MAX_HISTORY) return null
        val units = unitsOf(back)?.plus(unitsOf(listOf(home)) ?: return null) ?: return null
        if (units > MAX_UNITS) return null
        val packet = Packet(ints = 1, flagBytes = 0, strings = back.size + 1, units = units)
        packet.str(home)
        packet.list(back)
        val raw = NativeTooling.bytes(OP, packet.bytes, 8) ?: return null
        val buf = NativeTooling.packet(raw)
        if (buf.remaining() < 4) return null
        val count = buf.int
        if (count !in 1..back.size + 1 || buf.remaining() != count * 4) return null
        val seen = BooleanArray(back.size + 1)
        val places = ArrayList<String>(count)
        repeat(count) {
            val index = buf.int
            if (index !in 0..back.size || seen[index]) return null
            seen[index] = true
            places.add(if (index == back.size) home else back[index])
        }
        return places
    }
}

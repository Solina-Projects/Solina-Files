package ir.solina.files.feature.discovery

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.discovery.DiscoveredServer
import ir.solina.files.core.discovery.LanDiscovery
import ir.solina.files.core.remote.RemoteConnection
import ir.solina.files.core.remote.RemoteConnectionRepository
import ir.solina.files.ui.expressive.Art
import ir.solina.files.ui.expressive.ExpressiveEmptyState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class DiscoveryViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = RemoteConnectionRepository(app)
    private val context = app.applicationContext

    private val _servers = MutableStateFlow<List<DiscoveredServer>>(emptyList())
    val servers: StateFlow<List<DiscoveredServer>> = _servers.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _added = MutableStateFlow<Set<String>>(emptySet())
    val added: StateFlow<Set<String>> = _added.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var scanJob: Job? = null

    init {
        scan()
    }

    fun scan() {
        if (_scanning.value) return
        scanJob?.cancel()
        _servers.value = emptyList()
        _scanning.value = true
        scanJob = viewModelScope.launch {
            runCatching {
                LanDiscovery.discover(context) { server ->
                    _servers.update { list ->
                        if (list.any { it.key == server.key }) list else (list + server).sortedWith(compareByDescending<DiscoveredServer> { it.announced }.thenBy { it.host })
                    }
                }
            }
            _scanning.value = false
        }
    }

    fun add(server: DiscoveredServer) {
        if (server.key in _added.value) return
        viewModelScope.launch {
            runCatching {
                repo.save(
                    RemoteConnection(
                        id = "",
                        name = server.name.ifBlank { server.host },
                        protocol = server.protocol,
                        host = server.host,
                        port = server.port,
                        anonymous = true,
                        savePassword = false,
                    ),
                )
                _added.update { it + server.key }
                _message.value = getApplication<Application>().getString(R.string.discovery_added, server.name.ifBlank { server.host })
            }.onFailure {
                _message.value = getApplication<Application>().getString(R.string.discovery_add_failed)
            }
        }
    }

    fun consumeMessage() {
        _message.value = null
    }

    override fun onCleared() {
        scanJob?.cancel()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DiscoveryScreen(
    onBack: () -> Unit,
    vm: DiscoveryViewModel = viewModel(),
) {
    val servers by vm.servers.collectAsStateWithLifecycle()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    val added by vm.added.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val message by vm.message.collectAsStateWithLifecycle()
    message?.let {
        LaunchedEffect(it) {
            snackbar.showSnackbar(it)
            vm.consumeMessage()
        }
    }
    BackHandler { onBack() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.discovery_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = vm::scan) {
                        Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.discovery_scan))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (scanning) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LoadingIndicator()
                    Text(stringResource(R.string.discovery_scanning), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                Text(
                    stringResource(R.string.discovery_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (servers.isEmpty() && !scanning) {
                ExpressiveEmptyState(
                    stringResource(R.string.discovery_empty),
                    Modifier.fillMaxSize().padding(32.dp),
                    icon = Icons.Rounded.Wifi,
                    body = stringResource(R.string.discovery_empty_body),
                    maxHero = 168.dp,
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(servers, key = { it.key }) { server ->
                        val isAdded = server.key in added
                        ListItem(
                            leadingContent = { Icon(if (server.announced) Icons.Rounded.Wifi else Icons.Rounded.Cloud, null, tint = MaterialTheme.colorScheme.primary) },
                            headlineContent = { Text(server.name.ifBlank { server.host }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = {
                                Text("${server.protocol.name.lowercase()}://${server.host}:${server.port}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                            },
                            trailingContent = {
                                IconButton(onClick = { vm.add(server) }, enabled = !isAdded) {
                                    Icon(if (isAdded) Icons.Rounded.Check else Icons.Rounded.Add, contentDescription = stringResource(if (isAdded) R.string.discovery_added else R.string.discovery_add))
                                }
                            },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

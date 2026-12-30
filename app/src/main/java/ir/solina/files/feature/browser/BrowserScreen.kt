// Batch C, gap 28 — basic in-app browser (WebView).
// Address bar, back/forward/reload, history and a download listener that
// hands files to the built-in downloader. This is a simple browser: no
// tabs, no ad blocking, no sync and no private mode.
package ir.solina.files.feature.browser

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ir.solina.files.R
import ir.solina.files.core.download.DownloadEngine
import java.net.URLEncoder

private const val HOME_URL = "https://duckduckgo.com"

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    onBack: () -> Unit,
    onOpenDownloads: () -> Unit,
    vm: BrowserViewModel = viewModel(),
) {
    val history by vm.history.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var currentUrl by remember { mutableStateOf(HOME_URL) }
    var urlText by remember { mutableStateOf(HOME_URL) }
    var pageTitle by remember { mutableStateOf("") }
    var progress by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var historyVisible by remember { mutableStateOf(false) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var downloadName by remember { mutableStateOf<String?>(null) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var lastLoaded by remember { mutableStateOf<String?>(null) }

    BackHandler(enabled = historyVisible) { historyVisible = false }
    BackHandler(enabled = !historyVisible && canGoBack) { webView?.goBack() }

    fun navigate(raw: String) {
        val target = normalize(raw) ?: return
        pageError = null
        downloadName = null
        historyVisible = false
        currentUrl = target
        urlText = target
    }

    DisposableEffect(Unit) {
        onDispose {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back)) } },
                title = { Text(pageTitle.ifBlank { stringResource(R.string.c2_web_title) }, maxLines = 1) },
                actions = {
                    IconButton(onClick = { webView?.reload() }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.c2_web_reload))
                    }
                    IconButton(onClick = { historyVisible = !historyVisible }) {
                        Icon(Icons.Rounded.History, contentDescription = stringResource(R.string.c2_web_history))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                IconButton(onClick = { webView?.goBack() }, enabled = canGoBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                }
                IconButton(onClick = { webView?.goForward() }, enabled = canGoForward) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = stringResource(R.string.c2_web_forward))
                }
                OutlinedTextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    label = { Text(stringResource(R.string.c2_web_address)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { navigate(urlText) }),
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onOpenDownloads) { Text(stringResource(R.string.c2_web_open_downloads)) }
            }
            if (progress in 1..99) {
                LinearProgressIndicator(
                    progress = progress / 100f,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            downloadName?.let {
                Text(
                    stringResource(R.string.c2_web_download_started, it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            pageError?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            if (historyVisible) {
                HistoryList(
                    history = history,
                    onOpen = { navigate(it) },
                    onClear = vm::clearHistory,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                )
            } else {
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.databaseEnabled = true
                            settings.loadsImagesAutomatically = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false

                                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                    urlText = url
                                    pageError = null
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    canGoBack = view.canGoBack()
                                    canGoForward = view.canGoForward()
                                    vm.addHistory(url, pageTitle)
                                }

                                @Suppress("DEPRECATION")
                                override fun onReceivedError(view: WebView, errorCode: Int, description: String, failingUrl: String) {
                                    pageError = description
                                }

                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (request.isForMainFrame) {
                                        pageError = error.description.toString()
                                    }
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView, newProgress: Int) {
                                    progress = newProgress
                                }

                                override fun onReceivedTitle(view: WebView, title: String) {
                                    pageTitle = title
                                }
                            }
                            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                                val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                                val item = DownloadEngine.enqueue(ctx, url, fileName)
                                if (item != null) downloadName = fileName
                            }
                            webView = this
                            loadUrl(currentUrl)
                            lastLoaded = currentUrl
                        }
                    },
                    update = { view ->
                        if (lastLoaded != currentUrl) {
                            lastLoaded = currentUrl
                            view.loadUrl(currentUrl)
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun HistoryList(
    history: List<BrowserViewModel.HistoryEntry>,
    onOpen: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        ) {
            Text(stringResource(R.string.c2_web_history), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = onClear) { Text(stringResource(R.string.c2_web_clear_history)) }
        }
        if (history.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.c2_web_empty_history), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(history, key = { it.url + it.time }) { entry ->
                    ElevatedCard(onClick = { onOpen(entry.url) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(entry.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                            Text(entry.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

// Plain text with no dot and no scheme is treated as a search query.
private fun normalize(raw: String): String? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    if (text.startsWith("http://") || text.startsWith("https://")) return text
    if (!text.contains(" ") && text.contains(".")) return "https://" + text
    return "https://duckduckgo.com/?q=" + URLEncoder.encode(text, "UTF-8")
}

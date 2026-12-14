package com.paperlight.reader.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.paperlight.reader.data.BookEntity
import com.paperlight.reader.ui.reader.EpubReaderScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume

private const val WTR_LAB_URL = "https://wtr-lab.com/en/library"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WtrLabBrowserScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    var canGoBack by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var currentUrl by remember { mutableStateOf<String?>(null) }
    var chapter by remember { mutableStateOf<WtrChapter?>(null) }
    var book by remember { mutableStateOf<BookEntity?>(null) }
    val sessionId = remember { "wtr-" + UUID.randomUUID().toString() }
    var requestId by remember { mutableIntStateOf(0) }
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    var navigationError by remember { mutableStateOf<String?>(null) }
    fun clearChapterCaches() {
        File(context.filesDir, "epub").listFiles()?.filter { it.name.startsWith("$sessionId-") }
            ?.forEach { it.deleteRecursively() }
    }
    val webView = remember(context) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    if (uri.scheme.equals("https", true)) return false
                    // Only hand ordinary external links to installed apps; never launch arbitrary intent URLs.
                    if (uri.scheme.equals("mailto", true) || uri.scheme.equals("tel", true)) {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                    }
                    return true
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    loading = true
                    failed = false
                    canGoBack = view.canGoBack()
                    if (book == null && pendingUrl != null && url != null && url != pendingUrl) {
                        requestId++
                        pendingUrl = null
                        navigationError = null
                    }
                    currentUrl = url
                }

                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                    canGoBack = view.canGoBack()
                    if (book == null && pendingUrl != null && url != null && url != pendingUrl) {
                        requestId++
                        pendingUrl = null
                        navigationError = null
                    }
                    currentUrl = url
                }

                override fun onPageCommitVisible(view: WebView, url: String?) {
                    if (url == view.url) loading = false
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (url == view.url) {
                        loading = false
                        canGoBack = view.canGoBack()
                        currentUrl = url
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        loading = false
                        failed = true
                    }
                }
            }
            loadUrl(WTR_LAB_URL)
        }
    }
    DisposableEffect(webView) {
        onDispose {
            CookieManager.getInstance().flush()
            webView.stopLoading()
            webView.destroy()
            context.cacheDir.listFiles()?.filter { it.name.startsWith("$sessionId-") && it.extension == "epub" }?.forEach { it.delete() }
            clearChapterCaches()
        }
    }
    // A page can remain busy indefinitely when a subresource stalls.
    LaunchedEffect(currentUrl, loading) {
        if (loading) {
            delay(15000)
            loading = false
        }
    }
    // Only explicit Read and chapter navigation requests may start extraction.
    LaunchedEffect(requestId) {
        val url = pendingUrl ?: return@LaunchedEffect
        val attempt = requestId
        var refreshedStalePage = false
        repeat(30) { poll ->
            if (requestId != attempt || navigationError != null) return@LaunchedEffect
            if (failed) {
                navigationError = "Could not load this chapter. Check your connection and try again."
                return@LaunchedEffect
            }
            if (currentUrl == url && webView.url == url) {
                val raw = withTimeoutOrNull(1500) { webView.javascriptResult(WTR_EXTRACT_SCRIPT) }
                val data = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
                // Next.js retains the initial document's data after client-side navigation.
                // Reload once so the current chapter has its own server-provided identity.
                if (data?.optString("url") == url && data.optBoolean("stale") && poll >= 3 && !refreshedStalePage) {
                    refreshedStalePage = true
                    webView.reload()
                }
                if (data?.optString("url") == url && data.optBoolean("blocked")) {
                    navigationError = "This chapter is locked or unavailable on the website."
                    return@LaunchedEffect
                }
                if (data?.optString("url") == url && data.optBoolean("ready")) {
                    val lines = data.optJSONArray("lines") ?: return@LaunchedEffect
                    val paragraphs = (0 until lines.length()).map { lines.optString(it) }.filter { it.isNotBlank() }
                    if (paragraphs.isEmpty() || paragraphs.sumOf { it.length } > 1_000_000) {
                        navigationError = "This chapter could not be prepared for reading."
                        return@LaunchedEffect
                    }
                    val found = WtrChapter(url, data.optString("title").take(300), data.optInt("order"), data.optInt("count"))
                    val epubFile = File(context.cacheDir, "$sessionId-${UUID.randomUUID()}.epub")
                    val built = withContext(Dispatchers.IO) { runCatching { writeWtrEpub(epubFile, found.title, paragraphs) }.isSuccess }
                    if (built && requestId == attempt && navigationError == null && pendingUrl == url && currentUrl == url && webView.url == url) {
                        book = BookEntity("$sessionId-${Uri.parse(url).pathSegments[2]}-${found.order}-${UUID.randomUUID()}", found.title, fileName = epubFile.name, localPath = epubFile.absolutePath,
                            progress = if (found.order < (chapter?.order ?: 0)) 1f else 0f,
                            format = "EPUB", importedAt = System.currentTimeMillis())
                        chapter = found
                        pendingUrl = null
                    } else {
                        epubFile.delete()
                        if (requestId == attempt) navigationError = "This chapter could not be prepared for reading."
                    }
                    return@LaunchedEffect
                }
            }
            delay(500)
        }
        if (requestId == attempt && navigationError == null) navigationError = "This chapter took too long to load."
    }
    LaunchedEffect(pendingUrl, requestId) {
        val target = pendingUrl
        val attempt = requestId
        if (target != null) {
            delay(30000)
            if (pendingUrl == target && requestId == attempt && navigationError == null) {
                navigationError = "This chapter took too long to load."
            }
        }
    }
    val returnToWebsite = {
        requestId++
        pendingUrl = null
        navigationError = null
        book = null
        chapter = null
    }
    val navigateTo: (String) -> Unit = { url ->
        requestId++
        pendingUrl = url
        navigationError = null
        loading = true
        failed = false
        webView.loadUrl(url)
    }
    val goBack = {
        if (book != null) returnToWebsite()
        else if (pendingUrl != null) { requestId++; pendingUrl = null; navigationError = null }
        else if (webView.canGoBack()) webView.goBack() else onClose()
    }
    val retry = {
        failed = false
        loading = true
        webView.reload()
    }
    BackHandler(onBack = goBack)
    Box(Modifier.fillMaxSize()) {
        Scaffold(modifier = if (book != null) Modifier.clearAndSetSemantics {} else Modifier, topBar = {
            TopAppBar(
                title = { Text("WTR-LAB", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = { webView.goBack() }, enabled = canGoBack) {
                        Icon(Icons.Rounded.ArrowBack, contentDescription = "Go back")
                    }
                },
                actions = {
                    if (currentUrl != null && isWtrChapterUrl(currentUrl!!)) {
                        FilledTonalButton(onClick = { currentUrl?.let { url -> requestId++; pendingUrl = url; navigationError = null } }, enabled = pendingUrl == null && !failed) { Text("Read") }
                    }
                    IconButton(onClick = retry) { Icon(Icons.Rounded.Refresh, contentDescription = "Reload") }
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, contentDescription = "Close WTR-LAB") }
                },
            )
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                if (loading || (pendingUrl != null && navigationError == null)) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (pendingUrl != null) {
                    Surface(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                        color = if (navigationError == null) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.errorContainer) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(navigationError ?: "Preparing chapter…", Modifier.weight(1f).padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = { requestId++; pendingUrl = null; navigationError = null }) { Text("Cancel") }
                            if (navigationError != null) TextButton(onClick = { requestId++; navigationError = null }) { Text("Retry") }
                        }
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    AndroidView(
                        factory = { webView },
                        modifier = Modifier.fillMaxSize(),
                        update = {
                            it.importantForAccessibility = if (failed || book != null) {
                                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                            } else {
                                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                            }
                        },
                    )
                    if (failed) {
                        Surface(Modifier.fillMaxSize().semantics { liveRegion = LiveRegionMode.Polite }) {
                            Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("Could not load this page", style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(8.dp))
                                Text("Check your connection and try again.", style = MaterialTheme.typography.bodyMedium)
                                Spacer(Modifier.height(16.dp))
                                Button(onClick = retry) { Text("Retry") }
                            }
                        }
                    }
                }
            }
        }
        if (book != null && chapter != null) {
            val activeBook = book!!
            val activeChapter = chapter!!
            fun canTurn(direction: Int) = pendingUrl == null && book?.id == activeBook.id &&
                activeChapter.order + direction in 1..activeChapter.count
            fun turn(direction: Int) {
                if (canTurn(direction)) navigateTo(adjacentWtrUrl(activeChapter.url, activeChapter.order + direction))
            }
            Surface(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))) {
                    key(activeBook.id) {
                        EpubReaderScreen(
                            activeBook, emptyList(), onBack = returnToWebsite, onProgress = {},
                            onReaderReady = {
                                if (book?.id == activeBook.id) {
                                context.cacheDir.listFiles()?.filter { it.name.startsWith("$sessionId-") && it.extension == "epub" && it.name != activeBook.fileName }?.forEach { it.delete() }
                                File(context.filesDir, "epub").listFiles()?.filter { it.name.startsWith("$sessionId-") && it.name != activeBook.id }?.forEach { it.deleteRecursively() }
                                }
                            },
                            onChapterBoundary = ::turn,
                            chapterNavigation = {
                                TextButton(colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current), modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Previous chapter" },
                                    onClick = { turn(-1) },
                                    enabled = canTurn(-1)) { Text("Previous") }
                                TextButton(colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current), modifier = Modifier.heightIn(min = 48.dp), onClick = returnToWebsite) { Text("Website") }
                                TextButton(colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current), modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Next chapter" },
                                    onClick = { turn(1) },
                                    enabled = canTurn(1)) { Text("Next") }
                            },
                        )
                    }
                    if (pendingUrl != null) {
                        Surface(Modifier.fillMaxSize().semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.surface) {
                            Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                                if (navigationError == null) {
                                    CircularProgressIndicator()
                                    Spacer(Modifier.height(16.dp))
                                    Text("Loading chapter...", style = MaterialTheme.typography.bodyMedium)
                                } else {
                                    Text(navigationError!!, style = MaterialTheme.typography.bodyMedium)
                                    Spacer(Modifier.height(16.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (activeChapter.url != pendingUrl) {
                                            TextButton(onClick = {
                                                requestId++
                                                webView.stopLoading()
                                                pendingUrl = null
                                                navigationError = null
                                            }) { Text("Back to chapter") }
                                        }
                                        TextButton(onClick = returnToWebsite) { Text("Website") }
                                        Button(onClick = { pendingUrl?.let(navigateTo) }) { Text("Retry") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class WtrChapter(val url: String, val title: String, val order: Int, val count: Int)

private fun isWtrChapterUrl(url: String): Boolean {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
    return uri.scheme == "https" && uri.host.equals("wtr-lab.com", true) &&
        uri.path.orEmpty().matches(Regex("/[a-z]{2}/novel/[0-9]+/[^/]+/chapter-[1-9][0-9]*"))
}

private fun adjacentWtrUrl(url: String, number: Int): String =
    Uri.parse(url).buildUpon().path(Uri.parse(url).path!!.replace(Regex("chapter-[0-9]+$"), "chapter-$number"))
        .clearQuery().fragment(null).build().toString()

private suspend fun WebView.javascriptResult(script: String): String = suspendCancellableCoroutine { continuation ->
    evaluateJavascript(script) { result ->
        if (continuation.isActive) continuation.resume(runCatching { org.json.JSONArray("[$result]").getString(0) }.getOrDefault(""))
    }
}

// The website supplies both identity and lock state; never infer access from an empty body.
private val WTR_EXTRACT_SCRIPT = """
    (() => {
      const result = {url: location.href};
      try {
        const page = JSON.parse(document.querySelector('#__NEXT_DATA__')?.textContent || '{}').props?.pageProps;
        const chapter = page?.serie?.chapter, series = page?.serie?.serie_data;
        const match = location.pathname.match(/\/novel\/([0-9]+)\/[^/]+\/chapter-([1-9][0-9]*)$/);
        if (!match || !chapter || !series || Number(match[1]) !== Number(chapter.raw_id) || Number(match[2]) !== Number(chapter.order))
          return JSON.stringify({...result, stale: true});
        if (chapter.locked || !chapter.released || document.querySelector('.chapter-gate'))
          return JSON.stringify({...result, blocked: true});
        const body = [...document.querySelectorAll('.chapter-body[data-chapter-id]')]
          .find(e => e.dataset.chapterId === String(chapter.id) && e.getClientRects().length);
        if (!body) return JSON.stringify(result);
        const lines = [...body.querySelectorAll('.wtr-line')].slice(0, 10000).map(e => e.innerText.trim()).filter(Boolean);
        if (lines.reduce((sum, line) => sum + line.length, 0) > 1000000) return JSON.stringify({...result, blocked: true});
        return JSON.stringify({...result, ready: lines.length > 0, lines,
          title: chapter.title || chapter.name || ('Chapter ' + chapter.order),
          order: chapter.order, count: series.chapter_count});
      } catch (_) { return JSON.stringify(result); }
    })()
""".trimIndent()

private fun writeWtrEpub(file: File, title: String, paragraphs: List<String>) {
    fun xml(text: String) = text.filter { it == '\n' || it == '\r' || it == '\t' || it >= ' ' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
    val safeTitle = xml(title.ifBlank { "Chapter" })
    val content = paragraphs.joinToString("") { "<p>${xml(it)}</p>" }
    ZipOutputStream(file.outputStream().buffered()).use { zip ->
        fun entry(name: String, value: String, stored: Boolean = false) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            val item = ZipEntry(name)
            if (stored) { item.method = ZipEntry.STORED; item.size = bytes.size.toLong(); item.crc = CRC32().apply { update(bytes) }.value }
            zip.putNextEntry(item); zip.write(bytes); zip.closeEntry()
        }
        entry("mimetype", "application/epub+zip", true)
        entry("META-INF/container.xml", """<?xml version="1.0"?><container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="EPUB/book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
        entry("EPUB/book.opf", """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:${UUID.randomUUID()}</dc:identifier><dc:title>$safeTitle</dc:title><dc:language>en</dc:language><meta property="dcterms:modified">2020-01-01T00:00:00Z</meta></metadata><manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="chapter"/></spine></package>""")
        entry("EPUB/nav.xhtml", """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Contents</title></head><body><nav epub:type="toc"><ol><li><a href="chapter.xhtml">$safeTitle</a></li></ol></nav></body></html>""")
        entry("EPUB/chapter.xhtml", """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>$safeTitle</title></head><body><h1>$safeTitle</h1>$content</body></html>""")
    }
}

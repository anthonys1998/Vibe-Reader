package com.paperlight.reader.ui

import android.graphics.BitmapFactory
import android.net.Uri
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.paperlight.reader.data.pdf.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

private data class ChapterDraft(val title: String, val page: String, val id: String = UUID.randomUUID().toString())

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PositionedPdfPreviewScreen(
    viewModel: LibraryViewModel,
    source: Uri?,
    bookId: String?,
    password: String,
    onBack: () -> Unit,
    onConvert: (PdfPositionedOptions) -> Unit,
) {
    var page by remember { mutableIntStateOf(1) }
    var section by remember { mutableStateOf("Pages") }
    var selectedPages by remember { mutableStateOf(emptySet<Int>()) }
    var ranges by remember { mutableStateOf(emptyList<PdfPositionedRange>()) }
    var chapters by remember { mutableStateOf(emptyList<ChapterDraft>()) }
    var chaptersEdited by remember { mutableStateOf(false) }
    var seeded by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<PdfPositionedPreview?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var jumpPage by remember { mutableStateOf("1") }
    var original by remember { mutableStateOf(true) }
    var from by remember { mutableStateOf("1") }
    var through by remember { mutableStateOf("1") }
    var rangeMode by remember { mutableStateOf(PdfPositionedOverride.Auto) }
    var editError by remember { mutableStateOf<String?>(null) }
    val pageStateHolder = rememberSaveableStateHolder()
    val effective = ranges.lastOrNull { page in it.startPage..it.endPage }?.override ?: PdfPositionedOverride.Auto
    LaunchedEffect(page, effective) { if (effective == PdfPositionedOverride.Rebuild) original = false }
    DisposableEffect(Unit) { onDispose { viewModel.clearPositionedPdfPreview() } }
    LaunchedEffect(page, effective, section) {
        if (section != "Preview" && result != null) return@LaunchedEffect
        loading = true
        error = null
        try {
            val next = viewModel.previewPositionedPdf(source, bookId, page, password, if (section == "Preview") effective else PdfPositionedOverride.KeepImage)
            result = next
            if (!seeded) {
                chapters = next.outlines.map { ChapterDraft(it.title, it.startPage.toString()) }
                seeded = true
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            result = null
            error = e.message ?: "Could not preview this PDF. Check the file and password."
        } finally { loading = false }
    }
    BackHandler(onBack = onBack)
    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Scaffold(
                topBar = { TopAppBar(title = { Text("Positioned preview") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } }) },
                bottomBar = {
                    Surface(tonalElevation = 3.dp) {
                        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), horizontalArrangement = Arrangement.End) {
                            Button(enabled = result != null && !loading, onClick = {
                                val total = result?.totalPages ?: return@Button
                                val normalized = chapters.map { PdfPositionedChapter(it.title.trim(), it.page.toIntOrNull() ?: 0) }.sortedBy { it.startPage }
                                editError = when {
                                    chaptersEdited && normalized.any { it.title.isEmpty() || it.startPage !in 1..total } -> "Each chapter needs a title and a page within the document."
                                    chaptersEdited && normalized.map { it.startPage }.distinct().size != normalized.size -> "Choose a different start page for each chapter."
                                    else -> null
                                }
                                if (editError == null) onConvert(PdfPositionedOptions(ranges, if (chaptersEdited) normalized else null))
                            }) { Text("Convert and add") }
                        }
                    }
                },
            ) { padding ->
                Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
                    val total = result?.totalPages ?: 0
                    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Pages", "Preview", "Chapters").forEach { name ->
                            FilterChip(selected = section == name, onClick = { section = name }, label = { Text(name) })
                        }
                    }
                    if (section == "Pages") {
                        if (loading && result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
                        editError?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
                        if (total > 0) pageStateHolder.SaveableStateProvider("pages") { PositionedPdfPageChecklist(
                            totalPages = total,
                            ranges = ranges,
                            selectedPages = selectedPages,
                            thumbnailKey = password,
                            onSelectionChange = { selectedPages = it },
                            loadThumbnail = { viewModel.loadPositionedPdfThumbnail(source, bookId, it, password) },
                            onApply = { selected, mode ->
                                ranges = ranges + selectedPageRanges(selected, mode)
                                if (page in selected && mode == PdfPositionedOverride.Rebuild) original = false
                                editError = null
                            },
                            onPreviewPage = { page = it; jumpPage = it.toString(); section = "Preview" },
                        ) }
                    } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (section == "Preview") {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(enabled = page > 1 && !loading, onClick = { page-- }) { Text("Previous") }
                        Text(if (total > 0) "Page $page of $total" else "Page $page", style = MaterialTheme.typography.titleSmall)
                        TextButton(enabled = page < total && !loading, onClick = { page++ }) { Text("Next") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(jumpPage, { jumpPage = it }, Modifier.weight(1f), label = { Text("Go to page") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        OutlinedButton(enabled = total > 0 && !loading, onClick = {
                            val target = jumpPage.toIntOrNull()
                            if (target == null || target !in 1..total) editError = "Enter a page from 1 to $total."
                            else { page = target; editError = null }
                        }) { Text("Go") }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = original, onClick = { original = true }, label = { Text("Original") })
                        FilterChip(selected = !original, onClick = { original = false }, label = { Text("EPUB preview") })
                    }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    editError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    result?.let { preview ->
                        if (!loading) {
                            if (original || preview.page.imageFallback) {
                                val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, preview.imageFile) {
                                    value = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(preview.imageFile.absolutePath)?.asImageBitmap() }
                                }
                                if (bitmap != null) Image(bitmap!!, contentDescription = "${if (original) "Original" else if (preview.page.lines.isNotEmpty()) "Preserved graphics" else "Image fallback"} page $page", modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp))
                                else Text("Loading page image…", style = MaterialTheme.typography.bodySmall)
                            } else if (effective == PdfPositionedOverride.Rebuild && preview.page.lines.isEmpty()) {
                                Text("No text could be rebuilt for this page. Conversion will fail unless you choose Keep image.", color = MaterialTheme.colorScheme.error)
                                OutlinedButton(onClick = { ranges = ranges + PdfPositionedRange(page, page, PdfPositionedOverride.KeepImage) }) { Text("Keep this page as an image") }
                            } else {
                                val context = LocalContext.current
                                val html = remember(preview.page) { "<html><head><meta name=\"viewport\" content=\"width=${preview.page.width.toInt().coerceAtLeast(1)}\"></head><body style=\"margin:0\">" + PdfReflowEngine(context).positionedPageHtml(preview.page) + "</body></html>" }
                                AndroidView(factory = { ctx -> WebView(ctx).apply {
                                    settings.javaScriptEnabled = false
                                    settings.allowFileAccess = false
                                    settings.allowContentAccess = false
                                    settings.blockNetworkLoads = true
                                    settings.useWideViewPort = true
                                    settings.loadWithOverviewMode = true
                                } }, update = { it.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null) }, onRelease = { it.destroy() }, modifier = Modifier.fillMaxWidth().height(520.dp))
                            }
                            Text(preview.diagnostic, style = MaterialTheme.typography.bodyMedium)
                            if (!original && preview.page.imageFallback) Text(
                                if (preview.page.lines.isNotEmpty()) "Source graphics will be preserved with selectable original text." else "This page will remain an image.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    HorizontalDivider()
                    Text("Page treatment", style = MaterialTheme.typography.titleMedium)
                    Text("Apply a treatment to a page or range. Later choices replace earlier ones for overlapping pages.", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(from, { from = it }, Modifier.weight(1f), label = { Text("From page") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        OutlinedTextField(through, { through = it }, Modifier.weight(1f), label = { Text("Through page") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    }
                    Column {
                        Text("Auto preserves source graphics with selectable original text on mixed pages, or rebuilds using native text or OCR. It keeps the image if rebuilding fails. Rebuild reports an error if no text is found.", style = MaterialTheme.typography.bodySmall)
                        listOf(PdfPositionedOverride.Auto to "Auto", PdfPositionedOverride.Rebuild to "Rebuild", PdfPositionedOverride.KeepImage to "Keep image").forEach { (mode, label) ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = rangeMode == mode, onClick = { rangeMode = mode })
                                Text(label)
                            }
                        }
                    }
                    OutlinedButton(onClick = {
                        val start = from.toIntOrNull()
                        val end = through.toIntOrNull()
                        if (start == null || end == null || start < 1 || end < start || end > total) editError = "Enter a valid page range from 1 to $total."
                        else { ranges = ranges + PdfPositionedRange(start, end, rangeMode); if (page in start..end && rangeMode == PdfPositionedOverride.Rebuild) original = false; editError = null }
                    }, enabled = total > 0) { Text("Apply to range") }
                    if (ranges.isNotEmpty()) {
                        ranges.forEachIndexed { index, range ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("Pages ${range.startPage}–${range.endPage}: ${when (range.override) { PdfPositionedOverride.Auto -> "Auto"; PdfPositionedOverride.Rebuild -> "Rebuild"; PdfPositionedOverride.KeepImage -> "Keep image" }}", Modifier.weight(1f))
                                TextButton(onClick = { ranges = ranges.filterIndexed { i, _ -> i != index } }) { Text("Remove") }
                            }
                        }
                    }
                    }
                    if (section == "Chapters") {
                    Text("Chapters", style = MaterialTheme.typography.titleMedium)
                    Text("Bookmarks become chapter starts. Edit their titles and pages, or add your own.", style = MaterialTheme.typography.bodySmall)
                    chapters.forEachIndexed { index, chapter -> key(chapter.id) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            OutlinedTextField(chapter.title, { value -> chaptersEdited = true; chapters = chapters.toMutableList().also { it[index] = chapter.copy(title = value) } }, Modifier.fillMaxWidth(), label = { Text("Chapter title") }, singleLine = true)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(chapter.page, { value -> chaptersEdited = true; chapters = chapters.toMutableList().also { it[index] = chapter.copy(page = value) } }, Modifier.weight(1f), label = { Text("Start page") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                                TextButton(onClick = { chaptersEdited = true; chapters = chapters.filterIndexed { i, _ -> i != index } }) { Text("Remove") }
                            }
                        }
                    } }
                    OutlinedButton(enabled = total > 0, onClick = { chaptersEdited = true; chapters = chapters + ChapterDraft("", page.toString()) }) { Text("Add chapter at page $page") }
                    editError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Spacer(Modifier.height(16.dp))
                    }
                    }
                }
            }
        }
    }
}

internal fun selectedPageRanges(pages: Set<Int>, mode: PdfPositionedOverride): List<PdfPositionedRange> {
    val sorted = pages.sorted()
    if (sorted.isEmpty()) return emptyList()
    val result = mutableListOf<PdfPositionedRange>()
    var start = sorted.first()
    var end = start
    for (page in sorted.drop(1)) {
        if (page == end + 1) end = page
        else {
            result += PdfPositionedRange(start, end, mode)
            start = page
            end = page
        }
    }
    result += PdfPositionedRange(start, end, mode)
    return result
}

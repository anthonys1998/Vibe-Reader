package com.paperlight.reader.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.paperlight.reader.data.pdf.PdfPositionedOverride
import com.paperlight.reader.data.pdf.PdfPositionedRange
import kotlinx.coroutines.CancellationException

/** A bounded, lazy overview so large documents do not render every page at once. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PositionedPdfPageChecklist(
    totalPages: Int,
    ranges: List<PdfPositionedRange>,
    selectedPages: Set<Int>,
    onSelectionChange: (Set<Int>) -> Unit,
    loadThumbnail: suspend (Int) -> Bitmap,
    thumbnailKey: Any?,
    onApply: (Set<Int>, PdfPositionedOverride) -> Unit,
    onPreviewPage: (Int) -> Unit,
) {
    var treatmentName by rememberSaveable { mutableStateOf(PdfPositionedOverride.Auto.name) }
    val treatment = PdfPositionedOverride.values().firstOrNull { it.name == treatmentName } ?: PdfPositionedOverride.Auto
    val gridState = rememberLazyGridState()
    var appliedMessage by androidx.compose.runtime.remember { mutableStateOf<String?>(null) }
    val selectedCount = selectedPages.count { it in 1..totalPages }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Select pages", style = MaterialTheme.typography.titleMedium)
        Text("Choose pages, then apply a treatment to the selection.", style = MaterialTheme.typography.bodySmall)
        FlowRow(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("$selectedCount of $totalPages selected", style = MaterialTheme.typography.labelLarge)
            Row {
                TextButton(enabled = totalPages > 0 && selectedCount < totalPages, onClick = { onSelectionChange((1..totalPages).toSet()) }) { Text("Select all") }
                TextButton(enabled = selectedCount > 0, onClick = { onSelectionChange(emptySet()) }) { Text("Select none") }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(PdfPositionedOverride.Auto to "Auto", PdfPositionedOverride.Rebuild to "Rebuild", PdfPositionedOverride.KeepImage to "Keep image").forEach { (mode, label) ->
                FilterChip(selected = treatment == mode, onClick = { treatmentName = mode.name }, label = { Text(label) })
            }
        }
        Button(enabled = selectedCount > 0, onClick = { onApply(selectedPages.filter { it in 1..totalPages }.toSet(), treatment); appliedMessage = "Applied ${treatment.name} to $selectedCount pages." }) {
            Text("Apply to selected")
        }
        appliedMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 132.dp),
            modifier = Modifier.fillMaxWidth().weight(1f),
            state = gridState,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items((1..totalPages).toList(), key = { it }) { page ->
                val mode = ranges.lastOrNull { page in it.startPage..it.endPage }?.override ?: PdfPositionedOverride.Auto
                PageChecklistTile(page, mode, page in selectedPages, loadThumbnail, thumbnailKey, { checked ->
                    onSelectionChange(if (checked) selectedPages + page else selectedPages - page)
                }, { onPreviewPage(page) })
            }
        }
    }
}

@Composable
private fun PageChecklistTile(
    page: Int,
    mode: PdfPositionedOverride,
    selected: Boolean,
    loadThumbnail: suspend (Int) -> Bitmap,
    thumbnailKey: Any?,
    onSelectedChange: (Boolean) -> Unit,
    onPreview: () -> Unit,
) {
    var error by androidx.compose.runtime.remember(page, thumbnailKey) { mutableStateOf<String?>(null) }
    var retry by androidx.compose.runtime.remember(page, thumbnailKey) { mutableStateOf(0) }
    val thumbnail by produceState<ImageBitmap?>(null, page, thumbnailKey, retry) {
        value = null
        error = null
        try {
            value = loadThumbnail(page).asImageBitmap()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message?.takeIf { it.isNotBlank() } ?: "Could not render this page."
        }
    }
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column {
            Column(Modifier.fillMaxWidth().toggleable(value = selected, role = Role.Checkbox, onValueChange = onSelectedChange).padding(8.dp)) {
                Box(Modifier.fillMaxWidth().aspectRatio(0.72f).background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                    val image = thumbnail
                    if (image != null) Image(image, contentDescription = null, modifier = Modifier.fillMaxSize())
                    else if (error != null) Text("Preview unavailable", Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
                    else CircularProgressIndicator(modifier = Modifier.height(24.dp), strokeWidth = 2.dp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = selected, onCheckedChange = null)
                    Column {
                        Text("Page $page", style = MaterialTheme.typography.labelLarge)
                        Text(when (mode) {
                            PdfPositionedOverride.Auto -> "Auto"
                            PdfPositionedOverride.Rebuild -> "Rebuild"
                            PdfPositionedOverride.KeepImage -> "Keep image"
                        }, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            error?.let { message ->
                Text(message, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { retry++ }, modifier = Modifier.fillMaxWidth()) { Text("Retry thumbnail") }
            }
            OutlinedButton(onClick = onPreview, modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp).semantics { contentDescription = "Preview page $page" }) {
                Text("Preview page")
            }
        }
    }
}

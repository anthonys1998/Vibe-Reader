package com.paperlight.reader.ui.reader

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.io.File
import kotlin.math.roundToInt
import org.json.JSONObject

internal data class ReadingAppearance(
    val size: Float = 1f,
    val lineHeight: Float = 1.65f,
    val margins: Int = 24,
    val font: String = "serif",
    val alignment: String = "original",
    val texture: String = "none",
    val letterSpacing: Float = 0f,
    val paragraphSpacing: Float = 1f,
    val bold: Boolean = false, val italic: Boolean = false, val shadow: Boolean = false,
    val hyphens: Boolean = false, val trim: Boolean = false, val spread: Boolean = false,
    val indent: Int = -1, val wordSpacing: Int = 0,
    val top: Int = -1, val bottom: Int = -1,
    val paper: Int = 0xFFFFF3D5.toInt(), val ink: Int = 0xFF352D21.toInt(),
) {
    fun json() = JSONObject().put("size", size.toDouble()).put("lineHeight", lineHeight.toDouble())
        .put("margins", margins).put("font", font).put("alignment", alignment).put("texture", texture)
        .put("letterSpacing", letterSpacing.toDouble()).put("paragraphSpacing", paragraphSpacing.toDouble())
        .put("bold", bold).put("italic", italic).put("shadow", shadow)
        .put("hyphens", hyphens).put("trim", trim).put("spread", spread)
        .put("indent", indent).put("wordSpacing", wordSpacing)
        .put("top", top).put("bottom", bottom).put("paper", paper).put("ink", ink)
}

internal data class ReaderPalette(val paper: Color, val ink: Color, val panel: Color, val accent: Color)

internal val readerPalettes = listOf(
    ReaderPalette(Color(0xFFF9F9F5), Color(0xFF2C302E), Color(0xFFE8EBE6), Color(0xFF395F55)),
    ReaderPalette(Color(0xFF1D201F), Color(0xFFE1DFD5), Color(0xFF292D2B), Color(0xFFB4CA9A)),
)

internal val eInkPalette = ReaderPalette(Color.White, Color.Black, Color.White, Color.Black)

@Composable
internal fun ReaderTheme(palette: ReaderPalette, dark: Boolean, content: @Composable () -> Unit) {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val muted = androidx.compose.ui.graphics.lerp(palette.ink, palette.panel, .24f)
    val tint = androidx.compose.ui.graphics.lerp(palette.panel, palette.accent, .15f)
    MaterialTheme(
        colorScheme = base.copy(
            primary = palette.accent, onPrimary = palette.paper,
            primaryContainer = tint, onPrimaryContainer = palette.ink,
            secondaryContainer = tint, onSecondaryContainer = palette.ink,
            background = palette.paper, onBackground = palette.ink,
            surface = palette.panel, onSurface = palette.ink,
            surfaceVariant = tint, onSurfaceVariant = muted,
            surfaceTint = palette.accent, outline = muted,
            outlineVariant = androidx.compose.ui.graphics.lerp(palette.ink, palette.panel, .79f),
            surfaceContainerLowest = palette.panel, surfaceContainerLow = palette.panel,
            surfaceContainer = palette.panel, surfaceContainerHigh = palette.panel,
            surfaceContainerHighest = tint,
        ),
        content = content,
    )
}

private const val MaxFontSize = 6 * 1024 * 1024

internal fun customFontFile(context: Context) = File(context.filesDir, "reading-font")

internal fun fontData(file: File): String? {
    if (file.length() !in 4L..MaxFontSize.toLong()) return null
    return fontData(file.readBytes())
}

private fun fontData(bytes: ByteArray): String? {
    if (bytes.size !in 4..MaxFontSize) return null
    val header = bytes.take(4).map { it.toInt() and 0xff }
    val type = when {
        header == listOf(0, 1, 0, 0) -> "ttf"
        String(bytes, 0, 4, Charsets.US_ASCII) == "OTTO" -> "otf"
        else -> return null
    }
    return "data:font/$type;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
}

internal fun importReadingFont(context: Context, uri: Uri): String? {
    val bytes = context.contentResolver.openInputStream(uri)?.use {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            if (output.size() + count > MaxFontSize) return null
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    } ?: return null
    return fontData(bytes)?.also { customFontFile(context).writeBytes(bytes) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadingAppearanceDialog(
    value: ReadingAppearance,
    theme: Int,
    palette: ReaderPalette,
    hasFont: Boolean,
    eInkMode: Boolean,
    onEInkMode: (Boolean) -> Unit,
    onChange: (ReadingAppearance) -> Unit,
    onTheme: (Int) -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.panel,
        titleContentColor = palette.ink,
        textContentColor = palette.ink,
        title = {
            Column {
                Text("Appearance")
                ReaderTabs(listOf("Color", "Type", "Page", "Saved"), tab) { tab = it }
            }
        },
        text = {
            Column(Modifier.verticalScroll(key(tab) { rememberScrollState() }), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                when (tab) {
                    0 -> {
                        Text("Page color", style = MaterialTheme.typography.labelLarge)
                        if (eInkMode) {
                            Text("E-Ink mode uses black text on a white page.", style = MaterialTheme.typography.bodySmall)
                        } else {
                            PageColors(value, theme, palette, onChange, onTheme)
                        }
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("E-Ink display mode", style = MaterialTheme.typography.labelLarge)
                                Text("Black text on white paper, no texture or page animation. Panel refresh is controlled by your device.", style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(checked = eInkMode, onCheckedChange = onEInkMode)
                        }
                        if (!eInkMode) {
                            TexturePicker(value.texture, palette.paper, palette.ink) { onChange(value.copy(texture = it)) }
                        }
                    }
                    1 -> {
                        Text("Typeface", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("serif" to "Serif", "sans-serif" to "Sans", "monospace" to "Mono").forEach { (font, label) ->
                                FilterChip(selected = value.font == font, onClick = { onChange(value.copy(font = font)) }, label = { Text(label) })
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (hasFont) FilterChip(selected = value.font == "custom",
                                onClick = { onChange(value.copy(font = "custom")) }, label = { Text("Imported font") })
                            TextButton(onClick = onImport) { Text("Import font", color = palette.accent) }
                        }
                        AppearanceSlider("Text size", "${(value.size * 100).roundToInt()}%", value.size, .6f..2.4f) {
                            onChange(value.copy(size = it))
                        }
                        AppearanceSlider("Line spacing", "${(value.lineHeight * 100).roundToInt()}%", value.lineHeight, 1.1f..2.6f) {
                            onChange(value.copy(lineHeight = it))
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(value.bold, { onChange(value.copy(bold = !value.bold)) }, { Text("Bold") })
                            FilterChip(value.italic, { onChange(value.copy(italic = !value.italic)) }, { Text("Italic") })
                            FilterChip(value.shadow, { onChange(value.copy(shadow = !value.shadow)) }, { Text("Shadow") })
                        }
                        AppearanceSlider("Word spacing", "${value.wordSpacing}%", value.wordSpacing.toFloat(), -10f..50f) {
                            onChange(value.copy(wordSpacing = it.roundToInt()))
                        }
                        AppearanceSlider("Letter spacing", "${value.letterSpacing.roundToInt()}%", value.letterSpacing, -2f..12f) {
                            onChange(value.copy(letterSpacing = it))
                        }
                        AppearanceSlider("Paragraph spacing", "${(value.paragraphSpacing * 100).roundToInt()}%", value.paragraphSpacing, 0f..2f) {
                            onChange(value.copy(paragraphSpacing = it))
                        }
                        Text("Alignment", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("original" to "Book", "start" to "Start", "justify" to "Justify", "center" to "Center", "end" to "End").forEach { (alignment, label) ->
                                FilterChip(selected = value.alignment == alignment, onClick = { onChange(value.copy(alignment = alignment)) },
                                    label = { Text(label) })
                            }
                        }
                        AppearanceSlider("First line", if (value.indent < 0) "Book" else "${value.indent / 10f} em",
                            value.indent.toFloat(), -1f..40f) { onChange(value.copy(indent = it.roundToInt())) }
                        ReaderSwitch("Hyphenation", value.hyphens) { onChange(value.copy(hyphens = it)) }
                        ReaderSwitch("Hide blank paragraphs", value.trim) { onChange(value.copy(trim = it)) }
                    }
                    2 -> {
                        AppearanceSlider("Side margins", "${value.margins}", value.margins.toFloat(), 8f..64f) {
                            onChange(value.copy(margins = it.roundToInt()))
                        }
                        val top = if (value.top < 0) value.margins + 32 else value.top
                        val bottom = if (value.bottom < 0) value.margins else value.bottom
                        AppearanceSlider("Top", "$top", top.toFloat(), 0f..120f) { onChange(value.copy(top = it.roundToInt())) }
                        AppearanceSlider("Bottom", "$bottom", bottom.toFloat(), 0f..120f) { onChange(value.copy(bottom = it.roundToInt())) }
                        TextButton(onClick = { onChange(value.copy(top = -1, bottom = -1)) }) { Text("Link to side margins") }
                        ReaderSwitch("Two pages in landscape", value.spread) { onChange(value.copy(spread = it)) }
                        Text("Applies in Pages mode on screens at least 600 dp wide.", style = MaterialTheme.typography.bodySmall)
                    }
                    else -> SavedStyles(value, theme, onChange, onTheme)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done", color = palette.accent) } },
        dismissButton = { TextButton(onClick = { onChange(ReadingAppearance(paper = value.paper, ink = value.ink)) }) { Text("Reset type", color = palette.accent) } },
    )
}

@Composable
internal fun AppearanceSlider(label: String, display: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        Text(display, style = MaterialTheme.typography.labelMedium)
    }
    Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range)
}

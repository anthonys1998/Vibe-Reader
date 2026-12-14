package com.paperlight.reader.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import kotlin.math.roundToInt

@Composable
internal fun ReaderTabs(labels: List<String>, tab: Int, select: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        labels.forEachIndexed { index, label ->
            TextButton(onClick = { select(index) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                Text(label, fontWeight = if (tab == index) FontWeight.Bold else FontWeight.Normal,
                    color = if (tab == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    Row {
        repeat(labels.size) { Box(Modifier.weight(1f).height(2.dp).background(
            if (it == tab) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) }
    }
}

@Composable
internal fun ReaderSwitch(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, change)
    }
}

@Composable
internal fun PageColors(value: ReadingAppearance, theme: Int, palette: ReaderPalette,
                        onChange: (ReadingAppearance) -> Unit, onTheme: (Int) -> Unit) {
    pageThemes.chunked(2).forEachIndexed { row, pair ->
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            pair.forEachIndexed { col, (label, colors) ->
                val index = row * 2 + col
                val shape = MaterialTheme.shapes.small
                Box(Modifier.weight(1f).heightIn(min = 48.dp).background(colors.paper, shape)
                    .border(if (theme == index) 2.dp else 1.dp,
                        if (theme == index) palette.accent else palette.ink.copy(alpha = .18f), shape)
                    .clickable { onTheme(index) }.padding(8.dp), contentAlignment = Alignment.Center) {
                    Text(if (theme == index) "✓ $label" else label, color = colors.ink,
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
    var editing by remember { mutableStateOf(false) }
    TextButton(onClick = { editing = !editing }) {
        Text(if (theme == customTheme) "✓ Custom colors" else "Custom colors")
    }
    if (editing) {
        var paper by remember { mutableStateOf(Color(value.paper).hex().drop(1)) }
        var ink by remember { mutableStateOf(Color(value.ink).hex().drop(1)) }
        fun clean(s: String) = s.filter { it in "0123456789abcdefABCDEF" }.take(6)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(paper, { paper = clean(it) }, Modifier.weight(1f), label = { Text("Paper") },
                prefix = { Text("#") }, singleLine = true)
            OutlinedTextField(ink, { ink = clean(it) }, Modifier.weight(1f), label = { Text("Ink") },
                prefix = { Text("#") }, singleLine = true)
        }
        if (paper.length == 6 && ink.length == 6) {
            val bg = paper.toInt(16) or 0xff000000.toInt()
            val fg = ink.toInt(16) or 0xff000000.toInt()
            val a = Color(bg).luminance() + .05f
            val b = Color(fg).luminance() + .05f
            val readable = maxOf(a,b) / minOf(a,b) >= 4.5f
            Text("The sky was full of stars.", Modifier.fillMaxWidth().background(Color(bg)).padding(12.dp), color = Color(fg))
            if (!readable) Text("Increase the contrast between paper and ink.", style = MaterialTheme.typography.bodySmall)
            Button(enabled = readable, onClick = {
                onChange(value.copy(paper = bg, ink = fg))
                onTheme(customTheme)
            }) { Text("Use colors") }
        }
    }
}

@Composable
internal fun SavedStyles(value: ReadingAppearance, theme: Int, onChange: (ReadingAppearance) -> Unit, onTheme: (Int) -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("reader", 0)
    Text("Save colors, type and page layout together.", style = MaterialTheme.typography.bodyMedium)
    repeat(4) { slot ->
        val name = "readerProfile$slot"
        var saved by remember { mutableStateOf(prefs.getString(name, null)) }
        val profile = remember(saved) { saved?.let { runCatching { JSONObject(it) }.getOrNull() } }
        val index = profile?.optInt("theme")?.coerceIn(0, customTheme) ?: 0
        var replace by remember { mutableStateOf(false) }
        HorizontalDivider()
        Text("Style ${slot+1}", style = MaterialTheme.typography.titleSmall)
        Text(if (profile == null) "Empty" else
            "${pageThemes.getOrNull(index)?.first ?: "Custom"} · ${(profile.appearance().size*100).roundToInt()}% · ${profile.appearance().font}")
        Row {
            TextButton(enabled = profile != null, onClick = {
                onChange(profile!!.appearance())
                onTheme(index)
            }) { Text("Apply") }
            TextButton(onClick = {
                if (profile != null && !replace) replace = true else {
                    saved = value.json().put("theme", theme).toString()
                    prefs.edit().putString(name, saved).apply()
                    replace = false
                }
            }) { Text(if (replace) "Confirm replace" else if (profile == null) "Save" else "Replace") }
            if (replace) TextButton(onClick = { replace = false }) { Text("Cancel") }
        }
    }
}

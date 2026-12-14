package com.paperlight.reader.ui.reader

import android.content.SharedPreferences
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import org.json.JSONObject

internal fun Color.hex() = "#%06X".format(toArgb() and 0xffffff)
internal val ReaderPalette.dark get() = paper.luminance() < .32f
internal fun ReaderPalette.webColors() = JSONObject()
    .put("bg", paper.hex()).put("fg", ink.hex()).put("link", accent.hex())

internal fun pagePalette(paper: Color, ink: Color): ReaderPalette {
    val night = paper.luminance() < .32f
    return ReaderPalette(paper, ink, lerp(paper, ink, .075f),
        lerp(ink, if (night) Color(0xFF71DEC4) else Color(0xFF006A60), .55f))
}

internal val pageThemes = listOf(
    "Light" to readerPalettes[0], "Dark" to readerPalettes[1],
    "Sepia" to pagePalette(Color(0xFFF4E4C4), Color(0xFF49341D)),
    "Parchment" to pagePalette(Color(0xFFFFF6DC), Color(0xFF433A30)),
    "Mist" to pagePalette(Color(0xFFE6EFF5), Color(0xFF213747)),
    "Sage" to pagePalette(Color(0xFFDEEBDD), Color(0xFF233D31)),
    "Rose" to pagePalette(Color(0xFFF7E5E4), Color(0xFF4D2D36)),
    "Slate" to pagePalette(Color(0xFF2D3541), Color(0xFFE4E7EF)),
    "Midnight" to pagePalette(Color(0xFF101C31), Color(0xFFBBD0ED)),
    "Ember" to pagePalette(Color(0xFF231914), Color(0xFFF1C18E)),
    "Forest" to pagePalette(Color(0xFF102821), Color(0xFFC0DFCB)),
    "OLED" to pagePalette(Color.Black, Color(0xFFCCCCCC)),
)
internal val customTheme get() = pageThemes.size
internal fun ReadingAppearance.palette(index: Int): ReaderPalette =
    pageThemes.getOrNull(index)?.second ?: pagePalette(Color(paper), Color(ink))

internal fun SharedPreferences.readAppearance(): ReadingAppearance {
    val extra = runCatching { JSONObject(getString("pageStyle", "{}")!!) }.getOrElse { JSONObject() }
    return extra.appearance().copy(
        size = getFloat("textSize", 1f).coerceIn(.6f, 2.4f),
        lineHeight = getFloat("lineHeight", 1.65f).coerceIn(1.1f, 2.6f),
        margins = getInt("margins", 24).coerceIn(8, 64),
        font = getString("font", "serif") ?: "serif",
        alignment = getString("alignment", "original") ?: "original",
        texture = getString("texture", "none") ?: "none",
        letterSpacing = getFloat("letterSpacing", 0f),
        paragraphSpacing = getFloat("paragraphSpacing", 1f),
    )
}

internal fun JSONObject.appearance() = ReadingAppearance(
    size = optDouble("size", 1.0).toFloat().coerceIn(.6f, 2.4f),
    lineHeight = optDouble("lineHeight", 1.65).toFloat().coerceIn(1.1f, 2.6f),
    margins = optInt("margins", 24).coerceIn(8, 64),
    font = optString("font", "serif").takeIf { it in listOf("serif","sans-serif","monospace","custom") } ?: "serif",
    alignment = optString("alignment", "original").takeIf { it in listOf("start","justify","center","end") } ?: "original",
    texture = optString("texture", "none"),
    letterSpacing = optDouble("letterSpacing", 0.0).toFloat().coerceIn(-2f, 12f),
    paragraphSpacing = optDouble("paragraphSpacing", 1.0).toFloat().coerceIn(0f, 2f),
    bold = optBoolean("bold"), italic = optBoolean("italic"), shadow = optBoolean("shadow"),
    hyphens = optBoolean("hyphens"), trim = optBoolean("trim"), spread = optBoolean("spread"),
    indent = optInt("indent", -1).coerceIn(-1, 40), wordSpacing = optInt("wordSpacing").coerceIn(-10,50),
    top = optInt("top", -1).coerceIn(-1,120), bottom = optInt("bottom", -1).coerceIn(-1,120),
    paper = optInt("paper", 0xFFFFF3D5.toInt()) or 0xff000000.toInt(),
    ink = optInt("ink", 0xFF352D21.toInt()) or 0xff000000.toInt(),
)

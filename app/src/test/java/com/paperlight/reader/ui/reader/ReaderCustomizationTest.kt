package com.paperlight.reader.ui.reader

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReaderCustomizationTest {
    private val prefs get() = RuntimeEnvironment.getApplication().getSharedPreferences("reader", 0)

    @Test fun savedAppearanceRoundTripsWithoutChangingLegacyTextScale() {
        val style = ReadingAppearance(font = "sans-serif", alignment = "end", letterSpacing = 4f,
            bold = true, italic = true, shadow = true, hyphens = true, trim = true, spread = true,
            indent = 24, wordSpacing = 5, top = 71, bottom = 21, paper = 0xff000000.toInt(), ink = -1)
        assertEquals(style, style.json().appearance())
        prefs.edit().clear().putFloat("textSize", 1.25f).putString("pageStyle", style.json().toString()).commit()
        val restored = prefs.readAppearance()
        assertEquals(1.25f, restored.size, 0f)
        assertEquals(71, restored.top)
        assertTrue(restored.bold)
        val palette = restored.palette(customTheme)
        assertTrue(palette.dark)
        assertEquals("#000000", palette.webColors().getString("bg"))
        assertEquals("#FFFFFF", palette.webColors().getString("fg"))
    }

    @Test fun settingsPersistAndCenterCannotBeOverridden() {
        prefs.edit().clear().commit()
        val controls = ReaderControls(prefs)
        assertFalse(controls.zones)
        assertFalse(controls.volume)
        assertEquals(-1, controls.brightness)
        controls.zones = true
        controls.actions[0] = ReaderAction.Notes
        controls.actions[4] = ReaderAction.None
        controls.orientation = ReaderOrientation.ReverseWide
        controls.duration = 0
        controls.clock = false
        controls.save()
        val restored = ReaderControls(prefs)
        assertTrue(restored.zones)
        assertEquals(ReaderAction.Notes, restored.actions[0])
        assertEquals(ReaderAction.Menu, restored.actions[4])
        assertEquals(ReaderOrientation.ReverseWide, restored.orientation)
        assertEquals(0, restored.duration)
        assertFalse(restored.clock)
    }

    @Test fun kindleDefersOnlyIllustrationsWithReservedGeometry() {
        val image = """<img src="a.jpg" width="200" height="300">"""
        assertEquals(image, deferKindleImages(image))
        val unsized = """<img src="b.jpg">"""
        val explicit = """<img src="c.jpg" width="2" height="4" loading="eager">"""
        val optimized = deferKindleImages(image.repeat(60) + unsized + explicit)
        assertEquals(60, Regex("loading=\"lazy\"").findAll(optimized).count())
        assertTrue(optimized.endsWith(unsized + explicit))
    }
    @Test fun existingMarginsAndDefaultsSurviveMissingStyle() {
        prefs.edit().clear().putInt("margins", 33).putString("pageStyle", "invalid").commit()
        assertEquals(ReadingAppearance(margins = 33), prefs.readAppearance())
    }
}

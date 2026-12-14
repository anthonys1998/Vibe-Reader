package com.paperlight.reader.ui.reader

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.view.KeyEvent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.paperlight.reader.MainActivity
import kotlin.math.roundToInt

internal enum class ReaderAction(val label: String) {
    Previous("Previous"), Next("Next"), Menu("Controls"), Larger("Larger"), Smaller("Smaller"),
    Theme("Day/night"), Contents("Contents"), Search("Search"), Notes("Notes"), Listen("Listen"),
    Type("Style"), Settings("Settings"), Bookmark("Bookmark"), None("Off")
}

internal enum class ReaderOrientation(val label: String, val mode: Int) {
    System("System", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
    Portrait("Portrait", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT),
    Landscape("Landscape", ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE),
    Reverse("Reverse portrait", ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT),
    ReverseWide("Reverse landscape", ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE),
    Rotate("All directions", ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR)
}

internal class ReaderControls(private val prefs: SharedPreferences) {
    private fun flag(key: String, default: Boolean = false) = mutableStateOf(prefs.getBoolean(key, default))
    var swipeUp by mutableStateOf(ReaderAction.entries.find { it.name == prefs.getString("swipeUp", null) } ?: ReaderAction.None)
    var swipeDown by mutableStateOf(ReaderAction.entries.find { it.name == prefs.getString("swipeDown", null) } ?: ReaderAction.None)
    var pace by mutableIntStateOf(prefs.getInt("pace", 30).coerceIn(3, 120))
    var pacing by mutableStateOf(prefs.getString("pacing", "smooth") ?: "smooth")
    var rate by mutableIntStateOf(prefs.getInt("speechRate", 100).coerceIn(50, 250))
    var pitch by mutableIntStateOf(prefs.getInt("speechPitch", 100).coerceIn(50, 180))
    var zones by flag("tapZones")
    var volume by flag("volumePages")
    var reverse by flag("reverseVolume")
    var edge by flag("edgeBrightness")
    var awake by flag("stayAwake")
    var fullscreen by flag("hideStatus")
    var footer by flag("footer", true)
    var clock by flag("footerClock", true)
    var battery by flag("footerBattery", true)
    var chapter by flag("footerChapter", true)
    var page by flag("footerPage", true)
    var progress by flag("footerProgress", true)
    var brightness by mutableIntStateOf(prefs.getInt("readerBrightness", -1).coerceIn(-1,100))
    var duration by mutableIntStateOf(prefs.getInt("turnDuration", 220).coerceIn(0,600))
    var orientation by mutableStateOf(ReaderOrientation.entries.find { it.name == prefs.getString("orientation", null) }
        ?: ReaderOrientation.System)
    val actions = mutableStateListOf<ReaderAction>().apply {
        repeat(9) { i ->
            val default = listOf(ReaderAction.Previous, ReaderAction.Menu, ReaderAction.Next)[i % 3]
            add(if (i == 4) ReaderAction.Menu else ReaderAction.entries.find {
                it.name == prefs.getString("zone$i", null) } ?: default)
        }
    }
    fun save() {
        val editor = prefs.edit().putBoolean("tapZones", zones).putBoolean("volumePages", volume)
            .putBoolean("reverseVolume", reverse).putBoolean("edgeBrightness", edge)
            .putBoolean("stayAwake", awake).putBoolean("hideStatus", fullscreen)
            .putBoolean("footer", footer).putBoolean("footerClock", clock).putBoolean("footerBattery", battery)
            .putBoolean("footerChapter", chapter).putBoolean("footerPage", page).putBoolean("footerProgress", progress)
            .putInt("readerBrightness", brightness).putInt("turnDuration", duration).putString("orientation", orientation.name)
        editor.putString("swipeUp", swipeUp.name).putString("swipeDown", swipeDown.name)
            .putInt("pace", pace).putString("pacing", pacing)
            .putInt("speechRate", rate).putInt("speechPitch", pitch)
        actions.forEachIndexed { i, action -> editor.putString("zone$i", action.name) }
        editor.apply()
    }
}

@Composable
internal fun ReaderWindow(controls: ReaderControls, active: Boolean, move: (Int) -> Unit) {
    val context = LocalContext.current
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<MainActivity>().firstOrNull()
    } ?: return
    val window = activity.window
    val decor = window.decorView
    val latestMove by rememberUpdatedState(move)
    val enabled by rememberUpdatedState(active)
    DisposableEffect(activity, controls) {
        val brightness = window.attributes.screenBrightness
        val keepAwake = decor.keepScreenOn
        val orientation = activity.requestedOrientation
        activity.readerKey = { event ->
            if (!enabled || !controls.volume || !activity.hasWindowFocus() ||
                event.keyCode !in listOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN)) false
            else {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    latestMove(if ((event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) xor controls.reverse) 1 else -1)
                }
                true
            }
        }
        onDispose {
            activity.readerKey = null
            decor.keepScreenOn = keepAwake
            window.attributes = window.attributes.apply { screenBrightness = brightness }
            if (activity.requestedOrientation != orientation) activity.requestedOrientation = orientation
        }
    }
    LaunchedEffect(controls.awake) { decor.keepScreenOn = controls.awake }
    LaunchedEffect(controls.brightness) {
        window.attributes = window.attributes.apply {
            screenBrightness = if (controls.brightness < 0) -1f else controls.brightness.coerceAtLeast(3) / 100f
        }
    }
    LaunchedEffect(controls.orientation) {
        if (activity.requestedOrientation != controls.orientation.mode) activity.requestedOrientation = controls.orientation.mode
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScreenOptions(c: ReaderControls, textReader: Boolean) {
    ReaderSwitch("Use system brightness", c.brightness < 0) { c.brightness = if (it) -1 else 50 }
    if (c.brightness >= 0) AppearanceSlider("Brightness", "${c.brightness}%", c.brightness.toFloat(), 3f..100f) {
        c.brightness = it.roundToInt()
    }
    if (textReader) ReaderSwitch("Slide left edge for brightness", c.edge) { c.edge = it }
    ReaderSwitch("Keep screen awake", c.awake) { c.awake = it }
    ReaderSwitch("Hide status bar", c.fullscreen) { c.fullscreen = it }
    Text("Orientation", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ReaderOrientation.entries.forEach { option ->
            FilterChip(c.orientation == option, { c.orientation = option }, { Text(option.label) })
        }
    }
    if (textReader) {
        HorizontalDivider()
        ReaderSwitch("Show footer", c.footer) { c.footer = it }
        if (c.footer) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(c.clock, { c.clock = !c.clock }, { Text("Time") })
                FilterChip(c.battery, { c.battery = !c.battery }, { Text("Battery") })
                FilterChip(c.chapter, { c.chapter = !c.chapter }, { Text("Chapter") })
                FilterChip(c.page, { c.page = !c.page }, { Text("Page") })
                FilterChip(c.progress, { c.progress = !c.progress }, { Text("Progress") })
            }
        }
    }
}

@Composable
internal fun VolumeOptions(c: ReaderControls) {
    ReaderSwitch("Turn pages with volume keys", c.volume) { c.volume = it }
    if (c.volume) ReaderSwitch("Volume up goes forward", c.reverse) { c.reverse = it }
}

@Composable
internal fun TapOptions(c: ReaderControls) {
    VolumeOptions(c)
    HorizontalDivider()
    Text("Vertical swipes in Pages mode", style = MaterialTheme.typography.labelLarge)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        ActionPicker("Up", c.swipeUp) { c.swipeUp = it }
        ActionPicker("Down", c.swipeDown) { c.swipeDown = it }
    }
    HorizontalDivider()
    ReaderSwitch("Custom tap zones", c.zones) { c.zones = it }
    if (!c.zones) return
    Text("Tap a zone to change its action. The center always opens or closes the controls.",
        style = MaterialTheme.typography.bodySmall)
    var editing by remember { mutableIntStateOf(-1) }
    repeat(3) { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            repeat(3) { col ->
                val i = row * 3 + col
                Box(Modifier.weight(1f)) {
                    FilledTonalButton(enabled = i != 4, onClick = { editing = i },
                        shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(2.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
                        Text(c.actions[i].label, style = MaterialTheme.typography.labelSmall)
                    }
                    DropdownMenu(expanded = editing == i, onDismissRequest = { editing = -1 }) {
                        ReaderAction.entries.forEach { action ->
                            DropdownMenuItem(text = { Text(action.label) }, onClick = {
                                c.actions[i] = action
                                editing = -1
                            })
                        }
                    }
                }
            }
        }
    }
    TextButton(onClick = {
        repeat(9) { c.actions[it] = listOf(ReaderAction.Previous, ReaderAction.Menu, ReaderAction.Next)[it % 3] }
    }) { Text("Reset zones") }
}

@Composable
private fun ActionPicker(label: String, action: ReaderAction, select: (ReaderAction) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, contentPadding = PaddingValues(horizontal = 10.dp)) {
            Text("$label · ${action.label}")
        }
        DropdownMenu(expanded, { expanded = false }) {
            ReaderAction.entries.forEach { item ->
                DropdownMenuItem(text = { Text(item.label) }, onClick = { select(item); expanded = false })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlaybackOptions(c: ReaderControls, scrolling: Boolean, start: () -> Unit) {
    Text("Hands-free reading", style = MaterialTheme.typography.titleSmall)
    if (scrolling) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("smooth" to "Smooth", "line" to "Line", "page" to "Page").forEach { (mode, label) ->
                FilterChip(c.pacing == mode, { c.pacing = mode }, { Text(label) })
            }
        }
    } else Text("Switch to Scroll for smooth or line-by-line movement.", style = MaterialTheme.typography.bodySmall)
    AppearanceSlider("Seconds per screen", "${c.pace} s", c.pace.toFloat(), 3f..120f) { c.pace = it.roundToInt() }
    Text("Stops when you touch the page, leave the app or reach the end of the chapter.", style = MaterialTheme.typography.bodySmall)
    FilledTonalButton(onClick = start) { Text("Start auto-read") }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Text("Read aloud", style = MaterialTheme.typography.titleSmall)
    Text("Speed and pitch apply the next time you tap Listen.", style = MaterialTheme.typography.bodySmall)
    AppearanceSlider("Voice speed", "${c.rate}%", c.rate.toFloat(), 50f..250f) { c.rate = it.roundToInt() }
    AppearanceSlider("Pitch", "${c.pitch}%", c.pitch.toFloat(), 50f..180f) { c.pitch = it.roundToInt() }
    TextButton(onClick = { c.rate = 100; c.pitch = 100 }) { Text("Reset voice") }
}

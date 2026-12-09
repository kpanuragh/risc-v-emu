package com.rvemu.android.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvemu.android.EmulatorViewModel
import com.rvemu.core.hw.DisplaySurface
import com.rvemu.core.hw.HwModule
import kotlinx.coroutines.delay

/** Live view of the attached hardware modules: screens (touch), LEDs, buttons, sliders, keyboard, registers. */
@Composable
fun DevicesScreen(vm: EmulatorViewModel, onManage: () -> Unit) {
    @Suppress("UNUSED_VARIABLE") val v = vm.modulesVersion
    val modules = vm.machine.modules.toList()
    // Slow ticker for LEDs and register values.
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) { while (true) { delay(60); tick++ } }

    if (modules.isEmpty()) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("No hardware attached", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.size(8.dp))
            Text(
                "Plug in hardware modules such as a touch screen, LEDs and buttons, a keyboard or sensors. " +
                    "You can also write your own in the RVD hardware description language.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(16.dp))
            Button(onClick = onManage) { Text("Add hardware") }
        }
        return
    }

    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (mod in modules) ModuleCard(mod, tick)
        if (vm.deviceLog.isNotEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Device log", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { vm.deviceLog.clear() }) { Text("Clear") }
                    }
                    for (l in vm.deviceLog.takeLast(30)) Text(l, style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp))
                }
            }
        }
        TextButton(onClick = onManage) { Text("Manage hardware modules…") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModuleCard(mod: HwModule, tick: Long) {
    var showRegs by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val p = mod.placement
            Text("${mod.instanceName}  ·  ${mod.def.name}", fontWeight = FontWeight.SemiBold)
            Text(
                buildString {
                    if (p != null && mod.window != null) append("regs 0x${p.base.toString(16)}")
                    p?.memBases?.forEachIndexed { i, b -> append(if (isNotEmpty()) ", " else ""); append("${mod.def.memories[i].name} 0x${b.toString(16)}") }
                    if (p != null && p.irqs.isNotEmpty()) append(", irq ${p.irqs.joinToString()}")
                },
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            for (d in mod.displays) DisplayView(mod, d)
            if (mod.leds.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (l in mod.leds) {
                        @Suppress("UNUSED_EXPRESSION") tick
                        val on = l.value() != 0L
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(16.dp).background(if (on) ledColor(l.color) else Color(0xFF333333), CircleShape)
                                    .border(1.dp, Color(0xFF555555), CircleShape),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(l.label, fontSize = 12.sp)
                        }
                    }
                }
            }
            if (mod.buttons.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (b in mod.buttons) HoldButton(b.label) { down -> mod.button(b.name, down) }
                }
            }
            for (s in mod.sliders) {
                var value by remember(mod, s.name) { mutableFloatStateOf(mod.sliderValue(s.name).toFloat()) }
                Text("${s.label}: ${value.toLong()}", fontSize = 13.sp)
                Slider(
                    value = value,
                    onValueChange = { value = it; mod.setSlider(s.name, it.toLong()) },
                    valueRange = s.min.toFloat()..s.max.toFloat(),
                )
            }
            if (mod.keyboard) KeyboardInput(mod)
            if (mod.registers.isNotEmpty()) {
                TextButton(onClick = { showRegs = !showRegs }) { Text(if (showRegs) "Hide registers" else "Show registers") }
                if (showRegs) {
                    @Suppress("UNUSED_EXPRESSION") tick
                    Column(Modifier.horizontalScroll(rememberScrollState())) {
                        for (r in mod.registers) {
                            val addr = (p?.base ?: 0) + r.offset
                            val fields = r.fields.entries.joinToString(" ") { (n, f) ->
                                val (lo, w) = f
                                "$n=${(r.value ushr lo) and (if (w == 64) -1L else (1L shl w) - 1)}"
                            }
                            Text(
                                String.format("%-12s %08x  %0${r.bytes * 2}x  %s %s", r.name, addr, r.value, r.access.name.lowercase(), fields),
                                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DisplayView(mod: HwModule, d: DisplaySurface) {
    val bitmap = remember(d) { Bitmap.createBitmap(d.width, d.height, Bitmap.Config.ARGB_8888) }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val pixels = remember(d) { IntArray(d.width * d.height) }
    var frame by remember { mutableLongStateOf(0L) }
    LaunchedEffect(d) {
        var last = -1L
        var lastEnabled: Boolean? = null
        while (true) {
            val v = d.version
            val en = d.enabled
            if (v != last || en != lastEnabled) {
                last = v; lastEnabled = en
                d.render(pixels)
                bitmap.setPixels(pixels, 0, d.width, 0, 0, d.width, d.height)
                frame++
            }
            delay(33)
        }
    }
    Column {
        Text("${d.name}: ${d.width}×${d.height} ${d.format}" + if (d.touch) " · touch" else "", fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(
            Modifier.fillMaxWidth().aspectRatio(d.width.toFloat() / d.height).background(Color.Black)
                .border(1.dp, Color(0xFF444444))
                .then(
                    if (!d.touch) Modifier else Modifier.pointerInput(d) {
                        var wasDown = false
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                val c = ev.changes.firstOrNull() ?: continue
                                val x = (c.position.x / size.width * d.width).toInt().coerceIn(0, d.width - 1)
                                val y = (c.position.y / size.height * d.height).toInt().coerceIn(0, d.height - 1)
                                if (c.pressed || wasDown) mod.touch(d.name, x, y, c.pressed)
                                wasDown = c.pressed
                                c.consume()
                            }
                        }
                    },
                ),
        ) {
            Canvas(Modifier.fillMaxSize()) {
                @Suppress("UNUSED_EXPRESSION") frame
                drawImage(
                    image,
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(d.width, d.height),
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                    filterQuality = FilterQuality.None,
                )
            }
        }
    }
}

@Composable
private fun HoldButton(label: String, onChange: (Boolean) -> Unit) {
    var pressed by remember { mutableStateOf(false) }
    Box(
        Modifier.widthIn(min = 56.dp)
            .background(if (pressed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(10.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true; onChange(true)
                    waitForUpOrCancellation()
                    pressed = false; onChange(false)
                }
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (pressed) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
            fontWeight = FontWeight.SemiBold)
    }
}

private const val KB_SENTINEL = "​"

@Composable
private fun KeyboardInput(mod: HwModule) {
    var field by remember { mutableStateOf(TextFieldValue(KB_SENTINEL, TextRange(1))) }
    fun tap(code: Int) { mod.key(code, true); mod.key(code, false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = field,
            onValueChange = { v ->
                val t = v.text
                when {
                    t.isEmpty() -> tap(8)
                    t.startsWith(KB_SENTINEL) -> t.substring(KB_SENTINEL.length).forEach { c -> tap(if (c == '\n') 10 else c.code) }
                    else -> t.replace(KB_SENTINEL, "").forEach { c -> tap(if (c == '\n') 10 else c.code) }
                }
                field = TextFieldValue(KB_SENTINEL, TextRange(KB_SENTINEL.length))
            },
            label = { Text("Keyboard (keys go to the device)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Ascii),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((label, code) in listOf("Enter" to 10, "Esc" to 27, "Tab" to 9, "⌫" to 8, "↑" to 0x100, "↓" to 0x101, "←" to 0x102, "→" to 0x103)) {
                FilledTonalButton(onClick = { tap(code) }) { Text(label, fontSize = 12.sp) }
            }
        }
    }
}

fun ledColor(name: String): Color = when (name.lowercase()) {
    "red" -> Color(0xFFFF4040); "yellow" -> Color(0xFFFFD020); "blue" -> Color(0xFF4090FF)
    "white" -> Color.White; "orange" -> Color(0xFFFF9020); "green" -> Color(0xFF40E040)
    else -> try { Color(android.graphics.Color.parseColor(name)) } catch (e: Exception) { Color(0xFF40E040) }
}

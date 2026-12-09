package com.rvemu.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rvemu.android.EmulatorViewModel

private val monoStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)

private const val NEW_MODULE_TEMPLATE = """# my-device.rvd: describe your hardware here.
# Registers appear in the guest's memory map; scripts run when the guest
# reads or writes them, or when you interact with the device in the Devices tab.

device "my-device" {
    description "A counter with a button and an LED"
    irq

    register COUNT @ 0x00 : rw
    register CTRL  @ 0x04 : rw { LED[0], IRQ_EN[1] }

    led light "Light" color "yellow" = CTRL.LED
    button go "Count"

    on button go(down) {
        if down {
            COUNT += 1
            if CTRL.IRQ_EN { irq.raise() }
        }
    }

    on write COUNT { irq.lower() }
}
"""

/** "Hardware modules" section of the Machine tab. */
@Composable
fun HardwareModulesSection(vm: EmulatorViewModel) {
    @Suppress("UNUSED_VARIABLE") val v = vm.modulesVersion
    var adding by remember { mutableStateOf(false) }
    var headerFor by remember { mutableStateOf<Int?>(null) }
    var editing by remember { mutableStateOf<Pair<String, String>?>(null) } // (file name, text)
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importModule(it) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Plug hardware into the machine. Each module gets registers, memory and an interrupt line, " +
                "and appears in the device tree. Use the Devices tab to see screens and press buttons.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val mods = vm.machine.modules
        if (mods.isEmpty()) Text("No modules attached.", fontSize = 13.sp)
        mods.forEachIndexed { i, m ->
            val p = m.placement
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(m.instanceName, fontWeight = FontWeight.SemiBold)
                    Text(
                        buildString {
                            append(m.def.name)
                            if (p != null && m.window != null) append(" · 0x${p.base.toString(16)}")
                            p?.memBases?.forEach { append(" · mem 0x${it.toString(16)}") }
                            if (p != null && p.irqs.isNotEmpty()) append(" · irq ${p.irqs.joinToString()}")
                            if (m.params.isNotEmpty()) append(" · " + m.params.entries.joinToString { "${it.key}=${it.value}" })
                        },
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { headerFor = i }) { Text("Header") }
                TextButton(onClick = { vm.detachModule(i) }) { Text("Remove") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { adding = true }) { Text("Add module…") }
            OutlinedButton(onClick = { editing = "my-device.rvd" to NEW_MODULE_TEMPLATE }) { Text("New") }
            OutlinedButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) { Text("Import") }
        }
        val user = vm.userModules()
        if (user.isNotEmpty()) {
            Text("My modules", fontWeight = FontWeight.SemiBold)
            for (name in user) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name, modifier = Modifier.weight(1f), fontSize = 13.sp)
                    TextButton(onClick = { editing = name to (vm.moduleSource("user:$name") ?: "") }) { Text("Edit") }
                }
            }
        }
        if (mods.isNotEmpty()) TextButton(onClick = { vm.reloadModules() }) { Text("Reload modules (after editing)") }
    }

    if (adding) AddModuleDialog(vm, onDismiss = { adding = false }, onEdit = { name, text -> adding = false; editing = name to text })
    headerFor?.let { HeaderDialog(vm, it) { headerFor = null } }
    editing?.let { (name, text) -> ModuleEditor(vm, name, text) { editing = null } }
}

@Composable
private fun AddModuleDialog(vm: EmulatorViewModel, onDismiss: () -> Unit, onEdit: (String, String) -> Unit) {
    var selected by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val paramText = remember { mutableStateMapOf<String, String>() }

    val sources = vm.libraryModules().map { "lib:$it" } + vm.userModules().map { "user:$it" }
    val def = selected?.let { s -> vm.moduleSource(s)?.let { vm.parseModule(it) } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (selected == null) "Add hardware module" else selected!!.substringAfter(':').removeSuffix(".rvd")) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (selected == null) {
                    for (s in sources) {
                        val d = vm.moduleSource(s)?.let { vm.parseModule(it) }
                        Column(Modifier.fillMaxWidth().clickable {
                            selected = s; error = null; paramText.clear()
                            d?.first?.params?.forEach { p -> paramText[p.name] = "" }
                        }.padding(vertical = 6.dp)) {
                            Text(
                                s.substringAfter(':').removeSuffix(".rvd") + if (s.startsWith("user:")) "  (mine)" else "",
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                d?.first?.description?.ifEmpty { null } ?: d?.second?.let { "Error: $it" } ?: "",
                                fontSize = 12.sp,
                                color = if (d?.second != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        HorizontalDivider()
                    }
                } else {
                    val md = def?.first
                    if (md == null) {
                        Text("This module has an error: ${def?.second}", color = MaterialTheme.colorScheme.error)
                    } else {
                        if (md.description.isNotEmpty()) Text(md.description, fontSize = 13.sp)
                        Text(
                            "${md.registers.size} registers, ${md.memories.size} memory regions, ${md.irqs.size} interrupts" +
                                (if (md.displays.isNotEmpty()) ", display" else "") +
                                (if (md.buttons.isNotEmpty()) ", ${md.buttons.size} buttons" else "") +
                                (if (md.leds.isNotEmpty()) ", ${md.leds.size} LEDs" else ""),
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (md.params.isNotEmpty()) Text("Parameters (leave blank for the default)", fontWeight = FontWeight.SemiBold)
                        for (p in md.params) {
                            OutlinedTextField(
                                value = paramText[p.name] ?: "",
                                onValueChange = { paramText[p.name] = it },
                                label = { Text(p.name) },
                                placeholder = { Text((p.value as? com.rvemu.core.hw.ENum)?.v?.toString() ?: "default") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrect = false),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        TextButton(onClick = {
                            val s = selected!!
                            val name = s.substringAfter(':').let { if (s.startsWith("lib:")) "$it.rvd" else it }
                            onEdit(name, vm.moduleSource(s) ?: "")
                        }) { Text(if (selected!!.startsWith("lib:")) "View source / make a copy" else "Edit source") }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
                }
            }
        },
        confirmButton = {
            if (selected != null && def?.first != null) {
                TextButton(onClick = {
                    val params = HashMap<String, Long>()
                    for ((k, t) in paramText) {
                        val s = t.trim()
                        if (s.isEmpty()) continue
                        val v = if (s.startsWith("0x")) s.substring(2).toLongOrNull(16) else s.toLongOrNull()
                        if (v == null) { error = "$k: not a number"; return@TextButton }
                        params[k] = v
                    }
                    error = vm.attachModule(selected!!, params)
                    if (error == null) onDismiss()
                }) { Text("Attach") }
            }
        },
        dismissButton = {
            TextButton(onClick = { if (selected != null) selected = null else onDismiss() }) {
                Text(if (selected != null) "Back" else "Cancel")
            }
        },
    )
}

@Composable
private fun HeaderDialog(vm: EmulatorViewModel, index: Int, onDismiss: () -> Unit) {
    val mod = vm.machine.modules.getOrNull(index) ?: run { onDismiss(); return }
    var asm by remember { mutableStateOf(false) }
    val text = mod.header(asm)
    val clipboard = LocalClipboardManager.current
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        uri?.let { vm.exportText(it, text) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${mod.instanceName} addresses") },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = !asm, onClick = { asm = false }, label = { Text("C header") })
                    FilterChip(selected = asm, onClick = { asm = true }, label = { Text("Assembly") })
                }
                Spacer(Modifier.size(6.dp))
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                    Text(text, style = monoStyle, softWrap = false)
                }
            }
        },
        confirmButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(text)); onDismiss() }) { Text("Copy") } },
        dismissButton = {
            TextButton(onClick = { save.launch(mod.instanceName + if (asm) ".inc" else ".h") }) { Text("Save…") }
        },
    )
}

/** Full-screen editor for .rvd module sources with a syntax check. */
@Composable
private fun ModuleEditor(vm: EmulatorViewModel, initialName: String, initialText: String, onClose: () -> Unit) {
    var name by remember { mutableStateOf(initialName) }
    var text by remember { mutableStateOf(initialText) }
    var result by remember { mutableStateOf<String?>(null) }
    var ok by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        uri?.let { vm.exportText(it, text) }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().imePadding(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = name, onValueChange = { name = it }, singleLine = true, label = { Text("File name") },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onClose) { Text("Close") }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        val err = vm.parseModule(text).second
                        ok = err == null
                        result = err ?: "No errors"
                    }) { Text("Check") }
                    Button(onClick = {
                        val err = vm.parseModule(text).second
                        val saved = vm.saveUserModule(name, text)
                        name = saved
                        ok = err == null
                        result = if (err == null) "Saved as $saved. Attach it from Add module (or Reload modules if it is attached)."
                        else "Saved as $saved, but it has an error: $err"
                    }) { Text("Save") }
                    OutlinedButton(onClick = { export.launch(name) }) { Text("Export…") }
                    if (vm.userModules().contains(name)) {
                        OutlinedButton(onClick = { vm.deleteUserModule(name); onClose() }) { Text("Delete") }
                    }
                }
                result?.let {
                    Text(
                        it, fontSize = 13.sp,
                        color = if (ok) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(4.dp),
                    )
                }
                Surface(Modifier.fillMaxWidth().weight(1f), color = CodeColors.background) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                        BasicTextField(
                            value = text,
                            onValueChange = { text = it; result = null },
                            textStyle = monoStyle.copy(color = CodeColors.text, fontSize = 13.sp),
                            cursorBrush = SolidColor(CodeColors.text),
                            keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Ascii),
                            modifier = Modifier.padding(8.dp).background(CodeColors.background),
                        )
                    }
                }
            }
        }
    }
}

package com.rvemu.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvemu.android.EmulatorViewModel
import com.rvemu.core.Cpu
import com.rvemu.core.Csr
import com.rvemu.core.MachineState
import com.rvemu.core.debug.Disassembler

private val mono = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = CodeColors.text)

val ABI_NAMES = arrayOf(
    "zero", "ra", "sp", "gp", "tp", "t0", "t1", "t2", "s0", "s1", "a0", "a1", "a2", "a3", "a4", "a5",
    "a6", "a7", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "s10", "s11", "t3", "t4", "t5", "t6",
)
val FP_NAMES = arrayOf(
    "ft0", "ft1", "ft2", "ft3", "ft4", "ft5", "ft6", "ft7", "fs0", "fs1", "fa0", "fa1", "fa2", "fa3", "fa4", "fa5",
    "fa6", "fa7", "fs2", "fs3", "fs4", "fs5", "fs6", "fs7", "fs8", "fs9", "fs10", "fs11", "ft8", "ft9", "ft10", "ft11",
)

fun hex(v: Long, digits: Int = 16): String = String.format("%0${digits}x", v)

@Composable
fun DebuggerScreen(vm: EmulatorViewModel) {
    var tab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Registers", "Code", "Memory", "CSRs")
    // Reading debugTick makes every view refresh when the machine stops or steps.
    val tick = vm.debugTick
    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = tab) {
            tabs.forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, fontSize = 13.sp) }) }
        }
        if (vm.state == MachineState.RUNNING) {
            Text(
                "Running — values update live; pause for a stable view.",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(CodeColors.background)) {
            when (tab) {
                0 -> RegistersView(vm, tick)
                1 -> CodeView(vm, tick)
                2 -> MemoryView(vm, tick)
                else -> CsrView(vm, tick)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Registers
// ---------------------------------------------------------------------------------------------

@Composable
private fun RegistersView(vm: EmulatorViewModel, tick: Long) {
    val cpu = vm.machine.cpu
    var showFp by remember { mutableStateOf(false) }
    val previous = remember { LongArray(32) }
    val prevTick = remember { longArrayOf(-1) }
    val values = cpu.x.copyOf()
    val changed = BooleanArray(32) { prevTick[0] >= 0 && values[it] != previous[it] }
    var editing by remember { mutableStateOf<Int?>(null) }

    LazyColumn(Modifier.fillMaxSize().padding(6.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("pc  ", style = mono.copy(color = CodeColors.label, fontWeight = FontWeight.Bold))
                Text(hex(cpu.pc), style = mono)
                Spacer(Modifier.width(8.dp))
                Text(vm.machine.symbolize(cpu.pc) ?: "", style = mono.copy(color = CodeColors.comment))
            }
            Row {
                Text("priv ${privName(cpu.priv)}   instret ${cpu.instret}", style = mono.copy(color = CodeColors.comment))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                FilterChip(selected = !showFp, onClick = { showFp = false }, label = { Text("Integer") })
                FilterChip(selected = showFp, onClick = { showFp = true }, label = { Text("Float") })
            }
        }
        if (!showFp) {
            items((0 until 32).toList()) { i ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = i != 0 && vm.state != MachineState.RUNNING) { editing = i }
                        .padding(vertical = 1.dp),
                ) {
                    Text(String.format("x%-2d %-4s ", i, ABI_NAMES[i]), style = mono.copy(color = CodeColors.label))
                    Text(
                        hex(values[i]),
                        style = mono.copy(color = if (changed[i]) Color(0xFFFFB74D) else CodeColors.text),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(decimalOrSymbol(vm, values[i]), style = mono.copy(color = CodeColors.comment))
                }
            }
        } else {
            item {
                Text(
                    "fcsr ${hex(vm.machine.cpu.debugReadCsr(Csr.FCSR) ?: 0L, 2)}  (frm ${(vm.machine.cpu.debugReadCsr(Csr.FRM) ?: 0L)}, fflags ${hex(vm.machine.cpu.debugReadCsr(Csr.FFLAGS) ?: 0L, 2)})",
                    style = mono.copy(color = CodeColors.comment),
                )
            }
            items((0 until 32).toList()) { i ->
                val bits = cpu.f[i]
                val boxed = (bits ushr 32) == 0xFFFFFFFFL
                val asFloat = if (boxed) java.lang.Float.intBitsToFloat(bits.toInt()).toString() + "f" else ""
                Row(Modifier.padding(vertical = 1.dp)) {
                    Text(String.format("f%-2d %-4s ", i, FP_NAMES[i]), style = mono.copy(color = CodeColors.label))
                    Text(hex(bits), style = mono)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (boxed) asFloat else java.lang.Double.longBitsToDouble(bits).toString(),
                        style = mono.copy(color = CodeColors.comment),
                    )
                }
            }
        }
    }
    // Snapshot after composing so the next stop highlights what changed.
    if (prevTick[0] != tick) {
        values.copyInto(previous)
        prevTick[0] = tick
    }

    editing?.let { idx ->
        var text by remember(idx) { mutableStateOf("0x" + hex(cpu.x[idx])) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("Set x$idx (${ABI_NAMES[idx]})") },
            text = {
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, singleLine = true,
                    textStyle = mono.copy(fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface),
                    keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Ascii),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    EmulatorViewModel.parseAddress(text)?.let { vm.writeRegister(idx, it) }
                    editing = null
                }) { Text("Set") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
        )
    }
}

private fun privName(p: Int) = when (p) {
    Cpu.PRIV_M -> "M"
    Cpu.PRIV_S -> "S"
    else -> "U"
}

private fun decimalOrSymbol(vm: EmulatorViewModel, v: Long): String {
    if (v in -9999L..99999L) return v.toString()
    return vm.machine.symbolize(v)?.let { "<$it>" } ?: ""
}

// ---------------------------------------------------------------------------------------------
// Code / disassembly
// ---------------------------------------------------------------------------------------------

@Composable
private fun CodeView(vm: EmulatorViewModel, tick: Long) {
    val m = vm.machine
    var anchorText by remember { mutableStateOf("") }
    var anchor by remember { mutableStateOf<Long?>(null) }
    val pc = m.cpu.pc
    val start = (anchor ?: pc) - 16 * 4
    val rows = remember(tick, anchor, pc, m.breakpoints.size) { disassembleRange(vm, start and 1L.inv(), 96) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = anchorText, onValueChange = { anchorText = it }, singleLine = true,
                placeholder = { Text("Address or symbol", fontSize = 12.sp) },
                textStyle = mono.copy(color = MaterialTheme.colorScheme.onSurface),
                keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { anchor = resolve(vm, anchorText) }),
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { anchor = resolve(vm, anchorText) }) { Text("Go") }
            TextButton(onClick = { anchor = null; anchorText = "" }) { Text("PC") }
        }
        Text(
            "Tap a line to toggle a breakpoint.",
            fontSize = 11.sp, color = CodeColors.comment, modifier = Modifier.padding(horizontal = 8.dp),
        )
        LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
            items(rows) { r ->
                Column {
                    if (r.label != null) {
                        Text("${r.label}:", style = mono.copy(color = CodeColors.label), modifier = Modifier.padding(start = 20.dp, top = 4.dp))
                    }
                    val isPc = r.addr == pc
                    val isBp = r.addr in m.breakpoints
                    Row(
                        Modifier.clickable { vm.toggleBreakpoint(r.addr) }
                            .background(if (isPc) Color(0x3342A5F5) else Color.Transparent)
                            .padding(vertical = 1.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(12.dp), contentAlignment = Alignment.Center) {
                            if (isBp) Box(Modifier.size(9.dp).background(Color(0xFFE53935), CircleShape))
                        }
                        Spacer(Modifier.width(4.dp))
                        Text(if (isPc) "▶" else " ", style = mono.copy(color = Color(0xFF42A5F5)))
                        Text(" ${hex(r.addr)}  ", style = mono.copy(color = CodeColors.comment))
                        Text(r.raw.padEnd(9), style = mono.copy(color = CodeColors.number))
                        Text(r.text, style = mono)
                    }
                }
            }
        }
    }
}

private data class DisasmRow(val addr: Long, val raw: String, val text: String, val label: String?)

private fun disassembleRange(vm: EmulatorViewModel, start: Long, count: Int): List<DisasmRow> {
    val m = vm.machine
    val out = ArrayList<DisasmRow>(count)
    var a = start
    val sym: (Long) -> String? = { m.symbolize(it) }
    repeat(count) {
        val inst = m.readInstruction(a)
        val label = m.symbolize(a)?.takeIf { !it.contains('+') }
        if (inst == null) {
            out += DisasmRow(a, "????????", "<unmapped>", label)
            a += 4
        } else {
            val compressed = inst and 3 != 3
            val raw = if (compressed) hex(inst.toLong() and 0xFFFF, 4) else hex(inst.toLong() and 0xFFFFFFFFL, 8)
            val text = try {
                Disassembler.disassemble(inst, a, sym)
            } catch (e: Exception) {
                ".word 0x$raw"
            }
            out += DisasmRow(a, raw, text, label)
            a += if (compressed) 2 else 4
        }
    }
    return out
}

private fun resolve(vm: EmulatorViewModel, text: String): Long? {
    val t = text.trim()
    if (t.isEmpty()) return null
    vm.machine.symbols[t]?.let { return it }
    val reg = ABI_NAMES.indexOf(t)
    if (reg >= 0) return vm.machine.cpu.x[reg]
    if (t == "pc") return vm.machine.cpu.pc
    return EmulatorViewModel.parseAddress(t)
}

// ---------------------------------------------------------------------------------------------
// Memory
// ---------------------------------------------------------------------------------------------

@Composable
private fun MemoryView(vm: EmulatorViewModel, tick: Long) {
    var addrText by remember { mutableStateOf("0x80000000") }
    var addr by remember { mutableStateOf(0x80000000L) }
    var virtual by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    val bytesPerRow = 8
    val rowCount = 64
    val data = remember(tick, addr, virtual) { vm.machine.readMemory(addr, bytesPerRow * rowCount, virtual) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = addrText, onValueChange = { addrText = it }, singleLine = true,
                label = { Text("Address / symbol / register") },
                textStyle = mono.copy(color = MaterialTheme.colorScheme.onSurface),
                keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = {
                    val a = resolve(vm, addrText)
                    if (a == null) error = "Can't parse \"$addrText\"" else { addr = a; error = null }
                }),
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = {
                val a = resolve(vm, addrText)
                if (a == null) error = "Can't parse \"$addrText\"" else { addr = a; error = null }
            }) { Text("Go") }
        }
        Row(Modifier.padding(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = virtual, onClick = { virtual = true }, label = { Text("Virtual") })
            FilterChip(selected = !virtual, onClick = { virtual = false }, label = { Text("Physical") })
            TextButton(onClick = { addr -= bytesPerRow * rowCount; addrText = "0x" + hex(addr, 1) }) { Text("◀ Prev") }
            TextButton(onClick = { addr += bytesPerRow * rowCount; addrText = "0x" + hex(addr, 1) }) { Text("Next ▶") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp)) }
        if (data == null) {
            Text(
                "Memory at 0x${hex(addr, 1)} is not readable" + if (virtual) " (unmapped page or not RAM)." else " (not RAM/ROM).",
                color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp),
            )
        } else {
            LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp)) {
                items((0 until rowCount).toList()) { r ->
                    val sb = StringBuilder()
                    val ascii = StringBuilder()
                    for (i in 0 until bytesPerRow) {
                        val b = data[r * bytesPerRow + i].toInt() and 0xFF
                        sb.append(String.format("%02x ", b))
                        ascii.append(if (b in 0x20..0x7E) b.toChar() else '.')
                    }
                    Row {
                        Text(hex(addr + r * bytesPerRow) + "  ", style = mono.copy(color = CodeColors.comment))
                        Text(sb.toString(), style = mono)
                        Text(" $ascii", style = mono.copy(color = CodeColors.string))
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// CSRs
// ---------------------------------------------------------------------------------------------

@Composable
private fun CsrView(vm: EmulatorViewModel, tick: Long) {
    val cpu = vm.machine.cpu
    val important = listOf(
        Csr.MSTATUS, Csr.MISA, Csr.MEDELEG, Csr.MIDELEG, Csr.MIE, Csr.MIP, Csr.MTVEC, Csr.MSCRATCH, Csr.MEPC,
        Csr.MCAUSE, Csr.MTVAL, Csr.MCOUNTEREN, Csr.MENVCFG, Csr.MHARTID,
        Csr.SSTATUS, Csr.SIE, Csr.SIP, Csr.STVEC, Csr.SSCRATCH, Csr.SEPC, Csr.SCAUSE, Csr.STVAL, Csr.SATP, Csr.STIMECMP,
        Csr.SCOUNTEREN, Csr.SENVCFG, Csr.TIME, Csr.CYCLE, Csr.INSTRET, Csr.FCSR,
    )
    LazyColumn(Modifier.fillMaxSize().padding(6.dp)) {
        item {
            val ms = cpu.debugReadCsr(Csr.MSTATUS) ?: 0L
            Text("mstatus: " + decodeMstatus(ms), style = mono.copy(color = CodeColors.comment))
            val mc = cpu.debugReadCsr(Csr.MCAUSE) ?: 0L
            val sc = cpu.debugReadCsr(Csr.SCAUSE) ?: 0L
            Text("mcause: ${Csr.causeName(mc)}", style = mono.copy(color = CodeColors.comment))
            Text("scause: ${Csr.causeName(sc)}", style = mono.copy(color = CodeColors.comment))
            val satp = cpu.debugReadCsr(Csr.SATP) ?: 0L
            val mode = when ((satp ushr 60).toInt()) { 0 -> "Bare"; 8 -> "Sv39"; 9 -> "Sv48"; else -> "?" }
            Text("satp: $mode root=0x${hex((satp and 0xFFFFFFFFFFFL) shl 12, 1)} asid=${(satp ushr 44) and 0xFFFF}", style = mono.copy(color = CodeColors.comment))
            Spacer(Modifier.size(6.dp))
        }
        items(important) { c ->
            val v = cpu.debugReadCsr(c)
            Row(Modifier.padding(vertical = 1.dp)) {
                Text(String.format("%-11s", Csr.names[c] ?: "csr%03x".format(c)), style = mono.copy(color = CodeColors.label))
                Text(v?.let { hex(it) } ?: "—", style = mono)
            }
        }
    }
}

private fun decodeMstatus(v: Long): String {
    val parts = ArrayList<String>()
    if (v and (1L shl 1) != 0L) parts += "SIE"
    if (v and (1L shl 3) != 0L) parts += "MIE"
    if (v and (1L shl 5) != 0L) parts += "SPIE"
    if (v and (1L shl 7) != 0L) parts += "MPIE"
    parts += "SPP=" + ((v ushr 8) and 1)
    parts += "MPP=" + when ((v ushr 11) and 3) { 3L -> "M"; 1L -> "S"; else -> "U" }
    parts += "FS=" + ((v ushr 13) and 3)
    if (v and (1L shl 17) != 0L) parts += "MPRV"
    if (v and (1L shl 18) != 0L) parts += "SUM"
    if (v and (1L shl 19) != 0L) parts += "MXR"
    if (v and (1L shl 20) != 0L) parts += "TVM"
    if (v and (1L shl 21) != 0L) parts += "TW"
    if (v and (1L shl 22) != 0L) parts += "TSR"
    return parts.joinToString(" ")
}

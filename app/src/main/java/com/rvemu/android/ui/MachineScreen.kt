package com.rvemu.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvemu.android.EmulatorViewModel
import com.rvemu.core.BootMode
import com.rvemu.core.Machine
import com.rvemu.core.TimeMode

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MachineScreen(vm: EmulatorViewModel) {
    val pickProgram = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.loadProgramFile(it) }
    }
    val pickFirmware = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.loadFirmwareFile(it) }
    }
    val pickDisk = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.loadDiskFile(it) }
    }
    val exportDisk = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let { vm.exportDisk(it) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section("Images") {
            ImageRow("Program (ELF / raw .bin)", vm.programName ?: "from editor / none") {
                OutlinedButton(onClick = { pickProgram.launch(arrayOf("*/*")) }) { Text("Open…") }
            }
            OutlinedTextField(
                value = vm.loadAddress, onValueChange = { vm.loadAddress = it }, singleLine = true,
                label = { Text("Raw binary load address (blank = default)") },
                placeholder = { Text(if (vm.bootMode == BootMode.MACHINE) "0x80000000" else "0x80200000") },
                keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            ImageRow("Firmware (e.g. OpenSBI fw_jump)", vm.firmwareName ?: "none (built-in SBI)") {
                OutlinedButton(onClick = { pickFirmware.launch(arrayOf("*/*")) }) { Text("Open…") }
                if (vm.firmwareName != null) TextButton(onClick = { vm.loadFirmwareFile(null) }) { Text("Remove") }
            }
            ImageRow("virtio-blk disk image", vm.diskName ?: "none") {
                OutlinedButton(onClick = { pickDisk.launch(arrayOf("*/*")) }) { Text("Attach…") }
                if (vm.diskName != null) {
                    TextButton(onClick = { exportDisk.launch(vm.diskName ?: "disk.img") }) { Text("Export") }
                    TextButton(onClick = { vm.loadDiskFile(null) }) { Text("Detach") }
                }
            }
            Text(
                "The disk is copied into app storage and written in place, so changes made by the guest " +
                    "persist. Use Export to get the modified image back.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section("Hardware modules") { HardwareModulesSection(vm) }

        Section("Hardware") {
            Text("RAM", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (mb in listOf(16, 32, 64, 128, 256, 512)) {
                    FilterChip(selected = vm.ramMb == mb, onClick = { vm.ramMb = mb }, label = { Text("$mb MiB") })
                }
            }
            Text("Boot mode", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = vm.bootMode == BootMode.MACHINE, onClick = { vm.bootMode = BootMode.MACHINE },
                    label = { Text("M-mode (bare metal)") })
                FilterChip(selected = vm.bootMode == BootMode.SUPERVISOR_SBI, onClick = { vm.bootMode = BootMode.SUPERVISOR_SBI },
                    label = { Text("S-mode + SBI (kernel)") })
            }
            Text(
                if (vm.bootMode == BootMode.MACHINE)
                    "Program runs in machine mode from its entry point (default 0x80000000). a0 = hartid, a1 = DTB."
                else
                    "A built-in SBI (v2.0: base, time, ipi, rfence, hsm, srst, dbcn + legacy console) runs in M-mode; " +
                        "your kernel starts in S-mode at 0x80200000 with a0 = hartid, a1 = DTB. Load OpenSBI as firmware to use it instead.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("Timer", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = vm.timeMode == TimeMode.REALTIME, onClick = { vm.timeMode = TimeMode.REALTIME },
                    label = { Text("Real time (10 MHz)") })
                FilterChip(selected = vm.timeMode == TimeMode.INSTRUCTIONS, onClick = { vm.timeMode = TimeMode.INSTRUCTIONS },
                    label = { Text("Deterministic") })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Linux-style syscalls", fontWeight = FontWeight.SemiBold)
                    Text(
                        "When no trap handler is installed, ecall a7=64 write, 63 read, 93 exit work like Linux.",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = vm.emulateSyscalls, onCheckedChange = { vm.emulateSyscalls = it })
            }
            OutlinedTextField(
                value = vm.bootArgs, onValueChange = { vm.bootArgs = it }, singleLine = true,
                label = { Text("Kernel command line (/chosen/bootargs)") },
                keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { vm.applyConfig() }, modifier = Modifier.fillMaxWidth()) { Text("Apply & reset machine") }
        }

        Section("GDB remote debugging") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = vm.gdbPort.toString(),
                    onValueChange = { t -> t.toIntOrNull()?.takeIf { it in 1..65535 }?.let { vm.gdbPort = it } },
                    singleLine = true, enabled = !vm.gdbRunning, label = { Text("Port") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.size(12.dp))
                Switch(checked = vm.gdbRunning, onCheckedChange = { if (it) vm.startGdb() else vm.stopGdb() })
            }
            if (vm.gdbRunning) {
                Text("Listening. From a computer on the same network:", fontSize = 12.sp)
                for (ip in vm.localAddresses()) {
                    Text(
                        "riscv64-unknown-elf-gdb -ex 'target remote $ip:${vm.gdbPort}'",
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    )
                }
                Text(
                    "Or over USB: adb forward tcp:${vm.gdbPort} tcp:${vm.gdbPort}, then target remote :${vm.gdbPort}. " +
                        "While GDB is attached, the Run button is disabled; use continue/step in GDB.",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Section("Memory map") {
            val rows = listOf(
                "0x00001000" to "Boot ROM (reset vector)",
                "0x00100000" to "syscon: write 0x5555 = power off, 0x3333 = fail, 0x7777 = reboot",
                "0x02000000" to "CLINT (msip, mtimecmp @+0x4000, mtime @+0xBFF8)",
                "0x0C000000" to "PLIC (context 0 = M, 1 = S)",
                "0x10000000" to "UART 16550 (IRQ 10)",
                "0x10001000" to "virtio-mmio block device (IRQ 1)",
                "0x10010000" to "Hardware modules: registers (in attach order)",
                "0x30000000" to "Hardware modules: memory (frame buffers...), IRQs from 32",
                "0x80000000" to "RAM (${vm.ramMb} MiB), DTB at the top",
                "tohost" to "HTIF: tohost symbol supported (riscv-tests)",
            )
            for ((a, d) in rows) {
                Row {
                    Text(a.padEnd(11), style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = CodeColors.label))
                    Text(d, fontSize = 12.sp)
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("ISA: ${Machine.ISA_STRING}, Sv39/Sv48 MMU, M/S/U modes", fontSize = 12.sp)
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun ImageRow(label: String, value: String, actions: @Composable () -> Unit) {
    Column {
        Text(label, fontWeight = FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(value, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            actions()
        }
    }
}

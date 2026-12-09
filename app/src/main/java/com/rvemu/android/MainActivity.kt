package com.rvemu.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvemu.android.ui.ConsoleScreen
import com.rvemu.android.ui.DebuggerScreen
import com.rvemu.android.ui.DevicesScreen
import com.rvemu.android.ui.EditorScreen
import com.rvemu.android.ui.MachineScreen
import com.rvemu.android.ui.RvEmuTheme
import com.rvemu.core.MachineState

class MainActivity : ComponentActivity() {
    private val vm: EmulatorViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            RvEmuTheme { App(vm) }
        }
    }

    override fun onStop() {
        super.onStop()
        vm.persistSource()
    }
}

private enum class Tab(val label: String) { CODE("Code"), CONSOLE("Console"), DEVICES("Devices"), DEBUG("Debug"), MACHINE("Machine") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App(vm: EmulatorViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val running = vm.state == MachineState.RUNNING
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("RV Emu", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        StateLine(vm)
                    }
                },
                actions = {
                    if (running) {
                        IconButton(onClick = { vm.pause() }) { Icon(Icons.Filled.Pause, "Pause") }
                    } else {
                        IconButton(onClick = {
                            if (vm.programName == null) vm.assembleAndRun() else vm.run()
                            tab = Tab.CONSOLE.ordinal
                        }, enabled = !vm.gdbRunning) { Icon(Icons.Filled.PlayArrow, "Run") }
                    }
                    IconButton(onClick = { vm.step() }, enabled = !running && !vm.gdbRunning) {
                        Icon(Icons.Filled.SkipNext, "Step instruction")
                    }
                    IconButton(onClick = { vm.stepOver() }, enabled = !running && !vm.gdbRunning) {
                        Icon(Icons.AutoMirrored.Filled.Redo, "Step over")
                    }
                    IconButton(onClick = { vm.reset() }, enabled = !vm.gdbRunning) {
                        Icon(Icons.Filled.RestartAlt, "Reset")
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t.ordinal,
                        onClick = { tab = t.ordinal },
                        icon = {
                            Icon(
                                when (t) {
                                    Tab.CODE -> Icons.Filled.Code
                                    Tab.CONSOLE -> Icons.Filled.Terminal
                                    Tab.DEVICES -> Icons.Filled.Devices
                                    Tab.DEBUG -> Icons.Filled.BugReport
                                    Tab.MACHINE -> Icons.Filled.DeveloperBoard
                                },
                                t.label,
                            )
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            vm.statusMessage?.let { msg -> StatusBanner(msg) { vm.clearStatus() } }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (Tab.entries[tab]) {
                    Tab.CODE -> EditorScreen(vm, onRun = { tab = Tab.CONSOLE.ordinal })
                    Tab.CONSOLE -> ConsoleScreen(vm)
                    Tab.DEVICES -> DevicesScreen(vm, onManage = { tab = Tab.MACHINE.ordinal })
                    Tab.DEBUG -> DebuggerScreen(vm)
                    Tab.MACHINE -> MachineScreen(vm)
                }
            }
        }
    }
}

@Composable
private fun StateLine(vm: EmulatorViewModel) {
    val (label, color) = when {
        vm.gdbRunning -> "GDB" to Color(0xFF8AB4F8)
        vm.state == MachineState.RUNNING -> "RUNNING" to Color(0xFF66BB6A)
        vm.state == MachineState.PAUSED -> "PAUSED" to Color(0xFFFDB515)
        vm.state == MachineState.HALTED -> "HALTED" to Color(0xFFEF5350)
        else -> "READY" to Color(0xFF9E9E9E)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.background(color.copy(alpha = 0.2f), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp),
        ) { Text(label, color = color, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
        val extra = buildString {
            append("  ")
            if (vm.state == MachineState.RUNNING) append("%.1f MIPS  ".format(vm.mips))
            append("pc=0x%x".format(vm.machine.cpu.pc.also { vm.debugTick }))
        }
        Text(extra, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StatusBanner(msg: String, onClose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).clickable(onClick = onClose)
            .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(msg, Modifier.weight(1f), fontSize = 13.sp)
        Icon(Icons.Filled.Close, "Dismiss", Modifier.size(18.dp))
    }
}

package com.rvemu.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.ShortText
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvemu.android.EmulatorViewModel

private const val SENTINEL = "​" // zero-width space keeps backspace detectable

@Composable
fun ConsoleScreen(vm: EmulatorViewModel) {
    val lines = remember(vm.terminalVersion) { vm.terminal.snapshot() }
    val listState = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    var rawMode by remember { mutableStateOf(true) }
    var fontSize by remember { mutableStateOf(12f) }
    var input by remember { mutableStateOf(TextFieldValue(SENTINEL, TextRange(1))) }
    var lineInput by remember { mutableStateOf("") }

    LaunchedEffect(lines.size, vm.terminalVersion) {
        if (follow && lines.isNotEmpty()) listState.scrollToItem(lines.size - 1)
    }
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            follow = last >= lines.size - 2
        }
    }

    val hScroll = rememberScrollState()
    Column(Modifier.fillMaxSize().imePadding()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth().background(CodeColors.background).horizontalScroll(hScroll)
                .padding(horizontal = 6.dp),
        ) {
            itemsIndexed(lines) { _, l ->
                Text(
                    l.ifEmpty { " " },
                    style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = fontSize.sp, color = CodeColors.text),
                    softWrap = false,
                )
            }
        }

        // Special keys
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            KeyButton("Esc") { vm.sendInput(byteArrayOf(0x1B)) }
            KeyButton("Tab") { vm.sendInput("\t") }
            KeyButton("^C") { vm.sendInput(byteArrayOf(3)) }
            KeyButton("^D") { vm.sendInput(byteArrayOf(4)) }
            KeyButton("^Z") { vm.sendInput(byteArrayOf(26)) }
            KeyButton("↑") { vm.sendInput("\u001b[A") }
            KeyButton("↓") { vm.sendInput("\u001b[B") }
            KeyButton("←") { vm.sendInput("\u001b[D") }
            KeyButton("→") { vm.sendInput("\u001b[C") }
            KeyButton("A+") { fontSize = (fontSize + 1).coerceAtMost(22f) }
            KeyButton("A-") { fontSize = (fontSize - 1).coerceAtLeast(7f) }
            KeyButton("Clear") { vm.terminal.clear() }
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { rawMode = !rawMode }) {
                Icon(if (rawMode) Icons.Filled.Keyboard else Icons.Filled.ShortText, if (rawMode) "Raw keys" else "Line mode")
            }
            if (rawMode) {
                // Every key is sent to the UART immediately.
                OutlinedTextField(
                    value = input,
                    onValueChange = { v ->
                        val t = v.text
                        when {
                            t.isEmpty() -> vm.sendInput(byteArrayOf(0x7F))
                            t.startsWith(SENTINEL) -> if (t.length > SENTINEL.length) vm.sendInput(t.substring(SENTINEL.length))
                            else -> vm.sendInput(t.replace(SENTINEL, ""))
                        }
                        input = TextFieldValue(SENTINEL, TextRange(SENTINEL.length))
                    },
                    placeholder = { Text("Tap to type (keys go straight to the UART)", fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrect = false,
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(onSend = { vm.sendInput("\n") }),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { vm.sendInput("\n") }) { Icon(Icons.AutoMirrored.Filled.Send, "Enter") }
            } else {
                OutlinedTextField(
                    value = lineInput,
                    onValueChange = { lineInput = it },
                    placeholder = { Text("Type a line, then send", fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { vm.sendInput(lineInput + "\n"); lineInput = "" }),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { vm.sendInput(lineInput + "\n"); lineInput = "" }) {
                    Icon(Icons.AutoMirrored.Filled.Send, "Send")
                }
            }
        }
    }
}

@Composable
private fun KeyButton(label: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface)
    }
}

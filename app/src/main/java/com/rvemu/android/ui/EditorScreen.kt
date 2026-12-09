package com.rvemu.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvemu.android.EmulatorViewModel
import com.rvemu.core.MachineState

@Composable
fun EditorScreen(vm: EmulatorViewModel, onRun: () -> Unit) {
    var tfv by remember { mutableStateOf(TextFieldValue(vm.source)) }
    // Keep the local field in sync when the source changes externally (examples, open file).
    LaunchedEffect(vm.source) {
        if (vm.source != tfv.text) tfv = TextFieldValue(vm.source)
    }
    var menu by remember { mutableStateOf(false) }
    var examplesMenu by remember { mutableStateOf(false) }
    var fontSize by remember { mutableStateOf(13f) }

    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.openSource(uri)
    }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) vm.saveSource(uri)
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) vm.exportBinary(uri)
    }

    val errorLines = vm.asmErrors.map { it.line }.toSet()
    val pcLine = if (vm.state != MachineState.RUNNING) vm.debugTick.let { vm.currentSourceLine() } else null

    Column(Modifier.fillMaxSize().imePadding()) {
        // Toolbar
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(vm.sourceName, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
            OutlinedButton(onClick = { vm.assemble() }, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp)) {
                Icon(Icons.Filled.Build, null, Modifier.width(16.dp)); Spacer(Modifier.width(4.dp)); Text("Build")
            }
            Spacer(Modifier.width(6.dp))
            Button(onClick = { vm.assembleAndRun(); if (vm.asmErrors.isEmpty()) onRun() }, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp)) {
                Icon(Icons.Filled.PlayArrow, null, Modifier.width(16.dp)); Spacer(Modifier.width(4.dp)); Text("Run")
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Examples…") }, onClick = { menu = false; examplesMenu = true })
                    DropdownMenuItem(text = { Text("New file") }, onClick = { menu = false; vm.newSource() })
                    DropdownMenuItem(text = { Text("Open…") }, onClick = { menu = false; openLauncher.launch(arrayOf("*/*")) })
                    DropdownMenuItem(text = { Text("Save as…") }, onClick = { menu = false; saveLauncher.launch(vm.sourceName) })
                    DropdownMenuItem(text = { Text("Assemble & load (no run)") }, onClick = { menu = false; vm.assembleAndLoad() })
                    DropdownMenuItem(text = { Text("Export binary…") }, onClick = {
                        menu = false; exportLauncher.launch(vm.sourceName.substringBeforeLast('.') + ".bin")
                    })
                    DropdownMenuItem(text = { Text("Font larger") }, onClick = { fontSize = (fontSize + 1).coerceAtMost(24f) })
                    DropdownMenuItem(text = { Text("Font smaller") }, onClick = { fontSize = (fontSize - 1).coerceAtLeast(8f) })
                }
                DropdownMenu(expanded = examplesMenu, onDismissRequest = { examplesMenu = false }) {
                    vm.exampleNames().forEach { name ->
                        DropdownMenuItem(text = { Text(name) }, onClick = { examplesMenu = false; vm.loadExample(name) })
                    }
                }
            }
        }
        if (vm.asmStatus.isNotEmpty()) {
            Text(
                vm.asmStatus, Modifier.padding(horizontal = 10.dp), fontSize = 12.sp,
                color = if (vm.asmErrors.isEmpty()) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
            )
        }
        HorizontalDivider()

        // Editor with line numbers
        val vScroll = rememberScrollState()
        val hScroll = rememberScrollState()
        val lineCount = tfv.text.count { it == '\n' } + 1
        val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = fontSize.sp, color = CodeColors.text, lineHeight = (fontSize * 1.35f).sp)
        val screenWidth = LocalConfiguration.current.screenWidthDp.dp
        Row(Modifier.weight(1f).fillMaxWidth().background(CodeColors.background).verticalScroll(vScroll)) {
            Column(Modifier.padding(start = 4.dp, end = 6.dp, top = 4.dp)) {
                for (i in 1..lineCount) {
                    val bg = when (i) {
                        pcLine -> CodeColors.currentLine
                        in errorLines -> CodeColors.errorLine
                        else -> androidx.compose.ui.graphics.Color.Transparent
                    }
                    Text(
                        i.toString().padStart(3), style = style.copy(color = CodeColors.gutter),
                        modifier = Modifier.background(bg),
                    )
                }
            }
            Box(Modifier.horizontalScroll(hScroll).padding(top = 4.dp, end = 16.dp)) {
                BasicTextField(
                    value = tfv,
                    onValueChange = {
                        tfv = it
                        if (it.text != vm.source) vm.updateSource(it.text)
                    },
                    textStyle = style,
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    visualTransformation = AsmHighlighter(pcLine),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrect = false,
                        keyboardType = KeyboardType.Ascii,
                    ),
                    modifier = Modifier.widthIn(min = screenWidth),
                )
            }
        }

        // Errors
        if (vm.asmErrors.isNotEmpty()) {
            HorizontalDivider()
            LazyColumn(Modifier.heightIn(max = 140.dp).fillMaxWidth()) {
                items(vm.asmErrors) { e ->
                    Text(
                        "line ${e.line}: ${e.message}",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.fillMaxWidth().clickable {
                            // Move the cursor to the start of the offending line.
                            val text = tfv.text
                            var idx = 0
                            var line = 1
                            while (line < e.line && idx < text.length) {
                                if (text[idx] == '\n') line++
                                idx++
                            }
                            tfv = tfv.copy(selection = TextRange(idx))
                        }.padding(horizontal = 10.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

/** Lightweight syntax highlighting for RISC-V assembly. */
private class AsmHighlighter(private val pcLine: Int?) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText =
        TransformedText(highlight(text.text, pcLine), OffsetMapping.Identity)

    override fun equals(other: Any?) = other is AsmHighlighter && other.pcLine == pcLine
    override fun hashCode() = pcLine ?: 0

    companion object {
        private val registers = (
            (0..31).map { "x$it" } + (0..31).map { "f$it" } + com.rvemu.core.Cpu.ABI_NAMES + com.rvemu.core.Cpu.FP_ABI_NAMES + listOf("fp")
            ).toHashSet()
        private val token = Regex("""[A-Za-z_.$][\w.$]*|0[xX][0-9a-fA-F_]+|0[bB][01_]+|-?\d+|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])'|%\w+""")

        fun highlight(src: String, pcLine: Int?): AnnotatedString = buildAnnotatedString {
            append(src)
            var lineStart = 0
            var lineNo = 1
            while (lineStart <= src.length) {
                var lineEnd = src.indexOf('\n', lineStart)
                if (lineEnd < 0) lineEnd = src.length
                if (lineNo == pcLine) addStyle(SpanStyle(background = CodeColors.currentLine), lineStart, lineEnd)
                highlightLine(this, src, lineStart, lineEnd)
                lineStart = lineEnd + 1
                lineNo++
            }
        }

        private fun highlightLine(b: AnnotatedString.Builder, src: String, start: Int, end: Int) {
            val line = src.substring(start, end)
            // Comment start (outside quotes)
            var commentAt = -1
            var inStr = false
            var inChr = false
            var i = 0
            while (i < line.length) {
                val c = line[i]
                if (inStr) { if (c == '\\') i++ else if (c == '"') inStr = false }
                else if (inChr) { if (c == '\\') i++ else if (c == '\'') inChr = false }
                else if (c == '"') inStr = true
                else if (c == '\'') inChr = true
                else if (c == '#' || (c == '/' && i + 1 < line.length && line[i + 1] == '/')) { commentAt = i; break }
                i++
            }
            val codeEnd = if (commentAt >= 0) commentAt else line.length
            if (commentAt >= 0) b.addStyle(SpanStyle(color = CodeColors.comment), start + commentAt, end)
            var first = true
            for (m in token.findAll(line.substring(0, codeEnd))) {
                val t = m.value
                val s = start + m.range.first
                val e = start + m.range.last + 1
                val afterIsColon = m.range.last + 1 < codeEnd && line[m.range.last + 1] == ':'
                val color = when {
                    afterIsColon -> CodeColors.label
                    t.startsWith("\"") || t.startsWith("'") -> CodeColors.string
                    t.startsWith("%") -> CodeColors.directive
                    t.startsWith(".") && first -> CodeColors.directive
                    t[0].isDigit() || t.startsWith("-") -> CodeColors.number
                    t.lowercase() in registers -> CodeColors.register
                    first -> CodeColors.mnemonic
                    else -> null
                }
                if (color != null) b.addStyle(SpanStyle(color = color), s, e)
                if (!afterIsColon) first = false
            }
        }
    }
}

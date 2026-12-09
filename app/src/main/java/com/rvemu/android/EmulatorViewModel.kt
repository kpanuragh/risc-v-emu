package com.rvemu.android

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rvemu.core.BootMode
import com.rvemu.core.FileBlockBackend
import com.rvemu.core.Machine
import com.rvemu.core.MachineConfig
import com.rvemu.core.MachineState
import com.rvemu.core.TimeMode
import com.rvemu.core.asm.AsmMessage
import com.rvemu.core.asm.Assembler
import com.rvemu.core.asm.AssemblyResult
import com.rvemu.core.debug.GdbServer
import com.rvemu.core.hw.HwError
import com.rvemu.core.hw.HwHost
import com.rvemu.core.hw.HwModule
import com.rvemu.core.hw.ModuleDef
import com.rvemu.core.hw.ModuleLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.NetworkInterface

/** Holds the emulated machine and all UI state. Survives configuration changes. */
class EmulatorViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("rvemu", 0)
    private val filesDir: File = app.filesDir

    val terminal = Terminal()

    // ---- Editor ----
    var source by mutableStateOf(loadSavedSource())
        private set
    var sourceName by mutableStateOf(prefs.getString("sourceName", "hello.s") ?: "hello.s")
        private set
    var asmErrors by mutableStateOf<List<AsmMessage>>(emptyList())
        private set
    var lastAssembly: AssemblyResult? = null
        private set
    var asmStatus by mutableStateOf("")
        private set

    // ---- Machine configuration ----
    var ramMb by mutableStateOf(prefs.getInt("ramMb", 128))
    var bootMode by mutableStateOf(BootMode.valueOf(prefs.getString("bootMode", BootMode.MACHINE.name)!!))
    var timeMode by mutableStateOf(TimeMode.valueOf(prefs.getString("timeMode", TimeMode.REALTIME.name)!!))
    var emulateSyscalls by mutableStateOf(prefs.getBoolean("syscalls", true))
    var bootArgs by mutableStateOf(prefs.getString("bootArgs", "console=ttyS0 earlycon") ?: "")
    var loadAddress by mutableStateOf(prefs.getString("loadAddr", "") ?: "")

    // ---- Loaded images ----
    private var programBytes: ByteArray? = null
    var programName by mutableStateOf<String?>(null)
        private set
    private var programFromEditor = false
    private var firmwareBytes: ByteArray? = null
    var firmwareName by mutableStateOf<String?>(null)
        private set
    var diskName by mutableStateOf<String?>(null)
        private set
    private val diskFile = File(filesDir, "disk.img")

    // ---- Hardware modules (.rvd) ----
    /** Which module to attach: [source] is "lib:<name>" (built in) or "user:<file>.rvd" (app storage). */
    data class ModuleSpec(val source: String, val params: Map<String, Long>) {
        val displayName: String get() = source.substringAfter(':').removeSuffix(".rvd")
    }

    private val modulesDir = File(filesDir, "modules").apply { mkdirs() }
    val moduleSpecs = mutableStateListOf<ModuleSpec>().apply { addAll(loadModuleSpecs()) }
    /** Bumped whenever the set of attached modules changes. */
    var modulesVersion by mutableLongStateOf(0L)
        private set
    val deviceLog = mutableStateListOf<String>()
    var statusMessage by mutableStateOf<String?>(null)
        private set

    // ---- Runtime state ----
    var machine: Machine = createMachine()
        private set
    var state by mutableStateOf(MachineState.STOPPED)
        private set
    var mips by mutableStateOf(0.0)
        private set
    var instructions by mutableLongStateOf(0L)
        private set
    /** Incremented whenever the debugger views should refresh. */
    var debugTick by mutableLongStateOf(0L)
        private set
    var terminalVersion by mutableLongStateOf(0L)
        private set

    // ---- GDB ----
    var gdbPort by mutableStateOf(prefs.getInt("gdbPort", 1234))
    var gdbRunning by mutableStateOf(false)
        private set
    private var gdbServer: GdbServer? = null
    private var gdbThread: Thread? = null

    init {
        if (diskFile.exists()) {
            diskName = prefs.getString("diskName", "disk.img")
            attachDisk()
        }
        viewModelScope.launch {
            var lastInstr = 0L
            var lastTime = System.nanoTime()
            while (true) {
                delay(150)
                if (terminal.version != terminalVersion) terminalVersion = terminal.version
                val m = machine
                val now = System.nanoTime()
                val ins = m.instructionCount
                if (m.state == MachineState.RUNNING || gdbRunning) {
                    val dt = (now - lastTime) / 1e9
                    if (dt > 0.5) {
                        mips = (ins - lastInstr).coerceAtLeast(0) / dt / 1e6
                        lastInstr = ins; lastTime = now
                    }
                    instructions = ins
                    if (gdbRunning) debugTick++
                } else {
                    lastInstr = ins; lastTime = now
                    if (instructions != ins) instructions = ins
                }
                if (state != m.state) {
                    state = m.state
                    debugTick++
                }
            }
        }
    }

    private fun loadSavedSource(): String {
        val f = File(getApplication<Application>().filesDir, "editor.s")
        return if (f.exists()) f.readText() else readAsset("examples/hello.s") ?: ""
    }

    fun readAsset(path: String): String? = try {
        getApplication<Application>().assets.open(path).bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        null
    }

    fun exampleNames(): List<String> =
        getApplication<Application>().assets.list("examples")?.sorted()?.toList() ?: emptyList()

    private fun createMachine(): Machine {
        val m = Machine(
            MachineConfig(
                ramSizeMb = ramMb,
                bootMode = bootMode,
                emulateSyscalls = emulateSyscalls,
                timeMode = timeMode,
                bootArgs = bootArgs,
            ),
        )
        for (spec in moduleSpecs) {
            try {
                val def = ModuleDef.parse(moduleSource(spec.source) ?: throw HwError(0, "module file not found"))
                m.attachModule(def, params = spec.params)
            } catch (e: HwError) {
                statusMessage = "Module ${spec.displayName} not attached: ${e.message}"
            }
        }
        if (m.modules.isNotEmpty()) m.reset()
        m.listener = object : Machine.Listener {
            override fun onOutput(b: Int) = terminal.write(b)
            override fun onDeviceLog(module: String, message: String) {
                viewModelScope.launch(Dispatchers.Main) {
                    deviceLog.add("[$module] $message")
                    if (deviceLog.size > 200) deviceLog.removeRange(0, deviceLog.size - 200)
                }
            }
            override fun onStateChanged(state: MachineState, reason: String?) {
                viewModelScope.launch(Dispatchers.Main) {
                    this@EmulatorViewModel.state = state
                    if (reason != null) statusMessage = reason
                    debugTick++
                }
            }
        }
        return m
    }

    private fun savePrefs() {
        prefs.edit()
            .putInt("ramMb", ramMb)
            .putString("bootMode", bootMode.name)
            .putString("timeMode", timeMode.name)
            .putBoolean("syscalls", emulateSyscalls)
            .putString("bootArgs", bootArgs)
            .putString("loadAddr", loadAddress)
            .putInt("gdbPort", gdbPort)
            .putString("sourceName", sourceName)
            .apply()
    }

    // =====================================================================
    // Editor
    // =====================================================================

    fun updateSource(text: String) {
        source = text
        asmErrors = emptyList()
    }

    fun persistSource() {
        File(filesDir, "editor.s").writeText(source)
        savePrefs()
    }

    fun loadExample(name: String) {
        readAsset("examples/$name")?.let {
            source = it; sourceName = name; asmErrors = emptyList(); persistSource()
        }
    }

    fun newSource() {
        source = "    .text\n    .globl _start\n_start:\n    \n"
        sourceName = "untitled.s"
        asmErrors = emptyList()
    }

    fun openSource(uri: Uri) {
        val ctx = getApplication<Application>()
        try {
            source = ctx.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
            sourceName = displayName(uri) ?: "file.s"
            asmErrors = emptyList()
            persistSource()
        } catch (e: Exception) {
            statusMessage = "Could not open file: ${e.message}"
        }
    }

    fun saveSource(uri: Uri) {
        val ctx = getApplication<Application>()
        try {
            ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(source.toByteArray()) }
            sourceName = displayName(uri) ?: sourceName
            statusMessage = "Saved $sourceName"
        } catch (e: Exception) {
            statusMessage = "Could not save: ${e.message}"
        }
    }

    fun exportBinary(uri: Uri) {
        val res = lastAssembly ?: assemble() ?: return
        val ctx = getApplication<Application>()
        try {
            ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(res.image) }
            statusMessage = "Exported ${res.image.size} bytes (load at 0x${res.base.toString(16)})"
        } catch (e: Exception) {
            statusMessage = "Could not export: ${e.message}"
        }
    }

    private fun programBase(): Long =
        parseAddress(loadAddress) ?: if (bootMode == BootMode.SUPERVISOR_SBI) 0x80200000L else 0x80000000L

    /** Assemble the editor contents. Returns the result if there were no errors. */
    fun assemble(): AssemblyResult? {
        persistSource()
        val res = try {
            Assembler().assemble(source, programBase())
        } catch (e: Exception) {
            asmErrors = listOf(AsmMessage(0, "Assembler crashed: $e")); return null
        }
        asmErrors = res.errors
        lastAssembly = res
        asmStatus = if (res.ok) "OK: ${res.image.size} bytes at 0x${res.base.toString(16)}, entry 0x${res.entry.toString(16)}"
        else "${res.errors.size} error(s)"
        return if (res.ok) res else null
    }

    /** Assemble and load the editor program into the machine (does not start it). */
    fun assembleAndLoad(): Boolean {
        val res = assemble() ?: return false
        stopGdb()
        machine.pause()
        programBytes = res.image
        programName = sourceName
        programFromEditor = true
        machine.loadProgram(res.image, sourceName, res.base, res.entry)
        machine.addSymbols(res.symbols)
        terminal.clear()
        statusMessage = null
        state = machine.state
        debugTick++
        return true
    }

    fun assembleAndRun() {
        if (assembleAndLoad()) run()
    }

    /** Editor line corresponding to the current pc (when the program came from the editor). */
    fun currentSourceLine(): Int? {
        if (!programFromEditor) return null
        return lastAssembly?.addressToLine?.get(machine.cpu.pc)
    }

    // =====================================================================
    // Images
    // =====================================================================

    private fun displayName(uri: Uri): String? {
        val ctx = getApplication<Application>()
        return try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        } ?: uri.lastPathSegment
    }

    private fun readUri(uri: Uri): ByteArray =
        getApplication<Application>().contentResolver.openInputStream(uri)!!.use { it.readBytes() }

    fun loadProgramFile(uri: Uri) {
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { readUri(uri) }
                stopGdb()
                machine.pause()
                programBytes = bytes
                programName = displayName(uri)
                programFromEditor = false
                machine.loadProgram(bytes, programName ?: "program", parseAddress(loadAddress))
                terminal.clear()
                statusMessage = "Loaded $programName (${bytes.size} bytes), entry 0x${machine.entryPoint.toString(16)}"
                debugTick++
            } catch (e: Exception) {
                statusMessage = "Could not load: ${e.message}"
            }
        }
    }

    fun loadFirmwareFile(uri: Uri?) {
        viewModelScope.launch {
            try {
                val bytes = if (uri == null) null else withContext(Dispatchers.IO) { readUri(uri) }
                machine.pause()
                firmwareBytes = bytes
                firmwareName = uri?.let { displayName(it) }
                machine.loadFirmware(bytes, firmwareName ?: "firmware")
                debugTick++
            } catch (e: Exception) {
                statusMessage = "Could not load firmware: ${e.message}"
            }
        }
    }

    fun loadDiskFile(uri: Uri?) {
        viewModelScope.launch {
            try {
                machine.pause()
                machine.setDisk(null)
                if (uri == null) {
                    diskFile.delete(); diskName = null
                } else {
                    withContext(Dispatchers.IO) {
                        getApplication<Application>().contentResolver.openInputStream(uri)!!.use { input ->
                            diskFile.outputStream().use { input.copyTo(it) }
                        }
                    }
                    diskName = displayName(uri)
                    attachDisk()
                }
                prefs.edit().putString("diskName", diskName).apply()
                statusMessage = if (diskName != null) "Disk attached: $diskName (${diskFile.length() / 1024} KiB)" else "Disk detached"
            } catch (e: Exception) {
                statusMessage = "Could not attach disk: ${e.message}"
            }
        }
    }

    fun exportDisk(uri: Uri) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                        diskFile.inputStream().use { it.copyTo(out) }
                    }
                }
                statusMessage = "Disk exported"
            } catch (e: Exception) {
                statusMessage = "Export failed: ${e.message}"
            }
        }
    }

    private fun attachDisk() {
        if (diskFile.exists()) machine.setDisk(FileBlockBackend(diskFile.absolutePath))
    }

    /** Rebuild the machine with the current configuration and reload all images. */
    fun applyConfig() {
        stopGdb()
        machine.close()
        savePrefs()
        machine = createMachine()
        firmwareBytes?.let { machine.loadFirmware(it, firmwareName ?: "firmware") }
        programBytes?.let { bytes ->
            if (programFromEditor) {
                // Re-assemble: the base address may depend on the boot mode.
                val res = assemble()
                if (res != null) {
                    machine.loadProgram(res.image, sourceName, res.base, res.entry); machine.addSymbols(res.symbols)
                }
            } else machine.loadProgram(bytes, programName ?: "program", parseAddress(loadAddress))
        }
        attachDisk()
        terminal.clear()
        state = machine.state
        statusMessage = "Machine reconfigured: ${ramMb} MiB, ${if (bootMode == BootMode.MACHINE) "M-mode boot" else "S-mode + built-in SBI"}"
        debugTick++
    }

    // =====================================================================
    // Execution control
    // =====================================================================

    fun run() {
        if (gdbRunning) return
        if (machine.state == MachineState.HALTED) reset()
        statusMessage = null
        machine.start()
        state = machine.state
    }

    fun pause() {
        machine.pause()
        state = machine.state
        debugTick++
    }

    fun step() {
        if (gdbRunning || machine.state == MachineState.RUNNING) return
        machine.stepInstruction()
        state = machine.state
        debugTick++
    }

    fun stepOver() {
        if (gdbRunning || machine.state == MachineState.RUNNING) return
        machine.stepOver()
        state = machine.state
        debugTick++
    }

    fun reset() {
        if (gdbRunning) return
        machine.pause()
        machine.reset()
        terminal.clear()
        statusMessage = null
        state = machine.state
        debugTick++
    }

    fun toggleBreakpoint(addr: Long) {
        if (!machine.breakpoints.remove(addr)) machine.breakpoints.add(addr)
        debugTick++
    }

    fun sendInput(text: String) = machine.sendInput(text.toByteArray())
    fun sendInput(bytes: ByteArray) = machine.sendInput(bytes)

    fun clearStatus() {
        statusMessage = null
    }

    fun writeRegister(index: Int, value: Long) {
        if (index in 1..31) machine.cpu.x[index] = value
        else if (index == 32) machine.cpu.pc = value
        debugTick++
    }

    // =====================================================================
    // GDB server
    // =====================================================================

    fun startGdb() {
        if (gdbRunning) return
        machine.pause()
        val server = GdbServer(machine, gdbPort)
        server.log = { msg -> viewModelScope.launch(Dispatchers.Main) { statusMessage = msg } }
        gdbServer = server
        gdbRunning = true
        savePrefs()
        statusMessage = "GDB server listening on port $gdbPort"
        gdbThread = Thread({
            try {
                server.serveBlocking()
            } catch (e: Exception) {
                viewModelScope.launch(Dispatchers.Main) { statusMessage = "GDB server: ${e.message}" }
            }
            viewModelScope.launch(Dispatchers.Main) {
                gdbRunning = false; gdbServer = null; debugTick++
            }
        }, "gdb-server").also { it.start() }
    }

    fun stopGdb() {
        val s = gdbServer ?: return
        s.close()
        gdbThread?.join(1000)
        gdbServer = null
        gdbRunning = false
    }

    fun localAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is java.net.Inet4Address }
            .map { it.hostAddress ?: "" }
    } catch (e: Exception) {
        emptyList()
    }

    override fun onCleared() {
        persistSource()
        stopGdb()
        machine.close()
    }

    // =====================================================================
    // Hardware modules
    // =====================================================================

    private fun loadModuleSpecs(): List<ModuleSpec> =
        (prefs.getString("modules", "") ?: "").lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val parts = line.split('\t')
            val params = parts.getOrNull(1)?.split(',')?.filter { it.contains('=') }?.associate {
                it.substringBefore('=') to (it.substringAfter('=').toLongOrNull() ?: 0L)
            } ?: emptyMap()
            ModuleSpec(parts[0], params)
        }

    private fun saveModuleSpecs() {
        prefs.edit().putString("modules", moduleSpecs.joinToString("\n") { s ->
            s.source + "\t" + s.params.entries.joinToString(",") { "${it.key}=${it.value}" }
        }).apply()
    }

    fun libraryModules(): List<String> = ModuleLibrary.names

    fun userModules(): List<String> = modulesDir.list()?.filter { it.endsWith(".rvd") }?.sorted() ?: emptyList()

    fun moduleSource(source: String): String? = when {
        source.startsWith("lib:") -> ModuleLibrary.source(source.substringAfter(':'))
        source.startsWith("user:") -> File(modulesDir, source.substringAfter(':')).takeIf { it.isFile }?.readText()
        else -> null
    }

    /** Parse a module source; returns (definition, null) or (null, error message). */
    fun parseModule(text: String): Pair<ModuleDef?, String?> = try {
        val def = ModuleDef.parse(text)
        HwModule(def, "check", emptyMap(), object : HwHost {
            override fun nowNs() = 0L
            override fun setIrq(line: Int, level: Boolean) {}
            override fun busRead(addr: Long, width: Int) = 0L
            override fun busWrite(addr: Long, width: Int, value: Long) {}
            override fun log(module: String, message: String) {}
        })
        def to null
    } catch (e: HwError) {
        null to (e.message ?: "error")
    }

    /** Attach a module and reset the machine. Returns an error message, or null on success. */
    fun attachModule(source: String, params: Map<String, Long>): String? {
        val text = moduleSource(source) ?: return "Module not found"
        return try {
            val def = ModuleDef.parse(text)
            stopGdb()
            machine.pause()
            val mod = machine.attachModule(def, params = params)
            machine.reset()
            moduleSpecs += ModuleSpec(source, params)
            saveModuleSpecs()
            modulesVersion++; debugTick++
            val p = mod.placement!!
            statusMessage = "Attached ${mod.instanceName}" +
                (if (mod.window != null) " at 0x${p.base.toString(16)}" else "") +
                (if (p.irqs.isNotEmpty()) ", irq ${p.irqs.joinToString()}" else "") + ". Machine reset."
            null
        } catch (e: HwError) {
            e.message ?: "error"
        }
    }

    fun detachModule(index: Int) {
        val mod = machine.modules.getOrNull(index) ?: return
        stopGdb()
        machine.pause()
        machine.detachModule(mod)
        machine.reset()
        if (index < moduleSpecs.size) moduleSpecs.removeAt(index)
        saveModuleSpecs()
        modulesVersion++; debugTick++
        statusMessage = "Detached ${mod.instanceName}. Machine reset."
    }

    /** Re-attach every module (e.g. after editing a module file). */
    fun reloadModules() {
        val specs = moduleSpecs.toList()
        stopGdb()
        machine.pause()
        machine.detachAllModules()
        val errors = ArrayList<String>()
        for (s in specs) {
            try {
                machine.attachModule(ModuleDef.parse(moduleSource(s.source) ?: throw HwError(0, "file not found")), params = s.params)
            } catch (e: HwError) {
                errors += "${s.displayName}: ${e.message}"
            }
        }
        machine.reset()
        modulesVersion++; debugTick++
        statusMessage = if (errors.isEmpty()) "Modules reloaded. Machine reset." else "Not attached: " + errors.joinToString("; ")
    }

    fun saveUserModule(fileName: String, text: String): String {
        val name = fileName.trim().replace(Regex("[^A-Za-z0-9_.-]"), "_").let { if (it.endsWith(".rvd")) it else "$it.rvd" }
        File(modulesDir, name).writeText(text)
        return name
    }

    fun deleteUserModule(name: String) {
        File(modulesDir, name).delete()
    }

    fun importModule(uri: Uri) {
        viewModelScope.launch {
            try {
                val text = withContext(Dispatchers.IO) { String(readUri(uri), Charsets.UTF_8) }
                val name = saveUserModule(displayName(uri) ?: "module.rvd", text)
                val err = parseModule(text).second
                statusMessage = if (err == null) "Imported $name" else "Imported $name (it has an error: $err)"
                modulesVersion++
            } catch (e: Exception) {
                statusMessage = "Import failed: ${e.message}"
            }
        }
    }

    fun exportText(uri: Uri, text: String) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
                }
                statusMessage = "Saved"
            } catch (e: Exception) {
                statusMessage = "Save failed: ${e.message}"
            }
        }
    }

    companion object {
        fun parseAddress(text: String): Long? {
            val t = text.trim().lowercase().removePrefix("0x")
            if (t.isEmpty()) return null
            return try {
                java.lang.Long.parseUnsignedLong(t, 16)
            } catch (e: NumberFormatException) {
                null
            }
        }
    }
}

package com.rvemu.cli

import com.rvemu.core.BootMode
import com.rvemu.core.FileBlockBackend
import com.rvemu.core.Machine
import com.rvemu.core.MachineConfig
import com.rvemu.core.MachineState
import com.rvemu.core.TimeMode
import com.rvemu.core.asm.Assembler
import com.rvemu.core.debug.Disassembler
import com.rvemu.core.debug.GdbServer
import com.rvemu.core.hw.HwError
import com.rvemu.core.hw.ModuleDef
import com.rvemu.core.hw.ModuleLibrary
import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """
rvemu - RISC-V RV64GC emulator (desktop runner)

Usage: rvemu [options] <program.elf | program.bin | program.s>

Options:
  --ram <MiB>           RAM size (default 128)
  --sbi                 Built-in SBI: start the program in S-mode at 0x80200000
  --bios <file>         Firmware (e.g. OpenSBI fw_jump) loaded at 0x80000000
  --load-addr <hex>     Load address for raw binaries
  --disk <file>         Attach a virtio-blk disk image
  --initrd <file>       Load an initial ramdisk
  --append <args>       Kernel command line (bootargs)
  --deterministic       Advance time by instruction count instead of wall clock
  --no-syscalls         Do not emulate Linux syscalls for bare programs
  --max-instr <n>       Stop after n instructions
  --timeout <sec>       Stop after the given wall-clock time
  --gdb <port>          Wait for a GDB connection on the given TCP port
  --dump-dtb <file>     Write the generated device tree blob and exit
  --disasm              Disassemble the loaded program and exit
  --stats               Print instruction count and speed at exit
  --trace-traps         Log every trap (cause, pc, tval, privilege) to stderr
  -o <file>             With a .s input: write the assembled binary and exit

Hardware modules (.rvd):
  --module <m>[:K=V,..] Attach a module: a built-in name (see --list-modules) or a .rvd file,
                        with optional parameter overrides, e.g. --module touch-lcd:WIDTH=480
  --list-modules        List the built-in modules
  --module-header       Print a C header with the attached modules' addresses and exit
                        (--module-header=asm for assembler .equ lines)
  --display             Open a window with the modules' screens, LEDs, buttons and sliders
                        (mouse = touch, keyboard goes to keyboard modules)
  --screenshot <file>   At exit, save the first display as a PNG
"""

fun main(args: Array<String>) {
    var ram = 128
    var sbi = false
    var bios: String? = null
    var loadAddr: Long? = null
    var disk: String? = null
    var initrd: String? = null
    var append = "console=ttyS0 earlycon"
    var deterministic = false
    var syscalls = true
    var maxInstr = Long.MAX_VALUE
    var timeout = Long.MAX_VALUE
    var gdbPort = -1
    var dumpDtb: String? = null
    var disasm = false
    var stats = false
    var traceTraps = false
    var output: String? = null
    var program: String? = null
    val moduleSpecs = ArrayList<String>()
    var headerMode: String? = null
    var display = false
    var screenshot: String? = null

    var i = 0
    fun next(): String = args.getOrNull(++i) ?: run { System.err.println("Missing value for ${args[i - 1]}"); exitProcess(2) }
    while (i < args.size) {
        when (val a = args[i]) {
            "--ram" -> ram = next().toInt()
            "--sbi" -> sbi = true
            "--bios" -> bios = next()
            "--load-addr" -> loadAddr = java.lang.Long.parseUnsignedLong(next().removePrefix("0x"), 16)
            "--disk" -> disk = next()
            "--initrd" -> initrd = next()
            "--append" -> append = next()
            "--deterministic" -> deterministic = true
            "--no-syscalls" -> syscalls = false
            "--max-instr" -> maxInstr = next().toLong()
            "--timeout" -> timeout = next().toLong() * 1000
            "--gdb" -> gdbPort = next().toInt()
            "--dump-dtb" -> dumpDtb = next()
            "--disasm" -> disasm = true
            "--stats" -> stats = true
            "--trace-traps" -> traceTraps = true
            "-o" -> output = next()
            "--module" -> moduleSpecs += next()
            "--list-modules" -> {
                for (n in ModuleLibrary.names) println("%-12s %s".format(n, ModuleLibrary.load(n).description))
                return
            }
            "--module-header" -> headerMode = "c"
            "--module-header=asm" -> headerMode = "asm"
            "--display" -> display = true
            "--screenshot" -> screenshot = next()
            "-h", "--help" -> { println(USAGE); return }
            else -> if (a.startsWith("-")) { System.err.println("Unknown option $a"); exitProcess(2) } else program = a
        }
        i++
    }
    if (program == null && bios == null && dumpDtb == null && headerMode == null) { println(USAGE); exitProcess(2) }

    val config = MachineConfig(
        ramSizeMb = ram,
        bootMode = if (sbi) BootMode.SUPERVISOR_SBI else BootMode.MACHINE,
        emulateSyscalls = syscalls,
        timeMode = if (deterministic) TimeMode.INSTRUCTIONS else TimeMode.REALTIME,
        bootArgs = append,
    )
    val m = Machine(config)
    for (spec in moduleSpecs) {
        val (what, paramText) = spec.split(":", limit = 2).let { it[0] to it.getOrNull(1) }
        val params = paramText?.split(",")?.filter { it.isNotBlank() }?.associate { kv ->
            val (k, v) = kv.split("=", limit = 2).let { it[0].trim() to (it.getOrNull(1) ?: "1").trim() }
            k to (if (v.startsWith("0x")) java.lang.Long.parseUnsignedLong(v.substring(2), 16) else v.toLong())
        } ?: emptyMap()
        try {
            val def = if (what.endsWith(".rvd") || File(what).isFile) ModuleDef.parse(File(what).readText()) else ModuleLibrary.load(what)
            val mod = m.attachModule(def, params = params)
            val p = mod.placement!!
            System.err.println("[rvemu] module ${mod.instanceName}: " +
                (if (mod.window != null) "regs 0x%x".format(p.base) else "no regs") +
                p.memBases.mapIndexed { i, b -> ", ${def.memories[i].name} 0x%x".format(b) }.joinToString("") +
                (if (p.irqs.isNotEmpty()) ", irq ${p.irqs.joinToString()}" else ""))
        } catch (e: HwError) {
            System.err.println("$what: ${e.message}"); exitProcess(1)
        }
    }
    if (moduleSpecs.isNotEmpty()) m.reset()
    if (headerMode != null) {
        m.modules.forEach { println(it.header(asm = headerMode == "asm")) }
        return
    }
    var symbols: Map<String, Long> = emptyMap()
    program?.let { p ->
        val f = File(p)
        if (p.endsWith(".s") || p.endsWith(".S") || p.endsWith(".asm")) {
            val base = loadAddr ?: if (sbi) 0x80200000L else 0x80000000L
            val res = Assembler().assemble(f.readText(), base)
            if (res.errors.isNotEmpty()) {
                res.errors.forEach { System.err.println("${f.name}:${it.line}: error: ${it.message}") }
                exitProcess(1)
            }
            if (output != null) { File(output!!).writeBytes(res.image); println("Wrote ${res.image.size} bytes"); return }
            m.loadProgram(res.image, f.name, res.base, res.entry)
            symbols = res.symbols
            m.addSymbols(symbols)
        } else {
            m.loadProgram(f.readBytes(), f.name, loadAddr)
        }
    }
    bios?.let { m.loadFirmware(File(it).readBytes(), File(it).name) }
    initrd?.let { m.initrd = File(it).readBytes(); m.reset() }
    disk?.let { m.setDisk(FileBlockBackend(it)) }

    if (dumpDtb != null) { File(dumpDtb!!).writeBytes(m.dtb); println("Wrote DTB (${m.dtb.size} bytes)"); return }
    if (disasm) {
        var pc = m.entryPoint
        repeat(64) {
            val inst = m.readInstruction(pc) ?: return
            val len = if (inst and 3 != 3) 2 else 4
            val sym = m.symbols.entries.find { it.value == pc }?.key
            if (sym != null) println("\n$sym:")
            println("  %08x:  %-8s  %s".format(pc, if (len == 2) "%04x".format(inst and 0xFFFF) else "%08x".format(inst),
                Disassembler.disassemble(if (len == 2) inst and 0xFFFF else inst, pc) { m.symbolize(it) }))
            pc += len
        }
        return
    }

    if (traceTraps) {
        m.cpu.trapListener = { cause, epc, tval ->
            val c = m.cpu
            val extra = if (cause == 8L || cause == 9L) " a7=${c.x[17]} a0=0x%x".format(c.x[10]) else ""
            System.err.println("[trap] %s from %s pc=0x%x tval=0x%x%s".format(
                com.rvemu.core.Csr.causeName(cause), com.rvemu.core.Cpu.PRIV_NAMES[c.priv], epc, tval, extra))
        }
    }

    m.listener = object : Machine.Listener {
        override fun onOutput(b: Int) { System.out.write(b); if (b == 10) System.out.flush() }
        override fun onDeviceLog(module: String, message: String) { System.err.println("[$module] $message") }
    }

    // Raw terminal input forwarding
    val stdinThread = Thread {
        try {
            val buf = ByteArray(256)
            while (true) {
                val n = System.`in`.read(buf)
                if (n <= 0) break
                m.sendInput(buf.copyOf(n))
            }
        } catch (_: Exception) {}
    }
    stdinThread.isDaemon = true
    stdinThread.start()

    val start = System.nanoTime()
    if (gdbPort > 0) {
        val server = GdbServer(m, gdbPort)
        System.err.println("Waiting for GDB on port $gdbPort (target remote localhost:$gdbPort)")
        server.serveBlocking()
    } else if (display) {
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        DeviceWindow.open(m) { closed.set(true) }
        m.start()
        val deadline = if (timeout == Long.MAX_VALUE) Long.MAX_VALUE else System.currentTimeMillis() + timeout
        while (!closed.get() && m.state == MachineState.RUNNING && System.currentTimeMillis() < deadline) Thread.sleep(50)
        m.pause()
    } else {
        m.runBlocking(maxInstr, timeout)
    }
    screenshot?.let { path ->
        val d = m.modules.flatMap { it.displays }.firstOrNull()
        if (d == null) System.err.println("[rvemu] --screenshot: no display attached") else {
            val px = IntArray(d.width * d.height)
            d.render(px)
            val img = java.awt.image.BufferedImage(d.width, d.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
            img.setRGB(0, 0, d.width, d.height, px, 0, d.width)
            javax.imageio.ImageIO.write(img, "png", File(path))
            System.err.println("[rvemu] saved ${d.width}x${d.height} screenshot to $path")
        }
    }
    System.out.flush()
    val secs = (System.nanoTime() - start) / 1e9
    if (stats) {
        System.err.println("\n[rvemu] %d instructions in %.2fs (%.1f MIPS)".format(m.instructionCount, secs, m.instructionCount / secs / 1e6))
    }
    when (m.state) {
        MachineState.HALTED -> {
            System.err.println("[rvemu] ${m.haltReason}")
            exitProcess(m.exitCode ?: 1)
        }
        else -> {
            System.err.println("[rvemu] stopped at pc=0x%x after %d instructions".format(m.cpu.pc, m.instructionCount))
            exitProcess(3)
        }
    }
}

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
            "-h", "--help" -> { println(USAGE); return }
            else -> if (a.startsWith("-")) { System.err.println("Unknown option $a"); exitProcess(2) } else program = a
        }
        i++
    }
    if (program == null && bios == null && dumpDtb == null) { println(USAGE); exitProcess(2) }

    val config = MachineConfig(
        ramSizeMb = ram,
        bootMode = if (sbi) BootMode.SUPERVISOR_SBI else BootMode.MACHINE,
        emulateSyscalls = syscalls,
        timeMode = if (deterministic) TimeMode.INSTRUCTIONS else TimeMode.REALTIME,
        bootArgs = append,
    )
    val m = Machine(config)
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
    } else {
        m.runBlocking(maxInstr, timeout)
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

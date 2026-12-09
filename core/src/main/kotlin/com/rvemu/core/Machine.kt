package com.rvemu.core

import com.rvemu.core.hw.EStr
import com.rvemu.core.hw.HwError
import com.rvemu.core.hw.HwHost
import com.rvemu.core.hw.HwModule
import com.rvemu.core.hw.ModuleDef
import com.rvemu.core.hw.Placement

import java.util.concurrent.locks.LockSupport

enum class BootMode {
    /** Reset in M-mode at the boot ROM, which jumps to the program/firmware (like QEMU virt). */
    MACHINE,

    /** Built-in SBI firmware: the kernel starts directly in S-mode with SBI calls handled by the emulator. */
    SUPERVISOR_SBI,
}

enum class TimeMode {
    /** mtime follows the wall clock (10 MHz) while the machine is running. */
    REALTIME,

    /** mtime advances by one tick per 10 instructions: fully deterministic. */
    INSTRUCTIONS,
}

data class MachineConfig(
    val ramSizeMb: Int = 128,
    val bootMode: BootMode = BootMode.MACHINE,
    /** Emulate Linux-style syscalls (write/read/exit) for ECALLs that have no trap handler. */
    val emulateSyscalls: Boolean = true,
    /** Halt (instead of jumping to address 0) when a trap occurs and no trap vector is set. */
    val haltOnUnhandledTrap: Boolean = true,
    /** EBREAK with no trap handler installed pauses the machine like a breakpoint. */
    val ebreakPauses: Boolean = true,
    val timeMode: TimeMode = TimeMode.REALTIME,
    val bootArgs: String = "console=ttyS0 earlycon",
)

enum class MachineState { STOPPED, RUNNING, PAUSED, HALTED }

/** A RISC-V "virt"-style machine: one RV64GC hart, CLINT, PLIC, 16550 UART, virtio-blk, syscon. */
class Machine(val config: MachineConfig = MachineConfig()) : AutoCloseable {
    companion object {
        const val BOOTROM_BASE = 0x1000L
        const val SYSCON_BASE = 0x100000L
        const val CLINT_BASE = 0x2000000L
        const val PLIC_BASE = 0xC000000L
        const val UART_BASE = 0x10000000L
        const val VIRTIO_BASE = 0x10001000L
        const val RAM_BASE = 0x80000000L
        const val KERNEL_OFFSET_WITH_FIRMWARE = 0x200000L
        const val UART_IRQ = 10
        const val VIRTIO_IRQ = 1
        const val TIMEBASE_HZ = 10_000_000L
        /** Hardware modules: register windows, memory regions and interrupt lines are assigned from here. */
        const val MODULE_REG_BASE = 0x10010000L
        const val MODULE_REG_END = 0x10100000L
        const val MODULE_MEM_BASE = 0x30000000L
        const val MODULE_MEM_END = 0x40000000L
        const val MODULE_IRQ_BASE = 32
        const val ISA_STRING = "rv64imafdc_zicntr_zicsr_zifencei_sstc_svadu"
    }

    interface Listener {
        fun onOutput(b: Int) {}
        fun onStateChanged(state: MachineState, reason: String?) {}
        /** A message from a hardware module (its log(...) calls and script errors). */
        fun onDeviceLog(module: String, message: String) {}
    }

    class Image(val name: String, val bytes: ByteArray, val loadAddr: Long?, val isElf: Boolean, val entry: Long? = null)

    val ram = Ram(RAM_BASE, config.ramSizeMb * 1024 * 1024)
    val bus = Bus(ram)
    val cpu = Cpu(bus)
    val clint = Clint(cpu)
    val plic = Plic(cpu)
    val uart = Uart(plic, UART_IRQ)
    val virtio = VirtioBlock(bus, plic, VIRTIO_IRQ)
    val syscon = SysCon { ev, code -> onSyscon(ev, code) }
    private val bootRom = Rom("bootrom", ByteArray(0x100))

    var listener: Listener? = null

    // =====================================================================
    // Pluggable hardware modules (.rvd)
    // =====================================================================

    /** Attached hardware modules, in attach order (which decides their addresses). */
    val modules: List<HwModule> get() = moduleList
    private val moduleList = ArrayList<HwModule>()

    private val moduleHost = object : HwHost {
        override fun nowNs(): Long = clint.mtime * (1_000_000_000L / TIMEBASE_HZ)
        override fun setIrq(line: Int, level: Boolean) = plic.setSource(line, level)
        override fun busRead(addr: Long, width: Int): Long = try { bus.read(addr, width) } catch (e: BusFault) { 0L }
        override fun busWrite(addr: Long, width: Int, value: Long) {
            try { bus.write(addr, width, value) } catch (e: BusFault) {}
        }
        override fun log(module: String, message: String) { listener?.onDeviceLog(module, message) }
        override fun wake() { synchronized(lock) { lock.notifyAll() } }
    }

    /**
     * Plug in a hardware module. Registers, memories and interrupts are assigned automatically
     * (see [MODULE_REG_BASE], [MODULE_MEM_BASE], [MODULE_IRQ_BASE]); the device tree is rebuilt
     * on the next [reset]. Throws [HwError] if the module is invalid or does not fit.
     */
    fun attachModule(def: ModuleDef, instanceName: String? = null, params: Map<String, Long> = emptyMap()): HwModule {
        val base = instanceName ?: def.name.lowercase().replace(Regex("[^a-z0-9]+"), "_")
        var name = base
        var n = 1
        while (moduleList.any { it.instanceName == name }) name = "$base${n++}"
        val m = HwModule(def, name, params, moduleHost)
        moduleList += m
        try {
            layoutModules()
        } catch (e: HwError) {
            moduleList.remove(m); layoutModules(); throw e
        }
        m.reset()
        return m
    }

    fun detachModule(m: HwModule) {
        if (moduleList.remove(m)) {
            m.window?.let { bus.unmap(it) }
            m.memories.forEach { bus.unmap(it) }
            layoutModules()
        }
    }

    fun detachAllModules() = moduleList.toList().forEach { detachModule(it) }

    private fun layoutModules() {
        for (m in moduleList) {
            m.window?.let { bus.unmap(it) }
            m.memories.forEach { bus.unmap(it) }
        }
        var regNext = MODULE_REG_BASE
        var memNext = MODULE_MEM_BASE
        var irqNext = MODULE_IRQ_BASE
        for (m in moduleList) {
            var base = 0L
            m.window?.let { w ->
                val align = maxOf(0x1000L, java.lang.Long.highestOneBit(w.size - 1) shl 1).coerceAtLeast(0x1000L)
                base = (regNext + align - 1) and (align - 1).inv()
                regNext = base + w.size
                if (regNext > MODULE_REG_END) throw HwError(0, "not enough register space for module ${m.instanceName}")
                bus.map(base, w)
            }
            val memBases = m.memories.map { r ->
                val b = (memNext + 0xFFFF) and 0xFFFFL.inv()
                memNext = b + r.size
                if (memNext > MODULE_MEM_END) throw HwError(0, "not enough memory space for module ${m.instanceName}")
                bus.map(b, r)
                b
            }
            val irqs = m.irqNames.map {
                if (irqNext >= plic.numSources) throw HwError(0, "no free interrupt lines for module ${m.instanceName}")
                irqNext++
            }
            m.placement = Placement(base, memBases, irqs)
        }
    }

    // Loaded images
    var program: Image? = null
        private set
    var firmware: Image? = null
        private set
    var initrd: ByteArray? = null

    /** Symbol table from the last loaded ELF/assembly: name -> address. */
    val symbols = HashMap<String, Long>()
    private val userSymbols = HashMap<String, Long>()
    private var haltReasonPending: String? = null
    private var sortedSymbols: List<Pair<Long, String>> = emptyList()
    private var tohostAddr = -1L

    var entryPoint = RAM_BASE
        private set
    var dtbAddr = 0L
        private set
    var dtb = ByteArray(0)
        private set

    @Volatile
    var state = MachineState.STOPPED
        private set
    var haltReason: String? = null
        private set
    var exitCode: Int? = null
        private set

    val breakpoints: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Instructions executed since reset. */
    val instructionCount get() = cpu.instret

    private var thread: Thread? = null
    private val lock = Object()
    @Volatile private var pauseRequested = false
    @Volatile private var waitingForInput = false
    private var lastNanos = 0L
    private var nsRemainder = 0L

    init {
        bus.map(BOOTROM_BASE, bootRom)
        bus.map(SYSCON_BASE, syscon)
        bus.map(CLINT_BASE, clint)
        bus.map(PLIC_BASE, plic)
        bus.map(UART_BASE, uart)
        bus.map(VIRTIO_BASE, virtio)
        uart.onOutput = { b -> listener?.onOutput(b) }
        cpu.timeSource = { clint.mtime }
        cpu.ecallHandler = { c -> handleEcall(c) }
        cpu.ebreakHandler = { c ->
            if (config.ebreakPauses && c.mtvec == 0L && c.priv == Cpu.PRIV_M) {
                pauseRequested = true; c.stopRequested = true
                haltReasonPending = "ebreak at 0x%x".format(c.pc)
                true
            } else false
        }
        cpu.unhandledTrapListener = { cause, epc, tval ->
            if (config.haltOnUnhandledTrap) {
                halt(
                    "Unhandled trap: ${Csr.causeName(cause)} at pc=0x%x (tval=0x%x)%s".format(
                        epc, tval, symbolize(epc)?.let { " in $it" } ?: "",
                    ),
                    null,
                )
            }
        }
        reset()
    }

    // =====================================================================
    // Loading
    // =====================================================================

    /** Load a program/kernel. ELF files are loaded at their physical addresses; raw binaries at [loadAddr]. */
    fun loadProgram(bytes: ByteArray, name: String = "program", loadAddr: Long? = null, entry: Long? = null) {
        val isElf = ElfFile.isElf(bytes)
        if (isElf) ElfFile(bytes) // validate early
        program = Image(name, bytes, loadAddr, isElf, entry)
        userSymbols.clear()
        reset()
    }

    fun loadFirmware(bytes: ByteArray?, name: String = "firmware") {
        firmware = bytes?.let { Image(name, it, RAM_BASE, ElfFile.isElf(it)) }
        reset()
    }

    /** Add symbols (e.g. from the assembler) for the debugger. They persist across resets. */
    fun addSymbols(map: Map<String, Long>) {
        userSymbols.putAll(map)
        symbols.putAll(map)
        sortedSymbols = symbols.entries.map { it.value to it.key }.sortedBy { it.first }
        tohostAddr = symbols["tohost"] ?: -1L
    }

    fun setDisk(backend: BlockBackend?) {
        virtio.backend?.close()
        virtio.backend = backend
    }

    private fun defaultProgramAddress(): Long =
        if (firmware != null || config.bootMode == BootMode.SUPERVISOR_SBI) RAM_BASE + KERNEL_OFFSET_WITH_FIRMWARE
        else RAM_BASE

    private fun loadImage(img: Image, defaultAddr: Long): Long {
        if (img.isElf) {
            val elf = ElfFile(img.bytes)
            elf.load(bus)
            for (s in elf.symbols) if (s.value != 0L) symbols[s.name] = s.value
            return elf.physicalEntry
        }
        val addr = img.loadAddr ?: defaultAddr
        bus.loadBytes(addr, img.bytes)
        return img.entry ?: addr
    }

    // =====================================================================
    // Reset
    // =====================================================================

    fun reset() {
        val wasRunning = state == MachineState.RUNNING
        if (wasRunning) pause()
        ram.clear()
        bus.reset()
        for (m in moduleList) m.reset()
        symbols.clear()
        haltReason = null
        exitCode = null
        haltReasonPending = null
        clint.timerToSupervisor = config.bootMode == BootMode.SUPERVISOR_SBI && firmware == null

        var progEntry = defaultProgramAddress()
        var progEnd = RAM_BASE
        program?.let {
            progEntry = loadImage(it, defaultProgramAddress())
            progEnd = if (it.isElf) ElfFile(it.bytes).highestAddress else (it.loadAddr ?: defaultProgramAddress()) + it.bytes.size
        }
        var fwEntry = 0L
        firmware?.let { fwEntry = loadImage(it, RAM_BASE) }
        symbols.putAll(userSymbols)
        addSymbols(emptyMap())

        // initrd goes after the kernel (2 MiB aligned)
        var initrdStart = 0L
        var initrdEnd = 0L
        initrd?.let { rd ->
            initrdStart = (maxOf(progEnd, RAM_BASE + 0x4000000L) + 0x1FFFFF) and 0x1FFFFFL.inv()
            initrdEnd = initrdStart + rd.size
            if (ram.contains(initrdStart, rd.size)) bus.loadBytes(initrdStart, rd) else {
                initrdStart = 0; initrdEnd = 0
            }
        }

        // Device tree at the top of RAM
        dtb = buildDtb(initrdStart, initrdEnd)
        dtbAddr = (ram.end - dtb.size - 0x1000) and 0xFFFL.inv()
        bus.loadBytes(dtbAddr, dtb)

        entryPoint = if (firmware != null) fwEntry else progEntry
        bootRom.bytes = buildBootRom(entryPoint, dtbAddr)

        cpu.reset(BOOTROM_BASE)
        cpu.hartId = 0
        clint.mtime = 0
        // Convenience (not architectural): give directly-booted programs a usable stack just
        // below the device tree, so small assembly programs can call functions right away.
        if (firmware == null) cpu.x[2] = dtbAddr
        if (config.bootMode == BootMode.SUPERVISOR_SBI && firmware == null) {
            // Built-in SBI: enter the kernel in S-mode directly, as OpenSBI would.
            cpu.pc = progEntry
            cpu.x[10] = 0
            cpu.x[11] = dtbAddr
            cpu.medeleg = 0xB1FFL // everything except ecall from S/M and non-existent causes
            cpu.mideleg = 0x222L
            cpu.mcounteren = 7
            cpu.debugWriteCsr(Csr.MENVCFG, Csr.MENVCFG_STCE)
            cpu.setPrivilege(Cpu.PRIV_S)
        }
        clint.update()
        state = MachineState.STOPPED
        listener?.onStateChanged(state, null)
    }

    private fun buildBootRom(entry: Long, dtbAddr: Long): ByteArray {
        val words = intArrayOf(
            Encode.u(0x17, 5, 0), // auipc t0, 0
            Encode.i(0x73, 10, 2, 0, Csr.MHARTID), // csrr a0, mhartid
            Encode.i(0x03, 11, 3, 5, 0x20), // ld a1, 32(t0)
            Encode.i(0x03, 5, 3, 5, 0x18), // ld t0, 24(t0)
            Encode.i(0x67, 0, 0, 5, 0), // jr t0
            Encode.i(0x13, 0, 0, 0, 0), // nop
        )
        val b = ByteArray(0x100)
        words.forEachIndexed { i, w -> for (k in 0 until 4) b[i * 4 + k] = (w ushr (8 * k)).toByte() }
        for (k in 0 until 8) b[0x18 + k] = (entry ushr (8 * k)).toByte()
        for (k in 0 until 8) b[0x20 + k] = (dtbAddr ushr (8 * k)).toByte()
        return b
    }

    private fun moduleNode(soc: FdtBuilder.Node, m: HwModule) {
        val p = m.placement ?: return
        val unit = if (m.window != null) p.base else p.memBases.firstOrNull() ?: return
        soc.node("${m.instanceName.replace('_', '-')}@${java.lang.Long.toHexString(unit)}") {
            str("compatible", *m.def.compatible.toTypedArray())
            val reg = ArrayList<Long>()
            val names = ArrayList<String>()
            m.window?.let { reg += p.base; reg += it.size; names += "regs" }
            m.memories.forEachIndexed { i, r -> reg += p.memBases[i]; reg += r.size; names += m.def.memories[i].name }
            u64("reg", *reg.toLongArray())
            str("reg-names", *names.toTypedArray())
            if (p.irqs.isNotEmpty()) {
                u32("interrupts", *p.irqs.map { it.toLong() }.toLongArray())
                u32("interrupt-parent", 2)
            }
            for (d in m.def.dtProps) {
                val strs = d.values.filterIsInstance<EStr>()
                if (strs.size == d.values.size) str(d.name, *strs.map { it.s }.toTypedArray())
                else u32(d.name, *d.values.map { v -> m.evalConst(v) }.toLongArray())
            }
        }
    }

    fun buildDtb(initrdStart: Long = 0, initrdEnd: Long = 0): ByteArray {
        val fdt = FdtBuilder()
        fdt.root.apply {
            u32("#address-cells", 2)
            u32("#size-cells", 2)
            str("compatible", "riscv-virtio")
            str("model", "rvemu,virt")
            node("chosen") {
                str("bootargs", config.bootArgs)
                str("stdout-path", "/soc/serial@10000000")
                if (initrdEnd > initrdStart) {
                    u64("linux,initrd-start", initrdStart)
                    u64("linux,initrd-end", initrdEnd)
                }
            }
            node("memory@80000000") {
                str("device_type", "memory")
                u64("reg", RAM_BASE, ram.size)
            }
            node("cpus") {
                u32("#address-cells", 1)
                u32("#size-cells", 0)
                u32("timebase-frequency", TIMEBASE_HZ)
                node("cpu@0") {
                    str("device_type", "cpu")
                    u32("reg", 0)
                    str("status", "okay")
                    str("compatible", "riscv")
                    str("riscv,isa", ISA_STRING)
                    str("riscv,isa-base", "rv64i")
                    str("riscv,isa-extensions", "i", "m", "a", "f", "d", "c", "zicntr", "zicsr", "zifencei", "sstc", "svadu")
                    str("mmu-type", "riscv,sv48")
                    node("interrupt-controller") {
                        u32("#interrupt-cells", 1)
                        prop("interrupt-controller")
                        str("compatible", "riscv,cpu-intc")
                        u32("phandle", 1)
                    }
                }
                node("cpu-map") {
                    node("cluster0") { node("core0") { u32("cpu", 1) } }
                }
            }
            node("soc") {
                u32("#address-cells", 2)
                u32("#size-cells", 2)
                str("compatible", "simple-bus")
                prop("ranges")
                node("clint@2000000") {
                    str("compatible", "sifive,clint0", "riscv,clint0")
                    u64("reg", CLINT_BASE, 0x10000)
                    u32("interrupts-extended", 1, 3, 1, 7)
                }
                node("plic@c000000") {
                    str("compatible", "sifive,plic-1.0.0", "riscv,plic0")
                    u64("reg", PLIC_BASE, 0x600000)
                    u32("#interrupt-cells", 1)
                    u32("#address-cells", 0)
                    prop("interrupt-controller")
                    u32("interrupts-extended", 1, 11, 1, 9)
                    u32("riscv,ndev", 63)
                    u32("phandle", 2)
                }
                node("serial@10000000") {
                    str("compatible", "ns16550a")
                    u64("reg", UART_BASE, 0x100)
                    u32("clock-frequency", 3686400)
                    u32("interrupts", UART_IRQ.toLong())
                    u32("interrupt-parent", 2)
                }
                node("virtio_mmio@10001000") {
                    str("compatible", "virtio,mmio")
                    u64("reg", VIRTIO_BASE, 0x1000)
                    u32("interrupts", VIRTIO_IRQ.toLong())
                    u32("interrupt-parent", 2)
                }
                for (m in moduleList) moduleNode(this, m)
                node("test@100000") {
                    str("compatible", "sifive,test1", "sifive,test0", "syscon")
                    u64("reg", SYSCON_BASE, 0x1000)
                    u32("phandle", 3)
                }
            }
            node("poweroff") {
                str("compatible", "syscon-poweroff")
                u32("regmap", 3); u32("offset", 0); u32("value", 0x5555)
            }
            node("reboot") {
                str("compatible", "syscon-reboot")
                u32("regmap", 3); u32("offset", 0); u32("value", 0x7777)
            }
        }
        return fdt.build()
    }

    // =====================================================================
    // Execution control
    // =====================================================================

    private fun onSyscon(ev: Int, code: Int) {
        when (ev) {
            SysCon.POWEROFF -> halt("Power off (exit code $code)", code)
            SysCon.FAIL -> halt("Test failure (code $code)", if (code == 0) 1 else code)
            SysCon.RESET -> {
                rebootRequested = true; cpu.stopRequested = true
            }
        }
    }

    @Volatile private var rebootRequested = false

    fun halt(reason: String, code: Int?) {
        haltReason = reason
        exitCode = code
        state = MachineState.HALTED
        cpu.stopRequested = true
    }

    /** Advance mtime according to the configured time mode. */
    private fun advanceTime(executed: Int) {
        if (config.timeMode == TimeMode.INSTRUCTIONS) {
            nsRemainder += executed
            clint.mtime += nsRemainder / 10
            nsRemainder %= 10
        } else {
            val now = System.nanoTime()
            val delta = now - lastNanos + nsRemainder
            lastNanos = now
            clint.mtime += delta / 100
            nsRemainder = delta % 100
        }
        clint.update()
        cpu.updateSstc(clint.mtime)
    }

    private fun checkToHost(): Boolean {
        if (tohostAddr < 0) return false
        val v = try {
            bus.read(tohostAddr, 8)
        } catch (e: BusFault) {
            return false
        }
        if (v == 0L) return false
        val dev = (v ushr 56).toInt()
        val cmd = ((v ushr 48) and 0xFF).toInt()
        if (dev == 1 && cmd == 1) {
            // HTIF console putchar
            listener?.onOutput((v and 0xFF).toInt())
            bus.write(tohostAddr, 8, 0)
            symbols["fromhost"]?.let { bus.write(it, 8, (1L shl 56) or (1L shl 48)) }
            return false
        }
        if (dev != 0 || cmd != 0) {
            bus.write(tohostAddr, 8, 0)
            return false
        }
        if (v == 1L) halt("PASS (tohost=1)", 0)
        else if (v and 1L == 1L) halt("FAIL: test ${v ushr 1}", (v ushr 1).toInt())
        else {
            // Proxy-kernel style syscall via magic memory: [which, a0, a1, a2]
            try {
                val which = bus.read(v, 8)
                if (which == 64L) {
                    val buf = bus.read(v + 16, 8)
                    val len = bus.read(v + 24, 8)
                    for (i in 0 until len) listener?.onOutput(bus.read(buf + i, 1).toInt())
                    bus.write(v, 8, len)
                } else if (which == 93L) {
                    val c = bus.read(v + 8, 8).toInt()
                    halt(if (c == 0) "PASS" else "Exit code $c", c)
                }
            } catch (e: BusFault) {
            }
            bus.write(tohostAddr, 8, 0)
            symbols["fromhost"]?.let { bus.write(it, 8, 1) }
            return false
        }
        return true
    }

    /**
     * Run synchronously on the calling thread until the machine halts/pauses or [maxInstructions]
     * have been executed. Returns the number of instructions executed.
     */
    fun runBlocking(maxInstructions: Long = Long.MAX_VALUE, wallTimeoutMs: Long = Long.MAX_VALUE): Long {
        if (state == MachineState.HALTED) return 0
        state = MachineState.RUNNING
        val start = System.currentTimeMillis()
        lastNanos = System.nanoTime()
        var total = 0L
        var first = true
        pauseRequested = false
        while (state == MachineState.RUNNING && total < maxInstructions) {
            val batch = minOf(4096L, maxInstructions - total).toInt()
            val n = runBatch(batch, first)
            first = false
            total += n
            if (pauseRequested) {
                state = MachineState.PAUSED; break
            }
            if (n == 0 || cpu.waitingForInterrupt || waitingForInput) idle()
            if (System.currentTimeMillis() - start > wallTimeoutMs) {
                state = MachineState.PAUSED; break
            }
        }
        if (state == MachineState.RUNNING) state = MachineState.PAUSED
        return total
    }

    private fun runBatch(batch: Int, skipBreakpointAtStart: Boolean): Int {
        cpu.stopRequested = false
        var n: Int
        if (breakpoints.isEmpty()) {
            n = cpu.run(batch)
        } else {
            n = 0
            while (n < batch) {
                if (!(skipBreakpointAtStart && n == 0) && breakpoints.contains(cpu.pc)) {
                    pauseRequested = true
                    haltReasonPending = "breakpoint at 0x%x".format(cpu.pc)
                    break
                }
                val k = cpu.run(1)
                if (k == 0) break
                n += k
                if (cpu.stopRequested) break
            }
        }
        if (cpu.stopRequested && state == MachineState.RUNNING && !pauseRequested && !rebootRequested) {
            // ECALL retry (waiting for input) or a stop request from outside
            if (!uart.hasInput()) waitingForInput = true
        }
        advanceTime(n)
        tickDevices()
        if (checkToHost()) Unit
        if (rebootRequested) {
            rebootRequested = false
            val l = listener
            reset()
            listener = l
            state = MachineState.RUNNING
        }
        return n
    }

    private fun tickDevices() {
        bus.tick()
        for (m in moduleList) m.tick()
    }

    /** Earliest pending timer compare value (mtimecmp or Sstc stimecmp), or -1 if none. */
    private fun nextTimerEvent(): Long {
        var n = clint.mtimecmp
        if ((cpu.menvcfg and Csr.MENVCFG_STCE) != 0L && java.lang.Long.compareUnsigned(cpu.stimecmp, n) < 0) n = cpu.stimecmp
        val nsPerTick = 1_000_000_000L / TIMEBASE_HZ
        for (m in moduleList) {
            val d = m.nextDeadlineNs()
            if (d >= 0) {
                val t = (d + nsPerTick - 1) / nsPerTick
                if (java.lang.Long.compareUnsigned(t, n) < 0) n = t
            }
        }
        return n
    }

    /** Called when the hart is idle (WFI or waiting for console input). */
    private fun idle() {
        if (waitingForInput) {
            if (uart.hasInput()) {
                waitingForInput = false; return
            }
            if (config.timeMode == TimeMode.INSTRUCTIONS && thread == null) {
                // Nothing will ever arrive in a synchronous run without input.
                waitingForInput = false
                pauseRequested = true
                return
            }
            synchronized(lock) { lock.wait(5) }
            return
        }
        if (!cpu.waitingForInterrupt) return
        if (config.timeMode == TimeMode.INSTRUCTIONS) {
            // Fast-forward to the next timer event.
            if (!cpu.wakeupPending()) {
                val next = nextTimerEvent()
                if (next != -1L && java.lang.Long.compareUnsigned(next, clint.mtime) > 0) {
                    clint.mtime = next
                    clint.update()
                    cpu.updateSstc(clint.mtime)
                } else if (!uart.hasInput()) {
                    for (m in moduleList) m.tick()
                    if (cpu.wakeupPending()) return
                    if (thread == null) {
                        if (moduleList.any { it.acceptsInput }) {
                            // A user may still press a button / touch the screen: stop this run instead.
                            pauseRequested = true; cpu.stopRequested = true
                        } else halt("Hart is waiting for an interrupt that can never arrive (WFI)", null)
                    } else synchronized(lock) { lock.wait(5) }
                }
            }
            return
        }
        // Real time: sleep until the timer is due (max 5 ms) or input arrives.
        val next = nextTimerEvent()
        val ticks = next - clint.mtime
        val sleepNs = if (next == -1L || ticks <= 0) 5_000_000L else minOf(ticks * 100, 5_000_000L)
        if (sleepNs > 50_000) synchronized(lock) { lock.wait(sleepNs / 1_000_000, (sleepNs % 1_000_000).toInt()) }
        advanceTime(0)
        tickDevices()
    }

    /** Push console input (from a terminal) into the UART. */
    fun sendInput(bytes: ByteArray) {
        uart.receive(bytes)
        synchronized(lock) { lock.notifyAll() }
    }

    fun sendInput(text: String) = sendInput(text.toByteArray())

    /** Start running on a background thread. */
    fun start() {
        if (state == MachineState.RUNNING || state == MachineState.HALTED) return
        val t = Thread({
            runBlocking()
            val reason = haltReasonPending ?: haltReason
            haltReasonPending = null
            listener?.onStateChanged(state, reason)
            thread = null
        }, "rv-hart0")
        thread = t
        state = MachineState.RUNNING
        listener?.onStateChanged(state, null)
        t.start()
    }

    /** Pause a machine started with [start] and wait for the thread to stop. */
    fun pause() {
        val t = thread ?: return
        pauseRequested = true
        cpu.stopRequested = true
        synchronized(lock) { lock.notifyAll() }
        t.join(2000)
    }

    /** Execute a single instruction (debugger). */
    fun stepInstruction() {
        if (state == MachineState.RUNNING || state == MachineState.HALTED) return
        cpu.stopRequested = false
        cpu.step()
        advanceTime(1)
        tickDevices()
        checkToHost()
        if (state != MachineState.HALTED) state = MachineState.PAUSED
        listener?.onStateChanged(state, haltReason)
    }

    /** Step over calls: if the instruction at pc is a call, run until the return address. */
    fun stepOver() {
        val inst = readInstruction(cpu.pc)
        val len = if (inst != null && inst and 3 != 3) 2 else 4
        val isCall = inst != null && run {
            val full = if (len == 2) Compressed.expand(inst) else inst
            val op = full and 0x7F
            val rd = (full ushr 7) and 31
            (op == 0x6F || op == 0x67) && rd == 1
        }
        if (!isCall) {
            stepInstruction(); return
        }
        val target = cpu.pc + len
        val added = breakpoints.add(target)
        state = MachineState.PAUSED
        runBlocking(maxInstructions = 50_000_000L, wallTimeoutMs = 5000)
        if (added) breakpoints.remove(target)
        haltReasonPending = null
        listener?.onStateChanged(state, haltReason)
    }

    override fun close() {
        pause()
        virtio.backend?.close()
    }

    // =====================================================================
    // ECALL handling: built-in SBI and syscall emulation
    // =====================================================================

    private fun handleEcall(c: Cpu): Int {
        if (c.priv == Cpu.PRIV_S && config.bootMode == BootMode.SUPERVISOR_SBI && firmware == null) {
            return handleSbi(c)
        }
        val goesToM = c.priv == Cpu.PRIV_M || ((c.medeleg ushr (8 + c.priv)) and 1L) == 0L
        if (config.emulateSyscalls && goesToM && c.mtvec == 0L) return handleSyscall(c)
        return Cpu.ECALL_NOT_HANDLED
    }

    private fun handleSyscall(c: Cpu): Int {
        val a0 = c.x[10]
        val a1 = c.x[11]
        val a2 = c.x[12]
        val ret: Long = when (c.x[17]) {
            63L -> { // read(fd, buf, count)
                if (a0 != 0L) -9L else {
                    if (!uart.hasInput()) return Cpu.ECALL_RETRY
                    var n = 0L
                    while (n < a2 && uart.hasInput()) {
                        val b = uart.read(0, 1)
                        c.store(a1 + n, 1, b)
                        n++
                        if (b == 10L) break
                    }
                    n
                }
            }
            64L -> { // write(fd, buf, count)
                if (a0 != 1L && a0 != 2L) -9L else {
                    for (i in 0 until a2) listener?.onOutput(c.load(a1 + i, 1).toInt())
                    a2
                }
            }
            93L, 94L -> { // exit / exit_group
                halt("Program exited with code ${a0.toInt()}", a0.toInt())
                return Cpu.ECALL_HANDLED
            }
            57L -> 0L // close
            214L -> a0 // brk: report no change
            else -> -38L // ENOSYS
        }
        c.x[10] = ret
        return Cpu.ECALL_HANDLED
    }

    private val SBI_SUCCESS = 0L
    private val SBI_ERR_NOT_SUPPORTED = -2L
    private val SBI_ERR_INVALID_PARAM = -3L
    private val SBI_ERR_ALREADY_AVAILABLE = -6L

    private fun sbiSetTimer(t: Long) {
        clint.mtimecmp = t
        clint.update()
    }

    private fun handleSbi(c: Cpu): Int {
        val eid = c.x[17]
        val fid = c.x[16]
        val a0 = c.x[10]
        val a1 = c.x[11]
        val a2 = c.x[12]
        var err = SBI_SUCCESS
        var value = 0L
        when (eid) {
            0x00L -> { sbiSetTimer(a0); c.x[10] = 0; return Cpu.ECALL_HANDLED }
            0x01L -> { listener?.onOutput(a0.toInt() and 0xFF); c.x[10] = 0; return Cpu.ECALL_HANDLED }
            0x02L -> {
                c.x[10] = if (uart.hasInput()) uart.read(0, 1) else -1L
                return Cpu.ECALL_HANDLED
            }
            0x03L -> { c.debugWriteCsr(Csr.MIP, c.mip and (1L shl 1).inv()); c.x[10] = 0; return Cpu.ECALL_HANDLED }
            0x04L -> { c.debugWriteCsr(Csr.MIP, c.mip or (1L shl 1)); c.x[10] = 0; return Cpu.ECALL_HANDLED }
            0x05L, 0x06L, 0x07L -> { c.flushTlb(); c.x[10] = 0; return Cpu.ECALL_HANDLED }
            0x08L -> { halt("SBI shutdown", 0); return Cpu.ECALL_HANDLED }
            0x10L -> when (fid) { // BASE
                0L -> value = 0x02000000L // spec v2.0
                1L -> value = 0x52564555L // impl id "RVEU"
                2L -> value = 1L
                3L -> value = if (a0 in listOf(0x10L, 0x54494D45L, 0x735049L, 0x52464E43L, 0x48534DL, 0x53525354L, 0x4442434EL) || a0 in 0L..8L) 1L else 0L
                4L, 5L, 6L -> value = 0L
                else -> err = SBI_ERR_NOT_SUPPORTED
            }
            0x54494D45L -> if (fid == 0L) sbiSetTimer(a0) else err = SBI_ERR_NOT_SUPPORTED // TIME
            0x735049L -> if (fid == 0L) { // IPI
                val mask = a0
                val base = a1
                if (base == -1L || (base == 0L && mask and 1L != 0L)) c.debugWriteCsr(Csr.MIP, c.mip or (1L shl 1))
            } else err = SBI_ERR_NOT_SUPPORTED
            0x52464E43L -> c.flushTlb() // RFENCE
            0x48534DL -> when (fid) { // HSM
                0L -> err = SBI_ERR_ALREADY_AVAILABLE
                2L -> if (a0 == 0L) value = 0 else err = SBI_ERR_INVALID_PARAM
                else -> err = SBI_ERR_NOT_SUPPORTED
            }
            0x53525354L -> if (fid == 0L) { // SRST
                when (a0) {
                    0L -> halt("SBI system shutdown (reason $a1)", if (a1 == 0L) 0 else 1)
                    1L, 2L -> { rebootRequested = true; c.stopRequested = true }
                    else -> err = SBI_ERR_INVALID_PARAM
                }
            } else err = SBI_ERR_NOT_SUPPORTED
            0x4442434EL -> when (fid) { // DBCN
                0L -> {
                    for (i in 0 until a0) listener?.onOutput(bus.read(a1 + i, 1).toInt())
                    value = a0
                }
                1L -> {
                    var n = 0L
                    while (n < a0 && uart.hasInput()) {
                        bus.write(a1 + n, 1, uart.read(0, 1)); n++
                    }
                    value = n
                }
                2L -> listener?.onOutput(a0.toInt() and 0xFF)
                else -> err = SBI_ERR_NOT_SUPPORTED
            }
            else -> err = SBI_ERR_NOT_SUPPORTED
        }
        c.x[10] = err
        c.x[11] = value
        return Cpu.ECALL_HANDLED
    }

    // =====================================================================
    // Debugger helpers
    // =====================================================================

    /** Read the instruction at a virtual address (through the MMU if active), or null. */
    fun readInstruction(vaddr: Long): Int? = try {
        val pa = cpu.translate(vaddr, Cpu.ACCESS_FETCH)
        val lo = bus.read(pa, 2).toInt()
        if (lo and 3 != 3) lo else {
            val pa2 = cpu.translate(vaddr + 2, Cpu.ACCESS_FETCH)
            lo or (bus.read(pa2, 2).toInt() shl 16)
        }
    } catch (e: Exception) {
        null
    }

    /** Read memory for display: virtual addresses translated with data permissions. */
    fun readMemory(vaddr: Long, length: Int, virtual: Boolean = true): ByteArray? = try {
        ByteArray(length) {
            val a = vaddr + it
            val pa = if (virtual) cpu.translate(a, Cpu.ACCESS_LOAD) else a
            (bus.peek8(pa) ?: throw BusFault(pa)).toByte()
        }
    } catch (e: Exception) {
        null
    }

    fun writeMemory(vaddr: Long, data: ByteArray, virtual: Boolean = true): Boolean = try {
        for (i in data.indices) {
            val pa = if (virtual) cpu.translate(vaddr + i, Cpu.ACCESS_LOAD) else vaddr + i
            bus.write(pa, 1, data[i].toLong())
        }
        cpu.flushTlb()
        true
    } catch (e: Exception) {
        false
    }

    /** "symbol+0x10" for an address, or null if no symbol is near. */
    fun symbolize(addr: Long): String? {
        val list = sortedSymbols
        if (list.isEmpty()) return null
        var lo = 0
        var hi = list.size - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].first <= addr) {
                best = mid; lo = mid + 1
            } else hi = mid - 1
        }
        if (best < 0) return null
        val (a, name) = list[best]
        val off = addr - a
        if (off > 0x10000) return null
        return if (off == 0L) name else "$name+0x${off.toString(16)}"
    }
}

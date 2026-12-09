package com.rvemu.core

/** Interrupt lines driven by devices into the hart. */
interface IrqLines {
    fun setLine(mipBit: Int, level: Boolean)
}

/**
 * Core-local interruptor (SiFive CLINT compatible): msip, mtimecmp, mtime.
 * mtime itself is advanced by the [Machine].
 */
class Clint(private val irq: IrqLines) : Device {
    override val name = "clint"
    override val size = 0x10000L

    @Volatile
    var mtime: Long = 0
    var mtimecmp: Long = -1L // never fires until programmed
    var msip: Int = 0

    /** When true (built-in SBI mode) the timer raises STIP instead of MTIP. */
    var timerToSupervisor = false

    override fun read(offset: Long, width: Int): Long = when {
        offset in 0L..3L -> msip.toLong()
        offset in 0x4000L..0x4007L -> sub(mtimecmp, offset - 0x4000, width)
        offset in 0xBFF8L..0xBFFFL -> sub(mtime, offset - 0xBFF8, width)
        else -> 0
    }

    private fun sub(v: Long, off: Long, width: Int): Long {
        val shifted = v ushr (8 * off.toInt())
        return if (width == 8) shifted else shifted and ((1L shl (8 * width)) - 1)
    }

    private fun merge(old: Long, off: Long, width: Int, value: Long): Long {
        if (width == 8) return value
        val shift = 8 * off.toInt()
        val mask = ((1L shl (8 * width)) - 1) shl shift
        return (old and mask.inv()) or ((value shl shift) and mask)
    }

    override fun write(offset: Long, width: Int, value: Long) {
        when {
            offset in 0L..3L -> {
                msip = (value and 1).toInt(); update()
            }
            offset in 0x4000L..0x4007L -> {
                mtimecmp = merge(mtimecmp, offset - 0x4000, width, value); update()
            }
            offset in 0xBFF8L..0xBFFFL -> {
                mtime = merge(mtime, offset - 0xBFF8, width, value); update()
            }
        }
    }

    fun timerPending(): Boolean = java.lang.Long.compareUnsigned(mtime, mtimecmp) >= 0

    fun update() {
        irq.setLine(Csr.MIP_MSIP, msip != 0)
        val t = timerPending()
        if (timerToSupervisor) {
            irq.setLine(Csr.MIP_MTIP, false)
            irq.setLine(Csr.MIP_STIP, t)
        } else {
            irq.setLine(Csr.MIP_MTIP, t)
        }
    }

    override fun tick() = update()

    override fun reset() {
        mtime = 0; mtimecmp = -1L; msip = 0; update()
    }
}

/**
 * Platform-level interrupt controller (SiFive PLIC compatible) with two contexts:
 * context 0 = hart 0 M-mode, context 1 = hart 0 S-mode (same layout as QEMU virt).
 */
class Plic(private val irq: IrqLines) : Device {
    override val name = "plic"
    override val size = 0x600000L
    val numSources = 64

    private val priority = IntArray(numSources)
    private var pending = 0L
    private var claimed = 0L
    private var levels = 0L
    private val enable = LongArray(2)
    private val threshold = IntArray(2)

    /** Called by devices to set their interrupt line level. */
    fun setSource(id: Int, level: Boolean) {
        val bit = 1L shl id
        levels = if (level) levels or bit else levels and bit.inv()
        update()
    }

    private fun update() {
        // Level-triggered gateway: a source is pending while asserted and not in service.
        pending = levels and claimed.inv()
        irq.setLine(Csr.MIP_MEIP, best(0) != 0)
        irq.setLine(Csr.MIP_SEIP, best(1) != 0)
    }

    private fun best(ctx: Int): Int {
        var bestId = 0
        var bestPrio = threshold[ctx]
        var p = pending and enable[ctx] and claimed.inv()
        while (p != 0L) {
            val id = java.lang.Long.numberOfTrailingZeros(p)
            p = p and (p - 1)
            if (id == 0) continue
            if (priority[id] > bestPrio) {
                bestPrio = priority[id]; bestId = id
            }
        }
        return bestId
    }

    override fun read(offset: Long, width: Int): Long {
        val o = offset.toInt()
        return when {
            o < 0x1000 -> priority.getOrElse(o / 4) { 0 }.toLong()
            o in 0x1000..0x1007 -> ((pending ushr ((o - 0x1000) * 8)) and 0xFFFFFFFFL)
            o in 0x2000 until 0x2000 + 0x80 * 2 -> {
                val ctx = (o - 0x2000) / 0x80
                val word = ((o - 0x2000) % 0x80) / 4
                if (word < 2) (enable[ctx] ushr (word * 32)) and 0xFFFFFFFFL else 0
            }
            o >= 0x200000 -> {
                val ctx = (o - 0x200000) / 0x1000
                val reg = (o - 0x200000) % 0x1000
                if (ctx >= 2) return 0
                when (reg) {
                    0 -> threshold[ctx].toLong()
                    4 -> {
                        val id = best(ctx)
                        if (id != 0) {
                            claimed = claimed or (1L shl id)
                            pending = pending and (1L shl id).inv()
                            update()
                        }
                        id.toLong()
                    }
                    else -> 0
                }
            }
            else -> 0
        }
    }

    override fun write(offset: Long, width: Int, value: Long) {
        val o = offset.toInt()
        val v = value and 0xFFFFFFFFL
        when {
            o < 0x1000 -> {
                val id = o / 4
                if (id in 1 until numSources) priority[id] = (v and 7).toInt()
            }
            o in 0x2000 until 0x2000 + 0x80 * 2 -> {
                val ctx = (o - 0x2000) / 0x80
                val word = ((o - 0x2000) % 0x80) / 4
                if (word < 2) {
                    val shift = word * 32
                    enable[ctx] = (enable[ctx] and (0xFFFFFFFFL shl shift).inv()) or (v shl shift)
                }
            }
            o >= 0x200000 -> {
                val ctx = (o - 0x200000) / 0x1000
                val reg = (o - 0x200000) % 0x1000
                if (ctx >= 2) return
                when (reg) {
                    0 -> threshold[ctx] = (v and 7).toInt()
                    4 -> if (v in 1 until numSources) claimed = claimed and (1L shl v.toInt()).inv()
                }
            }
        }
        update()
    }

    override fun reset() {
        priority.fill(0); pending = 0; claimed = 0; enable.fill(0); threshold.fill(0)
        update()
    }
}

/** NS16550A UART. Output is passed to [onOutput]; input is pushed with [receive]. */
class Uart(private val plic: Plic, private val irqId: Int) : Device {
    override val name = "uart"
    override val size = 0x100L

    var onOutput: (Int) -> Unit = {}
    private val rx = java.util.concurrent.ConcurrentLinkedQueue<Int>()

    private var ier = 0
    private var lcr = 0
    private var mcr = 0
    private var scr = 0
    private var fcr = 0
    private var dll = 1
    private var dlm = 0
    private var thrIpending = false

    fun receive(byte: Int) {
        rx.add(byte and 0xFF)
    }

    fun receive(bytes: ByteArray) = bytes.forEach { receive(it.toInt()) }
    fun hasInput() = rx.isNotEmpty()

    private fun iir(): Int {
        val fifo = if (fcr and 1 != 0) 0xC0 else 0
        return fifo or when {
            ier and 1 != 0 && rx.isNotEmpty() -> 0x04
            ier and 2 != 0 && thrIpending -> 0x02
            else -> 0x01
        }
    }

    private fun updateIrq() = plic.setSource(irqId, iir() and 1 == 0)

    override fun read(offset: Long, width: Int): Long {
        val dlab = lcr and 0x80 != 0
        val r = when (offset.toInt()) {
            0 -> if (dlab) dll else (rx.poll() ?: 0)
            1 -> if (dlab) dlm else ier
            2 -> {
                val v = iir()
                if (v and 0x0F == 0x02) thrIpending = false
                v
            }
            3 -> lcr
            4 -> mcr
            5 -> 0x60 or (if (rx.isNotEmpty()) 1 else 0) // THR empty + transmitter empty
            6 -> 0xB0 // DCD, DSR, CTS
            7 -> scr
            else -> 0
        }
        updateIrq()
        return r.toLong()
    }

    override fun write(offset: Long, width: Int, value: Long) {
        val v = (value and 0xFF).toInt()
        val dlab = lcr and 0x80 != 0
        when (offset.toInt()) {
            0 -> if (dlab) dll = v else {
                if (mcr and 0x10 != 0) rx.add(v) else onOutput(v) // loopback mode
                thrIpending = true
            }
            1 -> if (dlab) dlm = v else {
                if (v and 2 != 0 && ier and 2 == 0) thrIpending = true
                ier = v and 0x0F
            }
            2 -> {
                fcr = v
                if (v and 2 != 0) rx.clear()
            }
            3 -> lcr = v
            4 -> mcr = v and 0x1F
            7 -> scr = v
        }
        updateIrq()
    }

    override fun tick() = updateIrq()

    override fun reset() {
        ier = 0; lcr = 0; mcr = 0; scr = 0; fcr = 0; thrIpending = false
        updateIrq()
    }
}

/** SiFive test device / syscon: write 0x5555 to power off, 0x3333 to fail, 0x7777 to reset. */
class SysCon(private val onEvent: (Int, Int) -> Unit) : Device {
    override val name = "syscon"
    override val size = 0x1000L
    override fun read(offset: Long, width: Int) = 0L
    override fun write(offset: Long, width: Int, value: Long) {
        if (offset != 0L) return
        val code = (value and 0xFFFF).toInt()
        val arg = ((value ushr 16) and 0xFFFF).toInt()
        when (code) {
            0x5555 -> onEvent(POWEROFF, arg)
            0x3333 -> onEvent(FAIL, arg)
            0x7777 -> onEvent(RESET, 0)
        }
    }

    companion object {
        const val POWEROFF = 0
        const val FAIL = 1
        const val RESET = 2
    }
}

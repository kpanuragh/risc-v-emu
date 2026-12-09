package com.rvemu.core

import com.rvemu.core.Csr.CAUSE_FETCH_ACCESS
import com.rvemu.core.Csr.CAUSE_FETCH_PAGE_FAULT
import com.rvemu.core.Csr.CAUSE_ILLEGAL_INSTRUCTION
import com.rvemu.core.Csr.CAUSE_LOAD_ACCESS
import com.rvemu.core.Csr.CAUSE_LOAD_PAGE_FAULT
import com.rvemu.core.Csr.CAUSE_MISALIGNED_LOAD
import com.rvemu.core.Csr.CAUSE_MISALIGNED_STORE
import com.rvemu.core.Csr.CAUSE_STORE_ACCESS
import com.rvemu.core.Csr.CAUSE_STORE_PAGE_FAULT
import com.rvemu.core.Csr.MSTATUS_FS
import com.rvemu.core.Csr.MSTATUS_MIE
import com.rvemu.core.Csr.MSTATUS_MPIE
import com.rvemu.core.Csr.MSTATUS_MPP
import com.rvemu.core.Csr.MSTATUS_MPRV
import com.rvemu.core.Csr.MSTATUS_MXR
import com.rvemu.core.Csr.MSTATUS_SIE
import com.rvemu.core.Csr.MSTATUS_SPIE
import com.rvemu.core.Csr.MSTATUS_SPP
import com.rvemu.core.Csr.MSTATUS_SUM
import com.rvemu.core.Csr.MSTATUS_TSR
import com.rvemu.core.Csr.MSTATUS_TVM
import com.rvemu.core.Csr.MSTATUS_TW

/**
 * One RV64IMAFDC hart with M/S/U privilege modes and Sv39/Sv48 virtual memory.
 */
class Cpu(val bus: Bus) : IrqLines {
    companion object {
        const val PRIV_U = 0
        const val PRIV_S = 1
        const val PRIV_M = 3

        const val ACCESS_FETCH = 0
        const val ACCESS_LOAD = 1
        const val ACCESS_STORE = 2

        // RV64 I M A F D C S U
        const val MISA_VALUE = (2L shl 62) or (1L shl 0) or (1L shl 2) or (1L shl 3) or (1L shl 5) or
            (1L shl 8) or (1L shl 12) or (1L shl 18) or (1L shl 20)

        val ABI_NAMES = arrayOf(
            "zero", "ra", "sp", "gp", "tp", "t0", "t1", "t2", "s0", "s1",
            "a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7",
            "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "s10", "s11",
            "t3", "t4", "t5", "t6",
        )
        val FP_ABI_NAMES = arrayOf(
            "ft0", "ft1", "ft2", "ft3", "ft4", "ft5", "ft6", "ft7", "fs0", "fs1",
            "fa0", "fa1", "fa2", "fa3", "fa4", "fa5", "fa6", "fa7",
            "fs2", "fs3", "fs4", "fs5", "fs6", "fs7", "fs8", "fs9", "fs10", "fs11",
            "ft8", "ft9", "ft10", "ft11",
        )
        val PRIV_NAMES = arrayOf("U", "S", "?", "M")

        const val ECALL_NOT_HANDLED = 0
        const val ECALL_HANDLED = 1
        const val ECALL_RETRY = 2
    }

    // ---- Architectural state ----
    val x = LongArray(32)
    val f = LongArray(32)
    var pc = 0L
    var priv = PRIV_M
        private set
    var hartId = 0L

    internal var fflags = 0
    internal var frm = 0

    var mstatus = 0L
        private set
    var medeleg = 0L
    var mideleg = 0L
    var mie = 0L
    /** Software-writable pending bits (SSIP, STIP, SEIP). */
    private var mipSw = 0L
    /** Hardware interrupt lines from devices. */
    @Volatile
    private var mipHw = 0L
    var mtvec = 0L
    var mscratch = 0L
    var mepc = 0L
    var mcause = 0L
    var mtval = 0L
    var mcounteren = 0L
    var menvcfg = 0L
    var mcountinhibit = 0L
    var stvec = 0L
    var sscratch = 0L
    var sepc = 0L
    var scause = 0L
    var stval = 0L
    var scounteren = 0L
    var senvcfg = 0L
    var satp = 0L
        private set
    var stimecmp = -1L
    /** Sstc: STIP driven by time >= stimecmp (when menvcfg.STCE is set). */
    private var sstcStip = false
    private val pmpcfg = LongArray(8)
    private val pmpaddr = LongArray(16)

    var cycle = 0L
    var instret = 0L

    /** Set by WFI; cleared when an interrupt becomes pending. */
    var waitingForInterrupt = false

    private var reservation = -1L

    /** Provides the value of the `time` CSR. */
    var timeSource: () -> Long = { 0L }

    /**
     * Optional handler for ECALL. Return [ECALL_HANDLED] if the call was handled (the hart then
     * continues at the next instruction), [ECALL_RETRY] to re-execute the ECALL later (pc is
     * unchanged and the run loop stops), or [ECALL_NOT_HANDLED] to raise the exception.
     */
    var ecallHandler: ((Cpu) -> Int)? = null

    /** Optional handler for EBREAK. Return true to suppress the exception (e.g. halt the machine). */
    var ebreakHandler: ((Cpu) -> Boolean)? = null

    /** Called whenever a trap is taken (for debugging/tracing). */
    var trapListener: ((cause: Long, epc: Long, tval: Long) -> Unit)? = null

    /** Called when a trap is taken to a mode whose trap vector is 0 (no handler installed). */
    var unhandledTrapListener: ((cause: Long, epc: Long, tval: Long) -> Unit)? = null

    // ---- MMU state ----
    private var mmuFetch = false
    private var mmuData = false
    private var dataPriv = PRIV_M
    private val tlbTag = Array(3) { LongArray(256) { -1L } }
    private val tlbPage = Array(3) { LongArray(256) }
    private var fetchVpn = -1L
    private var fetchRamOff = -1L

    private val stceOn get() = (menvcfg and Csr.MENVCFG_STCE) != 0L
    private val swMask get() = if (stceOn) (1L shl Csr.MIP_STIP).inv() else -1L

    val mip: Long get() = (mipSw and swMask) or mipHw or (if (sstcStip) 1L shl Csr.MIP_STIP else 0L)

    /** Re-evaluate the Sstc timer comparison against the current time. */
    fun updateSstc(time: Long) {
        sstcStip = stceOn && java.lang.Long.compareUnsigned(time, stimecmp) >= 0
    }

    override fun setLine(mipBit: Int, level: Boolean) {
        val bit = 1L shl mipBit
        mipHw = if (level) mipHw or bit else mipHw and bit.inv()
    }

    fun reset(startPc: Long) {
        x.fill(0); f.fill(0)
        pc = startPc
        priv = PRIV_M
        mstatus = (2L shl 32) or (2L shl 34) or (1L shl 13) // UXL=SXL=64, FS=initial
        medeleg = 0; mideleg = 0; mie = 0; mipSw = 0
        mtvec = 0; mscratch = 0; mepc = 0; mcause = 0; mtval = 0
        mcounteren = 0; menvcfg = Csr.MENVCFG_ADUE; mcountinhibit = 0
        stimecmp = -1L; sstcStip = false
        stvec = 0; sscratch = 0; sepc = 0; scause = 0; stval = 0; scounteren = 0; senvcfg = 0
        satp = 0
        pmpcfg.fill(0); pmpaddr.fill(0)
        fflags = 0; frm = 0
        cycle = 0; instret = 0
        reservation = -1
        waitingForInterrupt = false
        updateMmu()
    }

    /** Forcibly set privilege level (used by the built-in SBI boot path and debugger). */
    fun setPrivilege(p: Int) {
        priv = p; updateMmu()
    }

    fun setMstatusRaw(v: Long) {
        mstatus = v; updateMmu()
    }

    // =====================================================================
    // Virtual memory
    // =====================================================================

    private fun updateMmu() {
        val mode = satp ushr 60
        val paging = mode == 8L || mode == 9L
        mmuFetch = paging && priv != PRIV_M
        dataPriv = if (priv == PRIV_M && (mstatus and MSTATUS_MPRV) != 0L)
            ((mstatus and MSTATUS_MPP) ushr 11).toInt() else priv
        mmuData = paging && dataPriv != PRIV_M
        flushTlb()
    }

    fun flushTlb() {
        for (t in tlbTag) t.fill(-1L)
        fetchVpn = -1L
    }

    private fun pageFault(access: Int): Long = when (access) {
        ACCESS_FETCH -> CAUSE_FETCH_PAGE_FAULT
        ACCESS_LOAD -> CAUSE_LOAD_PAGE_FAULT
        else -> CAUSE_STORE_PAGE_FAULT
    }

    private fun accessFault(access: Int): Long = when (access) {
        ACCESS_FETCH -> CAUSE_FETCH_ACCESS
        ACCESS_LOAD -> CAUSE_LOAD_ACCESS
        else -> CAUSE_STORE_ACCESS
    }

    /** Translate a virtual address. Throws [Trap] on fault. */
    fun translate(vaddr: Long, access: Int): Long {
        if (if (access == ACCESS_FETCH) !mmuFetch else !mmuData) return vaddr
        val vpn = vaddr ushr 12
        val idx = (vpn and 255).toInt()
        if (tlbTag[access][idx] == vpn) return tlbPage[access][idx] or (vaddr and 0xFFF)
        val page = walk(vaddr, access)
        tlbTag[access][idx] = vpn
        tlbPage[access][idx] = page
        return page or (vaddr and 0xFFF)
    }

    /** Page-table walk. Returns the physical address of the 4 KiB page containing vaddr. */
    private fun walk(vaddr: Long, access: Int): Long {
        val sv48 = (satp ushr 60) == 9L
        val levels = if (sv48) 4 else 3
        val vaBits = 12 + 9 * levels
        // Canonical address check
        val top = vaddr shr (vaBits - 1)
        if (top != 0L && top != -1L) throw Trap(pageFault(access), vaddr)
        val effPriv = if (access == ACCESS_FETCH) priv else dataPriv
        var a = (satp and 0xFFFFFFFFFFFL) shl 12
        var i = levels - 1
        while (i >= 0) {
            val vpnI = (vaddr ushr (12 + 9 * i)) and 0x1FF
            val pteAddr = a + vpnI * 8
            var pte = try {
                bus.read(pteAddr, 8)
            } catch (e: BusFault) {
                throw Trap(accessFault(access), vaddr)
            }
            val v = pte and 1L != 0L
            val r = pte and 2L != 0L
            val w = pte and 4L != 0L
            val xx = pte and 8L != 0L
            if (!v || (!r && w) || (pte ushr 54) != 0L) throw Trap(pageFault(access), vaddr)
            if (r || xx) {
                // Leaf PTE: permission checks
                val u = pte and 16L != 0L
                if (effPriv == PRIV_U && !u) throw Trap(pageFault(access), vaddr)
                if (effPriv == PRIV_S && u) {
                    if (access == ACCESS_FETCH || (mstatus and MSTATUS_SUM) == 0L)
                        throw Trap(pageFault(access), vaddr)
                }
                val ok = when (access) {
                    ACCESS_FETCH -> xx
                    ACCESS_LOAD -> r || (xx && (mstatus and MSTATUS_MXR) != 0L)
                    else -> w
                }
                if (!ok) throw Trap(pageFault(access), vaddr)
                val ppn = (pte ushr 10) and 0xFFFFFFFFFFFL
                if (i > 0 && (ppn and ((1L shl (9 * i)) - 1)) != 0L) throw Trap(pageFault(access), vaddr)
                // Hardware A/D update
                val needD = access == ACCESS_STORE && (pte and 0x80L) == 0L
                if ((pte and 0x40L) == 0L || needD) {
                    pte = pte or 0x40L
                    if (access == ACCESS_STORE) pte = pte or 0x80L
                    try {
                        bus.write(pteAddr, 8, pte)
                    } catch (e: BusFault) {
                        throw Trap(accessFault(access), vaddr)
                    }
                }
                val offMask = (1L shl (12 + 9 * i)) - 1
                val pa = ((ppn shl 12) and offMask.inv()) or (vaddr and offMask)
                return pa and 0xFFFL.inv()
            }
            a = ((pte ushr 10) and 0xFFFFFFFFFFFL) shl 12
            i--
        }
        throw Trap(pageFault(access), vaddr)
    }

    // =====================================================================
    // Memory access helpers
    // =====================================================================

    fun load(vaddr: Long, width: Int): Long {
        if (vaddr and (width - 1).toLong() != 0L) {
            // Misaligned: perform byte by byte (each byte translated separately).
            var v = 0L
            for (i in 0 until width) v = v or (load(vaddr + i, 1) shl (8 * i))
            return v
        }
        val pa = translate(vaddr, ACCESS_LOAD)
        return try {
            bus.read(pa, width)
        } catch (e: BusFault) {
            throw Trap(CAUSE_LOAD_ACCESS, vaddr)
        }
    }

    fun store(vaddr: Long, width: Int, value: Long) {
        if (vaddr and (width - 1).toLong() != 0L) {
            // Translate all bytes first so a fault leaves memory unchanged.
            for (i in 0 until width) translate(vaddr + i, ACCESS_STORE)
            for (i in 0 until width) store(vaddr + i, 1, value ushr (8 * i))
            return
        }
        val pa = translate(vaddr, ACCESS_STORE)
        if (pa == reservation) reservation = -1
        try {
            bus.write(pa, width, value)
        } catch (e: BusFault) {
            throw Trap(CAUSE_STORE_ACCESS, vaddr)
        }
    }

    private fun fetch16(vaddr: Long): Int {
        val pa = translate(vaddr, ACCESS_FETCH)
        return try {
            bus.read(pa, 2).toInt()
        } catch (e: BusFault) {
            throw Trap(CAUSE_FETCH_ACCESS, vaddr)
        }
    }

    /** Fetch the instruction at pc. Compressed instructions are returned as 16-bit values. */
    fun fetch(): Int {
        val vpn = pc ushr 12
        val pageOff = (pc and 0xFFF).toInt()
        if (vpn == fetchVpn && pageOff <= 0xFFC) {
            val o = (fetchRamOff + pageOff).toInt()
            val lo = bus.ram.read16(o).toInt()
            return if (lo and 3 != 3) lo else lo or (bus.ram.read16(o + 2).toInt() shl 16)
        }
        val pa = translate(pc, ACCESS_FETCH)
        val pageBase = pa and 0xFFFL.inv()
        if (bus.isRam(pageBase, 4096)) {
            fetchVpn = vpn
            fetchRamOff = pageBase - bus.ram.base
        } else {
            fetchVpn = -1
        }
        val lo = try {
            bus.read(pa, 2).toInt()
        } catch (e: BusFault) {
            throw Trap(CAUSE_FETCH_ACCESS, pc)
        }
        if (lo and 3 != 3) return lo
        val hi = if (pageOff <= 0xFFC) {
            try {
                bus.read(pa + 2, 2).toInt()
            } catch (e: BusFault) {
                throw Trap(CAUSE_FETCH_ACCESS, pc + 2)
            }
        } else fetch16(pc + 2)
        return lo or (hi shl 16)
    }

    // =====================================================================
    // Traps and interrupts
    // =====================================================================

    /** Returns the interrupt cause to take, or -1. */
    fun pendingInterrupt(): Int {
        val pend = mip and mie
        if (pend == 0L) return -1
        val mEnabled = priv < PRIV_M || (mstatus and MSTATUS_MIE) != 0L
        val mPend = pend and mideleg.inv()
        if (mEnabled && mPend != 0L) return pickIrq(mPend)
        val sEnabled = priv < PRIV_S || (priv == PRIV_S && (mstatus and MSTATUS_SIE) != 0L)
        val sPend = pend and mideleg
        if (sEnabled && sPend != 0L) return pickIrq(sPend)
        return -1
    }

    private fun pickIrq(p: Long): Int {
        for (c in intArrayOf(11, 3, 7, 9, 1, 5)) if (p and (1L shl c) != 0L) return c
        return java.lang.Long.numberOfTrailingZeros(p)
    }

    /** True if any interrupt is pending and enabled in mie (regardless of global enables) — wakes WFI. */
    fun wakeupPending(): Boolean = (mip and mie) != 0L

    fun takeTrap(cause: Long, tval: Long, interrupt: Boolean) {
        val code = cause.toInt()
        val deleg = if (interrupt) mideleg else medeleg
        val causeVal = if (interrupt) cause or Long.MIN_VALUE else cause
        trapListener?.invoke(causeVal, pc, tval)
        reservation = -1
        waitingForInterrupt = false
        if (priv <= PRIV_S && code < 64 && (deleg ushr code) and 1L != 0L) {
            scause = causeVal
            sepc = pc
            stval = tval
            var s = mstatus
            s = if (s and MSTATUS_SIE != 0L) s or MSTATUS_SPIE else s and MSTATUS_SPIE.inv()
            s = s and MSTATUS_SIE.inv()
            s = if (priv == PRIV_S) s or MSTATUS_SPP else s and MSTATUS_SPP.inv()
            mstatus = s
            priv = PRIV_S
            pc = (stvec and 3L.inv()) + (if (interrupt && (stvec and 3L) == 1L) 4L * code else 0L)
            if (stvec == 0L) unhandledTrapListener?.invoke(causeVal, sepc, tval)
        } else {
            mcause = causeVal
            mepc = pc
            mtval = tval
            var s = mstatus
            s = if (s and MSTATUS_MIE != 0L) s or MSTATUS_MPIE else s and MSTATUS_MPIE.inv()
            s = s and MSTATUS_MIE.inv()
            s = (s and MSTATUS_MPP.inv()) or (priv.toLong() shl 11)
            mstatus = s
            priv = PRIV_M
            pc = (mtvec and 3L.inv()) + (if (interrupt && (mtvec and 3L) == 1L) 4L * code else 0L)
            if (mtvec == 0L) unhandledTrapListener?.invoke(causeVal, mepc, tval)
        }
        updateMmu()
    }

    // =====================================================================
    // CSRs
    // =====================================================================

    private fun illegal(inst: Int): Nothing = throw Trap(CAUSE_ILLEGAL_INSTRUCTION, inst.toLong() and 0xFFFFFFFFL)

    private fun counterAllowed(bit: Int): Boolean {
        if (priv == PRIV_M) return true
        if ((mcounteren ushr bit) and 1L == 0L) return false
        if (priv == PRIV_U && (scounteren ushr bit) and 1L == 0L) return false
        return true
    }

    private fun checkStimecmp(inst: Int) {
        if (priv < PRIV_M && (!stceOn || (mcounteren and 2L) == 0L)) illegal(inst)
    }

    private fun fpEnabled() = (mstatus and MSTATUS_FS) != 0L

    internal fun markFpDirty() {
        mstatus = mstatus or MSTATUS_FS or Csr.MSTATUS_SD
    }

    /** Read a CSR as software would (with privilege checks). Throws illegal-instruction on failure. */
    fun csrRead(csr: Int, inst: Int): Long {
        if (((csr ushr 8) and 3) > priv) illegal(inst)
        return when (csr) {
            Csr.FFLAGS -> if (fpEnabled()) fflags.toLong() else illegal(inst)
            Csr.FRM -> if (fpEnabled()) frm.toLong() else illegal(inst)
            Csr.FCSR -> if (fpEnabled()) ((frm shl 5) or fflags).toLong() else illegal(inst)
            Csr.CYCLE -> if (counterAllowed(0)) cycle else illegal(inst)
            Csr.TIME -> if (counterAllowed(1)) timeSource() else illegal(inst)
            Csr.INSTRET -> if (counterAllowed(2)) instret else illegal(inst)
            in 0xC03..0xC1F -> if (counterAllowed(csr - 0xC00)) 0L else illegal(inst)
            Csr.SSTATUS -> mstatusRead() and Csr.SSTATUS_MASK
            Csr.SIE -> mie and mideleg
            Csr.STVEC -> stvec
            Csr.SCOUNTEREN -> scounteren
            Csr.SENVCFG -> senvcfg
            Csr.SSCRATCH -> sscratch
            Csr.SEPC -> sepc
            Csr.SCAUSE -> scause
            Csr.STVAL -> stval
            Csr.SIP -> mip and mideleg
            Csr.SATP -> {
                if (priv == PRIV_S && (mstatus and MSTATUS_TVM) != 0L) illegal(inst)
                satp
            }
            Csr.STIMECMP -> {
                checkStimecmp(inst); stimecmp
            }
            Csr.MVENDORID, Csr.MARCHID, Csr.MIMPID, Csr.MCONFIGPTR -> 0L
            Csr.MHARTID -> hartId
            Csr.MSTATUS -> mstatusRead()
            Csr.MISA -> MISA_VALUE
            Csr.MEDELEG -> medeleg
            Csr.MIDELEG -> mideleg
            Csr.MIE -> mie
            Csr.MTVEC -> mtvec
            Csr.MCOUNTEREN -> mcounteren
            Csr.MENVCFG -> menvcfg
            Csr.MCOUNTINHIBIT -> mcountinhibit
            Csr.MSCRATCH -> mscratch
            // Sdtrig with zero triggers: tselect/tdata exist, tdata1 type 0 = "no trigger".
            Csr.TSELECT, Csr.TDATA1, Csr.TDATA2, Csr.TDATA3 -> 0L
            Csr.TINFO -> 1L
            Csr.MEPC -> mepc
            Csr.MCAUSE -> mcause
            Csr.MTVAL -> mtval
            Csr.MIP -> mip
            Csr.MCYCLE -> cycle
            Csr.MINSTRET -> instret
            in 0xB03..0xB1F, in 0x323..0x33F -> 0L
            in 0x3A0..0x3AF -> if (csr and 1 == 1) illegal(inst) else pmpcfg[(csr - 0x3A0) / 2]
            in 0x3B0..0x3EF -> pmpaddr.getOrElse(csr - 0x3B0) { 0L }
            else -> illegal(inst)
        }
    }

    private fun mstatusRead(): Long {
        var s = mstatus
        s = if ((s and MSTATUS_FS) == MSTATUS_FS) s or Csr.MSTATUS_SD else s and Csr.MSTATUS_SD.inv()
        return s
    }

    fun csrWrite(csr: Int, value: Long, inst: Int) {
        if (((csr ushr 8) and 3) > priv || (csr ushr 10) == 3) illegal(inst)
        when (csr) {
            Csr.FFLAGS -> {
                if (!fpEnabled()) illegal(inst); fflags = (value and 0x1F).toInt(); markFpDirty()
            }
            Csr.FRM -> {
                if (!fpEnabled()) illegal(inst); frm = (value and 7).toInt(); markFpDirty()
            }
            Csr.FCSR -> {
                if (!fpEnabled()) illegal(inst)
                fflags = (value and 0x1F).toInt(); frm = ((value ushr 5) and 7).toInt(); markFpDirty()
            }
            Csr.SSTATUS -> writeMstatus((mstatus and Csr.SSTATUS_MASK.inv()) or (value and Csr.SSTATUS_MASK))
            Csr.SIE -> mie = (mie and mideleg.inv()) or (value and mideleg)
            Csr.STVEC -> stvec = if (value and 3L >= 2L) value and 3L.inv() else value
            Csr.SCOUNTEREN -> scounteren = value and 0xFFFFFFFFL
            Csr.SENVCFG -> senvcfg = value and 1L
            Csr.STIMECMP -> {
                checkStimecmp(inst); stimecmp = value; updateSstc(timeSource())
            }
            Csr.SSCRATCH -> sscratch = value
            Csr.SEPC -> sepc = value and 1L.inv()
            Csr.SCAUSE -> scause = value
            Csr.STVAL -> stval = value
            Csr.SIP -> {
                val m = mideleg and (1L shl Csr.MIP_SSIP)
                mipSw = (mipSw and m.inv()) or (value and m)
            }
            Csr.SATP -> {
                if (priv == PRIV_S && (mstatus and MSTATUS_TVM) != 0L) illegal(inst)
                val mode = value ushr 60
                if (mode == 0L || mode == 8L || mode == 9L) {
                    satp = value
                    updateMmu()
                }
            }
            Csr.MSTATUS -> writeMstatus(value)
            Csr.MISA -> {}
            Csr.MEDELEG -> medeleg = value and 0xB3FFL
            Csr.MIDELEG -> mideleg = value and 0x222L
            Csr.MIE -> mie = value and 0xAAAL
            Csr.MTVEC -> mtvec = if (value and 3L >= 2L) value and 3L.inv() else value
            Csr.MCOUNTEREN -> mcounteren = value and 0xFFFFFFFFL
            Csr.MENVCFG -> {
                menvcfg = (value and (1L or Csr.MENVCFG_STCE)) or Csr.MENVCFG_ADUE
                updateSstc(timeSource())
            }
            Csr.MCOUNTINHIBIT -> mcountinhibit = value and 0xFFFFFFFDL
            Csr.MSCRATCH -> mscratch = value
            Csr.TSELECT, Csr.TDATA1, Csr.TDATA2, Csr.TDATA3, Csr.TINFO -> {}
            Csr.MEPC -> mepc = value and 1L.inv()
            Csr.MCAUSE -> mcause = value
            Csr.MTVAL -> mtval = value
            Csr.MIP -> {
                val m = 0x222L
                mipSw = (mipSw and m.inv()) or (value and m)
            }
            Csr.MCYCLE -> cycle = value - 1 // incremented after this instruction
            Csr.MINSTRET -> instret = value - 1 // incremented after this instruction retires
            in 0xB03..0xB1F, in 0x323..0x33F -> {}
            in 0x3A0..0x3AF -> {
                if (csr and 1 == 1) illegal(inst)
                pmpcfg[(csr - 0x3A0) / 2] = value
            }
            in 0x3B0..0x3EF -> {
                val i = csr - 0x3B0
                if (i < pmpaddr.size) pmpaddr[i] = value and 0x3FFFFFFFFFFFFFL
            }
            else -> illegal(inst)
        }
    }

    private fun writeMstatus(value: Long) {
        val mask = MSTATUS_SIE or MSTATUS_MIE or MSTATUS_SPIE or MSTATUS_MPIE or MSTATUS_SPP or
            MSTATUS_MPP or MSTATUS_FS or MSTATUS_MPRV or MSTATUS_SUM or MSTATUS_MXR or
            MSTATUS_TVM or MSTATUS_TW or MSTATUS_TSR
        var v = (mstatus and mask.inv()) or (value and mask)
        if ((v and MSTATUS_MPP) == (2L shl 11)) v = v and MSTATUS_MPP.inv() // WARL: H-mode not supported
        mstatus = v
        updateMmu()
    }

    /** Debugger access to CSRs: no privilege checks, never throws. Returns null if unknown. */
    fun debugReadCsr(csr: Int): Long? {
        val saved = priv
        priv = PRIV_M
        return try {
            csrRead(csr, 0)
        } catch (t: Trap) {
            null
        } finally {
            priv = saved
        }
    }

    fun debugWriteCsr(csr: Int, value: Long): Boolean {
        val saved = priv
        priv = PRIV_M
        return try {
            csrWrite(csr, value, 0); true
        } catch (t: Trap) {
            false
        } finally {
            priv = saved; updateMmu()
        }
    }

    // =====================================================================
    // Execution
    // =====================================================================

    /**
     * Execute up to [count] instructions. Returns the number executed. Stops early when
     * WFI is executed with no wake-up pending, or when [stopRequested] becomes true.
     */
    @Volatile
    var stopRequested = false

    fun run(count: Int): Int {
        var n = 0
        while (n < count) {
            if (waitingForInterrupt) {
                if (!wakeupPending()) break
                waitingForInterrupt = false
            }
            if ((mipSw or mipHw or (if (sstcStip) 0x20L else 0L)) and mie != 0L) {
                val irq = pendingInterrupt()
                if (irq >= 0) takeTrap(irq.toLong(), 0, true)
            }
            step1()
            n++
            if (stopRequested) break
        }
        return n
    }

    /** Execute exactly one instruction (taking a pending interrupt first). */
    fun step() {
        waitingForInterrupt = false
        val irq = pendingInterrupt()
        if (irq >= 0) takeTrap(irq.toLong(), 0, true)
        step1()
    }

    private fun step1() {
        val startPc = pc
        try {
            val inst = fetch()
            if (inst and 3 != 3) {
                val exp = Compressed.expand(inst)
                if (exp == 0) illegal(inst)
                execute(exp, 2)
            } else {
                execute(inst, 4)
            }
            instret++
        } catch (t: Trap) {
            pc = startPc
            takeTrap(t.code, t.tval, false)
        } catch (r: RetryInstruction) {
            pc = startPc
        }
        cycle++
    }

    private inline fun rd(inst: Int) = (inst ushr 7) and 31
    private inline fun rs1(inst: Int) = (inst ushr 15) and 31
    private inline fun rs2(inst: Int) = (inst ushr 20) and 31
    private inline fun funct3(inst: Int) = (inst ushr 12) and 7
    private inline fun funct7(inst: Int) = inst ushr 25
    private inline fun immI(inst: Int) = (inst shr 20).toLong()
    private inline fun immS(inst: Int) = (((inst shr 25) shl 5) or ((inst ushr 7) and 31)).toLong()
    private inline fun immB(inst: Int): Long =
        (((inst shr 31) shl 12) or (((inst ushr 7) and 1) shl 11) or
            (((inst ushr 25) and 0x3F) shl 5) or (((inst ushr 8) and 0xF) shl 1)).toLong()

    private inline fun immU(inst: Int) = (inst and 0xFFFFF000.toInt()).toLong()
    private inline fun immJ(inst: Int): Long =
        (((inst shr 31) shl 20) or (inst and 0xFF000) or (((inst ushr 20) and 1) shl 11) or
            (((inst ushr 21) and 0x3FF) shl 1)).toLong()

    private inline fun setX(r: Int, v: Long) {
        if (r != 0) x[r] = v
    }

    private fun execute(inst: Int, len: Int) {
        var next = pc + len
        when (inst and 0x7F) {
            0x37 -> setX(rd(inst), immU(inst)) // LUI
            0x17 -> setX(rd(inst), pc + immU(inst)) // AUIPC
            0x6F -> { // JAL
                setX(rd(inst), next)
                next = pc + immJ(inst)
            }
            0x67 -> { // JALR
                if (funct3(inst) != 0) illegal(inst)
                val t = (x[rs1(inst)] + immI(inst)) and 1L.inv()
                setX(rd(inst), next)
                next = t
            }
            0x63 -> { // BRANCH
                val a = x[rs1(inst)]
                val b = x[rs2(inst)]
                val taken = when (funct3(inst)) {
                    0 -> a == b
                    1 -> a != b
                    4 -> a < b
                    5 -> a >= b
                    6 -> java.lang.Long.compareUnsigned(a, b) < 0
                    7 -> java.lang.Long.compareUnsigned(a, b) >= 0
                    else -> illegal(inst)
                }
                if (taken) next = pc + immB(inst)
            }
            0x03 -> { // LOAD
                val addr = x[rs1(inst)] + immI(inst)
                val v = when (funct3(inst)) {
                    0 -> load(addr, 1).toByte().toLong()
                    1 -> load(addr, 2).toShort().toLong()
                    2 -> load(addr, 4).toInt().toLong()
                    3 -> load(addr, 8)
                    4 -> load(addr, 1)
                    5 -> load(addr, 2)
                    6 -> load(addr, 4)
                    else -> illegal(inst)
                }
                setX(rd(inst), v)
            }
            0x23 -> { // STORE
                val addr = x[rs1(inst)] + immS(inst)
                val v = x[rs2(inst)]
                when (funct3(inst)) {
                    0 -> store(addr, 1, v)
                    1 -> store(addr, 2, v)
                    2 -> store(addr, 4, v)
                    3 -> store(addr, 8, v)
                    else -> illegal(inst)
                }
            }
            0x13 -> { // OP-IMM
                val a = x[rs1(inst)]
                val imm = immI(inst)
                val v = when (funct3(inst)) {
                    0 -> a + imm
                    1 -> {
                        if ((inst ushr 26) != 0) illegal(inst)
                        a shl (imm.toInt() and 63)
                    }
                    2 -> if (a < imm) 1L else 0L
                    3 -> if (java.lang.Long.compareUnsigned(a, imm) < 0) 1L else 0L
                    4 -> a xor imm
                    5 -> when (inst ushr 26) {
                        0 -> a ushr (imm.toInt() and 63)
                        0x10 -> a shr (imm.toInt() and 63)
                        else -> illegal(inst)
                    }
                    6 -> a or imm
                    else -> a and imm
                }
                setX(rd(inst), v)
            }
            0x1B -> { // OP-IMM-32
                val a = x[rs1(inst)].toInt()
                val sh = (inst ushr 20) and 31
                val v = when (funct3(inst)) {
                    0 -> a + immI(inst).toInt()
                    1 -> if (funct7(inst) == 0) a shl sh else illegal(inst)
                    5 -> when (funct7(inst)) {
                        0 -> a ushr sh
                        0x20 -> a shr sh
                        else -> illegal(inst)
                    }
                    else -> illegal(inst)
                }
                setX(rd(inst), v.toLong())
            }
            0x33 -> { // OP
                val a = x[rs1(inst)]
                val b = x[rs2(inst)]
                val f7 = funct7(inst)
                val v = when (f7) {
                    0 -> when (funct3(inst)) {
                        0 -> a + b
                        1 -> a shl (b.toInt() and 63)
                        2 -> if (a < b) 1L else 0L
                        3 -> if (java.lang.Long.compareUnsigned(a, b) < 0) 1L else 0L
                        4 -> a xor b
                        5 -> a ushr (b.toInt() and 63)
                        6 -> a or b
                        else -> a and b
                    }
                    0x20 -> when (funct3(inst)) {
                        0 -> a - b
                        5 -> a shr (b.toInt() and 63)
                        else -> illegal(inst)
                    }
                    1 -> when (funct3(inst)) {
                        0 -> a * b
                        1 -> MulDiv.mulh(a, b)
                        2 -> MulDiv.mulhsu(a, b)
                        3 -> MulDiv.mulhu(a, b)
                        4 -> if (b == 0L) -1L else if (a == Long.MIN_VALUE && b == -1L) a else a / b
                        5 -> if (b == 0L) -1L else java.lang.Long.divideUnsigned(a, b)
                        6 -> if (b == 0L) a else if (a == Long.MIN_VALUE && b == -1L) 0L else a % b
                        else -> if (b == 0L) a else java.lang.Long.remainderUnsigned(a, b)
                    }
                    else -> illegal(inst)
                }
                setX(rd(inst), v)
            }
            0x3B -> { // OP-32
                val a = x[rs1(inst)].toInt()
                val b = x[rs2(inst)].toInt()
                val v: Int = when (funct7(inst)) {
                    0 -> when (funct3(inst)) {
                        0 -> a + b
                        1 -> a shl (b and 31)
                        5 -> a ushr (b and 31)
                        else -> illegal(inst)
                    }
                    0x20 -> when (funct3(inst)) {
                        0 -> a - b
                        5 -> a shr (b and 31)
                        else -> illegal(inst)
                    }
                    1 -> when (funct3(inst)) {
                        0 -> a * b
                        4 -> if (b == 0) -1 else if (a == Int.MIN_VALUE && b == -1) a else a / b
                        5 -> if (b == 0) -1 else Integer.divideUnsigned(a, b)
                        6 -> if (b == 0) a else if (a == Int.MIN_VALUE && b == -1) 0 else a % b
                        7 -> if (b == 0) a else Integer.remainderUnsigned(a, b)
                        else -> illegal(inst)
                    }
                    else -> illegal(inst)
                }
                setX(rd(inst), v.toLong())
            }
            0x0F -> { // MISC-MEM
                when (funct3(inst)) {
                    0 -> {} // FENCE
                    1 -> fetchVpn = -1L // FENCE.I
                    else -> illegal(inst)
                }
            }
            0x2F -> executeAmo(inst)
            0x73 -> {
                if (executeSystem(inst, len)) return
            }
            0x07, 0x27, 0x43, 0x47, 0x4B, 0x4F, 0x53 -> {
                if (!fpEnabled()) illegal(inst)
                Fpu.execute(this, inst)
            }
            else -> illegal(inst)
        }
        pc = next
    }

    private fun executeAmo(inst: Int) {
        val f3 = funct3(inst)
        if (f3 != 2 && f3 != 3) illegal(inst)
        val width = if (f3 == 2) 4 else 8
        val addr = x[rs1(inst)]
        if (addr and (width - 1).toLong() != 0L) {
            val f5 = inst ushr 27
            throw Trap(if (f5 == 2) CAUSE_MISALIGNED_LOAD else CAUSE_MISALIGNED_STORE, addr)
        }
        val rdv: Long
        when (val f5 = inst ushr 27) {
            2 -> { // LR
                if (rs2(inst) != 0) illegal(inst)
                val pa = translate(addr, ACCESS_LOAD)
                rdv = signExt(load(addr, width), width)
                reservation = pa
            }
            3 -> { // SC
                val pa = translate(addr, ACCESS_STORE)
                if (reservation == pa) {
                    store(addr, width, x[rs2(inst)])
                    rdv = 0
                } else {
                    rdv = 1
                }
                reservation = -1
            }
            else -> {
                translate(addr, ACCESS_STORE) // AMOs fault as stores
                val old = signExt(load(addr, width), width)
                val src = if (width == 4) x[rs2(inst)].toInt().toLong() else x[rs2(inst)]
                val nv = when (f5) {
                    0 -> old + src
                    1 -> src
                    4 -> old xor src
                    8 -> old or src
                    12 -> old and src
                    16 -> minOf(old, src)
                    20 -> maxOf(old, src)
                    24 -> if (ucmp(old, src, width) <= 0) old else src
                    28 -> if (ucmp(old, src, width) >= 0) old else src
                    else -> illegal(inst)
                }
                store(addr, width, nv)
                rdv = old
            }
        }
        setX(rd(inst), rdv)
    }

    private fun ucmp(a: Long, b: Long, width: Int): Int =
        if (width == 4) Integer.compareUnsigned(a.toInt(), b.toInt()) else java.lang.Long.compareUnsigned(a, b)

    private fun signExt(v: Long, width: Int) = if (width == 4) v.toInt().toLong() else v

    /** Returns true if pc has already been updated. */
    private fun executeSystem(inst: Int, len: Int): Boolean {
        val f3 = funct3(inst)
        if (f3 == 0) {
            when {
                inst == 0x00000073 -> { // ECALL
                    val h = ecallHandler
                    if (h != null) {
                        when (h(this)) {
                            ECALL_HANDLED -> {
                                pc += len; return true
                            }
                            ECALL_RETRY -> {
                                stopRequested = true; throw RetryInstruction
                            }
                        }
                    }
                    throw Trap(Csr.CAUSE_USER_ECALL + priv, 0)
                }
                inst == 0x00100073 -> { // EBREAK
                    val h = ebreakHandler
                    if (h != null && h(this)) {
                        return true // pc stays on the ebreak; machine halted by handler
                    }
                    throw Trap(Csr.CAUSE_BREAKPOINT, pc)
                }
                inst == 0x30200073 -> { // MRET
                    if (priv < PRIV_M) illegal(inst)
                    val mpp = ((mstatus and MSTATUS_MPP) ushr 11).toInt()
                    var s = mstatus
                    s = if (s and MSTATUS_MPIE != 0L) s or MSTATUS_MIE else s and MSTATUS_MIE.inv()
                    s = s or MSTATUS_MPIE
                    s = s and MSTATUS_MPP.inv()
                    if (mpp != PRIV_M) s = s and MSTATUS_MPRV.inv()
                    mstatus = s
                    priv = mpp
                    pc = mepc
                    reservation = -1
                    updateMmu()
                    return true
                }
                inst == 0x10200073 -> { // SRET
                    if (priv < PRIV_S || (priv == PRIV_S && (mstatus and MSTATUS_TSR) != 0L)) illegal(inst)
                    val spp = if (mstatus and MSTATUS_SPP != 0L) PRIV_S else PRIV_U
                    var s = mstatus
                    s = if (s and MSTATUS_SPIE != 0L) s or MSTATUS_SIE else s and MSTATUS_SIE.inv()
                    s = s or MSTATUS_SPIE
                    s = s and MSTATUS_SPP.inv()
                    s = s and MSTATUS_MPRV.inv()
                    mstatus = s
                    priv = spp
                    pc = sepc
                    reservation = -1
                    updateMmu()
                    return true
                }
                inst == 0x10500073 -> { // WFI
                    if (priv < PRIV_M && (mstatus and MSTATUS_TW) != 0L) illegal(inst)
                    if (priv == PRIV_U) illegal(inst)
                    waitingForInterrupt = true
                }
                funct7(inst) == 0x09 && rd(inst) == 0 -> { // SFENCE.VMA
                    if (priv == PRIV_U || (priv == PRIV_S && (mstatus and MSTATUS_TVM) != 0L)) illegal(inst)
                    flushTlb()
                }
                else -> illegal(inst)
            }
            return false
        }
        // Zicsr
        val csr = inst ushr 20
        val rdIdx = rd(inst)
        val rs1Idx = rs1(inst)
        val src = if (f3 >= 5) rs1Idx.toLong() else x[rs1Idx]
        when (f3 and 3) {
            1 -> { // CSRRW
                val old = if (rdIdx != 0) csrRead(csr, inst) else {
                    if (((csr ushr 8) and 3) > priv) illegal(inst); 0L
                }
                csrWrite(csr, src, inst)
                setX(rdIdx, old)
            }
            2 -> { // CSRRS
                val old = csrRead(csr, inst)
                if (rs1Idx != 0) csrWrite(csr, old or src, inst)
                setX(rdIdx, old)
            }
            3 -> { // CSRRC
                val old = csrRead(csr, inst)
                if (rs1Idx != 0) csrWrite(csr, old and src.inv(), inst)
                setX(rdIdx, old)
            }
            else -> illegal(inst)
        }
        return false
    }
}

/** Thrown to abandon the current instruction without side effects so it is re-executed later. */
object RetryInstruction : RuntimeException() {
    private fun readResolve(): Any = RetryInstruction
    override fun fillInStackTrace(): Throwable = this
}

object MulDiv {
    fun mulhu(a: Long, b: Long): Long {
        val m = 0xFFFFFFFFL
        val aLo = a and m
        val aHi = a ushr 32
        val bLo = b and m
        val bHi = b ushr 32
        val p0 = aLo * bLo
        val p1 = aLo * bHi
        val p2 = aHi * bLo
        val p3 = aHi * bHi
        val mid = (p0 ushr 32) + (p1 and m) + (p2 and m)
        return p3 + (p1 ushr 32) + (p2 ushr 32) + (mid ushr 32)
    }

    fun mulh(a: Long, b: Long): Long {
        var r = mulhu(a, b)
        if (a < 0) r -= b
        if (b < 0) r -= a
        return r
    }

    fun mulhsu(a: Long, b: Long): Long {
        var r = mulhu(a, b)
        if (a < 0) r -= b
        return r
    }
}

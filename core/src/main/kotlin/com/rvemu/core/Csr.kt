package com.rvemu.core

object Csr {
    // Unprivileged
    const val FFLAGS = 0x001
    const val FRM = 0x002
    const val FCSR = 0x003
    const val CYCLE = 0xC00
    const val TIME = 0xC01
    const val INSTRET = 0xC02

    // Supervisor
    const val SSTATUS = 0x100
    const val SIE = 0x104
    const val STVEC = 0x105
    const val SCOUNTEREN = 0x106
    const val SENVCFG = 0x10A
    const val SSCRATCH = 0x140
    const val SEPC = 0x141
    const val SCAUSE = 0x142
    const val STVAL = 0x143
    const val SIP = 0x144
    const val SATP = 0x180
    const val STIMECMP = 0x14D

    // Machine
    const val MVENDORID = 0xF11
    const val MARCHID = 0xF12
    const val MIMPID = 0xF13
    const val MHARTID = 0xF14
    const val MCONFIGPTR = 0xF15
    const val TSELECT = 0x7A0
    const val TDATA1 = 0x7A1
    const val TDATA2 = 0x7A2
    const val TDATA3 = 0x7A3
    const val TINFO = 0x7A4
    const val MSTATUS = 0x300
    const val MISA = 0x301
    const val MEDELEG = 0x302
    const val MIDELEG = 0x303
    const val MIE = 0x304
    const val MTVEC = 0x305
    const val MCOUNTEREN = 0x306
    const val MENVCFG = 0x30A
    const val MCOUNTINHIBIT = 0x320
    const val MSCRATCH = 0x340
    const val MEPC = 0x341
    const val MCAUSE = 0x342
    const val MTVAL = 0x343
    const val MIP = 0x344
    const val PMPCFG0 = 0x3A0
    const val PMPADDR0 = 0x3B0
    const val MCYCLE = 0xB00
    const val MINSTRET = 0xB02

    const val MENVCFG_STCE = 1L shl 63
    const val MENVCFG_ADUE = 1L shl 61

    // mip / mie bits
    const val MIP_SSIP = 1
    const val MIP_MSIP = 3
    const val MIP_STIP = 5
    const val MIP_MTIP = 7
    const val MIP_SEIP = 9
    const val MIP_MEIP = 11

    // mstatus bits
    const val MSTATUS_SIE = 1L shl 1
    const val MSTATUS_MIE = 1L shl 3
    const val MSTATUS_SPIE = 1L shl 5
    const val MSTATUS_UBE = 1L shl 6
    const val MSTATUS_MPIE = 1L shl 7
    const val MSTATUS_SPP = 1L shl 8
    const val MSTATUS_VS = 3L shl 9
    const val MSTATUS_MPP = 3L shl 11
    const val MSTATUS_FS = 3L shl 13
    const val MSTATUS_XS = 3L shl 15
    const val MSTATUS_MPRV = 1L shl 17
    const val MSTATUS_SUM = 1L shl 18
    const val MSTATUS_MXR = 1L shl 19
    const val MSTATUS_TVM = 1L shl 20
    const val MSTATUS_TW = 1L shl 21
    const val MSTATUS_TSR = 1L shl 22
    const val MSTATUS_UXL = 3L shl 32
    const val MSTATUS_SXL = 3L shl 34
    const val MSTATUS_SD = 1L shl 63

    const val SSTATUS_MASK = MSTATUS_SIE or MSTATUS_SPIE or MSTATUS_UBE or MSTATUS_SPP or
        MSTATUS_VS or MSTATUS_FS or MSTATUS_XS or MSTATUS_SUM or MSTATUS_MXR or MSTATUS_UXL or MSTATUS_SD

    // Exception causes
    const val CAUSE_MISALIGNED_FETCH = 0L
    const val CAUSE_FETCH_ACCESS = 1L
    const val CAUSE_ILLEGAL_INSTRUCTION = 2L
    const val CAUSE_BREAKPOINT = 3L
    const val CAUSE_MISALIGNED_LOAD = 4L
    const val CAUSE_LOAD_ACCESS = 5L
    const val CAUSE_MISALIGNED_STORE = 6L
    const val CAUSE_STORE_ACCESS = 7L
    const val CAUSE_USER_ECALL = 8L
    const val CAUSE_SUPERVISOR_ECALL = 9L
    const val CAUSE_MACHINE_ECALL = 11L
    const val CAUSE_FETCH_PAGE_FAULT = 12L
    const val CAUSE_LOAD_PAGE_FAULT = 13L
    const val CAUSE_STORE_PAGE_FAULT = 15L

    val names: Map<Int, String> = mapOf(
        FFLAGS to "fflags", FRM to "frm", FCSR to "fcsr",
        CYCLE to "cycle", TIME to "time", INSTRET to "instret",
        SSTATUS to "sstatus", SIE to "sie", STVEC to "stvec", SCOUNTEREN to "scounteren",
        SENVCFG to "senvcfg", SSCRATCH to "sscratch", SEPC to "sepc", SCAUSE to "scause",
        STVAL to "stval", SIP to "sip", SATP to "satp", STIMECMP to "stimecmp",
        MVENDORID to "mvendorid", MARCHID to "marchid", MIMPID to "mimpid", MHARTID to "mhartid",
        MCONFIGPTR to "mconfigptr", MSTATUS to "mstatus", MISA to "misa", MEDELEG to "medeleg",
        MIDELEG to "mideleg", MIE to "mie", MTVEC to "mtvec", MCOUNTEREN to "mcounteren",
        MENVCFG to "menvcfg", MCOUNTINHIBIT to "mcountinhibit", MSCRATCH to "mscratch",
        MEPC to "mepc", MCAUSE to "mcause", MTVAL to "mtval", MIP to "mip",
        MCYCLE to "mcycle", MINSTRET to "minstret",
        TSELECT to "tselect", TDATA1 to "tdata1", TDATA2 to "tdata2", TDATA3 to "tdata3", TINFO to "tinfo",
    ) + (0 until 16).associate { (PMPCFG0 + it) to "pmpcfg$it" } +
        (0 until 64).associate { (PMPADDR0 + it) to "pmpaddr$it" } +
        (3..31).associate { (0xC00 + it) to "hpmcounter$it" } +
        (3..31).associate { (0xB00 + it) to "mhpmcounter$it" } +
        (3..31).associate { (0x320 + it) to "mhpmevent$it" }

    val byName: Map<String, Int> = names.entries.associate { it.value to it.key }

    fun causeName(cause: Long): String {
        val irq = cause < 0
        val code = cause and Long.MAX_VALUE
        return if (irq) when (code) {
            1L -> "supervisor software interrupt"
            3L -> "machine software interrupt"
            5L -> "supervisor timer interrupt"
            7L -> "machine timer interrupt"
            9L -> "supervisor external interrupt"
            11L -> "machine external interrupt"
            else -> "interrupt $code"
        } else when (code) {
            0L -> "instruction address misaligned"
            1L -> "instruction access fault"
            2L -> "illegal instruction"
            3L -> "breakpoint"
            4L -> "load address misaligned"
            5L -> "load access fault"
            6L -> "store/AMO address misaligned"
            7L -> "store/AMO access fault"
            8L -> "environment call from U-mode"
            9L -> "environment call from S-mode"
            11L -> "environment call from M-mode"
            12L -> "instruction page fault"
            13L -> "load page fault"
            15L -> "store/AMO page fault"
            else -> "exception $code"
        }
    }
}

class Trap(val code: Long, val tval: Long) : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

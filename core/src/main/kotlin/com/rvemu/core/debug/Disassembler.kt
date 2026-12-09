package com.rvemu.core.debug

import com.rvemu.core.Compressed
import com.rvemu.core.Cpu
import com.rvemu.core.Csr

/** RV64GC disassembler producing GNU-style syntax with common pseudo-instructions. */
object Disassembler {
    private fun x(r: Int) = Cpu.ABI_NAMES[r]
    private fun f(r: Int) = Cpu.FP_ABI_NAMES[r]
    private fun hex(v: Long) = if (v < 0) "-0x" + (-v).toString(16) else "0x" + v.toString(16)
    private fun csrName(c: Int) = Csr.names[c] ?: "0x" + c.toString(16)
    private val RM = arrayOf("rne", "rtz", "rdn", "rup", "rmm", "rm5", "rm6", "dyn")

    /**
     * Disassemble one instruction. [inst] is a 16-bit value for compressed instructions.
     * [symbolizer] optionally names branch targets.
     */
    fun disassemble(inst: Int, pc: Long, symbolizer: ((Long) -> String?)? = null): String {
        if (inst and 3 != 3) {
            val c = inst and 0xFFFF
            if (c == 0) return "c.unimp"
            val e = Compressed.expand(c)
            if (e == 0) return ".half 0x%04x".format(c)
            return decode(e, pc, symbolizer)
        }
        return decode(inst, pc, symbolizer)
    }

    fun length(inst: Int) = if (inst and 3 != 3) 2 else 4

    private fun target(pc: Long, off: Long, sym: ((Long) -> String?)?): String {
        val t = pc + off
        val name = sym?.invoke(t)
        return if (name != null) "0x${t.toString(16)} <$name>" else "0x${t.toString(16)}"
    }

    fun decode(inst: Int, pc: Long, sym: ((Long) -> String?)? = null): String {
        val op = inst and 0x7F
        val rd = (inst ushr 7) and 31
        val rs1 = (inst ushr 15) and 31
        val rs2 = (inst ushr 20) and 31
        val f3 = (inst ushr 12) and 7
        val f7 = inst ushr 25
        val immI = (inst shr 20).toLong()
        val immS = (((inst shr 25) shl 5) or ((inst ushr 7) and 31)).toLong()
        val immB = (((inst shr 31) shl 12) or (((inst ushr 7) and 1) shl 11) or
            (((inst ushr 25) and 0x3F) shl 5) or (((inst ushr 8) and 0xF) shl 1)).toLong()
        val immJ = (((inst shr 31) shl 20) or (inst and 0xFF000) or (((inst ushr 20) and 1) shl 11) or
            (((inst ushr 21) and 0x3FF) shl 1)).toLong()
        val immU = (inst ushr 12).toLong() and 0xFFFFF
        val unk = ".word 0x%08x".format(inst)
        return when (op) {
            0x37 -> "lui ${x(rd)}, ${hex(immU)}"
            0x17 -> "auipc ${x(rd)}, ${hex(immU)}"
            0x6F -> when (rd) {
                0 -> "j ${target(pc, immJ, sym)}"
                1 -> "jal ${target(pc, immJ, sym)}"
                else -> "jal ${x(rd)}, ${target(pc, immJ, sym)}"
            }
            0x67 -> when {
                rd == 0 && rs1 == 1 && immI == 0L -> "ret"
                rd == 0 && immI == 0L -> "jr ${x(rs1)}"
                rd == 1 && immI == 0L -> "jalr ${x(rs1)}"
                else -> "jalr ${x(rd)}, $immI(${x(rs1)})"
            }
            0x63 -> {
                val names = arrayOf("beq", "bne", "?", "?", "blt", "bge", "bltu", "bgeu")
                if (f3 == 2 || f3 == 3) unk
                else if (rs2 == 0 && f3 <= 1) "${names[f3]}z ${x(rs1)}, ${target(pc, immB, sym)}"
                else "${names[f3]} ${x(rs1)}, ${x(rs2)}, ${target(pc, immB, sym)}"
            }
            0x03 -> {
                val names = arrayOf("lb", "lh", "lw", "ld", "lbu", "lhu", "lwu", null)
                names[f3]?.let { "$it ${x(rd)}, $immI(${x(rs1)})" } ?: unk
            }
            0x23 -> {
                val names = arrayOf("sb", "sh", "sw", "sd")
                if (f3 > 3) unk else "${names[f3]} ${x(rs2)}, $immS(${x(rs1)})"
            }
            0x13 -> when (f3) {
                0 -> when {
                    rd == 0 && rs1 == 0 && immI == 0L -> "nop"
                    rs1 == 0 -> "li ${x(rd)}, $immI"
                    immI == 0L -> "mv ${x(rd)}, ${x(rs1)}"
                    else -> "addi ${x(rd)}, ${x(rs1)}, $immI"
                }
                1 -> "slli ${x(rd)}, ${x(rs1)}, ${immI and 63}"
                2 -> "slti ${x(rd)}, ${x(rs1)}, $immI"
                3 -> if (immI == 1L) "seqz ${x(rd)}, ${x(rs1)}" else "sltiu ${x(rd)}, ${x(rs1)}, $immI"
                4 -> if (immI == -1L) "not ${x(rd)}, ${x(rs1)}" else "xori ${x(rd)}, ${x(rs1)}, $immI"
                5 -> (if (inst ushr 26 == 0x10) "srai" else "srli") + " ${x(rd)}, ${x(rs1)}, ${immI and 63}"
                6 -> "ori ${x(rd)}, ${x(rs1)}, $immI"
                else -> "andi ${x(rd)}, ${x(rs1)}, $immI"
            }
            0x1B -> when (f3) {
                0 -> if (immI == 0L) "sext.w ${x(rd)}, ${x(rs1)}" else "addiw ${x(rd)}, ${x(rs1)}, $immI"
                1 -> "slliw ${x(rd)}, ${x(rs1)}, ${immI and 31}"
                5 -> (if (f7 == 0x20) "sraiw" else "srliw") + " ${x(rd)}, ${x(rs1)}, ${immI and 31}"
                else -> unk
            }
            0x33 -> {
                val name = when (f7) {
                    0 -> arrayOf("add", "sll", "slt", "sltu", "xor", "srl", "or", "and")[f3]
                    0x20 -> when (f3) { 0 -> "sub"; 5 -> "sra"; else -> null }
                    1 -> arrayOf("mul", "mulh", "mulhsu", "mulhu", "div", "divu", "rem", "remu")[f3]
                    else -> null
                }
                when {
                    name == null -> unk
                    name == "sub" && rs1 == 0 -> "neg ${x(rd)}, ${x(rs2)}"
                    name == "sltu" && rs1 == 0 -> "snez ${x(rd)}, ${x(rs2)}"
                    else -> "$name ${x(rd)}, ${x(rs1)}, ${x(rs2)}"
                }
            }
            0x3B -> {
                val name = when (f7) {
                    0 -> when (f3) { 0 -> "addw"; 1 -> "sllw"; 5 -> "srlw"; else -> null }
                    0x20 -> when (f3) { 0 -> "subw"; 5 -> "sraw"; else -> null }
                    1 -> when (f3) { 0 -> "mulw"; 4 -> "divw"; 5 -> "divuw"; 6 -> "remw"; 7 -> "remuw"; else -> null }
                    else -> null
                }
                if (name == null) unk
                else if (name == "subw" && rs1 == 0) "negw ${x(rd)}, ${x(rs2)}"
                else "$name ${x(rd)}, ${x(rs1)}, ${x(rs2)}"
            }
            0x0F -> when (f3) {
                0 -> if ((inst ushr 20) == 0x0FF) "fence" else "fence ${fenceSet(inst ushr 24)}, ${fenceSet(inst ushr 20)}"
                1 -> "fence.i"
                else -> unk
            }
            0x2F -> {
                val sfx = when (f3) { 2 -> ".w"; 3 -> ".d"; else -> return unk }
                val aq = if ((inst ushr 26) and 1 != 0) ".aq" else ""
                val rl = if ((inst ushr 25) and 1 != 0) ".rl" else ""
                val ord = aq + rl
                when (inst ushr 27) {
                    2 -> "lr$sfx$ord ${x(rd)}, (${x(rs1)})"
                    3 -> "sc$sfx$ord ${x(rd)}, ${x(rs2)}, (${x(rs1)})"
                    else -> {
                        val n = when (inst ushr 27) {
                            0 -> "amoadd"; 1 -> "amoswap"; 4 -> "amoxor"; 8 -> "amoor"; 12 -> "amoand"
                            16 -> "amomin"; 20 -> "amomax"; 24 -> "amominu"; 28 -> "amomaxu"; else -> return unk
                        }
                        "$n$sfx$ord ${x(rd)}, ${x(rs2)}, (${x(rs1)})"
                    }
                }
            }
            0x73 -> when {
                inst == 0x00000073 -> "ecall"
                inst == 0x00100073 -> "ebreak"
                inst == 0x30200073 -> "mret"
                inst == 0x10200073 -> "sret"
                inst == 0x10500073 -> "wfi"
                f3 == 0 && f7 == 0x09 -> if (rs1 == 0 && rs2 == 0) "sfence.vma" else "sfence.vma ${x(rs1)}, ${x(rs2)}"
                f3 == 0 -> unk
                else -> {
                    val csr = inst ushr 20
                    val cn = csrName(csr)
                    val names = arrayOf("", "csrrw", "csrrs", "csrrc", "", "csrrwi", "csrrsi", "csrrci")
                    val src = if (f3 >= 5) rs1.toString() else x(rs1)
                    when {
                        f3 == 2 && rs1 == 0 -> when (csr) {
                            0xC00 -> "rdcycle ${x(rd)}"
                            0xC01 -> "rdtime ${x(rd)}"
                            0xC02 -> "rdinstret ${x(rd)}"
                            else -> "csrr ${x(rd)}, $cn"
                        }
                        rd == 0 && f3 == 1 -> "csrw $cn, $src"
                        rd == 0 && f3 == 2 -> "csrs $cn, $src"
                        rd == 0 && f3 == 3 -> "csrc $cn, $src"
                        rd == 0 && f3 == 5 -> "csrwi $cn, $src"
                        rd == 0 && f3 == 6 -> "csrsi $cn, $src"
                        rd == 0 && f3 == 7 -> "csrci $cn, $src"
                        names[f3].isEmpty() -> unk
                        else -> "${names[f3]} ${x(rd)}, $cn, $src"
                    }
                }
            }
            0x07 -> when (f3) {
                2 -> "flw ${f(rd)}, $immI(${x(rs1)})"
                3 -> "fld ${f(rd)}, $immI(${x(rs1)})"
                else -> unk
            }
            0x27 -> when (f3) {
                2 -> "fsw ${f(rs2)}, $immS(${x(rs1)})"
                3 -> "fsd ${f(rs2)}, $immS(${x(rs1)})"
                else -> unk
            }
            0x43, 0x47, 0x4B, 0x4F -> {
                val fmt = (inst ushr 25) and 3
                if (fmt > 1) return unk
                val n = arrayOf("fmadd", "fmsub", "fnmsub", "fnmadd")[(op - 0x43) / 4]
                "$n.${if (fmt == 0) "s" else "d"} ${f(rd)}, ${f(rs1)}, ${f(rs2)}, ${f(inst ushr 27)}${rmSfx(f3)}"
            }
            0x53 -> decodeFp(inst, rd, rs1, rs2, f3, f7) ?: unk
            else -> unk
        }
    }

    private fun rmSfx(rm: Int) = if (rm == 7) "" else ", ${RM[rm]}"

    private fun fenceSet(v: Int): String {
        val s = StringBuilder()
        if (v and 8 != 0) s.append('i')
        if (v and 4 != 0) s.append('o')
        if (v and 2 != 0) s.append('r')
        if (v and 1 != 0) s.append('w')
        return if (s.isEmpty()) "0" else s.toString()
    }

    private fun decodeFp(inst: Int, rd: Int, rs1: Int, rs2: Int, f3: Int, f7: Int): String? {
        val fmt = f7 and 3
        if (fmt > 1) return null
        val t = if (fmt == 0) "s" else "d"
        return when (f7 shr 2) {
            0 -> "fadd.$t ${f(rd)}, ${f(rs1)}, ${f(rs2)}${rmSfx(f3)}"
            1 -> "fsub.$t ${f(rd)}, ${f(rs1)}, ${f(rs2)}${rmSfx(f3)}"
            2 -> "fmul.$t ${f(rd)}, ${f(rs1)}, ${f(rs2)}${rmSfx(f3)}"
            3 -> "fdiv.$t ${f(rd)}, ${f(rs1)}, ${f(rs2)}${rmSfx(f3)}"
            0x0B -> "fsqrt.$t ${f(rd)}, ${f(rs1)}${rmSfx(f3)}"
            4 -> when (f3) {
                0 -> if (rs1 == rs2) "fmv.$t ${f(rd)}, ${f(rs1)}" else "fsgnj.$t ${f(rd)}, ${f(rs1)}, ${f(rs2)}"
                1 -> if (rs1 == rs2) "fneg.$t ${f(rd)}, ${f(rs1)}" else "fsgnjn.$t ${f(rd)}, ${f(rs1)}, ${f(rs2)}"
                2 -> if (rs1 == rs2) "fabs.$t ${f(rd)}, ${f(rs1)}" else "fsgnjx.$t ${f(rd)}, ${f(rs1)}, ${f(rs2)}"
                else -> null
            }
            5 -> when (f3) {
                0 -> "fmin.$t ${f(rd)}, ${f(rs1)}, ${f(rs2)}"
                1 -> "fmax.$t ${f(rd)}, ${f(rs1)}, ${f(rs2)}"
                else -> null
            }
            8 -> if (fmt == 0) "fcvt.s.d ${f(rd)}, ${f(rs1)}${rmSfx(f3)}" else "fcvt.d.s ${f(rd)}, ${f(rs1)}"
            0x14 -> when (f3) {
                0 -> "fle.$t ${x(rd)}, ${f(rs1)}, ${f(rs2)}"
                1 -> "flt.$t ${x(rd)}, ${f(rs1)}, ${f(rs2)}"
                2 -> "feq.$t ${x(rd)}, ${f(rs1)}, ${f(rs2)}"
                else -> null
            }
            0x18 -> {
                val it = arrayOf("w", "wu", "l", "lu").getOrNull(rs2) ?: return null
                "fcvt.$it.$t ${x(rd)}, ${f(rs1)}${rmSfx(f3)}"
            }
            0x1A -> {
                val it = arrayOf("w", "wu", "l", "lu").getOrNull(rs2) ?: return null
                "fcvt.$t.$it ${f(rd)}, ${x(rs1)}${rmSfx(f3)}"
            }
            0x1C -> when (f3) {
                0 -> if (fmt == 0) "fmv.x.w ${x(rd)}, ${f(rs1)}" else "fmv.x.d ${x(rd)}, ${f(rs1)}"
                1 -> "fclass.$t ${x(rd)}, ${f(rs1)}"
                else -> null
            }
            0x1E -> if (fmt == 0) "fmv.w.x ${f(rd)}, ${x(rs1)}" else "fmv.d.x ${f(rd)}, ${x(rs1)}"
            else -> null
        }
    }
}

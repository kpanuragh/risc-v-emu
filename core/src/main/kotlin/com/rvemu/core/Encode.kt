package com.rvemu.core

/** Instruction encoders for the 32-bit base formats. */
object Encode {
    fun r(op: Int, rd: Int, f3: Int, rs1: Int, rs2: Int, f7: Int): Int =
        (f7 shl 25) or (rs2 shl 20) or (rs1 shl 15) or (f3 shl 12) or (rd shl 7) or op

    fun i(op: Int, rd: Int, f3: Int, rs1: Int, imm: Int): Int =
        ((imm and 0xFFF) shl 20) or (rs1 shl 15) or (f3 shl 12) or (rd shl 7) or op

    fun s(op: Int, f3: Int, rs1: Int, rs2: Int, imm: Int): Int =
        (((imm shr 5) and 0x7F) shl 25) or (rs2 shl 20) or (rs1 shl 15) or (f3 shl 12) or
            ((imm and 31) shl 7) or op

    fun b(op: Int, f3: Int, rs1: Int, rs2: Int, imm: Int): Int =
        (((imm shr 12) and 1) shl 31) or (((imm shr 5) and 0x3F) shl 25) or (rs2 shl 20) or
            (rs1 shl 15) or (f3 shl 12) or (((imm shr 1) and 0xF) shl 8) or (((imm shr 11) and 1) shl 7) or op

    fun u(op: Int, rd: Int, imm20: Int): Int = ((imm20 and 0xFFFFF) shl 12) or (rd shl 7) or op

    fun j(op: Int, rd: Int, imm: Int): Int =
        (((imm shr 20) and 1) shl 31) or (((imm shr 1) and 0x3FF) shl 21) or (((imm shr 11) and 1) shl 20) or
            (((imm shr 12) and 0xFF) shl 12) or (rd shl 7) or op

    fun r4(op: Int, rd: Int, f3: Int, rs1: Int, rs2: Int, rs3: Int, fmt: Int): Int =
        (rs3 shl 27) or (fmt shl 25) or (rs2 shl 20) or (rs1 shl 15) or (f3 shl 12) or (rd shl 7) or op
}

/** Expansion of RV64C compressed instructions to their 32-bit equivalents. */
object Compressed {
    private fun bit(v: Int, b: Int) = (v ushr b) and 1
    private fun bits(v: Int, hi: Int, lo: Int) = (v ushr lo) and ((1 shl (hi - lo + 1)) - 1)
    private fun sext(v: Int, width: Int) = (v shl (32 - width)) shr (32 - width)

    /** Returns the 32-bit encoding, or 0 if the instruction is illegal/reserved. */
    fun expand(c: Int): Int {
        val op = c and 3
        val f3 = bits(c, 15, 13)
        val rdp = bits(c, 4, 2) + 8
        val rs1p = bits(c, 9, 7) + 8
        val rd = bits(c, 11, 7)
        val rs2 = bits(c, 6, 2)
        return when (op) {
            0 -> when (f3) {
                0 -> { // C.ADDI4SPN
                    val imm = (bits(c, 12, 11) shl 4) or (bits(c, 10, 7) shl 6) or (bit(c, 6) shl 2) or (bit(c, 5) shl 3)
                    if (imm == 0) 0 else Encode.i(0x13, rdp, 0, 2, imm)
                }
                1 -> Encode.i(0x07, rdp, 3, rs1p, (bits(c, 12, 10) shl 3) or (bits(c, 6, 5) shl 6)) // C.FLD
                2 -> Encode.i(0x03, rdp, 2, rs1p, (bits(c, 12, 10) shl 3) or (bit(c, 6) shl 2) or (bit(c, 5) shl 6)) // C.LW
                3 -> Encode.i(0x03, rdp, 3, rs1p, (bits(c, 12, 10) shl 3) or (bits(c, 6, 5) shl 6)) // C.LD
                5 -> Encode.s(0x27, 3, rs1p, rdp, (bits(c, 12, 10) shl 3) or (bits(c, 6, 5) shl 6)) // C.FSD
                6 -> Encode.s(0x23, 2, rs1p, rdp, (bits(c, 12, 10) shl 3) or (bit(c, 6) shl 2) or (bit(c, 5) shl 6)) // C.SW
                7 -> Encode.s(0x23, 3, rs1p, rdp, (bits(c, 12, 10) shl 3) or (bits(c, 6, 5) shl 6)) // C.SD
                else -> 0
            }
            1 -> {
                val imm6 = sext((bit(c, 12) shl 5) or bits(c, 6, 2), 6)
                when (f3) {
                    0 -> Encode.i(0x13, rd, 0, rd, imm6) // C.ADDI / C.NOP
                    1 -> if (rd == 0) 0 else Encode.i(0x1B, rd, 0, rd, imm6) // C.ADDIW
                    2 -> Encode.i(0x13, rd, 0, 0, imm6) // C.LI
                    3 -> if (rd == 2) { // C.ADDI16SP
                        val imm = sext(
                            (bit(c, 12) shl 9) or (bit(c, 6) shl 4) or (bit(c, 5) shl 6) or
                                (bits(c, 4, 3) shl 7) or (bit(c, 2) shl 5), 10,
                        )
                        if (imm == 0) 0 else Encode.i(0x13, 2, 0, 2, imm)
                    } else { // C.LUI
                        if (imm6 == 0) 0 else Encode.u(0x37, rd, imm6)
                    }
                    4 -> {
                        val shamt = (bit(c, 12) shl 5) or bits(c, 6, 2)
                        when (bits(c, 11, 10)) {
                            0 -> Encode.i(0x13, rs1p, 5, rs1p, shamt) // C.SRLI
                            1 -> Encode.i(0x13, rs1p, 5, rs1p, shamt or 0x400) // C.SRAI
                            2 -> Encode.i(0x13, rs1p, 7, rs1p, imm6) // C.ANDI
                            else -> {
                                val r2 = bits(c, 4, 2) + 8
                                if (bit(c, 12) == 0) when (bits(c, 6, 5)) {
                                    0 -> Encode.r(0x33, rs1p, 0, rs1p, r2, 0x20) // C.SUB
                                    1 -> Encode.r(0x33, rs1p, 4, rs1p, r2, 0) // C.XOR
                                    2 -> Encode.r(0x33, rs1p, 6, rs1p, r2, 0) // C.OR
                                    else -> Encode.r(0x33, rs1p, 7, rs1p, r2, 0) // C.AND
                                } else when (bits(c, 6, 5)) {
                                    0 -> Encode.r(0x3B, rs1p, 0, rs1p, r2, 0x20) // C.SUBW
                                    1 -> Encode.r(0x3B, rs1p, 0, rs1p, r2, 0) // C.ADDW
                                    else -> 0
                                }
                            }
                        }
                    }
                    5 -> Encode.j(0x6F, 0, jImm(c)) // C.J
                    6 -> Encode.b(0x63, 0, rs1p, 0, bImm(c)) // C.BEQZ
                    else -> Encode.b(0x63, 1, rs1p, 0, bImm(c)) // C.BNEZ
                }
            }
            2 -> when (f3) {
                0 -> Encode.i(0x13, rd, 1, rd, (bit(c, 12) shl 5) or bits(c, 6, 2)) // C.SLLI
                1 -> Encode.i(0x07, rd, 3, 2, (bit(c, 12) shl 5) or (bits(c, 6, 5) shl 3) or (bits(c, 4, 2) shl 6)) // C.FLDSP
                2 -> if (rd == 0) 0 else Encode.i(0x03, rd, 2, 2, (bit(c, 12) shl 5) or (bits(c, 6, 4) shl 2) or (bits(c, 3, 2) shl 6)) // C.LWSP
                3 -> if (rd == 0) 0 else Encode.i(0x03, rd, 3, 2, (bit(c, 12) shl 5) or (bits(c, 6, 5) shl 3) or (bits(c, 4, 2) shl 6)) // C.LDSP
                4 -> if (bit(c, 12) == 0) {
                    if (rs2 == 0) {
                        if (rd == 0) 0 else Encode.i(0x67, 0, 0, rd, 0) // C.JR
                    } else Encode.r(0x33, rd, 0, 0, rs2, 0) // C.MV
                } else {
                    if (rs2 == 0) {
                        if (rd == 0) 0x00100073 // C.EBREAK
                        else Encode.i(0x67, 1, 0, rd, 0) // C.JALR
                    } else Encode.r(0x33, rd, 0, rd, rs2, 0) // C.ADD
                }
                5 -> Encode.s(0x27, 3, 2, rs2, (bits(c, 12, 10) shl 3) or (bits(c, 9, 7) shl 6)) // C.FSDSP
                6 -> Encode.s(0x23, 2, 2, rs2, (bits(c, 12, 9) shl 2) or (bits(c, 8, 7) shl 6)) // C.SWSP
                else -> Encode.s(0x23, 3, 2, rs2, (bits(c, 12, 10) shl 3) or (bits(c, 9, 7) shl 6)) // C.SDSP
            }
            else -> 0
        }
    }

    private fun jImm(c: Int): Int = sext(
        (bit(c, 12) shl 11) or (bit(c, 11) shl 4) or (bits(c, 10, 9) shl 8) or (bit(c, 8) shl 10) or
            (bit(c, 7) shl 6) or (bit(c, 6) shl 7) or (bits(c, 5, 3) shl 1) or (bit(c, 2) shl 5), 12,
    )

    private fun bImm(c: Int): Int = sext(
        (bit(c, 12) shl 8) or (bits(c, 11, 10) shl 3) or (bits(c, 6, 5) shl 6) or
            (bits(c, 4, 3) shl 1) or (bit(c, 2) shl 5), 9,
    )
}

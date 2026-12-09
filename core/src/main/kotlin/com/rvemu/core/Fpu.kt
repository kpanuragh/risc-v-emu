package com.rvemu.core

import java.math.BigDecimal

/**
 * F and D extensions. Arithmetic is IEEE-754 binary32/binary64. Exception flags are computed
 * exactly using error-free transformations; directed rounding modes are supported for the
 * basic arithmetic operations and conversions.
 */
internal object Fpu {
    const val NX = 1
    const val UF = 2
    const val OF = 4
    const val DZ = 8
    const val NV = 16

    const val CANON_NAN_S = 0x7fc00000
    const val CANON_NAN_D = 0x7ff8000000000000L
    private const val BOX = -0x100000000L // upper 32 bits set

    private const val RNE = 0
    private const val RTZ = 1
    private const val RDN = 2
    private const val RUP = 3
    private const val RMM = 4

    // ---- register access ----
    fun getS(cpu: Cpu, r: Int): Int {
        val v = cpu.f[r]
        return if ((v and BOX) == BOX) v.toInt() else CANON_NAN_S
    }

    fun setS(cpu: Cpu, r: Int, bits: Int) {
        cpu.f[r] = BOX or (bits.toLong() and 0xFFFFFFFFL); cpu.markFpDirty()
    }

    fun setD(cpu: Cpu, r: Int, bits: Long) {
        cpu.f[r] = bits; cpu.markFpDirty()
    }

    private fun isSnanS(b: Int) = (b and 0x7f800000) == 0x7f800000 && (b and 0x7fffff) != 0 && (b and 0x400000) == 0
    private fun isSnanD(b: Long) = (b and 0x7ff0000000000000L) == 0x7ff0000000000000L &&
        (b and 0xfffffffffffffL) != 0L && (b and 0x8000000000000L) == 0L

    private fun isNanS(b: Int) = (b and 0x7f800000) == 0x7f800000 && (b and 0x7fffff) != 0
    private fun isNanD(b: Long) = (b and 0x7ff0000000000000L) == 0x7ff0000000000000L && (b and 0xfffffffffffffL) != 0L

    private fun illegal(inst: Int): Nothing = throw Trap(Csr.CAUSE_ILLEGAL_INSTRUCTION, inst.toLong() and 0xFFFFFFFFL)

    private fun rm(cpu: Cpu, inst: Int): Int {
        var r = (inst ushr 12) and 7
        if (r == 7) r = cpu.frm
        if (r > 4) illegal(inst)
        return r
    }

    fun execute(cpu: Cpu, inst: Int) {
        val op = inst and 0x7F
        val rd = (inst ushr 7) and 31
        val rs1 = (inst ushr 15) and 31
        val rs2 = (inst ushr 20) and 31
        val f3 = (inst ushr 12) and 7
        when (op) {
            0x07 -> { // FLW / FLD
                val addr = cpu.x[rs1] + (inst shr 20)
                when (f3) {
                    2 -> setS(cpu, rd, cpu.load(addr, 4).toInt())
                    3 -> setD(cpu, rd, cpu.load(addr, 8))
                    else -> illegal(inst)
                }
            }
            0x27 -> { // FSW / FSD
                val imm = ((inst shr 25) shl 5) or ((inst ushr 7) and 31)
                val addr = cpu.x[rs1] + imm
                when (f3) {
                    2 -> cpu.store(addr, 4, cpu.f[rs2])
                    3 -> cpu.store(addr, 8, cpu.f[rs2])
                    else -> illegal(inst)
                }
            }
            0x43, 0x47, 0x4B, 0x4F -> fma(cpu, inst, op, rd, rs1, rs2)
            0x53 -> opFp(cpu, inst, rd, rs1, rs2, f3)
            else -> illegal(inst)
        }
    }

    // =========================================================================
    // Rounding helpers
    // =========================================================================

    /** Adjust a round-to-nearest result r given the sign of the exact error (exact - r). */
    private fun directD(r: Double, errSign: Int, mode: Int): Double {
        if (errSign == 0) return r
        return when (mode) {
            RTZ -> if (r > 0 && errSign < 0) Math.nextDown(r) else if (r < 0 && errSign > 0) Math.nextUp(r) else r
            RDN -> if (errSign < 0) Math.nextDown(r) else r
            RUP -> if (errSign > 0) Math.nextUp(r) else r
            else -> r
        }
    }

    private fun directF(r: Float, errSign: Int, mode: Int): Float {
        if (errSign == 0) return r
        return when (mode) {
            RTZ -> if (r > 0 && errSign < 0) Math.nextDown(r) else if (r < 0 && errSign > 0) Math.nextUp(r) else r
            RDN -> if (errSign < 0) Math.nextDown(r) else r
            RUP -> if (errSign > 0) Math.nextUp(r) else r
            else -> r
        }
    }

    /**
     * Round an exact value represented as hi + lo (|lo| <= ulp(hi)/2, hi = RNE(exact)) to the
     * requested mode in double precision and compute flags.
     */
    private fun finishD(cpu: Cpu, hi: Double, lo: Double, mode: Int): Long {
        var r = hi
        var flags = 0
        if (lo != 0.0 || hi.isInfinite()) {
            if (lo != 0.0) flags = flags or NX
            if (mode == RMM && lo != 0.0) r = rmmFixD(hi, lo)
            else r = directD(hi, if (lo > 0) 1 else if (lo < 0) -1 else 0, mode)
        }
        if (r.isInfinite() && !hi.isInfinite()) flags = flags or OF or NX
        // Overflow under directed rounding saturates to the largest finite value.
        if (hi.isInfinite() && lo == 0.0 && flags and OF != 0) Unit
        if (r != 0.0 && Math.abs(r) < java.lang.Double.MIN_NORMAL && flags and NX != 0) flags = flags or UF
        if (Math.abs(r) == java.lang.Double.MIN_NORMAL && flags and NX != 0 && Math.abs(hi + lo) < java.lang.Double.MIN_NORMAL) flags = flags or UF
        cpu.fflags = cpu.fflags or flags
        return java.lang.Double.doubleToRawLongBits(r)
    }

    private fun rmmFixD(hi: Double, lo: Double): Double {
        // hi is round-to-nearest-even. Only differs from RMM on exact ties.
        val ulp = Math.ulp(hi)
        if (Math.abs(lo) * 2 == ulp) {
            // tie: round away from zero
            return if (hi > 0) (if (lo > 0) Math.nextUp(hi) else hi) else (if (lo < 0) Math.nextDown(hi) else hi)
        }
        return hi
    }

    /** Handles overflow for directed rounding modes. */
    private fun overflowD(sign: Boolean, mode: Int): Double = when (mode) {
        RTZ -> if (sign) -Double.MAX_VALUE else Double.MAX_VALUE
        RDN -> if (sign) Double.NEGATIVE_INFINITY else Double.MAX_VALUE
        RUP -> if (sign) -Double.MAX_VALUE else Double.POSITIVE_INFINITY
        else -> if (sign) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
    }

    private fun overflowF(sign: Boolean, mode: Int): Float = when (mode) {
        RTZ -> if (sign) -Float.MAX_VALUE else Float.MAX_VALUE
        RDN -> if (sign) Float.NEGATIVE_INFINITY else Float.MAX_VALUE
        RUP -> if (sign) -Float.MAX_VALUE else Float.POSITIVE_INFINITY
        else -> if (sign) Float.NEGATIVE_INFINITY else Float.POSITIVE_INFINITY
    }

    /** Exact rational value as BigDecimal (finite doubles only). */
    private fun bd(d: Double) = BigDecimal(d)

    /**
     * Round an exact BigDecimal value to double with the given mode, setting flags.
     * Used for the slow paths (overflow/underflow/directed rounding of FMA).
     */
    private fun roundBigToDouble(cpu: Cpu, exact: BigDecimal, mode: Int): Double {
        val nearest = exact.toDouble()
        var flags = 0
        if (nearest.isInfinite()) {
            cpu.fflags = cpu.fflags or OF or NX
            return overflowD(exact.signum() < 0, mode)
        }
        val cmp = exact.compareTo(bd(nearest))
        var r = nearest
        if (cmp != 0) {
            flags = flags or NX
            r = when (mode) {
                RNE -> nearest
                RMM -> {
                    // tie check
                    val other = if (cmp > 0) Math.nextUp(nearest) else Math.nextDown(nearest)
                    val dn = exact.subtract(bd(nearest)).abs()
                    val doo = exact.subtract(bd(other)).abs()
                    if (dn.compareTo(doo) == 0) (if (Math.abs(other) > Math.abs(nearest)) other else nearest) else nearest
                }
                else -> directD(nearest, cmp, mode)
            }
            if (r.isInfinite()) flags = flags or OF
            if (Math.abs(r) < java.lang.Double.MIN_NORMAL || (Math.abs(r) == java.lang.Double.MIN_NORMAL &&
                    exact.abs() < bd(java.lang.Double.MIN_NORMAL))) flags = flags or UF
        }
        if (r == 0.0 && exact.signum() == 0) r = 0.0
        cpu.fflags = cpu.fflags or flags
        return r
    }

    private fun roundBigToFloat(cpu: Cpu, exact: BigDecimal, mode: Int): Float {
        // Two-step: exact -> nearest float via double could double-round; do it carefully.
        var nearest = exact.toFloat()
        if (!nearest.isInfinite()) {
            // Correct a possible double-rounding error from BigDecimal.floatValue implementations.
            val cmp0 = exact.compareTo(BigDecimal(nearest.toDouble()))
            if (cmp0 != 0) {
                val other = if (cmp0 > 0) Math.nextUp(nearest) else Math.nextDown(nearest)
                if (!other.isInfinite()) {
                    val dn = exact.subtract(BigDecimal(nearest.toDouble())).abs()
                    val doo = exact.subtract(BigDecimal(other.toDouble())).abs()
                    val c = doo.compareTo(dn)
                    if (c < 0 || (c == 0 && (java.lang.Float.floatToRawIntBits(other) and 1) == 0)) nearest = other
                }
            }
        }
        var flags = 0
        if (nearest.isInfinite()) {
            cpu.fflags = cpu.fflags or OF or NX
            return overflowF(exact.signum() < 0, mode)
        }
        val cmp = exact.compareTo(BigDecimal(nearest.toDouble()))
        var r = nearest
        if (cmp != 0) {
            flags = flags or NX
            r = when (mode) {
                RNE -> nearest
                RMM -> {
                    val other = if (cmp > 0) Math.nextUp(nearest) else Math.nextDown(nearest)
                    val dn = exact.subtract(BigDecimal(nearest.toDouble())).abs()
                    val doo = exact.subtract(BigDecimal(other.toDouble())).abs()
                    if (dn.compareTo(doo) == 0) (if (Math.abs(other) > Math.abs(nearest)) other else nearest) else nearest
                }
                else -> directF(nearest, cmp, mode)
            }
            if (r.isInfinite()) flags = flags or OF
            if (Math.abs(r) < java.lang.Float.MIN_NORMAL || (Math.abs(r) == java.lang.Float.MIN_NORMAL &&
                    exact.abs() < BigDecimal(java.lang.Float.MIN_NORMAL.toDouble()))) flags = flags or UF
        }
        cpu.fflags = cpu.fflags or flags
        return r
    }

    // =========================================================================
    // Arithmetic
    // =========================================================================

    private const val OP_ADD = 0
    private const val OP_SUB = 1
    private const val OP_MUL = 2
    private const val OP_DIV = 3
    private const val OP_SQRT = 4

    private fun arithD(cpu: Cpu, opc: Int, a: Long, b: Long, mode: Int): Long {
        val x = java.lang.Double.longBitsToDouble(a)
        val y = java.lang.Double.longBitsToDouble(b)
        val snan = isSnanD(a) || (opc != OP_SQRT && isSnanD(b))
        if (isNanD(a) || (opc != OP_SQRT && isNanD(b))) {
            if (snan) cpu.fflags = cpu.fflags or NV
            return CANON_NAN_D
        }
        // Invalid operations
        val invalid = when (opc) {
            OP_ADD -> x.isInfinite() && y.isInfinite() && (x > 0) != (y > 0)
            OP_SUB -> x.isInfinite() && y.isInfinite() && (x > 0) == (y > 0)
            OP_MUL -> (x == 0.0 && y.isInfinite()) || (x.isInfinite() && y == 0.0)
            OP_DIV -> (x == 0.0 && y == 0.0) || (x.isInfinite() && y.isInfinite())
            else -> x < 0 && x != 0.0 // sqrt of negative (but -0 is fine)
        }
        if (invalid) {
            cpu.fflags = cpu.fflags or NV; return CANON_NAN_D
        }
        if (opc == OP_DIV && y == 0.0 && !x.isInfinite()) {
            cpu.fflags = cpu.fflags or DZ
            val neg = (a xor b) < 0
            return java.lang.Double.doubleToRawLongBits(if (neg) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY)
        }
        val r: Double = when (opc) {
            OP_ADD -> x + y
            OP_SUB -> x - y
            OP_MUL -> x * y
            OP_DIV -> x / y
            else -> Math.sqrt(x)
        }
        if (r.isInfinite() && !(x.isInfinite() || (opc != OP_SQRT && y.isInfinite()))) {
            cpu.fflags = cpu.fflags or OF or NX
            return java.lang.Double.doubleToRawLongBits(overflowD(r < 0, mode))
        }
        if (r.isInfinite() || x.isInfinite() || (opc != OP_SQRT && y.isInfinite())) {
            return java.lang.Double.doubleToRawLongBits(r)
        }
        if (r == 0.0 && (opc == OP_ADD || opc == OP_SUB)) {
            // Sums that round to zero are exactly zero.
            val yEff = if (opc == OP_SUB) -y else y
            val z = if (x == 0.0 && yEff == 0.0 && (1.0 / x < 0) == (1.0 / yEff < 0)) x
            else if (mode == RDN) -0.0 else 0.0
            return java.lang.Double.doubleToRawLongBits(z)
        }
        // Exact error term
        val tiny = Math.abs(r) < java.lang.Double.MIN_NORMAL * 4 || Math.abs(x) > 1e300 || Math.abs(y) > 1e300
        if (tiny) {
            // Slow exact path for values near the subnormal range or extreme magnitudes.
            val exact: BigDecimal? = when (opc) {
                OP_ADD -> bd(x).add(bd(y))
                OP_SUB -> bd(x).subtract(bd(y))
                OP_MUL -> bd(x).multiply(bd(y))
                else -> null
            }
            if (exact != null) {
                val res = roundBigToDouble(cpu, exact, mode)
                return java.lang.Double.doubleToRawLongBits(if (res == 0.0 && exact.signum() == 0) r else signedZero(res, r))
            }
        }
        val err: Double = when (opc) {
            OP_ADD -> twoSumErr(x, y, r)
            OP_SUB -> twoSumErr(x, -y, r)
            OP_MUL -> Fma.fma(x, y, -r)
            OP_DIV -> -Fma.fma(r, y, -x) / y // sign of (x - r*y)/y
            else -> -Fma.fma(r, r, -x) // sign of x - r*r
        }
        if (err == 0.0) return java.lang.Double.doubleToRawLongBits(r)
        return finishD(cpu, r, err, mode).let { bits ->
            val v = java.lang.Double.longBitsToDouble(bits)
            java.lang.Double.doubleToRawLongBits(signedZero(v, r))
        }
    }

    private fun signedZero(v: Double, ref: Double): Double =
        if (v == 0.0) (if (1.0 / ref < 0) -0.0 else 0.0).let { if (ref == 0.0) it else Math.copySign(0.0, ref) } else v

    private fun twoSumErr(a: Double, b: Double, s: Double): Double {
        val bb = s - a
        val err = (a - (s - bb)) + (b - bb)
        return err
    }

    private fun arithS(cpu: Cpu, opc: Int, a: Int, b: Int, mode: Int): Int {
        val snan = isSnanS(a) || (opc != OP_SQRT && isSnanS(b))
        if (isNanS(a) || (opc != OP_SQRT && isNanS(b))) {
            if (snan) cpu.fflags = cpu.fflags or NV
            return CANON_NAN_S
        }
        val x = java.lang.Float.intBitsToFloat(a)
        val y = java.lang.Float.intBitsToFloat(b)
        val invalid = when (opc) {
            OP_ADD -> x.isInfinite() && y.isInfinite() && (x > 0) != (y > 0)
            OP_SUB -> x.isInfinite() && y.isInfinite() && (x > 0) == (y > 0)
            OP_MUL -> (x == 0f && y.isInfinite()) || (x.isInfinite() && y == 0f)
            OP_DIV -> (x == 0f && y == 0f) || (x.isInfinite() && y.isInfinite())
            else -> x < 0 && x != 0f
        }
        if (invalid) {
            cpu.fflags = cpu.fflags or NV; return CANON_NAN_S
        }
        if (opc == OP_DIV && y == 0f && !x.isInfinite()) {
            cpu.fflags = cpu.fflags or DZ
            return java.lang.Float.floatToRawIntBits(if ((a xor b) < 0) Float.NEGATIVE_INFINITY else Float.POSITIVE_INFINITY)
        }
        if (x.isInfinite() || (opc != OP_SQRT && y.isInfinite())) {
            val r = when (opc) {
                OP_ADD -> x + y; OP_SUB -> x - y; OP_MUL -> x * y; OP_DIV -> x / y; else -> Math.sqrt(x.toDouble()).toFloat()
            }
            return java.lang.Float.floatToRawIntBits(r)
        }
        val xd = x.toDouble()
        val yd = y.toDouble()
        // Compute exactly in BigDecimal where needed (add/sub/mul are exact in BigDecimal; div/sqrt use double residues).
        val r: Float
        when (opc) {
            OP_ADD, OP_SUB, OP_MUL -> {
                val exact = when (opc) {
                    OP_ADD -> bd(xd).add(bd(yd))
                    OP_SUB -> bd(xd).subtract(bd(yd))
                    else -> bd(xd).multiply(bd(yd))
                }
                val nearest = when (opc) { OP_ADD -> x + y; OP_SUB -> x - y; else -> x * y }
                if (exact.signum() == 0) {
                    val z = if (opc == OP_MUL) nearest
                    else if (x == 0f && y == 0f) {
                        // signs of the effective operands differ -> +0 (or -0 in RDN)
                        val yEff = if (opc == OP_SUB) -y else y
                        val differ = (1f / x < 0) != (1f / yEff < 0)
                        if (differ) (if (mode == RDN) -0f else 0f) else nearest
                    } else if (mode == RDN) -0f else 0f
                    return java.lang.Float.floatToRawIntBits(z)
                }
                // Fast path: exact equals nearest
                if (!nearest.isInfinite() && exact.compareTo(BigDecimal(nearest.toDouble())) == 0) {
                    return java.lang.Float.floatToRawIntBits(nearest)
                }
                r = roundBigToFloat(cpu, exact, mode)
            }
            OP_DIV -> {
                // q = x/y exactly rational; use BigDecimal division with enough precision then compare.
                val nearest = x / y
                if (nearest.isInfinite()) {
                    cpu.fflags = cpu.fflags or OF or NX
                    return java.lang.Float.floatToRawIntBits(overflowF(nearest < 0, mode))
                }
                // residual sign: x - nearest*y (exact in BigDecimal)
                val res = bd(xd).subtract(BigDecimal(nearest.toDouble()).multiply(bd(yd)))
                if (res.signum() == 0) return java.lang.Float.floatToRawIntBits(nearest)
                val errSign = res.signum() * (if (y < 0) -1 else 1)
                r = roundWithErr(cpu, nearest, errSign, mode, isTie = {
                    // tie if 2x = (nearest + other) * y exactly
                    val other = if (errSign > 0) Math.nextUp(nearest) else Math.nextDown(nearest)
                    bd(xd).multiply(BigDecimal(2)).compareTo(
                        BigDecimal(nearest.toDouble()).add(BigDecimal(other.toDouble())).multiply(bd(yd)),
                    ) == 0
                })
            }
            else -> {
                val nearest = Math.sqrt(xd).toFloat()
                // double sqrt then round to float is correctly rounded (p=53 >= 2*24+2)
                val res = bd(xd).subtract(BigDecimal(nearest.toDouble()).multiply(BigDecimal(nearest.toDouble())))
                if (res.signum() == 0) return java.lang.Float.floatToRawIntBits(nearest)
                r = roundWithErr(cpu, nearest, res.signum(), mode, isTie = { false })
            }
        }
        return java.lang.Float.floatToRawIntBits(r)
    }

    private inline fun roundWithErr(cpu: Cpu, nearest: Float, errSign: Int, mode: Int, isTie: () -> Boolean): Float {
        var flags = NX
        val r = when (mode) {
            RNE -> nearest
            RMM -> if (isTie()) {
                val other = if (errSign > 0) Math.nextUp(nearest) else Math.nextDown(nearest)
                if (Math.abs(other) > Math.abs(nearest)) other else nearest
            } else nearest
            else -> directF(nearest, errSign, mode)
        }
        if (r.isInfinite()) flags = flags or OF
        if (Math.abs(r) < java.lang.Float.MIN_NORMAL) flags = flags or UF
        else if (Math.abs(r) == java.lang.Float.MIN_NORMAL && Math.abs(nearest) < java.lang.Float.MIN_NORMAL) flags = flags or UF
        cpu.fflags = cpu.fflags or flags
        return r
    }

    // =========================================================================
    // FMA
    // =========================================================================

    private fun fma(cpu: Cpu, inst: Int, op: Int, rd: Int, rs1: Int, rs2: Int) {
        val rs3 = inst ushr 27
        val fmt = (inst ushr 25) and 3
        val mode = rm(cpu, inst)
        val negProd = op == 0x4B || op == 0x4F
        val negAdd = op == 0x47 || op == 0x4F
        when (fmt) {
            0 -> {
                val a = getS(cpu, rs1); val b = getS(cpu, rs2); val c = getS(cpu, rs3)
                setS(cpu, rd, fmaS(cpu, a, b, c, negProd, negAdd, mode))
            }
            1 -> setD(cpu, rd, fmaD(cpu, cpu.f[rs1], cpu.f[rs2], cpu.f[rs3], negProd, negAdd, mode))
            else -> illegal(inst)
        }
    }

    private fun fmaS(cpu: Cpu, a: Int, b: Int, c: Int, negProd: Boolean, negAdd: Boolean, mode: Int): Int {
        val x = java.lang.Float.intBitsToFloat(a)
        val y = java.lang.Float.intBitsToFloat(b)
        val z = java.lang.Float.intBitsToFloat(c)
        val infTimesZero = (x == 0f && y.isInfinite()) || (x.isInfinite() && y == 0f)
        if (isNanS(a) || isNanS(b) || isNanS(c)) {
            if (isSnanS(a) || isSnanS(b) || isSnanS(c) || infTimesZero) cpu.fflags = cpu.fflags or NV
            return CANON_NAN_S
        }
        if (infTimesZero) {
            cpu.fflags = cpu.fflags or NV; return CANON_NAN_S
        }
        var px = x.toDouble() * y.toDouble() // exact
        if (negProd) px = -px
        val zz = if (negAdd) -z.toDouble() else z.toDouble()
        if (px.isInfinite() || zz.isInfinite()) {
            if (px.isInfinite() && zz.isInfinite() && (px > 0) != (zz > 0)) {
                cpu.fflags = cpu.fflags or NV; return CANON_NAN_S
            }
            return java.lang.Float.floatToRawIntBits((px + zz).toFloat())
        }
        val exact = bd(px).add(bd(zz))
        if (exact.signum() == 0) {
            val sum = px + zz
            val zero = if (px == 0.0 && zz == 0.0) {
                if ((1.0 / px < 0) && (1.0 / zz < 0)) -0f else if (mode == RDN && ((1.0 / px < 0) || (1.0 / zz < 0))) -0f else 0f
            } else if (mode == RDN) -0f else 0f
            return java.lang.Float.floatToRawIntBits(if (sum == 0.0) zero else sum.toFloat())
        }
        return java.lang.Float.floatToRawIntBits(roundBigToFloat(cpu, exact, mode))
    }

    private fun fmaD(cpu: Cpu, a: Long, b: Long, c: Long, negProd: Boolean, negAdd: Boolean, mode: Int): Long {
        val x = java.lang.Double.longBitsToDouble(a)
        val y = java.lang.Double.longBitsToDouble(b)
        val z = java.lang.Double.longBitsToDouble(c)
        val infTimesZero = (x == 0.0 && y.isInfinite()) || (x.isInfinite() && y == 0.0)
        if (isNanD(a) || isNanD(b) || isNanD(c)) {
            if (isSnanD(a) || isSnanD(b) || isSnanD(c) || infTimesZero) cpu.fflags = cpu.fflags or NV
            return CANON_NAN_D
        }
        if (infTimesZero) {
            cpu.fflags = cpu.fflags or NV; return CANON_NAN_D
        }
        val xs = if (negProd) -x else x
        val zz = if (negAdd) -z else z
        if (xs.isInfinite() || y.isInfinite() || zz.isInfinite()) {
            val p = xs * y
            if (p.isInfinite() && zz.isInfinite() && (p > 0) != (zz > 0)) {
                cpu.fflags = cpu.fflags or NV; return CANON_NAN_D
            }
            return java.lang.Double.doubleToRawLongBits(p + zz)
        }
        val exact = bd(xs).multiply(bd(y)).add(bd(zz))
        if (exact.signum() == 0) {
            val p = xs * y
            val bothNegZero = p == 0.0 && zz == 0.0 && (1.0 / p < 0) && (1.0 / zz < 0)
            val r = if (bothNegZero) -0.0 else if (mode == RDN) -0.0 else 0.0
            val res = if (p == 0.0 && zz == 0.0) (if (bothNegZero) -0.0 else if (mode == RDN && ((1.0 / p < 0) || (1.0 / zz < 0))) -0.0 else 0.0) else r
            return java.lang.Double.doubleToRawLongBits(res)
        }
        return java.lang.Double.doubleToRawLongBits(roundBigToDouble(cpu, exact, mode))
    }

    // =========================================================================
    // OP-FP
    // =========================================================================

    private fun opFp(cpu: Cpu, inst: Int, rd: Int, rs1: Int, rs2: Int, f3: Int) {
        val funct7 = inst ushr 25
        val fmt = funct7 and 3
        if (fmt > 1) illegal(inst)
        val dbl = fmt == 1
        when (funct7 shr 2) {
            0x00, 0x01, 0x02, 0x03 -> { // FADD FSUB FMUL FDIV
                val opc = funct7 shr 2
                val mode = rm(cpu, inst)
                if (dbl) setD(cpu, rd, arithD(cpu, opc, cpu.f[rs1], cpu.f[rs2], mode))
                else setS(cpu, rd, arithS(cpu, opc, getS(cpu, rs1), getS(cpu, rs2), mode))
            }
            0x0B -> { // FSQRT
                if (rs2 != 0) illegal(inst)
                val mode = rm(cpu, inst)
                if (dbl) setD(cpu, rd, arithD(cpu, OP_SQRT, cpu.f[rs1], 0, mode))
                else setS(cpu, rd, arithS(cpu, OP_SQRT, getS(cpu, rs1), 0, mode))
            }
            0x04 -> { // FSGNJ
                if (dbl) {
                    val a = cpu.f[rs1]; val b = cpu.f[rs2]
                    val sign = when (f3) {
                        0 -> b and Long.MIN_VALUE
                        1 -> b.inv() and Long.MIN_VALUE
                        2 -> (a xor b) and Long.MIN_VALUE
                        else -> illegal(inst)
                    }
                    setD(cpu, rd, (a and Long.MAX_VALUE) or sign)
                } else {
                    val a = getS(cpu, rs1); val b = getS(cpu, rs2)
                    val sign = when (f3) {
                        0 -> b and Int.MIN_VALUE
                        1 -> b.inv() and Int.MIN_VALUE
                        2 -> (a xor b) and Int.MIN_VALUE
                        else -> illegal(inst)
                    }
                    setS(cpu, rd, (a and Int.MAX_VALUE) or sign)
                }
            }
            0x05 -> { // FMIN / FMAX
                if (f3 > 1) illegal(inst)
                val isMax = f3 == 1
                if (dbl) {
                    val a = cpu.f[rs1]; val b = cpu.f[rs2]
                    if (isSnanD(a) || isSnanD(b)) cpu.fflags = cpu.fflags or NV
                    val r = when {
                        isNanD(a) && isNanD(b) -> CANON_NAN_D
                        isNanD(a) -> b
                        isNanD(b) -> a
                        else -> {
                            val x = java.lang.Double.longBitsToDouble(a)
                            val y = java.lang.Double.longBitsToDouble(b)
                            if (x == y) { // handles +-0
                                if (isMax) (if (a < 0) b else a) else (if (a < 0) a else b)
                            } else if ((x < y) != isMax) a else b
                        }
                    }
                    setD(cpu, rd, r)
                } else {
                    val a = getS(cpu, rs1); val b = getS(cpu, rs2)
                    if (isSnanS(a) || isSnanS(b)) cpu.fflags = cpu.fflags or NV
                    val r = when {
                        isNanS(a) && isNanS(b) -> CANON_NAN_S
                        isNanS(a) -> b
                        isNanS(b) -> a
                        else -> {
                            val x = java.lang.Float.intBitsToFloat(a)
                            val y = java.lang.Float.intBitsToFloat(b)
                            if (x == y) {
                                if (isMax) (if (a < 0) b else a) else (if (a < 0) a else b)
                            } else if ((x < y) != isMax) a else b
                        }
                    }
                    setS(cpu, rd, r)
                }
            }
            0x08 -> { // FCVT.S.D / FCVT.D.S
                val mode = rm(cpu, inst)
                if (dbl) {
                    if (rs2 != 0) illegal(inst)
                    val a = getS(cpu, rs1)
                    if (isNanS(a)) {
                        if (isSnanS(a)) cpu.fflags = cpu.fflags or NV
                        setD(cpu, rd, CANON_NAN_D)
                    } else setD(cpu, rd, java.lang.Double.doubleToRawLongBits(java.lang.Float.intBitsToFloat(a).toDouble()))
                } else {
                    if (rs2 != 1) illegal(inst)
                    val a = cpu.f[rs1]
                    if (isNanD(a)) {
                        if (isSnanD(a)) cpu.fflags = cpu.fflags or NV
                        setS(cpu, rd, CANON_NAN_S)
                    } else {
                        val d = java.lang.Double.longBitsToDouble(a)
                        val r = if (d.isInfinite() || d == 0.0) d.toFloat() else {
                            val near = d.toFloat()
                            if (!near.isInfinite() && near.toDouble() == d) near
                            else roundBigToFloat(cpu, bd(d), mode)
                        }
                        setS(cpu, rd, java.lang.Float.floatToRawIntBits(r))
                    }
                }
            }
            0x14 -> { // FEQ FLT FLE
                val r: Boolean
                if (dbl) {
                    val a = cpu.f[rs1]; val b = cpu.f[rs2]
                    val anyNan = isNanD(a) || isNanD(b)
                    if (f3 == 2) {
                        if (isSnanD(a) || isSnanD(b)) cpu.fflags = cpu.fflags or NV
                    } else if (anyNan) cpu.fflags = cpu.fflags or NV
                    val x = java.lang.Double.longBitsToDouble(a)
                    val y = java.lang.Double.longBitsToDouble(b)
                    r = !anyNan && when (f3) { 0 -> x <= y; 1 -> x < y; 2 -> x == y; else -> illegal(inst) }
                } else {
                    val a = getS(cpu, rs1); val b = getS(cpu, rs2)
                    val anyNan = isNanS(a) || isNanS(b)
                    if (f3 == 2) {
                        if (isSnanS(a) || isSnanS(b)) cpu.fflags = cpu.fflags or NV
                    } else if (anyNan) cpu.fflags = cpu.fflags or NV
                    val x = java.lang.Float.intBitsToFloat(a)
                    val y = java.lang.Float.intBitsToFloat(b)
                    r = !anyNan && when (f3) { 0 -> x <= y; 1 -> x < y; 2 -> x == y; else -> illegal(inst) }
                }
                if (rd != 0) cpu.x[rd] = if (r) 1L else 0L
                cpu.markFpDirty()
            }
            0x18 -> { // FCVT.int.fp
                val mode = rm(cpu, inst)
                val v: Double
                val nan: Boolean
                if (dbl) {
                    nan = isNanD(cpu.f[rs1]); v = java.lang.Double.longBitsToDouble(cpu.f[rs1])
                } else {
                    val s = getS(cpu, rs1); nan = isNanS(s); v = java.lang.Float.intBitsToFloat(s).toDouble()
                }
                val res = when (rs2) {
                    0 -> cvtToInt(cpu, v, nan, mode, -2147483648.0, 2147483647.0, false).toInt().toLong()
                    1 -> cvtToInt(cpu, v, nan, mode, 0.0, 4294967295.0, true).toInt().toLong()
                    2 -> cvtToLong(cpu, v, nan, mode)
                    3 -> cvtToULong(cpu, v, nan, mode)
                    else -> illegal(inst)
                }
                if (rd != 0) cpu.x[rd] = res
                cpu.markFpDirty()
            }
            0x1A -> { // FCVT.fp.int
                val mode = rm(cpu, inst)
                val src = cpu.x[rs1]
                val big: BigDecimal
                val near: Double
                when (rs2) {
                    0 -> { val i = src.toInt(); big = BigDecimal(i); near = i.toDouble() }
                    1 -> { val i = src.toInt().toLong() and 0xFFFFFFFFL; big = BigDecimal(i); near = i.toDouble() }
                    2 -> { big = BigDecimal(src); near = src.toDouble() }
                    3 -> { big = BigDecimal(java.lang.Long.toUnsignedString(src)); near = big.toDouble() }
                    else -> illegal(inst)
                }
                if (dbl) {
                    val exactNear = rs2 <= 1 || BigDecimal(near).compareTo(big) == 0
                    setD(cpu, rd, java.lang.Double.doubleToRawLongBits(if (exactNear) near else roundBigToDouble(cpu, big, mode)))
                } else {
                    val nf = near.toFloat()
                    val exactNear = !nf.isInfinite() && BigDecimal(nf.toDouble()).compareTo(big) == 0
                    setS(cpu, rd, java.lang.Float.floatToRawIntBits(if (exactNear) nf else roundBigToFloat(cpu, big, mode)))
                }
            }
            0x1C -> { // FMV.X / FCLASS
                if (rs2 != 0) illegal(inst)
                val r = when (f3) {
                    0 -> if (dbl) cpu.f[rs1] else cpu.f[rs1].toInt().toLong()
                    1 -> if (dbl) classD(cpu.f[rs1]).toLong() else classS(getS(cpu, rs1)).toLong()
                    else -> illegal(inst)
                }
                if (rd != 0) cpu.x[rd] = r
            }
            0x1E -> { // FMV.W.X / FMV.D.X
                if (rs2 != 0 || f3 != 0) illegal(inst)
                if (dbl) setD(cpu, rd, cpu.x[rs1]) else setS(cpu, rd, cpu.x[rs1].toInt())
            }
            else -> illegal(inst)
        }
    }

    private fun roundToIntegral(v: Double, mode: Int): Double = when (mode) {
        RNE -> Math.rint(v)
        RTZ -> if (v < 0) Math.ceil(v) else Math.floor(v)
        RDN -> Math.floor(v)
        RUP -> Math.ceil(v)
        else -> {
            val a = Math.abs(v)
            val fl = Math.floor(a)
            Math.copySign(if (a - fl >= 0.5) fl + 1 else fl, v)
        }
    }

    private fun cvtToInt(cpu: Cpu, v: Double, nan: Boolean, mode: Int, min: Double, max: Double, unsigned: Boolean): Long {
        if (nan) {
            cpu.fflags = cpu.fflags or NV; return max.toLong()
        }
        val r = roundToIntegral(v, mode)
        if (r < min || r > max) {
            cpu.fflags = cpu.fflags or NV
            return if (r < min) min.toLong() else max.toLong()
        }
        if (r != v) cpu.fflags = cpu.fflags or NX
        return r.toLong()
    }

    private fun cvtToLong(cpu: Cpu, v: Double, nan: Boolean, mode: Int): Long {
        if (nan) {
            cpu.fflags = cpu.fflags or NV; return Long.MAX_VALUE
        }
        val r = roundToIntegral(v, mode)
        if (r >= 9.223372036854775807E18 || r < -9.223372036854775807E18) {
            cpu.fflags = cpu.fflags or NV
            return if (r < 0) Long.MIN_VALUE else Long.MAX_VALUE
        }
        if (r != v) cpu.fflags = cpu.fflags or NX
        return r.toLong()
    }

    private fun cvtToULong(cpu: Cpu, v: Double, nan: Boolean, mode: Int): Long {
        if (nan) {
            cpu.fflags = cpu.fflags or NV; return -1L
        }
        val r = roundToIntegral(v, mode)
        if (r >= 1.8446744073709552E19) {
            cpu.fflags = cpu.fflags or NV; return -1L
        }
        if (r < 0) {
            cpu.fflags = cpu.fflags or NV; return 0L
        }
        if (r != v) cpu.fflags = cpu.fflags or NX
        return if (r >= 9.223372036854775807E18) (r - 9.223372036854775807E18).toLong() + Long.MIN_VALUE else r.toLong()
    }

    private fun classS(b: Int): Int {
        val neg = b < 0
        val exp = (b ushr 23) and 0xFF
        val man = b and 0x7FFFFF
        return when {
            exp == 0xFF && man == 0 -> if (neg) 1 shl 0 else 1 shl 7
            exp == 0xFF -> if (man and 0x400000 != 0) 1 shl 9 else 1 shl 8
            exp == 0 && man == 0 -> if (neg) 1 shl 3 else 1 shl 4
            exp == 0 -> if (neg) 1 shl 2 else 1 shl 5
            else -> if (neg) 1 shl 1 else 1 shl 6
        }
    }

    private fun classD(b: Long): Int {
        val neg = b < 0
        val exp = ((b ushr 52) and 0x7FF).toInt()
        val man = b and 0xFFFFFFFFFFFFFL
        return when {
            exp == 0x7FF && man == 0L -> if (neg) 1 shl 0 else 1 shl 7
            exp == 0x7FF -> if (man and 0x8000000000000L != 0L) 1 shl 9 else 1 shl 8
            exp == 0 && man == 0L -> if (neg) 1 shl 3 else 1 shl 4
            exp == 0 -> if (neg) 1 shl 2 else 1 shl 5
            else -> if (neg) 1 shl 1 else 1 shl 6
        }
    }
}

/** Fused multiply-add with a fallback for platforms without Math.fma (Android < 13). */
internal object Fma {
    private val hasNative: Boolean = try {
        Math::class.java.getMethod("fma", Double::class.javaPrimitiveType, Double::class.javaPrimitiveType, Double::class.javaPrimitiveType)
        true
    } catch (t: Throwable) {
        false
    }

    fun fma(a: Double, b: Double, c: Double): Double {
        if (hasNative) return Math.fma(a, b, c)
        if (a.isNaN() || b.isNaN() || c.isNaN() || a.isInfinite() || b.isInfinite() || c.isInfinite()) return a * b + c
        val exact = BigDecimal(a).multiply(BigDecimal(b)).add(BigDecimal(c))
        if (exact.signum() == 0) return a * b + c
        return exact.toDouble()
    }
}

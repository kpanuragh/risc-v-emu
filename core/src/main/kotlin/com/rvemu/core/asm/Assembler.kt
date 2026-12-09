package com.rvemu.core.asm

import com.rvemu.core.Csr
import com.rvemu.core.Encode
import java.io.ByteArrayOutputStream

class AsmMessage(val line: Int, val message: String) {
    override fun toString() = "line $line: $message"
}

class AssemblyResult(
    /** Flat binary image to load at [base] (does not include trailing .bss). */
    val image: ByteArray,
    val base: Long,
    val entry: Long,
    val symbols: Map<String, Long>,
    val errors: List<AsmMessage>,
    /** Source line (1-based) of each emitted statement, keyed by address. */
    val addressToLine: Map<Long, Int>,
    val sections: List<Section>,
) {
    class Section(val name: String, val address: Long, val size: Long)

    val ok get() = errors.isEmpty()
    val lineToAddress: Map<Int, Long> by lazy {
        val m = HashMap<Int, Long>()
        for ((a, l) in addressToLine) { val e = m[l]; if (e == null || a < e) m[l] = a }
        m
    }
}

/**
 * Two-pass (iterative layout) RISC-V assembler for RV64GC using GNU assembler syntax.
 * Produces a flat binary. Compressed instructions are never emitted (all instructions are 32-bit).
 */
class Assembler {
    private class Stmt(val line: Int, val labels: List<String>, val op: String, val args: String) {
        var reserved = 0
        var section = 0
        var offset = 0L
    }

    private class SectionState(val name: String) {
        var size = 0L
        var align = 16L
        var base = 0L
        val out = ByteArrayOutputStream()
        val kind: Int
            get() = when {
                name.startsWith(".text") || name == ".init" -> 0
                name.startsWith(".rodata") || name.startsWith(".srodata") -> 1
                name.startsWith(".bss") || name.startsWith(".sbss") || name.startsWith(".tbss") -> 3
                else -> 2
            }
    }

    private val stmts = ArrayList<Stmt>()
    private val errors = ArrayList<AsmMessage>()
    private val errorLines = HashSet<Int>()
    private var sections = ArrayList<SectionState>()
    private var symbols = HashMap<String, Long>()
    private var localLabels = HashMap<String, MutableList<Pair<Int, Long>>>() // "1" -> [(stmtIndex, addr)]
    private var finalPass = false
    private var curIndex = 0
    private var curPc = 0L
    private val auipcTargets = HashMap<Long, Long>()

    fun assemble(source: String, base: Long = 0x80000000L): AssemblyResult {
        parse(source)
        layout(base)
        // Final emission
        finalPass = true
        val addrToLine = HashMap<Long, Int>()
        for (s in sections) s.out.reset()
        var cur = sectionIndex(".text")
        for ((i, st) in stmts.withIndex()) {
            curIndex = i
            if (isSectionDirective(st.op)) { cur = sectionIndex(sectionName(st)); continue }
            val sec = sections[cur]
            val addr = sec.base + sec.out.size()
            curPc = addr
            val bytes = try {
                emit(st, addr)
            } catch (e: AsmError) {
                error(st.line, e.message ?: "error"); ByteArray(0)
            } catch (e: UnresolvedSymbol) {
                error(st.line, e.message ?: "undefined symbol"); ByteArray(0)
            } catch (e: Exception) {
                error(st.line, e.toString()); ByteArray(0)
            }
            val out = if (bytes.size < st.reserved) padTo(bytes, st.reserved, isCode(st.op)) else bytes
            if (out.size > st.reserved && errorLines.isEmpty()) error(st.line, "internal error: size changed (${out.size} > ${st.reserved})")
            if (out.isNotEmpty() && !st.op.startsWith(".")) addrToLine[addr] = st.line
            sec.out.write(out, 0, minOf(out.size, maxOf(st.reserved, 0)))
        }
        // Build image
        val ordered = sections.filter { it.size > 0 }.sortedBy { it.base }
        val nonBss = ordered.filter { it.kind != 3 }
        val end = nonBss.maxOfOrNull { it.base + it.size } ?: base
        val image = ByteArray((end - base).toInt().coerceAtLeast(0))
        for (s in nonBss) {
            val b = s.out.toByteArray()
            System.arraycopy(b, 0, image, (s.base - base).toInt(), minOf(b.size, image.size - (s.base - base).toInt()))
        }
        val entry = symbols["_start"] ?: symbols["main"] ?: sections[sectionIndex(".text")].base
        return AssemblyResult(
            image, base, entry, HashMap(symbols), errors.sortedBy { it.line }, addrToLine,
            ordered.map { AssemblyResult.Section(it.name, it.base, it.size) },
        )
    }

    private fun padTo(b: ByteArray, size: Int, code: Boolean): ByteArray {
        val out = b.copyOf(size)
        if (code) {
            var i = b.size
            while (i + 4 <= size) { // nop = 0x00000013
                out[i] = 0x13; out[i + 1] = 0; out[i + 2] = 0; out[i + 3] = 0; i += 4
            }
        }
        return out
    }

    private fun isCode(op: String) = !op.startsWith(".")

    private fun error(line: Int, msg: String) {
        if (errorLines.add(line * 1000 + (msg.hashCode() and 0x3FF))) errors += AsmMessage(line, msg)
    }

    // =====================================================================
    // Parsing
    // =====================================================================

    private fun stripBlockComments(src: String): String {
        val sb = StringBuilder(src.length)
        var i = 0
        var inStr = false
        while (i < src.length) {
            val c = src[i]
            if (!inStr && c == '/' && i + 1 < src.length && src[i + 1] == '*') {
                i += 2
                while (i < src.length && !(src[i] == '*' && i + 1 < src.length && src[i + 1] == '/')) {
                    if (src[i] == '\n') sb.append('\n')
                    i++
                }
                i += 2
                continue
            }
            if (c == '"') inStr = !inStr
            if (c == '\n') inStr = false
            if (c == '\\' && inStr && i + 1 < src.length) { sb.append(c).append(src[i + 1]); i += 2; continue }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    /** Strip '#' and '//' comments outside of quotes; split on ';'. */
    private fun splitLine(line: String): List<String> {
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        var inStr = false
        var inChr = false
        while (i < line.length) {
            val c = line[i]
            if (inStr || inChr) {
                cur.append(c)
                if (c == '\\' && i + 1 < line.length) { cur.append(line[i + 1]); i += 2; continue }
                if (inStr && c == '"') inStr = false
                else if (inChr && c == '\'') inChr = false
                i++; continue
            }
            when {
                c == '"' -> { inStr = true; cur.append(c) }
                c == '\'' -> { inChr = true; cur.append(c) }
                c == '#' -> break
                c == '/' && i + 1 < line.length && line[i + 1] == '/' -> break
                c == ';' -> { parts += cur.toString(); cur.clear() }
                else -> cur.append(c)
            }
            i++
        }
        parts += cur.toString()
        return parts
    }

    private val labelRe = Regex("""^\s*([A-Za-z_.$][\w.$]*|\d+)\s*:(?!=)""")
    private val assignRe = Regex("""^\s*([A-Za-z_.$][\w.$]*)\s*=\s*(.+)$""")

    private fun parse(source: String) {
        val lines = stripBlockComments(source).split('\n')
        for ((idx, raw) in lines.withIndex()) {
            val lineNo = idx + 1
            for (part in splitLine(raw)) {
                var rest = part
                val labels = ArrayList<String>()
                while (true) {
                    val m = labelRe.find(rest) ?: break
                    labels += m.groupValues[1]
                    rest = rest.substring(m.range.last + 1)
                }
                val t = rest.trim()
                if (t.isEmpty()) {
                    if (labels.isNotEmpty()) stmts += Stmt(lineNo, labels, "", "")
                    continue
                }
                val am = assignRe.find(t)
                if (am != null && !t.startsWith(".")) {
                    stmts += Stmt(lineNo, labels, ".set", am.groupValues[1] + ", " + am.groupValues[2])
                    continue
                }
                val sp = t.indexOfFirst { it.isWhitespace() }
                val op = (if (sp < 0) t else t.substring(0, sp)).lowercase()
                val args = if (sp < 0) "" else t.substring(sp + 1).trim()
                stmts += Stmt(lineNo, labels, op, args)
            }
        }
    }

    // =====================================================================
    // Layout
    // =====================================================================

    private fun isSectionDirective(op: String) = op == ".text" || op == ".data" || op == ".bss" ||
        op == ".rodata" || op == ".section" || op == ".pushsection" || op == ".popsection"

    private fun sectionName(st: Stmt): String = when (st.op) {
        ".text" -> ".text"
        ".data" -> ".data"
        ".bss" -> ".bss"
        ".rodata" -> ".rodata"
        ".popsection" -> ".text"
        else -> st.args.split(',')[0].trim().ifEmpty { ".text" }
    }

    private fun sectionIndex(name: String): Int {
        val i = sections.indexOfFirst { it.name == name }
        if (i >= 0) return i
        sections.add(SectionState(name))
        return sections.size - 1
    }

    private fun layout(base: Long) {
        sectionIndex(".text")
        var prevSymbols: Map<String, Long>? = null
        for (iter in 0 until 30) {
            finalPass = false
            for (s in sections) s.size = 0
            val labelPos = ArrayList<Triple<String, Int, Long>>() // name, section, offset
            val locals = HashMap<String, MutableList<Triple<Int, Int, Long>>>()
            val sets = ArrayList<Pair<String, Stmt>>()
            var cur = sectionIndex(".text")
            for ((i, st) in stmts.withIndex()) {
                curIndex = i
                if (isSectionDirective(st.op)) { cur = sectionIndex(sectionName(st)); continue }
                val sec = sections[cur]
                st.section = cur
                st.offset = sec.size
                for (l in st.labels) {
                    if (l.all { it.isDigit() }) locals.getOrPut(l) { ArrayList() } += Triple(i, cur, sec.size)
                    else labelPos += Triple(l, cur, sec.size)
                }
                curPc = sec.base + sec.size
                val size = try {
                    sizeOf(st, sec)
                } catch (e: Exception) {
                    if (iter > 0 && st.op.startsWith(".")) error(st.line, e.message ?: "error")
                    0
                }
                st.reserved = if (st.op.startsWith(".")) size else maxOf(st.reserved, size)
                sec.size += st.reserved
                if (st.op == ".set" || st.op == ".equ" || st.op == ".equiv") sets += st.args.substringBefore(',').trim() to st
            }
            // Assign section bases in kind order
            var addr = base
            val order = sections.indices.sortedWith(compareBy({ sections[it].kind }, { it }))
            for ((k, si) in order.withIndex()) {
                val s = sections[si]
                if (k > 0) addr = (addr + s.align - 1) and (s.align - 1).inv()
                s.base = addr
                addr += s.size
            }
            val newSyms = HashMap<String, Long>()
            for ((n, s, o) in labelPos) {
                if (iter == 0 && newSyms.containsKey(n)) error(stmts.first { n in it.labels }.line, "symbol '$n' redefined")
                newSyms[n] = sections[s].base + o
            }
            localLabels = HashMap()
            for ((n, list) in locals) localLabels[n] = list.map { (i, s, o) -> i to sections[s].base + o }.toMutableList()
            symbols = newSyms
            // Evaluate .set/.equ symbols (they may reference labels)
            for (k in 0 until 3) for ((name, st) in sets) {
                try {
                    curIndex = stmts.indexOf(st)
                    curPc = sections[st.section].base + st.offset
                    symbols[name] = eval(st.args.substringAfter(',').trim())
                } catch (e: Exception) {
                }
            }
            if (symbols == prevSymbols) break
            prevSymbols = HashMap(symbols)
        }
    }

    private fun sizeOf(st: Stmt, sec: SectionState): Int {
        if (st.op.isEmpty()) return 0
        if (st.op.startsWith(".")) {
            return directive(st, sec, sizeOnly = true)?.size ?: 0
        }
        return try {
            encode(st).size * 4
        } catch (e: AsmError) {
            0
        } catch (e: UnresolvedSymbol) {
            0
        }
    }

    // =====================================================================
    // Symbols & expressions
    // =====================================================================

    private fun resolve(name: String): Long {
        if (name == ".") return curPc
        if (name.length > 1 && name.dropLast(1).all { it.isDigit() } && (name.endsWith("b") || name.endsWith("f"))) {
            val list = localLabels[name.dropLast(1)]
            if (list != null) {
                if (name.endsWith("b")) {
                    list.lastOrNull { it.first <= curIndex }?.let { return it.second }
                } else {
                    list.firstOrNull { it.first > curIndex }?.let { return it.second }
                }
            }
            if (finalPass) throw UnresolvedSymbol(name)
            return curPc
        }
        symbols[name]?.let { return it }
        if (finalPass) throw UnresolvedSymbol(name)
        return curPc // layout estimate
    }

    private fun reloc(fn: String, v: Long, arg: String): Long = when (fn) {
        "hi" -> ((v + 0x800) shr 12) and 0xFFFFF
        "lo" -> sext12(v)
        "pcrel_hi" -> ((v - curPc + 0x800) shr 12) and 0xFFFFF
        "pcrel_lo" -> {
            val labelAddr = eval(arg)
            val delta = auipcTargets[labelAddr]
            if (delta == null) {
                if (finalPass) throw AsmError("%pcrel_lo: no matching auipc with %pcrel_hi at '$arg'")
                0L
            } else sext12(delta)
        }
        else -> throw AsmError("unknown relocation %$fn")
    }

    private fun eval(expr: String): Long {
        if (expr.isBlank()) throw AsmError("missing expression")
        return ExprParser(expr, ::resolve, ::reloc).parse()
    }

    private fun sext12(v: Long): Long = ((v and 0xFFF) xor 0x800) - 0x800

    // =====================================================================
    // Directives
    // =====================================================================

    private fun emit(st: Stmt, addr: Long): ByteArray {
        if (st.op.isEmpty()) return ByteArray(0)
        if (st.op.startsWith(".")) {
            val sec = sections[st.section]
            return directive(st, sec, sizeOnly = false) ?: ByteArray(0)
        }
        val words = encode(st)
        val b = ByteArray(words.size * 4)
        for ((i, w) in words.withIndex()) for (k in 0 until 4) b[i * 4 + k] = (w ushr (8 * k)).toByte()
        return b
    }

    private fun directive(st: Stmt, sec: SectionState, sizeOnly: Boolean): ByteArray? {
        val args = st.args
        fun values(): List<String> = Lexer.splitOperands(args).filter { it.isNotEmpty() }
        fun ints(width: Int): ByteArray {
            val vals = values()
            val b = ByteArray(vals.size * width)
            for ((i, v) in vals.withIndex()) {
                val x = if (sizeOnly) 0L else eval(v)
                for (k in 0 until width) b[i * width + k] = (x ushr (8 * k)).toByte()
            }
            return b
        }
        return when (st.op) {
            ".byte" -> ints(1)
            ".half", ".short", ".2byte", ".hword" -> ints(2)
            ".word", ".long", ".4byte", ".int" -> ints(4)
            ".dword", ".quad", ".8byte" -> ints(8)
            ".ascii" -> values().map { Lexer.parseString(it) }.fold(ByteArray(0)) { a, b -> a + b }
            ".asciz", ".string" -> values().map { Lexer.parseString(it) + byteArrayOf(0) }.fold(ByteArray(0)) { a, b -> a + b }
            ".zero", ".space", ".skip" -> {
                val v = values()
                val n = eval(v[0]).toInt()
                if (n < 0 || n > 64 * 1024 * 1024) throw AsmError("invalid size $n")
                val fill = if (v.size > 1) eval(v[1]).toByte() else 0
                ByteArray(n) { fill }
            }
            ".fill" -> {
                val v = values()
                val repeat = eval(v[0]).toInt()
                val size = if (v.size > 1) eval(v[1]).toInt() else 1
                val value = if (v.size > 2 && !sizeOnly) eval(v[2]) else 0L
                val b = ByteArray(repeat * size)
                for (r in 0 until repeat) for (k in 0 until minOf(size, 8)) b[r * size + k] = (value ushr (8 * k)).toByte()
                b
            }
            ".align", ".p2align", ".balign" -> {
                val v = values()
                val n = eval(v[0])
                val align = if (st.op == ".balign") n else 1L shl n.toInt()
                if (align <= 0 || align > 0x100000 || (align and (align - 1)) != 0L) throw AsmError("invalid alignment")
                if (align > sec.align) sec.align = align
                val off = st.offset
                val pad = ((align - (off % align)) % align).toInt()
                val code = sec.kind == 0 && v.size < 2
                val b = ByteArray(pad)
                if (code) {
                    var i = 0
                    while (i + 4 <= pad) { b[i] = 0x13; i += 4 }
                } else if (v.size > 1) {
                    val fill = eval(v[1]).toByte(); b.fill(fill)
                }
                b
            }
            ".float" -> {
                val vals = values()
                val b = ByteArray(vals.size * 4)
                for ((i, v) in vals.withIndex()) {
                    val bits = java.lang.Float.floatToRawIntBits(parseFloat(v).toFloat())
                    for (k in 0 until 4) b[i * 4 + k] = (bits ushr (8 * k)).toByte()
                }
                b
            }
            ".double" -> {
                val vals = values()
                val b = ByteArray(vals.size * 8)
                for ((i, v) in vals.withIndex()) {
                    val bits = java.lang.Double.doubleToRawLongBits(parseFloat(v))
                    for (k in 0 until 8) b[i * 8 + k] = (bits ushr (8 * k)).toByte()
                }
                b
            }
            ".set", ".equ", ".equiv" -> null // handled in layout
            ".globl", ".global", ".local", ".weak", ".type", ".size", ".file", ".ident", ".option",
            ".attribute", ".cfi_startproc", ".cfi_endproc", ".end", ".loc", ".hidden", ".protected",
            ".insn_unused", ".addrsig", ".addrsig_sym", ".previous", ".func", ".endfunc", ".extern" -> null
            else -> if (st.op.startsWith(".cfi_")) null else throw AsmError("unknown directive ${st.op}")
        }
    }

    private fun parseFloat(s: String): Double {
        val t = s.trim().lowercase()
        return when (t) {
            "inf", "+inf" -> Double.POSITIVE_INFINITY
            "-inf" -> Double.NEGATIVE_INFINITY
            "nan" -> Double.NaN
            else -> t.removePrefix("0f").removePrefix("0d").toDoubleOrNull() ?: eval(s).toDouble()
        }
    }

    // =====================================================================
    // Instruction encoding
    // =====================================================================

    private val xregs: Map<String, Int> = HashMap<String, Int>().apply {
        for (i in 0 until 32) put("x$i", i)
        com.rvemu.core.Cpu.ABI_NAMES.forEachIndexed { i, n -> put(n, i) }
        put("fp", 8)
    }
    private val fregs: Map<String, Int> = HashMap<String, Int>().apply {
        for (i in 0 until 32) put("f$i", i)
        com.rvemu.core.Cpu.FP_ABI_NAMES.forEachIndexed { i, n -> put(n, i) }
    }

    private fun reg(s: String): Int = xregs[s.trim().lowercase()] ?: throw AsmError("expected integer register, got '$s'")
    private fun freg(s: String): Int = fregs[s.trim().lowercase()] ?: throw AsmError("expected FP register, got '$s'")
    private fun isReg(s: String) = xregs.containsKey(s.trim().lowercase())

    private fun imm(s: String, bits: Int, signed: Boolean = true): Int {
        val v = eval(s)
        if (finalPass) {
            val ok = if (signed) v >= -(1L shl (bits - 1)) && v < (1L shl (bits - 1))
            else v >= 0 && v < (1L shl bits)
            if (!ok) throw AsmError("immediate $v out of range for $bits-bit ${if (signed) "signed" else "unsigned"} field")
        }
        return v.toInt()
    }

    /** Parse "imm(reg)" or "(reg)" or "reg"; returns (imm expression or "0", reg). */
    private fun memOperand(s: String): Pair<String, Int>? {
        val t = s.trim()
        if (!t.endsWith(")")) return null
        var depth = 0
        var i = t.length - 1
        while (i >= 0) {
            if (t[i] == ')') depth++
            if (t[i] == '(') { depth--; if (depth == 0) break }
            i--
        }
        if (i < 0) return null
        val inner = t.substring(i + 1, t.length - 1)
        if (!isReg(inner)) return null
        val off = t.substring(0, i).trim()
        return (if (off.isEmpty()) "0" else off) to reg(inner)
    }

    private fun csrNum(s: String): Int {
        val t = s.trim().lowercase()
        Csr.byName[t]?.let { return it }
        val v = eval(s)
        if (v < 0 || v > 0xFFF) throw AsmError("invalid CSR '$s'")
        return v.toInt()
    }

    private fun rmOf(s: String): Int = when (s.trim().lowercase()) {
        "rne" -> 0; "rtz" -> 1; "rdn" -> 2; "rup" -> 3; "rmm" -> 4; "dyn" -> 7
        else -> throw AsmError("invalid rounding mode '$s'")
    }

    private fun pcRel(target: Long): Long = target - curPc

    private fun need(a: List<String>, n: Int, op: String) {
        if (a.size != n) throw AsmError("'$op' expects $n operand${if (n == 1) "" else "s"}, got ${a.size}")
    }

    /** Generate an `li` sequence for a 64-bit constant. */
    private fun liSeq(rd: Int, v: Long): List<Int> {
        if (v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) {
            val hi = ((v + 0x800) shr 12).toInt() and 0xFFFFF
            val lo = sext12(v).toInt()
            val out = ArrayList<Int>()
            if (hi != 0) {
                out += Encode.u(0x37, rd, hi)
                if (lo != 0) out += Encode.i(0x1B, rd, 0, rd, lo) // addiw
            } else {
                out += Encode.i(0x13, rd, 0, 0, lo)
            }
            return out
        }
        val lo12 = sext12(v)
        var hi52 = (v - lo12) shr 12
        val shift = 12 + java.lang.Long.numberOfTrailingZeros(hi52)
        hi52 = (v - lo12) shr shift
        // sign-extend hi52 from (64 - shift) bits
        val bitsLeft = 64 - shift
        hi52 = (hi52 shl (64 - bitsLeft)) shr (64 - bitsLeft)
        val out = ArrayList(liSeq(rd, hi52))
        out += Encode.i(0x13, rd, 1, rd, shift)
        if (lo12 != 0L) out += Encode.i(0x13, rd, 0, rd, lo12.toInt())
        return out
    }

    private fun auipcPair(rd: Int, target: Long, second: (Int) -> Int): List<Int> {
        val delta = pcRel(target)
        if (finalPass && (delta < Int.MIN_VALUE.toLong() || delta > Int.MAX_VALUE.toLong() - 0x800)) throw AsmError("target out of ±2 GiB range")
        val hi = ((delta + 0x800) shr 12).toInt() and 0xFFFFF
        val lo = sext12(delta).toInt()
        return listOf(Encode.u(0x17, rd, hi), second(lo))
    }

    private val R_OPS = mapOf(
        "add" to intArrayOf(0x33, 0, 0), "sub" to intArrayOf(0x33, 0, 0x20), "sll" to intArrayOf(0x33, 1, 0),
        "slt" to intArrayOf(0x33, 2, 0), "sltu" to intArrayOf(0x33, 3, 0), "xor" to intArrayOf(0x33, 4, 0),
        "srl" to intArrayOf(0x33, 5, 0), "sra" to intArrayOf(0x33, 5, 0x20), "or" to intArrayOf(0x33, 6, 0),
        "and" to intArrayOf(0x33, 7, 0),
        "addw" to intArrayOf(0x3B, 0, 0), "subw" to intArrayOf(0x3B, 0, 0x20), "sllw" to intArrayOf(0x3B, 1, 0),
        "srlw" to intArrayOf(0x3B, 5, 0), "sraw" to intArrayOf(0x3B, 5, 0x20),
        "mul" to intArrayOf(0x33, 0, 1), "mulh" to intArrayOf(0x33, 1, 1), "mulhsu" to intArrayOf(0x33, 2, 1),
        "mulhu" to intArrayOf(0x33, 3, 1), "div" to intArrayOf(0x33, 4, 1), "divu" to intArrayOf(0x33, 5, 1),
        "rem" to intArrayOf(0x33, 6, 1), "remu" to intArrayOf(0x33, 7, 1),
        "mulw" to intArrayOf(0x3B, 0, 1), "divw" to intArrayOf(0x3B, 4, 1), "divuw" to intArrayOf(0x3B, 5, 1),
        "remw" to intArrayOf(0x3B, 6, 1), "remuw" to intArrayOf(0x3B, 7, 1),
    )
    private val I_OPS = mapOf(
        "addi" to intArrayOf(0x13, 0), "slti" to intArrayOf(0x13, 2), "sltiu" to intArrayOf(0x13, 3),
        "xori" to intArrayOf(0x13, 4), "ori" to intArrayOf(0x13, 6), "andi" to intArrayOf(0x13, 7),
        "addiw" to intArrayOf(0x1B, 0),
    )
    private val SHIFT_OPS = mapOf(
        "slli" to intArrayOf(0x13, 1, 0, 6), "srli" to intArrayOf(0x13, 5, 0, 6), "srai" to intArrayOf(0x13, 5, 0x400, 6),
        "slliw" to intArrayOf(0x1B, 1, 0, 5), "srliw" to intArrayOf(0x1B, 5, 0, 5), "sraiw" to intArrayOf(0x1B, 5, 0x400, 5),
    )
    private val LOADS = mapOf("lb" to 0, "lh" to 1, "lw" to 2, "ld" to 3, "lbu" to 4, "lhu" to 5, "lwu" to 6)
    private val STORES = mapOf("sb" to 0, "sh" to 1, "sw" to 2, "sd" to 3)
    private val BRANCHES = mapOf("beq" to 0, "bne" to 1, "blt" to 4, "bge" to 5, "bltu" to 6, "bgeu" to 7)
    private val AMOS = mapOf(
        "amoadd" to 0, "amoswap" to 1, "amoxor" to 4, "amoor" to 8, "amoand" to 12,
        "amomin" to 16, "amomax" to 20, "amominu" to 24, "amomaxu" to 28,
    )

    private fun branch(f3: Int, rs1: Int, rs2: Int, target: String): Int {
        val off = pcRel(eval(target))
        if (finalPass) {
            if (off < -4096 || off > 4094) throw AsmError("branch target out of range (${off} bytes); use a jump")
            if (off and 1L != 0L) throw AsmError("misaligned branch target")
        }
        return Encode.b(0x63, f3, rs1, rs2, off.toInt())
    }

    private fun jal(rd: Int, target: String): Int {
        val off = pcRel(eval(target))
        if (finalPass && (off < -(1 shl 20) || off >= (1 shl 20))) throw AsmError("jump target out of range; use 'call' or 'tail'")
        return Encode.j(0x6F, rd, off.toInt())
    }

    private fun fence(s: String): Int {
        var v = 0
        for (c in s.trim().lowercase()) v = v or when (c) {
            'i' -> 8; 'o' -> 4; 'r' -> 2; 'w' -> 1; else -> throw AsmError("invalid fence operand '$s'")
        }
        return v
    }

    private fun encode(st: Stmt): List<Int> {
        val op = st.op
        val a = Lexer.splitOperands(st.args).filter { it.isNotEmpty() }

        R_OPS[op]?.let { (opc, f3, f7) ->
            need(a, 3, op); return listOf(Encode.r(opc, reg(a[0]), f3, reg(a[1]), reg(a[2]), f7))
        }
        I_OPS[op]?.let { (opc, f3) ->
            need(a, 3, op); return listOf(Encode.i(opc, reg(a[0]), f3, reg(a[1]), imm(a[2], 12)))
        }
        SHIFT_OPS[op]?.let { (opc, f3, hi, bits) ->
            need(a, 3, op)
            return listOf(Encode.i(opc, reg(a[0]), f3, reg(a[1]), imm(a[2], bits, signed = false) or hi))
        }
        LOADS[op]?.let { f3 ->
            if (a.size != 2) throw AsmError("'$op' expects rd, offset(rs1)")
            val rd = reg(a[0])
            val m = memOperand(a[1])
            if (m != null) return listOf(Encode.i(0x03, rd, f3, m.second, imm(m.first, 12)))
            // lw rd, symbol
            return auipcPair(rd, eval(a[1])) { lo -> Encode.i(0x03, rd, f3, rd, lo) }
        }
        STORES[op]?.let { f3 ->
            val m = if (a.size == 2) memOperand(a[1]) else null
            if (m != null) return listOf(Encode.s(0x23, f3, m.second, reg(a[0]), imm(m.first, 12)))
            if (a.size == 3) { // sw rs, symbol, rt
                val rt = reg(a[2])
                return auipcPair(rt, eval(a[1])) { lo -> Encode.s(0x23, f3, rt, reg(a[0]), lo) }
            }
            throw AsmError("'$op' expects rs2, offset(rs1)")
        }
        BRANCHES[op]?.let { f3 ->
            need(a, 3, op); return listOf(branch(f3, reg(a[0]), reg(a[1]), a[2]))
        }
        if (op.startsWith("f") && op.contains('.') || op == "flw" || op == "fld" || op == "fsw" || op == "fsd") {
            encodeFp(op, a)?.let { return it }
        }
        if (op.startsWith("amo") || op.startsWith("lr.") || op.startsWith("sc.")) return listOf(encodeAmo(op, a))

        return when (op) {
            "lui" -> { need(a, 2, op); listOf(Encode.u(0x37, reg(a[0]), luiImm(a[1]))) }
            "auipc" -> {
                need(a, 2, op)
                val v = luiImm(a[1])
                if (a[1].contains("%pcrel_hi")) {
                    val inner = a[1].substringAfter("%pcrel_hi(").substringBeforeLast(")")
                    try { auipcTargets[curPc] = eval(inner) - curPc } catch (e: Exception) { if (finalPass) throw e }
                }
                listOf(Encode.u(0x17, reg(a[0]), v))
            }
            "jal" -> when (a.size) {
                1 -> listOf(jal(1, a[0]))
                2 -> listOf(jal(reg(a[0]), a[1]))
                else -> throw AsmError("'jal' expects [rd,] target")
            }
            "jalr" -> when (a.size) {
                1 -> {
                    val m = memOperand(a[0])
                    if (m != null) listOf(Encode.i(0x67, 1, 0, m.second, imm(m.first, 12)))
                    else listOf(Encode.i(0x67, 1, 0, reg(a[0]), 0))
                }
                2 -> {
                    val m = memOperand(a[1])
                    if (m != null) listOf(Encode.i(0x67, reg(a[0]), 0, m.second, imm(m.first, 12)))
                    else listOf(Encode.i(0x67, reg(a[0]), 0, reg(a[1]), 0))
                }
                3 -> listOf(Encode.i(0x67, reg(a[0]), 0, reg(a[1]), imm(a[2], 12)))
                else -> throw AsmError("bad 'jalr' operands")
            }
            "j" -> { need(a, 1, op); listOf(jal(0, a[0])) }
            "jr" -> {
                need(a, 1, op)
                val m = memOperand(a[0])
                if (m != null) listOf(Encode.i(0x67, 0, 0, m.second, imm(m.first, 12))) else listOf(Encode.i(0x67, 0, 0, reg(a[0]), 0))
            }
            "ret" -> listOf(Encode.i(0x67, 0, 0, 1, 0))
            "call" -> {
                val (rd, t) = if (a.size == 2) reg(a[0]) to a[1] else { need(a, 1, op); 1 to a[0] }
                auipcPair(rd, eval(t)) { lo -> Encode.i(0x67, rd, 0, rd, lo) }
            }
            "tail" -> { need(a, 1, op); auipcPair(6, eval(a[0])) { lo -> Encode.i(0x67, 0, 0, 6, lo) } }
            "la", "lla" -> {
                need(a, 2, op)
                val rd = reg(a[0])
                auipcPair(rd, eval(a[1])) { lo -> Encode.i(0x13, rd, 0, rd, lo) }
            }
            "li" -> {
                need(a, 2, op)
                liSeq(reg(a[0]), eval(a[1]))
            }
            "nop" -> listOf(0x13)
            "mv" -> { need(a, 2, op); listOf(Encode.i(0x13, reg(a[0]), 0, reg(a[1]), 0)) }
            "not" -> { need(a, 2, op); listOf(Encode.i(0x13, reg(a[0]), 4, reg(a[1]), -1)) }
            "neg" -> { need(a, 2, op); listOf(Encode.r(0x33, reg(a[0]), 0, 0, reg(a[1]), 0x20)) }
            "negw" -> { need(a, 2, op); listOf(Encode.r(0x3B, reg(a[0]), 0, 0, reg(a[1]), 0x20)) }
            "sext.w" -> { need(a, 2, op); listOf(Encode.i(0x1B, reg(a[0]), 0, reg(a[1]), 0)) }
            "zext.b" -> { need(a, 2, op); listOf(Encode.i(0x13, reg(a[0]), 7, reg(a[1]), 255)) }
            "seqz" -> { need(a, 2, op); listOf(Encode.i(0x13, reg(a[0]), 3, reg(a[1]), 1)) }
            "snez" -> { need(a, 2, op); listOf(Encode.r(0x33, reg(a[0]), 3, 0, reg(a[1]), 0)) }
            "sltz" -> { need(a, 2, op); listOf(Encode.r(0x33, reg(a[0]), 2, reg(a[1]), 0, 0)) }
            "sgtz" -> { need(a, 2, op); listOf(Encode.r(0x33, reg(a[0]), 2, 0, reg(a[1]), 0)) }
            "sgt" -> { need(a, 3, op); listOf(Encode.r(0x33, reg(a[0]), 2, reg(a[2]), reg(a[1]), 0)) }
            "sgtu" -> { need(a, 3, op); listOf(Encode.r(0x33, reg(a[0]), 3, reg(a[2]), reg(a[1]), 0)) }
            "beqz" -> { need(a, 2, op); listOf(branch(0, reg(a[0]), 0, a[1])) }
            "bnez" -> { need(a, 2, op); listOf(branch(1, reg(a[0]), 0, a[1])) }
            "blez" -> { need(a, 2, op); listOf(branch(5, 0, reg(a[0]), a[1])) }
            "bgez" -> { need(a, 2, op); listOf(branch(5, reg(a[0]), 0, a[1])) }
            "bltz" -> { need(a, 2, op); listOf(branch(4, reg(a[0]), 0, a[1])) }
            "bgtz" -> { need(a, 2, op); listOf(branch(4, 0, reg(a[0]), a[1])) }
            "bgt" -> { need(a, 3, op); listOf(branch(4, reg(a[1]), reg(a[0]), a[2])) }
            "ble" -> { need(a, 3, op); listOf(branch(5, reg(a[1]), reg(a[0]), a[2])) }
            "bgtu" -> { need(a, 3, op); listOf(branch(6, reg(a[1]), reg(a[0]), a[2])) }
            "bleu" -> { need(a, 3, op); listOf(branch(7, reg(a[1]), reg(a[0]), a[2])) }
            "ecall", "scall" -> listOf(0x00000073)
            "ebreak", "sbreak" -> listOf(0x00100073)
            "mret" -> listOf(0x30200073)
            "sret" -> listOf(0x10200073)
            "wfi" -> listOf(0x10500073)
            "unimp" -> listOf(0xC0001073.toInt())
            "sfence.vma" -> {
                val rs1 = if (a.isNotEmpty()) reg(a[0]) else 0
                val rs2 = if (a.size > 1) reg(a[1]) else 0
                listOf(Encode.r(0x73, 0, 0, rs1, rs2, 0x09))
            }
            "fence" -> if (a.isEmpty()) listOf(0x0FF0000F) else {
                need(a, 2, op); listOf((fence(a[0]) shl 24) or (fence(a[1]) shl 20) or 0x0F)
            }
            "fence.i" -> listOf(0x0000100F)
            "fence.tso" -> listOf(0x8330000F.toInt())
            "pause" -> listOf(0x0100000F)
            "csrrw", "csrrs", "csrrc", "csrrwi", "csrrsi", "csrrci" -> {
                need(a, 3, op)
                val f3 = when (op) { "csrrw" -> 1; "csrrs" -> 2; "csrrc" -> 3; "csrrwi" -> 5; "csrrsi" -> 6; else -> 7 }
                val src = if (f3 >= 5) imm(a[2], 5, signed = false) else reg(a[2])
                listOf(Encode.i(0x73, reg(a[0]), f3, src, csrNum(a[1])))
            }
            "csrr" -> { need(a, 2, op); listOf(Encode.i(0x73, reg(a[0]), 2, 0, csrNum(a[1]))) }
            "csrw", "csrs", "csrc", "csrwi", "csrsi", "csrci" -> {
                need(a, 2, op)
                val base = when (op.take(4)) { "csrw" -> 1; "csrs" -> 2; else -> 3 }
                val immForm = op.endsWith("i") || !isReg(a[1])
                if (immForm) listOf(Encode.i(0x73, 0, base + 4, imm(a[1], 5, signed = false), csrNum(a[0])))
                else listOf(Encode.i(0x73, 0, base, reg(a[1]), csrNum(a[0])))
            }
            "rdcycle" -> { need(a, 1, op); listOf(Encode.i(0x73, reg(a[0]), 2, 0, 0xC00)) }
            "rdtime" -> { need(a, 1, op); listOf(Encode.i(0x73, reg(a[0]), 2, 0, 0xC01)) }
            "rdinstret" -> { need(a, 1, op); listOf(Encode.i(0x73, reg(a[0]), 2, 0, 0xC02)) }
            "frcsr", "frrm", "frflags" -> {
                need(a, 1, op)
                listOf(Encode.i(0x73, reg(a[0]), 2, 0, when (op) { "frcsr" -> 3; "frrm" -> 2; else -> 1 }))
            }
            "fscsr", "fsrm", "fsflags" -> {
                val csr = when (op) { "fscsr" -> 3; "fsrm" -> 2; else -> 1 }
                if (a.size == 1) listOf(Encode.i(0x73, 0, 1, reg(a[0]), csr))
                else { need(a, 2, op); listOf(Encode.i(0x73, reg(a[0]), 1, reg(a[1]), csr)) }
            }
            else -> throw AsmError("unknown instruction '$op'")
        }
    }

    private fun luiImm(s: String): Int {
        val v = eval(s)
        if (finalPass && (v < -0x80000 || v > 0xFFFFF)) throw AsmError("immediate $v out of range for 20-bit field")
        return v.toInt() and 0xFFFFF
    }

    private fun encodeAmo(op: String, a: List<String>): Int {
        val parts = op.split('.')
        val base = parts[0]
        val width = parts.getOrNull(1) ?: throw AsmError("missing .w/.d suffix on '$op'")
        val f3 = when (width) { "w" -> 2; "d" -> 3; else -> throw AsmError("bad width in '$op'") }
        var aq = 0
        var rl = 0
        for (sfx in parts.drop(2)) when (sfx) {
            "aq" -> aq = 1; "rl" -> rl = 1; "aqrl" -> { aq = 1; rl = 1 }
            else -> throw AsmError("bad suffix in '$op'")
        }
        fun addr(s: String): Int {
            val m = memOperand(s) ?: throw AsmError("expected (rs1)")
            if (eval(m.first) != 0L) throw AsmError("AMO address offset must be 0")
            return m.second
        }
        val f5 = when (base) {
            "lr" -> 2; "sc" -> 3
            else -> AMOS[base] ?: throw AsmError("unknown instruction '$op'")
        }
        val ordering = (aq shl 1) or rl
        return if (f5 == 2) {
            need(a, 2, op)
            Encode.r(0x2F, reg(a[0]), f3, addr(a[1]), 0, (f5 shl 2) or ordering)
        } else {
            need(a, 3, op)
            Encode.r(0x2F, reg(a[0]), f3, addr(a[2]), reg(a[1]), (f5 shl 2) or ordering)
        }
    }

    private fun encodeFp(op: String, a: List<String>): List<Int>? {
        // Loads / stores
        when (op) {
            "flw", "fld" -> {
                val f3 = if (op == "flw") 2 else 3
                val m = if (a.size == 2) memOperand(a[1]) else null
                if (m != null) return listOf(Encode.i(0x07, freg(a[0]), f3, m.second, imm(m.first, 12)))
                if (a.size == 3) {
                    val rt = reg(a[2]); val fd = freg(a[0])
                    return auipcPair(rt, eval(a[1])) { lo -> Encode.i(0x07, fd, f3, rt, lo) }
                }
                throw AsmError("'$op' expects fd, offset(rs1)")
            }
            "fsw", "fsd" -> {
                val f3 = if (op == "fsw") 2 else 3
                val m = if (a.size == 2) memOperand(a[1]) else null
                if (m != null) return listOf(Encode.s(0x27, f3, m.second, freg(a[0]), imm(m.first, 12)))
                if (a.size == 3) {
                    val rt = reg(a[2])
                    return auipcPair(rt, eval(a[1])) { lo -> Encode.s(0x27, f3, rt, freg(a[0]), lo) }
                }
                throw AsmError("'$op' expects fs2, offset(rs1)")
            }
            "fmv.x.w", "fmv.x.s" -> { need(a, 2, op); return listOf(Encode.r(0x53, reg(a[0]), 0, freg(a[1]), 0, 0x70)) }
            "fmv.x.d" -> { need(a, 2, op); return listOf(Encode.r(0x53, reg(a[0]), 0, freg(a[1]), 0, 0x71)) }
            "fmv.w.x", "fmv.s.x" -> { need(a, 2, op); return listOf(Encode.r(0x53, freg(a[0]), 0, reg(a[1]), 0, 0x78)) }
            "fmv.d.x" -> { need(a, 2, op); return listOf(Encode.r(0x53, freg(a[0]), 0, reg(a[1]), 0, 0x79)) }
        }
        val parts = op.split('.')
        if (parts.size < 2) return null
        val base = parts[0]
        if (base == "fcvt") {
            if (parts.size != 3) throw AsmError("bad fcvt form '$op'")
            val dst = parts[1]; val src = parts[2]
            val intTypes = mapOf("w" to 0, "wu" to 1, "l" to 2, "lu" to 3)
            val fpTypes = mapOf("s" to 0, "d" to 1)
            val rmDefault = 7
            fun rmArg(n: Int) = if (a.size > n) rmOf(a[n]) else rmDefault
            return when {
                dst in intTypes && src in fpTypes -> {
                    if (a.size !in 2..3) throw AsmError("'$op' expects rd, fs1[, rm]")
                    listOf(Encode.r(0x53, reg(a[0]), rmArg(2), freg(a[1]), intTypes[dst]!!, (0x18 shl 2) or fpTypes[src]!!))
                }
                dst in fpTypes && src in intTypes -> {
                    if (a.size !in 2..3) throw AsmError("'$op' expects fd, rs1[, rm]")
                    val exact = dst == "d" && (src == "w" || src == "wu")
                    val rm = if (a.size > 2) rmOf(a[2]) else if (exact) 0 else 7
                    listOf(Encode.r(0x53, freg(a[0]), rm, reg(a[1]), intTypes[src]!!, (0x1A shl 2) or fpTypes[dst]!!))
                }
                dst == "s" && src == "d" -> listOf(Encode.r(0x53, freg(a[0]), rmArg(2), freg(a[1]), 1, 0x20))
                dst == "d" && src == "s" -> listOf(Encode.r(0x53, freg(a[0]), if (a.size > 2) rmOf(a[2]) else 0, freg(a[1]), 0, 0x21))
                else -> throw AsmError("bad fcvt form '$op'")
            }
        }
        if (parts.size != 2) return null
        val fmt = when (parts[1]) { "s" -> 0; "d" -> 1; else -> return null }
        fun rmArg(n: Int) = if (a.size > n) rmOf(a[n]) else 7
        return when (base) {
            "fadd", "fsub", "fmul", "fdiv" -> {
                if (a.size !in 3..4) throw AsmError("'$op' expects fd, fs1, fs2[, rm]")
                val code = when (base) { "fadd" -> 0; "fsub" -> 1; "fmul" -> 2; else -> 3 }
                listOf(Encode.r(0x53, freg(a[0]), rmArg(3), freg(a[1]), freg(a[2]), (code shl 2) or fmt))
            }
            "fsqrt" -> {
                if (a.size !in 2..3) throw AsmError("'$op' expects fd, fs1[, rm]")
                listOf(Encode.r(0x53, freg(a[0]), rmArg(2), freg(a[1]), 0, (0x0B shl 2) or fmt))
            }
            "fsgnj", "fsgnjn", "fsgnjx" -> {
                need(a, 3, op)
                val f3 = when (base) { "fsgnj" -> 0; "fsgnjn" -> 1; else -> 2 }
                listOf(Encode.r(0x53, freg(a[0]), f3, freg(a[1]), freg(a[2]), (4 shl 2) or fmt))
            }
            "fmv", "fneg", "fabs" -> {
                need(a, 2, op)
                val f3 = when (base) { "fmv" -> 0; "fneg" -> 1; else -> 2 }
                listOf(Encode.r(0x53, freg(a[0]), f3, freg(a[1]), freg(a[1]), (4 shl 2) or fmt))
            }
            "fmin", "fmax" -> {
                need(a, 3, op)
                listOf(Encode.r(0x53, freg(a[0]), if (base == "fmin") 0 else 1, freg(a[1]), freg(a[2]), (5 shl 2) or fmt))
            }
            "feq", "flt", "fle" -> {
                need(a, 3, op)
                val f3 = when (base) { "feq" -> 2; "flt" -> 1; else -> 0 }
                listOf(Encode.r(0x53, reg(a[0]), f3, freg(a[1]), freg(a[2]), (0x14 shl 2) or fmt))
            }
            "fgt", "fge" -> {
                need(a, 3, op)
                val f3 = if (base == "fgt") 1 else 0
                listOf(Encode.r(0x53, reg(a[0]), f3, freg(a[2]), freg(a[1]), (0x14 shl 2) or fmt))
            }
            "fclass" -> { need(a, 2, op); listOf(Encode.r(0x53, reg(a[0]), 1, freg(a[1]), 0, (0x1C shl 2) or fmt)) }
            "fmadd", "fmsub", "fnmsub", "fnmadd" -> {
                if (a.size !in 4..5) throw AsmError("'$op' expects fd, fs1, fs2, fs3[, rm]")
                val opc = when (base) { "fmadd" -> 0x43; "fmsub" -> 0x47; "fnmsub" -> 0x4B; else -> 0x4F }
                listOf(Encode.r4(opc, freg(a[0]), rmArg(4), freg(a[1]), freg(a[2]), freg(a[3]), fmt))
            }
            else -> null
        }
    }
}

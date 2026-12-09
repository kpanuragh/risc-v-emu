package com.rvemu.core.hw

/*
 * RVD: the RV Emu device description language.
 *
 * A .rvd file describes one memory-mapped peripheral: its register map, memory regions,
 * interrupt lines, host-facing parts (display, touch, buttons, LEDs, sliders, keyboard) and
 * behaviour scripts that run when the guest touches a register or the user touches the device.
 * See docs/hardware-modules.md for the language reference.
 */

class HwError(val line: Int, message: String) : Exception(if (line > 0) "line $line: $message" else message)

// =============================================================================================
// Lexer
// =============================================================================================

enum class T { IDENT, NUM, STR, OP, EOF }

data class Tok(val type: T, val text: String, val line: Int, val num: Long = 0)

object HwLexer {
    private val ops = listOf(
        ">>>=", ">>>", "<<=", ">>=", "&&", "||", "==", "!=", "<=", ">=", "<<", ">>", "+=", "-=", "*=", "|=", "&=", "^=",
        "{", "}", "(", ")", "[", "]", ",", ";", ":", "@", ".", "=", "<", ">", "+", "-", "*", "/", "%", "&", "|", "^",
        "~", "!", "?",
    )

    fun lex(src: String): List<Tok> {
        val out = ArrayList<Tok>()
        var i = 0
        var line = 1
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '\n' -> { line++; i++ }
                c.isWhitespace() -> i++
                c == '#' || (c == '/' && i + 1 < n && src[i + 1] == '/') -> {
                    while (i < n && src[i] != '\n') i++
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    val start = line
                    i += 2
                    while (i < n && !(src[i] == '*' && i + 1 < n && src[i + 1] == '/')) {
                        if (src[i] == '\n') line++
                        i++
                    }
                    if (i >= n) throw HwError(start, "unterminated comment")
                    i += 2
                }
                c.isLetter() || c == '_' -> {
                    val s = i
                    while (i < n && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                    out += Tok(T.IDENT, src.substring(s, i), line)
                }
                c.isDigit() -> {
                    val s = i
                    while (i < n && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                    val text = src.substring(s, i)
                    out += Tok(T.NUM, text, line, parseNumber(text, line))
                }
                c == '\'' -> {
                    if (i + 2 < n && src[i + 1] == '\\' && i + 3 < n && src[i + 3] == '\'') {
                        val v = when (src[i + 2]) { 'n' -> 10; 't' -> 9; 'r' -> 13; '0' -> 0; else -> src[i + 2].code }
                        out += Tok(T.NUM, src.substring(i, i + 4), line, v.toLong()); i += 4
                    } else if (i + 2 < n && src[i + 2] == '\'') {
                        out += Tok(T.NUM, src.substring(i, i + 3), line, src[i + 1].code.toLong()); i += 3
                    } else throw HwError(line, "bad character literal")
                }
                c == '"' -> {
                    val sb = StringBuilder()
                    i++
                    while (i < n && src[i] != '"') {
                        if (src[i] == '\n') throw HwError(line, "unterminated string")
                        if (src[i] == '\\' && i + 1 < n) {
                            i++
                            sb.append(when (src[i]) { 'n' -> '\n'; 't' -> '\t'; else -> src[i] })
                        } else sb.append(src[i])
                        i++
                    }
                    if (i >= n) throw HwError(line, "unterminated string")
                    i++
                    out += Tok(T.STR, sb.toString(), line)
                }
                else -> {
                    val op = ops.firstOrNull { src.startsWith(it, i) } ?: throw HwError(line, "unexpected character '$c'")
                    out += Tok(T.OP, op, line)
                    i += op.length
                }
            }
        }
        out += Tok(T.EOF, "<end of file>", line)
        return out
    }

    private fun parseNumber(t: String, line: Int): Long {
        val s = t.replace("_", "").lowercase()
        return try {
            when {
                s.startsWith("0x") -> java.lang.Long.parseUnsignedLong(s.substring(2), 16)
                s.startsWith("0b") -> java.lang.Long.parseUnsignedLong(s.substring(2), 2)
                s.endsWith("k") -> s.dropLast(1).toLong() * 1024
                s.endsWith("m") -> s.dropLast(1).toLong() * 1024 * 1024
                else -> s.toLong()
            }
        } catch (e: NumberFormatException) {
            throw HwError(line, "bad number '$t'")
        }
    }
}

// =============================================================================================
// AST
// =============================================================================================

sealed class Expr { abstract val line: Int }
data class ENum(val v: Long, override val line: Int) : Expr()
data class EName(val name: String, override val line: Int) : Expr()
/** a.b (register field, fifo.count, timer.running, mem.size, ...) */
data class EMember(val obj: String, val member: String, override val line: Int) : Expr()
/** a.kind[idx] (memory element) or a[idx] (internal array) */
data class EIndex(val obj: String, val kind: String?, val index: Expr, override val line: Int) : Expr()
data class ECall(val obj: String?, val name: String, val args: List<Expr>, override val line: Int) : Expr()
data class EStr(val s: String, override val line: Int) : Expr()
data class EUnary(val op: String, val e: Expr, override val line: Int) : Expr()
data class EBinary(val op: String, val a: Expr, val b: Expr, override val line: Int) : Expr()
data class ECond(val c: Expr, val a: Expr, val b: Expr, override val line: Int) : Expr()

sealed class Stmt { abstract val line: Int }
data class SAssign(val target: Expr, val op: String, val value: Expr, override val line: Int) : Stmt()
data class SIf(val cond: Expr, val then: List<Stmt>, val otherwise: List<Stmt>, override val line: Int) : Stmt()
data class SWhile(val cond: Expr, val body: List<Stmt>, override val line: Int) : Stmt()
data class SExpr(val e: Expr, override val line: Int) : Stmt()
data class SReturn(override val line: Int) : Stmt()

enum class Access { RW, RO, WO, W1C, W1S }

data class FieldDef(val name: String, val hi: Expr, val lo: Expr?, val line: Int)
data class RegisterDef(
    val name: String, val offset: Expr, val access: Access, val reset: Expr?, val widthBits: Int,
    val fields: List<FieldDef>, val description: String?, val line: Int,
)
data class MemoryDef(val name: String, val size: Expr, val line: Int)
data class ParamDef(val name: String, val value: Expr, val line: Int)
data class VarDef(val name: String, val init: Expr?, val arraySize: Expr?, val line: Int)
data class FifoDef(val name: String, val depth: Expr, val line: Int)
data class DisplayDef(
    val name: String, val width: Expr, val height: Expr, val format: String, val source: String,
    val offset: Expr?, val stride: Expr?, val enable: Expr?, val touch: Boolean, val line: Int,
)
data class ButtonDef(val name: String, val label: String, val line: Int)
data class LedDef(val name: String, val label: String, val color: String, val value: Expr, val line: Int)
data class SliderDef(val name: String, val label: String, val min: Expr, val max: Expr, val init: Expr?, val line: Int)
data class DtProp(val name: String, val values: List<Expr>, val line: Int)
data class Handler(val event: String, val target: String?, val body: List<Stmt>, val line: Int)

class ModuleDef(
    val name: String,
    val description: String,
    val compatible: List<String>,
    val windowSize: Expr?,
    val irqs: List<String>,
    val params: List<ParamDef>,
    val memories: List<MemoryDef>,
    val registers: List<RegisterDef>,
    val vars: List<VarDef>,
    val fifos: List<FifoDef>,
    val timers: List<String>,
    val displays: List<DisplayDef>,
    val buttons: List<ButtonDef>,
    val leds: List<LedDef>,
    val sliders: List<SliderDef>,
    val keyboard: Boolean,
    val dtProps: List<DtProp>,
    val handlers: List<Handler>,
    val source: String,
) {
    companion object {
        /** Parse a module; throws [HwError] with a line number on mistakes. */
        fun parse(source: String): ModuleDef = HwParser(source).parseModule()
    }
}

// =============================================================================================
// Parser
// =============================================================================================

class HwParser(private val source: String) {
    private val toks = HwLexer.lex(source)
    private var p = 0

    private val cur get() = toks[p]
    private fun peek(k: Int = 1) = toks[minOf(p + k, toks.size - 1)]
    private fun isOp(s: String) = cur.type == T.OP && cur.text == s
    private fun isWord(s: String) = cur.type == T.IDENT && cur.text == s
    private fun next(): Tok = toks[p].also { if (p < toks.size - 1) p++ }

    private fun expectOp(s: String): Tok {
        if (!isOp(s)) throw HwError(cur.line, "expected '$s' but found '${cur.text}'")
        return next()
    }

    private fun ident(what: String = "a name"): String {
        if (cur.type != T.IDENT) throw HwError(cur.line, "expected $what but found '${cur.text}'")
        return next().text
    }

    private fun string(what: String = "a string"): String {
        if (cur.type != T.STR) throw HwError(cur.line, "expected $what in quotes but found '${cur.text}'")
        return next().text
    }

    private fun optSemi() { if (isOp(";") || isOp(",")) next() }

    fun parseModule(): ModuleDef {
        if (!isWord("device")) throw HwError(cur.line, "a module starts with: device \"name\" { ... }")
        next()
        val name = if (cur.type == T.STR) next().text else ident("the device name")
        expectOp("{")
        var description = ""
        val compatible = ArrayList<String>()
        var window: Expr? = null
        val irqs = ArrayList<String>()
        val params = ArrayList<ParamDef>()
        val memories = ArrayList<MemoryDef>()
        val regs = ArrayList<RegisterDef>()
        val vars = ArrayList<VarDef>()
        val fifos = ArrayList<FifoDef>()
        val timers = ArrayList<String>()
        val displays = ArrayList<DisplayDef>()
        val buttons = ArrayList<ButtonDef>()
        val leds = ArrayList<LedDef>()
        val sliders = ArrayList<SliderDef>()
        var keyboard = false
        val dt = ArrayList<DtProp>()
        val handlers = ArrayList<Handler>()

        while (!isOp("}")) {
            if (cur.type == T.EOF) throw HwError(cur.line, "missing '}' at the end of the device")
            val line = cur.line
            when (val kw = ident("a declaration (register, memory, irq, on, ...)")) {
                "description" -> description = string()
                "compatible" -> {
                    compatible += string()
                    while (isOp(",")) { next(); compatible += string() }
                }
                "size" -> window = expr()
                "irq" -> irqs += if (cur.type == T.IDENT && !isKeyword(cur.text)) ident() else "irq"
                "param" -> {
                    val n = ident(); expectOp("="); params += ParamDef(n, expr(), line)
                }
                "memory" -> {
                    val n = ident(); memories += MemoryDef(n, expr(), line)
                }
                "register", "reg" -> regs += parseRegister(line)
                "var" -> {
                    val n = ident()
                    var size: Expr? = null
                    if (isOp("[")) { next(); size = expr(); expectOp("]") }
                    val init = if (isOp("=")) { next(); expr() } else null
                    vars += VarDef(n, init, size, line)
                }
                "fifo" -> { val n = ident(); fifos += FifoDef(n, expr(), line) }
                "timer" -> timers += ident()
                "display" -> displays += parseDisplay(line)
                "button" -> {
                    val n = ident(); buttons += ButtonDef(n, if (cur.type == T.STR) next().text else n, line)
                }
                "led" -> {
                    val n = ident()
                    val label = if (cur.type == T.STR) next().text else n
                    var color = "green"
                    if (isWord("color")) { next(); color = if (cur.type == T.STR) next().text else ident() }
                    expectOp("=")
                    leds += LedDef(n, label, color, expr(), line)
                }
                "slider" -> {
                    val n = ident()
                    val label = if (cur.type == T.STR) next().text else n
                    if (!isWord("min")) throw HwError(cur.line, "slider needs: min <value> max <value>")
                    next(); val mn = expr()
                    if (!isWord("max")) throw HwError(cur.line, "slider needs: max <value>")
                    next(); val mx = expr()
                    val init = if (isWord("init")) { next(); expr() } else null
                    sliders += SliderDef(n, label, mn, mx, init, line)
                }
                "keyboard" -> keyboard = true
                "dt" -> {
                    val prop = string("a device tree property name")
                    expectOp("=")
                    val values = ArrayList<Expr>()
                    values += if (cur.type == T.STR) EStr(next().text, line) else expr()
                    while (isOp(",")) { next(); values += if (cur.type == T.STR) EStr(next().text, line) else expr() }
                    dt += DtProp(prop, values, line)
                }
                "on" -> handlers += parseHandler(line)
                else -> throw HwError(line, "unknown declaration '$kw'")
            }
            optSemi()
        }
        next()
        if (cur.type != T.EOF) throw HwError(cur.line, "unexpected '${cur.text}' after the device")
        if (compatible.isEmpty()) compatible += "rvemu,${name.lowercase().replace(Regex("[^a-z0-9-]"), "-")}"
        return ModuleDef(
            name, description, compatible, window, irqs, params, memories, regs, vars, fifos, timers,
            displays, buttons, leds, sliders, keyboard, dt, handlers, source,
        )
    }

    private fun isKeyword(s: String) = s in setOf(
        "description", "compatible", "size", "irq", "param", "memory", "register", "reg", "var", "fifo", "timer",
        "display", "button", "led", "slider", "keyboard", "dt", "on",
    )

    private fun parseRegister(line: Int): RegisterDef {
        val name = ident("the register name")
        if (!isOp("@")) throw HwError(cur.line, "register needs an offset: register $name @ 0x00")
        next()
        val off = expr()
        var access = Access.RW
        var reset: Expr? = null
        var width = 32
        var desc: String? = null
        if (isOp(":")) {
            next()
            val a = ident("an access type (rw, ro, wo, w1c, w1s)")
            access = when (a.lowercase()) {
                "rw" -> Access.RW; "ro" -> Access.RO; "wo" -> Access.WO; "w1c" -> Access.W1C; "w1s" -> Access.W1S
                else -> throw HwError(line, "unknown access type '$a' (use rw, ro, wo, w1c or w1s)")
            }
        }
        while (true) {
            when {
                isWord("reset") -> { next(); reset = expr() }
                isWord("width") -> {
                    next()
                    val w = expr()
                    if (w !is ENum || w.v !in listOf(8L, 16L, 32L, 64L)) throw HwError(line, "register width must be 8, 16, 32 or 64")
                    width = w.v.toInt()
                }
                cur.type == T.STR -> desc = next().text
                else -> break
            }
        }
        val fields = ArrayList<FieldDef>()
        if (isOp("{")) {
            next()
            while (!isOp("}")) {
                val fl = cur.line
                val fn = ident("a field name")
                expectOp("[")
                val hi = expr()
                val lo = if (isOp(":")) { next(); expr() } else null
                expectOp("]")
                fields += FieldDef(fn, hi, lo, fl)
                optSemi()
            }
            next()
        }
        return RegisterDef(name, off, access, reset, width, fields, desc, line)
    }

    private fun parseDisplay(line: Int): DisplayDef {
        val name = ident("the display name")
        expectOp("{")
        var w: Expr? = null
        var h: Expr? = null
        var format = "rgb565"
        var source: String? = null
        var offset: Expr? = null
        var stride: Expr? = null
        var enable: Expr? = null
        var touch = false
        while (!isOp("}")) {
            when (val k = ident("a display property")) {
                "width" -> w = expr()
                "height" -> h = expr()
                "format" -> format = ident("a pixel format").lowercase()
                "source" -> source = ident("a memory region name")
                "offset" -> offset = expr()
                "stride" -> stride = expr()
                "enable" -> enable = expr()
                "touch" -> touch = true
                else -> throw HwError(cur.line, "unknown display property '$k'")
            }
            optSemi()
        }
        next()
        if (w == null || h == null) throw HwError(line, "display $name needs a width and a height")
        if (source == null) throw HwError(line, "display $name needs 'source <memory>'")
        if (format !in DisplayFormats.all) throw HwError(line, "unknown pixel format '$format' (use ${DisplayFormats.all.joinToString()})")
        return DisplayDef(name, w, h, format, source, offset, stride, enable, touch, line)
    }

    private fun parseHandler(line: Int): Handler {
        val event = ident("an event (reset, read, write, touch, key, button, change, timer)")
        val target: String? = when (event) {
            "reset", "key" -> null
            "read", "write", "button", "change", "timer" -> ident("the $event target")
            "touch" -> if (cur.type == T.IDENT) ident() else null
            else -> throw HwError(line, "unknown event '$event'")
        }
        // Optional parameter list for readability: on touch(x, y, down) — names are fixed.
        if (isOp("(")) {
            next()
            while (!isOp(")")) { next() }
            next()
        }
        return Handler(event, target, block(), line)
    }

    // ---- statements -----------------------------------------------------------------------

    private fun block(): List<Stmt> {
        expectOp("{")
        val out = ArrayList<Stmt>()
        while (!isOp("}")) {
            if (cur.type == T.EOF) throw HwError(cur.line, "missing '}'")
            out += statement()
            optSemi()
        }
        next()
        return out
    }

    private fun statement(): Stmt {
        val line = cur.line
        if (isWord("if")) {
            next()
            val c = expr()
            val t = block()
            var e: List<Stmt> = emptyList()
            if (isWord("else")) {
                next()
                e = if (isWord("if")) listOf(statement()) else block()
            }
            return SIf(c, t, e, line)
        }
        if (isWord("while")) {
            next(); val c = expr(); return SWhile(c, block(), line)
        }
        if (isWord("return")) { next(); return SReturn(line) }
        val e = expr()
        val assignOps = setOf("=", "+=", "-=", "*=", "|=", "&=", "^=", "<<=", ">>=", ">>>=")
        if (cur.type == T.OP && cur.text in assignOps) {
            val op = next().text
            if (e !is EName && e !is EMember && e !is EIndex) throw HwError(line, "can't assign to this expression")
            return SAssign(e, op, expr(), line)
        }
        if (e !is ECall) throw HwError(line, "expected an assignment or a call")
        return SExpr(e, line)
    }

    // ---- expressions (C precedence) ------------------------------------------------------

    fun expr(): Expr = ternary()

    private fun ternary(): Expr {
        val c = binary(0)
        if (isOp("?")) {
            val line = next().line
            val a = expr(); expectOp(":"); val b = expr()
            return ECond(c, a, b, line)
        }
        return c
    }

    private val levels = listOf(
        setOf("||"), setOf("&&"), setOf("|"), setOf("^"), setOf("&"), setOf("==", "!="),
        setOf("<", "<=", ">", ">="), setOf("<<", ">>", ">>>"), setOf("+", "-"), setOf("*", "/", "%"),
    )

    private fun binary(level: Int): Expr {
        if (level == levels.size) return unary()
        var a = binary(level + 1)
        while (cur.type == T.OP && cur.text in levels[level]) {
            val t = next()
            a = EBinary(t.text, a, binary(level + 1), t.line)
        }
        return a
    }

    private fun unary(): Expr {
        if (cur.type == T.OP && cur.text in setOf("-", "!", "~", "+")) {
            val t = next()
            val e = unary()
            return if (t.text == "+") e else EUnary(t.text, e, t.line)
        }
        return primary()
    }

    private fun primary(): Expr {
        val t = cur
        when (t.type) {
            T.NUM -> { next(); return ENum(t.num, t.line) }
            T.STR -> { next(); return EStr(t.text, t.line) }
            T.OP -> if (t.text == "(") {
                next(); val e = expr(); expectOp(")"); return e
            }
            T.IDENT -> {
                next()
                if (t.text == "true") return ENum(1, t.line)
                if (t.text == "false") return ENum(0, t.line)
                if (isOp("(")) return ECall(null, t.text, args(), t.line)
                if (isOp("[")) {
                    next(); val i = expr(); expectOp("]"); return EIndex(t.text, null, i, t.line)
                }
                if (isOp(".")) {
                    next()
                    val m = ident("a member name")
                    if (isOp("(")) return ECall(t.text, m, args(), t.line)
                    if (isOp("[")) {
                        next(); val i = expr(); expectOp("]"); return EIndex(t.text, m, i, t.line)
                    }
                    return EMember(t.text, m, t.line)
                }
                return EName(t.text, t.line)
            }
            else -> {}
        }
        throw HwError(t.line, "expected a value but found '${t.text}'")
    }

    private fun args(): List<Expr> {
        expectOp("(")
        val out = ArrayList<Expr>()
        while (!isOp(")")) {
            out += expr()
            if (!isOp(")")) expectOp(",")
        }
        next()
        return out
    }
}

object DisplayFormats {
    val all = listOf("rgb565", "xrgb8888", "rgb888", "gray8", "mono1", "rgb332")
    fun bytesPerPixel(f: String): Double = when (f) {
        "rgb565" -> 2.0; "xrgb8888" -> 4.0; "rgb888" -> 3.0; "gray8", "rgb332" -> 1.0; "mono1" -> 0.125
        else -> 2.0
    }
}

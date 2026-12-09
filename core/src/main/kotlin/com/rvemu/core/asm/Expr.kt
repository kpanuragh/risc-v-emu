package com.rvemu.core.asm

class AsmError(message: String) : Exception(message)

/** Thrown during layout when a symbol is not yet known. */
class UnresolvedSymbol(val name: String) : Exception("undefined symbol '$name'")

/**
 * Expression parser/evaluator supporting integers, characters, symbols, the location counter '.',
 * C operators and RISC-V relocation functions (%hi, %lo, %pcrel_hi, %pcrel_lo).
 */
class ExprParser(private val text: String, private val resolver: (String) -> Long, private val reloc: (String, Long, String) -> Long) {
    private var pos = 0

    fun parse(): Long {
        val v = parseOr()
        skipWs()
        if (pos < text.length) throw AsmError("unexpected '${text.substring(pos)}' in expression")
        return v
    }

    private fun skipWs() {
        while (pos < text.length && text[pos].isWhitespace()) pos++
    }

    private fun peek(s: String): Boolean {
        skipWs()
        return text.startsWith(s, pos)
    }

    private fun eat(s: String): Boolean {
        if (peek(s)) { pos += s.length; return true }
        return false
    }

    private fun parseOr(): Long {
        var v = parseXor()
        while (true) {
            if (peek("||")) return v
            if (eat("|")) v = v or parseXor() else return v
        }
    }

    private fun parseXor(): Long {
        var v = parseAnd()
        while (eat("^")) v = v xor parseAnd()
        return v
    }

    private fun parseAnd(): Long {
        var v = parseShift()
        while (true) {
            if (peek("&&")) return v
            if (eat("&")) v = v and parseShift() else return v
        }
    }

    private fun parseShift(): Long {
        var v = parseAdd()
        while (true) {
            v = when {
                eat("<<") -> v shl parseAdd().toInt()
                eat(">>") -> v shr parseAdd().toInt()
                else -> return v
            }
        }
    }

    private fun parseAdd(): Long {
        var v = parseMul()
        while (true) {
            v = when {
                eat("+") -> v + parseMul()
                eat("-") -> v - parseMul()
                else -> return v
            }
        }
    }

    private fun parseMul(): Long {
        var v = parseUnary()
        while (true) {
            v = when {
                eat("*") -> v * parseUnary()
                eat("/") -> {
                    val d = parseUnary(); if (d == 0L) throw AsmError("division by zero"); v / d
                }
                eat("%") -> {
                    val d = parseUnary(); if (d == 0L) throw AsmError("division by zero"); v % d
                }
                else -> return v
            }
        }
    }

    private fun parseUnary(): Long {
        skipWs()
        return when {
            eat("-") -> -parseUnary()
            eat("+") -> parseUnary()
            eat("~") -> parseUnary().inv()
            eat("!") -> if (parseUnary() == 0L) 1L else 0L
            else -> parsePrimary()
        }
    }

    private fun parsePrimary(): Long {
        skipWs()
        if (pos >= text.length) throw AsmError("missing operand in expression")
        val c = text[pos]
        if (c == '(') {
            pos++
            val v = parseOr()
            if (!eat(")")) throw AsmError("missing ')'")
            return v
        }
        if (c == '%') {
            pos++
            val start = pos
            while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_')) pos++
            val fn = text.substring(start, pos)
            if (!eat("(")) throw AsmError("expected '(' after %$fn")
            val argStart = pos
            var depth = 1
            while (pos < text.length && depth > 0) {
                if (text[pos] == '(') depth++ else if (text[pos] == ')') depth--
                pos++
            }
            if (depth != 0) throw AsmError("missing ')'")
            val arg = text.substring(argStart, pos - 1)
            val inner = ExprParser(arg, resolver, reloc)
            val v = if (fn == "pcrel_lo") 0L else inner.parse()
            return reloc(fn, v, arg.trim())
        }
        if (c == '\'') {
            pos++
            val (ch, n) = Lexer.unescapeChar(text, pos)
            pos = n
            if (pos < text.length && text[pos] == '\'') pos++
            return ch.toLong()
        }
        if (c.isDigit()) {
            val start = pos
            while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_')) pos++
            val tok = text.substring(start, pos).replace("_", "")
            // Local label reference like 1b / 1f
            if ((tok.endsWith("b") || tok.endsWith("f")) && tok.dropLast(1).all { it.isDigit() } && tok.length > 1 &&
                !tok.startsWith("0x") && !tok.startsWith("0b")
            ) {
                return resolver(tok)
            }
            return parseNumber(tok)
        }
        if (c.isLetter() || c == '_' || c == '.' || c == '$') {
            val start = pos
            pos++
            while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_' || text[pos] == '.' || text[pos] == '$')) pos++
            return resolver(text.substring(start, pos))
        }
        throw AsmError("unexpected '$c' in expression")
    }

    companion object {
        fun parseNumber(tok: String): Long {
            val t = tok.lowercase()
            return try {
                when {
                    t.startsWith("0x") -> java.lang.Long.parseUnsignedLong(t.substring(2), 16)
                    t.startsWith("0b") -> java.lang.Long.parseUnsignedLong(t.substring(2), 2)
                    t.startsWith("0o") -> java.lang.Long.parseUnsignedLong(t.substring(2), 8)
                    t.length > 1 && t.startsWith("0") && t.all { it in '0'..'7' } -> java.lang.Long.parseUnsignedLong(t.substring(1), 8)
                    else -> java.lang.Long.parseUnsignedLong(t)
                }
            } catch (e: NumberFormatException) {
                throw AsmError("invalid number '$tok'")
            }
        }
    }
}

object Lexer {
    /** Decode one (possibly escaped) character starting at [i]. Returns (char code, next index). */
    fun unescapeChar(s: String, i: Int): Pair<Int, Int> {
        if (i >= s.length) throw AsmError("unterminated character")
        val c = s[i]
        if (c != '\\') return c.code to i + 1
        if (i + 1 >= s.length) throw AsmError("bad escape")
        return when (val e = s[i + 1]) {
            'n' -> 10 to i + 2
            't' -> 9 to i + 2
            'r' -> 13 to i + 2
            '0' -> {
                // octal \0, \012
                var j = i + 1
                var v = 0
                var k = 0
                while (j < s.length && k < 3 && s[j] in '0'..'7') { v = v * 8 + (s[j] - '0'); j++; k++ }
                v to j
            }
            'a' -> 7 to i + 2
            'b' -> 8 to i + 2
            'f' -> 12 to i + 2
            'v' -> 11 to i + 2
            'e' -> 27 to i + 2
            'x' -> {
                var j = i + 2
                var v = 0
                while (j < s.length && s[j].isLetterOrDigit() && s[j].lowercaseChar() in "0123456789abcdef") {
                    v = v * 16 + Character.digit(s[j], 16); j++
                }
                (v and 0xFF) to j
            }
            in '1'..'7' -> {
                var j = i + 1
                var v = 0
                var k = 0
                while (j < s.length && k < 3 && s[j] in '0'..'7') { v = v * 8 + (s[j] - '0'); j++; k++ }
                v to j
            }
            else -> e.code to i + 2
        }
    }

    /** Parse a double-quoted string literal starting at s[0] == '"'. Returns bytes. */
    fun parseString(s: String): ByteArray {
        val t = s.trim()
        if (!t.startsWith("\"") || !t.endsWith("\"") || t.length < 2) throw AsmError("expected string literal")
        val out = java.io.ByteArrayOutputStream()
        var i = 1
        while (i < t.length - 1) {
            val (c, n) = unescapeChar(t, i)
            if (c > 0x7F && t[i] != '\\') out.write(t[i].toString().toByteArray(Charsets.UTF_8)) else out.write(c)
            i = n
        }
        return out.toByteArray()
    }

    /** Split operands on top-level commas (not inside parentheses or quotes). */
    fun splitOperands(s: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var inStr = false
        var inChr = false
        val cur = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (inStr || inChr) {
                cur.append(c)
                if (c == '\\' && i + 1 < s.length) { cur.append(s[i + 1]); i += 2; continue }
                if (inStr && c == '"') inStr = false
                if (inChr && c == '\'') inChr = false
            } else when (c) {
                '"' -> { inStr = true; cur.append(c) }
                '\'' -> { inChr = true; cur.append(c) }
                '(' -> { depth++; cur.append(c) }
                ')' -> { depth--; cur.append(c) }
                ',' -> if (depth == 0) { out += cur.toString().trim(); cur.clear() } else cur.append(c)
                else -> cur.append(c)
            }
            i++
        }
        if (cur.isNotBlank() || out.isNotEmpty()) out += cur.toString().trim()
        return out
    }
}

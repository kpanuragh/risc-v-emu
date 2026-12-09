package com.rvemu.android

/**
 * A small VT100-style terminal model: scrollback of lines plus a cursor. Handles printable
 * UTF-8 text, CR/LF/BS/TAB/BEL and the common CSI sequences (cursor movement, erase, SGR).
 * Thread-safe: bytes are written from the emulator thread, read from the UI thread.
 */
class Terminal(private val maxLines: Int = 5000) {
    private val lines = ArrayList<StringBuilder>().apply { add(StringBuilder()) }
    private var row = 0
    private var col = 0
    private var savedRow = 0
    private var savedCol = 0

    /** Number of rows considered the "screen" for absolute cursor addressing. */
    var screenRows = 40
    var screenCols = 80

    @Volatile
    var version = 0L
        private set

    private enum class State { NORMAL, ESC, CSI, OSC }

    private var state = State.NORMAL
    private val csiParams = StringBuilder()
    private var utf8Need = 0
    private var utf8Cp = 0

    @Synchronized
    fun clear() {
        lines.clear(); lines.add(StringBuilder())
        row = 0; col = 0; state = State.NORMAL
        version++
    }

    @Synchronized
    fun write(b: Int) {
        writeByte(b and 0xFF)
        version++
    }

    @Synchronized
    fun write(bytes: ByteArray) {
        for (b in bytes) writeByte(b.toInt() and 0xFF)
        version++
    }

    @Synchronized
    fun snapshot(): List<String> = lines.map { it.toString() }

    @Synchronized
    fun cursor(): Pair<Int, Int> = row to col

    private val screenTop: Int get() = maxOf(0, lines.size - screenRows)

    private fun writeByte(b: Int) {
        when (state) {
            State.NORMAL -> normal(b)
            State.ESC -> when (b.toChar()) {
                '[' -> { state = State.CSI; csiParams.clear() }
                ']' -> state = State.OSC
                '7' -> { savedRow = row; savedCol = col; state = State.NORMAL }
                '8' -> { row = savedRow.coerceAtMost(lines.size - 1); col = savedCol; state = State.NORMAL }
                'c' -> { clear(); state = State.NORMAL }
                else -> state = State.NORMAL
            }
            State.CSI -> {
                val c = b.toChar()
                if (c in '0'..'9' || c == ';' || c == '?' || c == '>' || c == '=') csiParams.append(c)
                else {
                    csi(c); state = State.NORMAL
                }
            }
            State.OSC -> if (b == 7 || b == 0x1B) state = State.NORMAL
        }
    }

    private fun normal(b: Int) {
        if (utf8Need > 0) {
            if (b and 0xC0 == 0x80) {
                utf8Cp = (utf8Cp shl 6) or (b and 0x3F)
                if (--utf8Need == 0) put(String(Character.toChars(utf8Cp)))
                return
            }
            utf8Need = 0
        }
        when {
            b == 0x1B -> state = State.ESC
            b == '\n'.code -> newline()
            b == '\r'.code -> col = 0
            b == 8 -> if (col > 0) col--
            b == '\t'.code -> { val n = 8 - (col % 8); repeat(n) { put(" ") } }
            b == 7 || b == 0 -> {}
            b < 0x20 -> {}
            b == 0x7F -> {}
            b and 0x80 == 0 -> put(b.toChar().toString())
            b and 0xE0 == 0xC0 -> { utf8Need = 1; utf8Cp = b and 0x1F }
            b and 0xF0 == 0xE0 -> { utf8Need = 2; utf8Cp = b and 0x0F }
            b and 0xF8 == 0xF0 -> { utf8Need = 3; utf8Cp = b and 0x07 }
        }
    }

    private fun put(s: String) {
        if (col >= screenCols) {
            newline(); col = 0
        }
        val l = lines[row]
        while (l.length < col) l.append(' ')
        if (col < l.length) l.replace(col, col + 1, s) else l.append(s)
        col += 1
    }

    private fun newline() {
        row++
        if (row >= lines.size) lines.add(StringBuilder())
        if (lines.size > maxLines) {
            val drop = lines.size - maxLines
            repeat(drop) { lines.removeAt(0) }
            row -= drop
        }
    }

    private fun params(): List<Int> =
        csiParams.toString().trimStart('?', '>', '=').split(';').map { it.toIntOrNull() ?: 0 }

    private fun ensureRow(r: Int) {
        while (lines.size <= r) lines.add(StringBuilder())
    }

    private fun csi(c: Char) {
        val p = params()
        val n = p.getOrElse(0) { 0 }.let { if (it == 0) 1 else it }
        when (c) {
            'A' -> row = maxOf(screenTop, row - n)
            'B' -> { row += n; ensureRow(row) }
            'C' -> col += n
            'D' -> col = maxOf(0, col - n)
            'G' -> col = maxOf(0, n - 1)
            'H', 'f' -> {
                val r = p.getOrElse(0) { 1 }.coerceAtLeast(1) - 1
                val cc = p.getOrElse(1) { 1 }.coerceAtLeast(1) - 1
                row = screenTop + r; ensureRow(row); col = cc
            }
            'J' -> when (p.getOrElse(0) { 0 }) {
                0 -> {
                    truncate(lines[row], col)
                    for (i in row + 1 until lines.size) lines[i].setLength(0)
                }
                1 -> for (i in screenTop until row) lines[i].setLength(0)
                else -> {
                    // Clear screen: push blank lines so history stays in scrollback.
                    repeat(screenRows) { lines.add(StringBuilder()) }
                    row = lines.size - screenRows; col = 0
                    if (lines.size > maxLines) {
                        val drop = lines.size - maxLines
                        repeat(drop) { lines.removeAt(0) }
                        row -= drop
                    }
                }
            }
            'K' -> {
                val l = lines[row]
                when (p.getOrElse(0) { 0 }) {
                    0 -> truncate(l, col)
                    1 -> for (i in 0 until minOf(col + 1, l.length)) l.setCharAt(i, ' ')
                    else -> l.setLength(0)
                }
            }
            'P' -> { // delete chars
                val l = lines[row]
                if (col < l.length) l.delete(col, minOf(l.length, col + n))
            }
            '@' -> { // insert blanks
                val l = lines[row]
                if (col <= l.length) l.insert(col, " ".repeat(n))
            }
            's' -> { savedRow = row; savedCol = col }
            'u' -> { row = savedRow.coerceAtMost(lines.size - 1); col = savedCol }
            else -> {} // 'm' (colors), 'h'/'l' modes, etc. are ignored
        }
    }

    private fun truncate(l: StringBuilder, at: Int) {
        if (at < l.length) l.setLength(at)
    }
}

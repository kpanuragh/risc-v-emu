package com.rvemu.core.hw

import com.rvemu.core.Device
import java.util.concurrent.ConcurrentLinkedQueue

/** What a hardware module can reach in the machine it is plugged into. */
interface HwHost {
    /** Machine time in nanoseconds (follows the CLINT timer, so it is deterministic in instruction-count mode). */
    fun nowNs(): Long
    fun setIrq(line: Int, level: Boolean)
    /** Physical bus access for DMA-style devices. Returns 0 / ignores on bus errors. */
    fun busRead(addr: Long, width: Int): Long
    fun busWrite(addr: Long, width: Int, value: Long)
    fun log(module: String, message: String)
    /** Wake the emulator thread (it may be sleeping in WFI) after host input was queued. */
    fun wake() {}
}

/** Where a module instance ended up in the address map. */
data class Placement(val base: Long, val memBases: List<Long>, val irqs: List<Int>)

/** A memory region of a module (frame buffer, buffer RAM...). Mapped on the bus like RAM. */
class MemRegion(override val name: String, sizeBytes: Int) : Device {
    val data = ByteArray(sizeBytes)
    override val size: Long = sizeBytes.toLong()
    @Volatile var version = 0L
        private set

    override fun read(offset: Long, width: Int): Long {
        val o = offset.toInt()
        var v = 0L
        for (i in 0 until width) v = v or ((data[o + i].toLong() and 0xFF) shl (8 * i))
        return v
    }

    override fun write(offset: Long, width: Int, value: Long) {
        val o = offset.toInt()
        for (i in 0 until width) data[o + i] = (value ushr (8 * i)).toByte()
        version++
    }

    override val peekable: Boolean get() = true
    fun touched() { version++ }
    override fun reset() { data.fill(0); version++ }
}

/** A display surface: decodes a memory region into ARGB pixels for the host UI. */
class DisplaySurface internal constructor(
    val name: String,
    val width: Int,
    val height: Int,
    val format: String,
    val touch: Boolean,
    private val region: MemRegion,
    private val offset: Int,
    private val stride: Int,
    private val enable: (() -> Long)?,
) {
    /** Changes whenever the backing memory may have changed. */
    val version: Long get() = region.version
    val enabled: Boolean get() = enable?.invoke()?.let { it != 0L } ?: true

    /** Fill [out] (width * height ARGB pixels). Returns false if the display is switched off. */
    fun render(out: IntArray): Boolean {
        if (!enabled) { out.fill(0xFF000000.toInt()); return false }
        val d = region.data
        for (y in 0 until height) {
            val row = offset + y * stride
            val o = y * width
            for (x in 0 until width) {
                out[o + x] = when (format) {
                    "rgb565" -> {
                        val i = row + x * 2
                        if (i + 1 >= d.size) 0 else {
                            val v = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8)
                            val r = (v ushr 11) and 31; val g = (v ushr 5) and 63; val b = v and 31
                            (0xFF shl 24) or ((r * 255 / 31) shl 16) or ((g * 255 / 63) shl 8) or (b * 255 / 31)
                        }
                    }
                    "xrgb8888" -> {
                        val i = row + x * 4
                        if (i + 3 >= d.size) 0 else
                            (0xFF shl 24) or ((d[i + 2].toInt() and 0xFF) shl 16) or ((d[i + 1].toInt() and 0xFF) shl 8) or (d[i].toInt() and 0xFF)
                    }
                    "rgb888" -> {
                        val i = row + x * 3
                        if (i + 2 >= d.size) 0 else
                            (0xFF shl 24) or ((d[i].toInt() and 0xFF) shl 16) or ((d[i + 1].toInt() and 0xFF) shl 8) or (d[i + 2].toInt() and 0xFF)
                    }
                    "gray8" -> {
                        val i = row + x
                        val g = if (i >= d.size) 0 else d[i].toInt() and 0xFF
                        (0xFF shl 24) or (g shl 16) or (g shl 8) or g
                    }
                    "rgb332" -> {
                        val i = row + x
                        val v = if (i >= d.size) 0 else d[i].toInt() and 0xFF
                        val r = (v ushr 5) and 7; val g = (v ushr 2) and 7; val b = v and 3
                        (0xFF shl 24) or ((r * 255 / 7) shl 16) or ((g * 255 / 7) shl 8) or (b * 255 / 3)
                    }
                    else -> { // mono1, MSB first
                        val i = row + x / 8
                        val on = i < d.size && ((d[i].toInt() ushr (7 - (x and 7))) and 1) != 0
                        if (on) 0xFFE8E8E8.toInt() else 0xFF101010.toInt()
                    }
                }
            }
        }
        return true
    }
}

class HwButton(val name: String, val label: String) { @Volatile var pressed = false }
class HwLed(val name: String, val label: String, val color: String, private val f: () -> Long) {
    fun value(): Long = try { f() } catch (e: Exception) { 0 }
}
class HwSlider(val name: String, val label: String, val min: Long, val max: Long, internal val slot: Int)

class HwRegister internal constructor(
    val name: String, val offset: Long, val bytes: Int, val access: Access, val resetValue: Long,
    val fields: Map<String, Pair<Int, Int>>, // name -> (lo, width)
    val description: String?,
) {
    @Volatile var value = 0L
    internal val mask = if (bytes == 8) -1L else (1L shl (bytes * 8)) - 1
    internal var onRead: (() -> Unit)? = null
    internal var onWrite: (() -> Unit)? = null
}

private class ReturnSignal : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * A running instance of a [ModuleDef]. All guest-facing work (register access, ticks, events)
 * happens on the emulator thread; host input (touch, keys, buttons, sliders) is queued from any
 * thread and applied on the next tick.
 */
class HwModule(
    val def: ModuleDef,
    val instanceName: String,
    paramOverrides: Map<String, Long>,
    private val host: HwHost,
) {
    val params = LinkedHashMap<String, Long>()
    val registers = ArrayList<HwRegister>()
    val memories = ArrayList<MemRegion>()
    val displays = ArrayList<DisplaySurface>()
    val buttons = ArrayList<HwButton>()
    val leds = ArrayList<HwLed>()
    val sliders = ArrayList<HwSlider>()
    val keyboard = def.keyboard
    val irqNames = def.irqs
    val windowSize: Long
    /** True if the user can interact with the module (touch, buttons, sliders, keyboard). */
    val acceptsInput: Boolean get() = displays.any { it.touch } || buttons.isNotEmpty() || sliders.isNotEmpty() || keyboard
    var placement: Placement? = null
        internal set

    private val regByName = HashMap<String, HwRegister>()
    private val regIndex: Array<HwRegister?>
    private val memByName = HashMap<String, MemRegion>()
    private val varSlots = HashMap<String, Int>()
    private var vars = LongArray(0)
    private val varInit = ArrayList<Pair<Int, (() -> Long)?>>()
    private val arrays = HashMap<String, LongArray>()
    private val fifos = HashMap<String, ArrayDeque<Long>>()
    private val fifoDepth = HashMap<String, Int>()
    private val timerDue = HashMap<String, Long>()     // ns, -1 = stopped
    private val timerPeriod = HashMap<String, Long>()  // ns, 0 = one shot
    private val timerHandlers = HashMap<String, () -> Unit>()
    private val irqLevel = BooleanArray(def.irqs.size)

    // Event arguments: value, old, x, y, down, code
    private val ev = LongArray(6)
    private val evNames = mapOf("value" to 0, "old" to 1, "x" to 2, "y" to 3, "down" to 4, "code" to 5)

    private var onReset: (() -> Unit)? = null
    private val onTouch = HashMap<String?, () -> Unit>()
    private var onKey: (() -> Unit)? = null
    private val onButton = HashMap<String, () -> Unit>()
    private val onChange = HashMap<String, () -> Unit>()

    private val pending = ConcurrentLinkedQueue<() -> Unit>()
    private val rng = java.util.Random(12345)

    /** Register window seen by the bus (null if the module has no registers). */
    val window: Device?

    init {
        // Parameters (constants), with overrides from the user who attaches the module.
        for (p in def.params) {
            params[p.name] = paramOverrides[p.name] ?: constEval(p.value)
        }
        for (k in paramOverrides.keys) if (k !in params) throw HwError(0, "module ${def.name} has no parameter '$k'")

        for (m in def.memories) {
            val size = constEval(m.size)
            if (size <= 0 || size > 64L * 1024 * 1024) throw HwError(m.line, "memory ${m.name}: size must be 1 byte to 64 MiB")
            val r = MemRegion("$instanceName.${m.name}", size.toInt())
            memories += r; memByName[m.name] = r
        }

        // Variables, arrays, sliders, fifos
        for (v in def.vars) {
            if (v.arraySize != null) arrays[v.name] = LongArray(constEval(v.arraySize).toInt().coerceIn(1, 1 shl 20))
            else varSlots[v.name] = varSlots.size
        }
        for (s in def.sliders) varSlots[s.name] = varSlots.size
        vars = LongArray(varSlots.size)
        for (f in def.fifos) { fifos[f.name] = ArrayDeque(); fifoDepth[f.name] = constEval(f.depth).toInt().coerceIn(1, 65536) }
        for (t in def.timers) { timerDue[t] = -1; timerPeriod[t] = 0 }

        // Registers
        var maxEnd = 0L
        for (r in def.registers) {
            val fields = LinkedHashMap<String, Pair<Int, Int>>()
            for (f in r.fields) {
                val hi = constEval(f.hi).toInt()
                val lo = f.lo?.let { constEval(it).toInt() } ?: hi
                val (h, l) = if (hi >= lo) hi to lo else lo to hi
                if (h >= r.widthBits) throw HwError(f.line, "field ${f.name} does not fit in a ${r.widthBits}-bit register")
                fields[f.name] = l to (h - l + 1)
            }
            val off = constEval(r.offset)
            val bytes = r.widthBits / 8
            if (off % bytes != 0L) throw HwError(r.line, "register ${r.name} offset must be a multiple of $bytes")
            val reg = HwRegister(r.name, off, bytes, r.access, r.reset?.let { constEval(it) } ?: 0L, fields, r.description)
            if (regByName.put(r.name, reg) != null) throw HwError(r.line, "register ${r.name} is defined twice")
            registers += reg
            maxEnd = maxOf(maxEnd, off + bytes)
        }
        val declared = def.windowSize?.let { constEval(it) }
        windowSize = when {
            declared != null -> declared
            registers.isEmpty() -> 0L
            else -> maxOf(0x1000L, (maxEnd + 0xFFF) and 0xFFFL.inv())
        }
        if (maxEnd > windowSize) throw HwError(0, "registers extend past the register window (size $windowSize)")
        regIndex = arrayOfNulls(windowSize.toInt().coerceAtMost(1 shl 20))
        for (r in registers) for (b in 0 until r.bytes) {
            val i = (r.offset + b).toInt()
            if (regIndex[i] != null) throw HwError(0, "registers ${regIndex[i]!!.name} and ${r.name} overlap")
            regIndex[i] = r
        }

        // Host parts
        for (b in def.buttons) buttons += HwButton(b.name, b.label)
        for (s in def.sliders) sliders += HwSlider(s.name, s.label, constEval(s.min), constEval(s.max), varSlots[s.name]!!)
        for (l in def.leds) leds += HwLed(l.name, l.label, l.color, compileExpr(l.value))
        for (d in def.displays) {
            val region = memByName[d.source] ?: throw HwError(d.line, "display ${d.name}: no memory named '${d.source}'")
            val w = constEval(d.width).toInt()
            val h = constEval(d.height).toInt()
            if (w !in 1..4096 || h !in 1..4096) throw HwError(d.line, "display ${d.name}: size must be 1..4096")
            val stride = d.stride?.let { constEval(it).toInt() } ?: kotlin.math.ceil(w * DisplayFormats.bytesPerPixel(d.format)).toInt()
            displays += DisplaySurface(d.name, w, h, d.format, d.touch, region, d.offset?.let { constEval(it).toInt() } ?: 0, stride,
                d.enable?.let { compileExpr(it) })
        }

        // Initial values of variables may use params
        for (v in def.vars) if (v.arraySize == null) varInit += varSlots[v.name]!! to v.init?.let { compileExpr(it) }
        for (s in def.sliders) varInit += varSlots[s.name]!! to (s.init?.let { compileExpr(it) } ?: { constEval(s.min) })

        // Handlers
        for (h in def.handlers) {
            val body = compileBlock(h.body)
            val run: () -> Unit = { runHandler(h, body) }
            when (h.event) {
                "reset" -> onReset = run
                "read" -> (regByName[h.target] ?: throw HwError(h.line, "no register named '${h.target}'")).onRead = run
                "write" -> (regByName[h.target] ?: throw HwError(h.line, "no register named '${h.target}'")).onWrite = run
                "touch" -> {
                    if (h.target != null && displays.none { it.name == h.target }) throw HwError(h.line, "no display named '${h.target}'")
                    onTouch[h.target] = run
                }
                "key" -> onKey = run
                "button" -> {
                    if (buttons.none { it.name == h.target }) throw HwError(h.line, "no button named '${h.target}'")
                    onButton[h.target!!] = run
                }
                "change" -> {
                    if (sliders.none { it.name == h.target }) throw HwError(h.line, "no slider named '${h.target}'")
                    onChange[h.target!!] = run
                }
                "timer" -> {
                    if (h.target !in timerDue) throw HwError(h.line, "no timer named '${h.target}'")
                    timerHandlers[h.target!!] = run
                }
            }
        }
        if (def.keyboard && onKey == null) throw HwError(0, "the module declares 'keyboard' but has no 'on key' handler")

        window = if (windowSize > 0) RegisterWindow() else null
    }

    // ------------------------------------------------------------------------------------------
    // Bus side
    // ------------------------------------------------------------------------------------------

    private inner class RegisterWindow : Device {
        override val name = instanceName
        override val size = windowSize

        override fun read(offset: Long, width: Int): Long {
            val r = regAt(offset) ?: return 0L
            r.onRead?.invoke()
            if (r.access == Access.WO) return 0L
            val sub = (offset - r.offset).toInt()
            val v = r.value ushr (sub * 8)
            return if (width == 8) v else v and ((1L shl (width * 8)) - 1)
        }

        override fun write(offset: Long, width: Int, value: Long) {
            val r = regAt(offset) ?: return
            val sub = (offset - r.offset).toInt()
            val wmask = (if (width == 8) -1L else (1L shl (width * 8)) - 1) shl (sub * 8)
            val bits = (value shl (sub * 8)) and wmask and r.mask
            val old = r.value
            r.value = when (r.access) {
                Access.RW, Access.WO -> ((old and wmask.inv()) or bits) and r.mask
                Access.RO -> old
                Access.W1C -> old and bits.inv()
                Access.W1S -> old or bits
            }
            val h = r.onWrite ?: return
            ev[0] = if (r.access == Access.RW || r.access == Access.WO) r.value else bits
            ev[1] = old
            h()
        }
    }

    private fun regAt(offset: Long): HwRegister? =
        if (offset < 0 || offset >= regIndex.size) null else regIndex[offset.toInt()]

    /** Restore the power-on state and run `on reset`. */
    fun reset() {
        pending.clear()
        for (r in registers) r.value = r.resetValue and r.mask
        vars.fill(0)
        for ((slot, f) in varInit) vars[slot] = f?.invoke() ?: 0L
        for (a in arrays.values) a.fill(0)
        for (f in fifos.values) f.clear()
        for (t in timerDue.keys) { timerDue[t] = -1; timerPeriod[t] = 0 }
        for (i in irqLevel.indices) setIrq(i, false)
        for (b in buttons) b.pressed = false
        onReset?.invoke()
    }

    /** Apply queued host input and fire due timers. Called on the emulator thread. */
    fun tick() {
        while (true) {
            val e = pending.poll() ?: break
            e()
        }
        if (timerDue.isEmpty()) return
        val now = host.nowNs()
        for ((t, due) in timerDue) {
            if (due < 0 || now < due) continue
            val period = timerPeriod[t] ?: 0
            timerDue[t] = if (period > 0) maxOf(due + period, now - period * 4) else -1
            timerHandlers[t]?.invoke()
        }
    }

    /** Earliest pending timer deadline in ns, or -1. Lets the machine wake from WFI in time. */
    fun nextDeadlineNs(): Long = timerDue.values.filter { it >= 0 }.minOrNull() ?: -1L

    // ------------------------------------------------------------------------------------------
    // Host side (any thread)
    // ------------------------------------------------------------------------------------------

    fun touch(display: String?, x: Int, y: Int, down: Boolean) {
        pending.add {
            val h = onTouch[display] ?: onTouch[null] ?: return@add
            ev[2] = x.toLong(); ev[3] = y.toLong(); ev[4] = if (down) 1 else 0
            h()
        }
        host.wake()
    }

    fun key(code: Int, down: Boolean) {
        pending.add {
            val h = onKey ?: return@add
            ev[5] = code.toLong(); ev[4] = if (down) 1 else 0
            h()
        }
        host.wake()
    }

    fun button(name: String, down: Boolean) {
        buttons.firstOrNull { it.name == name }?.pressed = down
        pending.add {
            val h = onButton[name] ?: return@add
            ev[4] = if (down) 1 else 0
            h()
        }
        host.wake()
    }

    fun setSlider(name: String, value: Long) {
        val s = sliders.firstOrNull { it.name == name } ?: return
        val v = value.coerceIn(s.min, s.max)
        pending.add {
            ev[1] = vars[s.slot]
            vars[s.slot] = v
            ev[0] = v
            onChange[name]?.invoke()
        }
        host.wake()
    }

    fun sliderValue(name: String): Long = sliders.firstOrNull { it.name == name }?.let { vars[it.slot] } ?: 0L

    fun variable(name: String): Long? = varSlots[name]?.let { vars[it] }

    // ------------------------------------------------------------------------------------------
    // Interpreter: AST -> closures
    // ------------------------------------------------------------------------------------------

    private var budget = 0

    private fun runHandler(h: Handler, body: () -> Unit) {
        budget = 1_000_000
        try {
            body()
        } catch (r: ReturnSignal) {
        } catch (e: HwError) {
            host.log(instanceName, "error in 'on ${h.event}${h.target?.let { " $it" } ?: ""}': ${e.message}")
        } catch (e: ArithmeticException) {
            host.log(instanceName, "error in 'on ${h.event}': ${e.message}")
        }
    }

    private fun setIrq(i: Int, level: Boolean) {
        irqLevel[i] = level
        val p = placement ?: return
        host.setIrq(p.irqs[i], level)
    }

    /** Evaluate a constant expression (numbers and params), e.g. for device tree properties. */
    fun evalConst(e: Expr): Long = constEval(e)

    private fun constEval(e: Expr): Long {
        return when (e) {
            is ENum -> e.v
            is EName -> params[e.name] ?: throw HwError(e.line, "'${e.name}' is not a parameter (only numbers and params are allowed here)")
            is EUnary -> unop(e.op, constEval(e.e))
            is EBinary -> binop(e.op, constEval(e.a), constEval(e.b), e.line)
            is ECond -> if (constEval(e.c) != 0L) constEval(e.a) else constEval(e.b)
            else -> throw HwError(e.line, "this must be a constant")
        }
    }

    private fun unop(op: String, v: Long): Long = when (op) {
        "-" -> -v; "~" -> v.inv(); "!" -> if (v == 0L) 1 else 0
        else -> v
    }

    private fun binop(op: String, a: Long, b: Long, line: Int): Long = when (op) {
        "+" -> a + b; "-" -> a - b; "*" -> a * b
        "/" -> if (b == 0L) throw HwError(line, "division by zero") else a / b
        "%" -> if (b == 0L) throw HwError(line, "division by zero") else a % b
        "<<" -> a shl b.toInt(); ">>" -> a shr b.toInt(); ">>>" -> a ushr b.toInt()
        "&" -> a and b; "|" -> a or b; "^" -> a xor b
        "==" -> if (a == b) 1 else 0; "!=" -> if (a != b) 1 else 0
        "<" -> if (a < b) 1 else 0; "<=" -> if (a <= b) 1 else 0
        ">" -> if (a > b) 1 else 0; ">=" -> if (a >= b) 1 else 0
        else -> throw HwError(line, "unknown operator $op")
    }

    private fun elemWidth(kind: String, line: Int): Int = when (kind) {
        "u8" -> 1; "u16" -> 2; "u32" -> 4; "u64" -> 8
        else -> throw HwError(line, "unknown element type '$kind' (use u8, u16, u32, u64)")
    }

    private fun compileExpr(e: Expr): () -> Long {
        when (e) {
            is ENum -> { val v = e.v; return { v } }
            is EStr -> throw HwError(e.line, "strings are only allowed in log(...)")
            is EName -> {
                val n = e.name
                params[n]?.let { v -> return { v } }
                varSlots[n]?.let { s -> return { vars[s] } }
                regByName[n]?.let { r -> return { r.value } }
                evNames[n]?.let { i -> return { ev[i] } }
                if (n in fifos) throw HwError(e.line, "use $n.pop(), $n.count or $n.empty")
                throw HwError(e.line, "unknown name '$n'")
            }
            is EMember -> {
                regByName[e.obj]?.let { r ->
                    val (lo, w) = r.fields[e.member] ?: throw HwError(e.line, "register ${r.name} has no field '${e.member}'")
                    val m = if (w == 64) -1L else (1L shl w) - 1
                    return { (r.value ushr lo) and m }
                }
                fifos[e.obj]?.let { f ->
                    val depth = fifoDepth[e.obj]!!
                    return when (e.member) {
                        "count" -> { { f.size.toLong() } }
                        "empty" -> { { if (f.isEmpty()) 1L else 0L } }
                        "full" -> { { if (f.size >= depth) 1L else 0L } }
                        else -> throw HwError(e.line, "fifo ${e.obj} has count, empty and full")
                    }
                }
                memByName[e.obj]?.let { m ->
                    if (e.member == "size") return { m.size }
                    throw HwError(e.line, "memory ${e.obj} has .size, .u8[i], .u16[i], .u32[i], .u64[i]")
                }
                if (e.obj in timerDue) {
                    val t = e.obj
                    if (e.member == "running") return { if ((timerDue[t] ?: -1) >= 0) 1L else 0L }
                    throw HwError(e.line, "timer $t has .running")
                }
                if (e.obj == "irq" || e.obj in def.irqs) {
                    val i = def.irqs.indexOf(e.obj).takeIf { it >= 0 } ?: 0
                    if (e.member == "level") return { if (irqLevel.getOrElse(i) { false }) 1L else 0L }
                }
                buttons.firstOrNull { it.name == e.obj }?.let { b ->
                    if (e.member == "pressed") return { if (b.pressed) 1L else 0L }
                }
                throw HwError(e.line, "unknown name '${e.obj}.${e.member}'")
            }
            is EIndex -> {
                val idx = compileExpr(e.index)
                if (e.kind == null) {
                    val a = arrays[e.obj] ?: throw HwError(e.line, "'${e.obj}' is not an array (declare it with var ${e.obj}[size])")
                    return { a[idx().toInt().coerceIn(0, a.size - 1)] }
                }
                val w = elemWidth(e.kind, e.line)
                if (e.obj == "bus") return { host.busRead(idx(), w) }
                val m = memByName[e.obj] ?: throw HwError(e.line, "no memory named '${e.obj}'")
                return {
                    val o = idx() * w
                    if (o < 0 || o + w > m.size) 0L else m.read(o, w)
                }
            }
            is EUnary -> {
                val a = compileExpr(e.e)
                return when (e.op) {
                    "-" -> { { -a() } }
                    "~" -> { { a().inv() } }
                    else -> { { if (a() == 0L) 1L else 0L } }
                }
            }
            is EBinary -> {
                val a = compileExpr(e.a)
                val b = compileExpr(e.b)
                val line = e.line
                return when (e.op) {
                    "&&" -> { { if (a() != 0L && b() != 0L) 1L else 0L } }
                    "||" -> { { if (a() != 0L || b() != 0L) 1L else 0L } }
                    "+" -> { { a() + b() } }
                    "-" -> { { a() - b() } }
                    "&" -> { { a() and b() } }
                    "|" -> { { a() or b() } }
                    "==" -> { { if (a() == b()) 1L else 0L } }
                    else -> { val op = e.op; { binop(op, a(), b(), line) } }
                }
            }
            is ECond -> {
                val c = compileExpr(e.c); val a = compileExpr(e.a); val b = compileExpr(e.b)
                return { if (c() != 0L) a() else b() }
            }
            is ECall -> return compileCall(e)
        }
    }

    private fun compileCall(e: ECall): () -> Long {
        val args = if (e.name == "log" && e.obj == null) emptyList() else e.args.map { compileExpr(it) }
        fun need(n: Int) {
            if (args.size != n) throw HwError(e.line, "${e.obj?.let { "$it." } ?: ""}${e.name} takes $n argument${if (n == 1) "" else "s"}")
        }
        if (e.obj == null) {
            return when (e.name) {
                "min" -> { need(2); { minOf(args[0](), args[1]()) } }
                "max" -> { need(2); { maxOf(args[0](), args[1]()) } }
                "abs" -> { need(1); { kotlin.math.abs(args[0]()) } }
                "clamp" -> { need(3); { args[0]().coerceIn(args[1](), args[2]()) } }
                "rand" -> { need(0); { rng.nextInt().toLong() and 0xFFFFFFFFL } }
                "now_ns" -> { need(0); { host.nowNs() } }
                "wall_ns" -> { need(0); { System.currentTimeMillis() * 1_000_000L } }
                "log" -> {
                    val parts: List<Any> = e.args.map { a -> if (a is EStr) a.s else compileExpr(a) }
                    return {
                        val sb = StringBuilder()
                        for (p in parts) {
                            @Suppress("UNCHECKED_CAST")
                            if (p is String) sb.append(p) else sb.append("0x").append(java.lang.Long.toHexString((p as () -> Long)()))
                        }
                        host.log(instanceName, sb.toString()); 0L
                    }
                }
                else -> throw HwError(e.line, "unknown function '${e.name}'")
            }
        }
        val obj = e.obj
        // irq lines
        if (obj == "irq" || obj in def.irqs) {
            val i = def.irqs.indexOf(obj).takeIf { it >= 0 } ?: if (def.irqs.isEmpty())
                throw HwError(e.line, "the module has no interrupt; declare one with 'irq'") else 0
            return when (e.name) {
                "raise" -> { need(0); { setIrq(i, true); 0L } }
                "lower" -> { need(0); { setIrq(i, false); 0L } }
                "set" -> { need(1); { setIrq(i, args[0]() != 0L); 0L } }
                else -> throw HwError(e.line, "irq has raise(), lower() and set(level)")
            }
        }
        fifos[obj]?.let { f ->
            val depth = fifoDepth[obj]!!
            return when (e.name) {
                "push" -> { need(1); { if (f.size < depth) { f.addLast(args[0]()); 1L } else 0L } }
                "pop" -> { need(0); { if (f.isEmpty()) 0L else f.removeFirst() } }
                "peek" -> { need(0); { f.firstOrNull() ?: 0L } }
                "clear" -> { need(0); { f.clear(); 0L } }
                else -> throw HwError(e.line, "fifo $obj has push(v), pop(), peek(), clear()")
            }
        }
        if (obj in timerDue) {
            val t = obj!!
            return when (e.name) {
                "start" -> { need(1); { val p = maxOf(1L, args[0]()); timerPeriod[t] = p; timerDue[t] = host.nowNs() + p; 0L } }
                "once" -> { need(1); { timerPeriod[t] = 0; timerDue[t] = host.nowNs() + maxOf(0L, args[0]()); 0L } }
                "stop" -> { need(0); { timerDue[t] = -1; 0L } }
                else -> throw HwError(e.line, "timer $t has start(period_ns), once(delay_ns), stop()")
            }
        }
        memByName[obj]?.let { m ->
            return when (e.name) {
                "fill" -> { need(3); {
                    val off = args[0](); val len = args[1](); val v = args[2]().toByte()
                    if (off >= 0 && len > 0 && off + len <= m.size) { m.data.fill(v, off.toInt(), (off + len).toInt()); m.touched() }
                    0L
                } }
                "copy" -> { need(3); {
                    val dst = args[0](); val src = args[1](); val len = args[2]()
                    if (dst >= 0 && src >= 0 && len > 0 && dst + len <= m.size && src + len <= m.size) {
                        System.arraycopy(m.data, src.toInt(), m.data, dst.toInt(), len.toInt()); m.touched()
                    }
                    0L
                } }
                "load" -> { need(3); { // load(offset, busAddr, len): DMA from guest memory into the region
                    val off = args[0](); val addr = args[1](); val len = args[2]()
                    if (off >= 0 && len > 0 && off + len <= m.size) {
                        for (i in 0 until len) m.data[(off + i).toInt()] = host.busRead(addr + i, 1).toByte()
                        m.touched()
                    }
                    0L
                } }
                "store" -> { need(3); { // store(offset, busAddr, len): DMA from the region into guest memory
                    val off = args[0](); val addr = args[1](); val len = args[2]()
                    if (off >= 0 && len > 0 && off + len <= m.size)
                        for (i in 0 until len) host.busWrite(addr + i, 1, m.data[(off + i).toInt()].toLong())
                    0L
                } }
                else -> throw HwError(e.line, "memory $obj has fill(off, len, byte), copy(dst, src, len), load(off, addr, len), store(off, addr, len)")
            }
        }
        throw HwError(e.line, "unknown function '$obj.${e.name}'")
    }

    private fun compileBlock(stmts: List<Stmt>): () -> Unit {
        val parts = stmts.map { compileStmt(it) }.toTypedArray()
        return { for (p in parts) p() }
    }

    private fun compileStmt(s: Stmt): () -> Unit {
        when (s) {
            is SExpr -> { val f = compileExpr(s.e); return { f() } }
            is SReturn -> return { throw ReturnSignal() }
            is SIf -> {
                val c = compileExpr(s.cond); val t = compileBlock(s.then); val o = compileBlock(s.otherwise)
                return { if (c() != 0L) t() else o() }
            }
            is SWhile -> {
                val c = compileExpr(s.cond); val b = compileBlock(s.body); val line = s.line
                return {
                    while (c() != 0L) {
                        if (--budget < 0) throw HwError(line, "loop ran too long (possible infinite loop)")
                        b()
                    }
                }
            }
            is SAssign -> {
                val rhs = compileExpr(s.value)
                val value: (() -> Long) -> () -> Long = if (s.op == "=") { _ -> rhs } else { cur ->
                    val op = s.op.dropLast(1); val line = s.line
                    { binop(op, cur(), rhs(), line) }
                }
                val t = s.target
                when (t) {
                    is EName -> {
                        varSlots[t.name]?.let { slot ->
                            val v = value { vars[slot] }; return { vars[slot] = v() }
                        }
                        regByName[t.name]?.let { r ->
                            val v = value { r.value }; return { r.value = v() and r.mask }
                        }
                        evNames[t.name]?.let { i -> val v = value { ev[i] }; return { ev[i] = v() } }
                        if (t.name in params) throw HwError(s.line, "'${t.name}' is a parameter and can't be changed")
                        throw HwError(s.line, "unknown name '${t.name}' (declare it with 'var ${t.name}')")
                    }
                    is EMember -> {
                        val r = regByName[t.obj] ?: throw HwError(s.line, "'${t.obj}' is not a register")
                        val (lo, w) = r.fields[t.member] ?: throw HwError(s.line, "register ${r.name} has no field '${t.member}'")
                        val m = (if (w == 64) -1L else (1L shl w) - 1) shl lo
                        val v = value { (r.value and m) ushr lo }
                        return { r.value = ((r.value and m.inv()) or ((v() shl lo) and m)) and r.mask }
                    }
                    is EIndex -> {
                        val idx = compileExpr(t.index)
                        if (t.kind == null) {
                            val a = arrays[t.obj] ?: throw HwError(s.line, "'${t.obj}' is not an array")
                            return {
                                val i = idx().toInt()
                                if (i in a.indices) {
                                    val v = value { a[i] }; a[i] = v()
                                }
                            }
                        }
                        val w = elemWidth(t.kind, s.line)
                        if (t.obj == "bus") {
                            return { val a = idx(); val v = value { host.busRead(a, w) }; host.busWrite(a, w, v()) }
                        }
                        val m = memByName[t.obj] ?: throw HwError(s.line, "no memory named '${t.obj}'")
                        return {
                            val o = idx() * w
                            if (o >= 0 && o + w <= m.size) { val v = value { m.read(o, w) }; m.write(o, w, v()) }
                        }
                    }
                    else -> throw HwError(s.line, "can't assign to this")
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Documentation helpers
    // ------------------------------------------------------------------------------------------

    /** C header (or assembler .equ list) with the absolute addresses of this instance. */
    fun header(asm: Boolean = false): String {
        val p = placement
        val pre = instanceName.uppercase().replace(Regex("[^A-Z0-9]"), "_")
        val sb = StringBuilder()
        fun def(name: String, value: String) {
            if (asm) sb.append("    .equ ${name}, $value\n") else sb.append("#define $name $value\n")
        }
        fun hex(v: Long) = "0x" + java.lang.Long.toHexString(v)
        val c = if (asm) "#" else "//"
        sb.append("$c ${def.name} \"$instanceName\" (${def.compatible.first()}), generated by RV Emu\n")
        if (!asm) sb.append("#pragma once\n")
        if (p != null && window != null) def("${pre}_BASE", hex(p.base))
        if (p != null) for ((i, m) in memories.withIndex()) {
            val mn = def.memories[i].name.uppercase()
            def("${pre}_${mn}_BASE", hex(p.memBases[i]))
            def("${pre}_${mn}_SIZE", hex(m.size))
        }
        if (p != null) for ((i, n) in def.irqs.withIndex()) def("${pre}_${n.uppercase()}", p.irqs[i].toString())
        for ((k, v) in params) def("${pre}_$k", v.toString())
        for (r in registers) {
            def("${pre}_${r.name}", if (p != null) hex(p.base + r.offset) else hex(r.offset))
            for ((fn, f) in r.fields) {
                val (lo, w) = f
                def("${pre}_${r.name}_${fn}_SHIFT", lo.toString())
                def("${pre}_${r.name}_${fn}_MASK", hex(((if (w == 64) -1L else (1L shl w) - 1)) shl lo))
            }
        }
        return sb.toString()
    }
}

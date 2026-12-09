package com.rvemu.core

import com.rvemu.core.asm.Assembler
import com.rvemu.core.hw.HwError
import com.rvemu.core.hw.ModuleDef
import com.rvemu.core.hw.ModuleLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HwModuleTest {
    private fun machine() = Machine(MachineConfig(ramSizeMb = 16, timeMode = TimeMode.INSTRUCTIONS))

    private fun plicEnable(m: Machine, irq: Int) {
        m.bus.write(Machine.PLIC_BASE + 4L * irq, 4, 1)
        m.bus.write(Machine.PLIC_BASE + 0x2000 + (irq / 32) * 4L, 4, 1L shl (irq % 32))
    }

    private fun plicClaim(m: Machine): Long = m.bus.read(Machine.PLIC_BASE + 0x200004, 4)

    @Test fun libraryModulesAttachTogether() {
        val m = machine()
        val mods = ModuleLibrary.names.map { m.attachModule(ModuleLibrary.load(it)) }
        m.reset()
        val bases = mods.filter { it.window != null }.map { it.placement!!.base }
        assertEquals(bases.size, bases.toSet().size)
        assertEquals(0x10010000L, mods[0].placement!!.base)
        assertEquals(0x30000000L, mods[0].placement!!.memBases[0])
        assertEquals(32, mods[0].placement!!.irqs[0])
        // device tree contains the nodes
        val dtb = String(m.dtb, Charsets.ISO_8859_1)
        assertTrue(dtb.contains("rvemu,touch-lcd"))
        assertTrue(dtb.contains("simple-framebuffer"))
        assertTrue(dtb.contains("google,goldfish-rtc"))
        assertTrue(mods[0].header().contains("#define TOUCH_LCD_CTRL 0x10010008"))
    }

    @Test fun touchLcdPixelsTouchAndIrq() {
        val m = machine()
        val lcd = m.attachModule(ModuleLibrary.load("touch-lcd"))
        m.reset()
        val p = lcd.placement!!
        assertEquals(0x4C434430L, m.bus.read(p.base, 4))
        assertEquals((320L shl 16) or 240, m.bus.read(p.base + 4, 4))
        // draw a red pixel at (10, 2)
        m.bus.write(p.memBases[0] + (2 * 320 + 10) * 2, 2, 0xF800)
        val px = IntArray(320 * 240)
        assertTrue(lcd.displays[0].render(px))
        assertEquals(0xFFFF0000.toInt(), px[2 * 320 + 10])
        // hardware fill
        m.bus.write(p.base + 0x1C, 4, 0x001F)
        m.bus.write(p.base + 0x20, 4, 1)
        lcd.displays[0].render(px)
        assertEquals(0xFF0000FF.toInt(), px[100])
        // touch with interrupts enabled
        plicEnable(m, p.irqs[0])
        m.bus.write(p.base + 8, 4, 0b111)
        lcd.touch(null, 123, 45, true)
        m.runBlocking(maxInstructions = 10)
        assertEquals(123L, m.bus.read(p.base + 0x14, 4))
        assertEquals(45L, m.bus.read(p.base + 0x18, 4))
        assertEquals(1L, m.bus.read(p.base + 0x0C, 4))
        assertTrue((m.cpu.mip ushr Csr.MIP_MEIP) and 1L == 1L)
        assertEquals(p.irqs[0].toLong(), plicClaim(m))
        // acknowledge: clear INT_STATUS (w1c), complete
        m.bus.write(p.base + 0x10, 4, 1)
        m.bus.write(Machine.PLIC_BASE + 0x200004, 4, p.irqs[0].toLong())
        assertEquals(0L, m.bus.read(p.base + 0x10, 4))
        assertEquals(0L, plicClaim(m))
        // switching the backlight off blanks the display
        m.bus.write(p.base + 8, 4, 0b001)
        assertTrue(!lcd.displays[0].render(px))
    }

    @Test fun keyboardFifo() {
        val m = machine()
        val kb = m.attachModule(ModuleLibrary.load("keyboard"))
        m.reset()
        val b = kb.placement!!.base
        kb.key('h'.code, true); kb.key('h'.code, false); kb.key('i'.code, true)
        m.runBlocking(maxInstructions = 5)
        assertEquals(3L, m.bus.read(b, 4) and 0xFF)
        assertEquals(0x80000000L or 'h'.code.toLong(), m.bus.read(b + 4, 4))
        assertEquals(0x80010000L or 'h'.code.toLong(), m.bus.read(b + 4, 4))
        assertEquals(0x80000000L or 'i'.code.toLong(), m.bus.read(b + 4, 4))
        assertEquals(0L, m.bus.read(b + 4, 4))
    }

    @Test fun gpioButtonsAndLeds() {
        val m = machine()
        val g = m.attachModule(ModuleLibrary.load("gpio-board"))
        m.reset()
        val b = g.placement!!.base
        m.bus.write(b, 4, 0b1000_0001)
        assertEquals(listOf(1L, 0L, 0L, 0L, 0L, 0L, 0L, 1L), g.leds.map { it.value() })
        plicEnable(m, g.placement!!.irqs[0])
        m.bus.write(b + 8, 4, 0b0100) // interrupt on button C only
        g.button("b0", true)
        m.runBlocking(maxInstructions = 5)
        assertEquals(1L, m.bus.read(b + 4, 4))
        assertEquals(0L, plicClaim(m))
        g.button("b2", true)
        m.runBlocking(maxInstructions = 5)
        assertEquals(0b101L, m.bus.read(b + 4, 4))
        assertEquals(g.placement!!.irqs[0].toLong(), plicClaim(m))
    }

    @Test fun timersAndSliders() {
        val src = """
            device "ticker" {
                irq
                timer t
                slider speed "Speed" min 1 max 10 init 2
                register COUNT @ 0 : ro
                register GO @ 4 : wo
                on write GO { t.start(1000 * speed) }
                on timer t { COUNT += 1 }
                on change speed { COUNT = 100 }
            }
        """.trimIndent()
        val m = machine()
        val t = m.attachModule(ModuleDef.parse(src))
        m.reset()
        val b = t.placement!!.base
        m.bus.write(b + 4, 4, 1)
        assertEquals(2000L, t.nextDeadlineNs() - m.clint.mtime * 100)
        m.clint.mtime += 100 // 10 us later
        t.tick()
        assertEquals(1L, m.bus.read(b, 4))
        t.setSlider("speed", 7)
        t.tick() // the change handler sets 100, then the (still catching up) periodic timer adds 1
        assertEquals(101L, m.bus.read(b, 4))
        assertEquals(7L, t.sliderValue("speed"))
    }

    @Test fun errorsHaveLineNumbers() {
        fun err(src: String): String = try {
            val m = machine(); m.attachModule(ModuleDef.parse(src)); fail("expected an error"); ""
        } catch (e: HwError) { e.message!! }
        assertTrue(err("device \"x\" {\n register A @ 0 : rw\n on write B { }\n}").startsWith("line 3"))
        assertTrue(err("device \"x\" {\n register A @ 0 : rx\n}").contains("unknown access type"))
        assertTrue(err("device \"x\" {\n register A @ 0\n on write A {\n  A = nope + 1\n }\n}").let { it.startsWith("line 4") && it.contains("nope") })
        assertTrue(err("device \"x\" {\n register A @ 0 { F[40] }\n}").contains("does not fit"))
        assertTrue(err("device \"x\" {\n display d { width 10 height 10 source vram }\n}").contains("no memory named"))
    }

    @Test fun guestDrawsOnLcd() {
        // Bare-metal program: clear the screen to green through the fill command, draw a white
        // diagonal, then power off.
        val src = """
            .equ LCD, 0x10010000
            .equ VRAM, 0x30000000
            _start:
                li   t0, LCD
                li   t1, 0x07E0
                sw   t1, 0x1C(t0)
                li   t1, 1
                sw   t1, 0x20(t0)
                li   t2, VRAM
                li   t3, 0
                li   t4, 240
            1:  li   t5, 321
                mul  t5, t5, t3
                slli t5, t5, 1
                add  t5, t5, t2
                li   t6, 0xFFFF
                sh   t6, 0(t5)
                addi t3, t3, 1
                blt  t3, t4, 1b
                li   t0, 0x100000
                li   t1, 0x5555
                sw   t1, 0(t0)
        """.trimIndent()
        val res = Assembler().assemble(src)
        assertTrue(res.errors.toString(), res.ok)
        val m = machine()
        val lcd = m.attachModule(ModuleLibrary.load("touch-lcd"))
        m.loadProgram(res.image, "t", res.base, res.entry)
        m.reset()
        m.runBlocking(maxInstructions = 1_000_000)
        assertEquals(MachineState.HALTED, m.state)
        val px = IntArray(320 * 240)
        lcd.displays[0].render(px)
        assertEquals(0xFF00FF00.toInt(), px[5])
        assertEquals(0xFFFFFFFF.toInt(), px[100 * 320 + 100])
    }
}

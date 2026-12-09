package com.rvemu.core

import com.rvemu.core.asm.Assembler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Assembles and runs every example bundled with the Android app. */
class ExamplesTest {
    private val dir = listOf("../app/src/main/assets/examples", "app/src/main/assets/examples")
        .map(::File).first { it.isDirectory }

    private fun run(name: String, input: String = "", sbi: Boolean = false): Pair<String, String?> {
        val cfg = MachineConfig(
            ramSizeMb = 32, timeMode = TimeMode.INSTRUCTIONS,
            bootMode = if (sbi) BootMode.SUPERVISOR_SBI else BootMode.MACHINE,
        )
        val res = Assembler().assemble(File(dir, name).readText(), if (sbi) 0x80200000L else 0x80000000L)
        assertTrue("$name: ${res.errors}", res.ok)
        val m = Machine(cfg)
        m.loadProgram(res.image, name, res.base, res.entry)
        m.addSymbols(res.symbols)
        val out = StringBuilder()
        m.listener = object : Machine.Listener {
            override fun onOutput(b: Int) { out.append(b.toChar()) }
        }
        m.reset()
        if (input.isNotEmpty()) m.sendInput(input)
        m.runBlocking(maxInstructions = 200_000_000L, wallTimeoutMs = 20_000)
        assertEquals("$name did not halt: $out", MachineState.HALTED, m.state)
        return out.toString() to m.haltReason
    }

    @Test fun allExamplesAssemble() {
        val files = dir.listFiles { f -> f.name.endsWith(".s") }!!
        assertTrue(files.size >= 5)
        for (f in files) {
            val base = if (f.name.startsWith("sbi")) 0x80200000L else 0x80000000L
            // examples using hardware modules are run by their own tests
            val res = Assembler().assemble(f.readText(), base)
            assertTrue("${f.name}: ${res.errors}", res.ok)
        }
    }

    @Test fun hello() = assertEquals("Hello from RISC-V!\n", run("hello.s").first)

    @Test fun fibonacci() = assertTrue(run("fibonacci.s").first.contains("49: 7778742049\n"))

    @Test fun syscalls() = assertTrue(run("syscalls.s", "Ann\n").first.endsWith("Hello, Ann\n"))

    @Test fun uartEcho() = assertTrue(run("uart_echo.s", "hi\n\u0004").first.contains("HI\n"))

    @Test fun timer() = assertTrue(run("timer_interrupt.s").first.endsWith("Done.\n"))

    @Test fun paging() = assertTrue(run("paging_sv39.s").first.contains("resumed after the fault"))

    @Test fun float() = assertTrue(run("float.s").first.startsWith("1.414213562373\n"))

    private fun load(name: String, vararg modules: String): Pair<Machine, List<com.rvemu.core.hw.HwModule>> {
        val res = Assembler().assemble(File(dir, name).readText())
        assertTrue("$name: ${res.errors}", res.ok)
        val m = Machine(MachineConfig(ramSizeMb = 32, timeMode = TimeMode.INSTRUCTIONS))
        val mods = modules.map { m.attachModule(com.rvemu.core.hw.ModuleLibrary.load(it)) }
        m.loadProgram(res.image, name, res.base, res.entry)
        m.addSymbols(res.symbols)
        m.reset()
        return m to mods
    }

    @Test fun touchPaint() {
        val (m, mods) = load("touch_paint.s", "touch-lcd")
        val lcd = mods[0]
        m.runBlocking(maxInstructions = 2_000_000)
        lcd.touch(null, 300, 5, true)   // pick blue... swatch 7 = magenta
        m.runBlocking(maxInstructions = 100_000)
        lcd.touch(null, 100, 100, true) // paint
        m.runBlocking(maxInstructions = 100_000)
        val px = IntArray(320 * 240)
        lcd.displays[0].render(px)
        assertEquals(0xFFFF00FF.toInt(), px[100 * 320 + 100])
        assertEquals(0xFFFF00FF.toInt(), px[102 * 320 + 98])
        assertEquals(0xFF0000FF.toInt(), px[5 * 320 + 250]) // blue swatch untouched
    }

    @Test fun gpioLeds() {
        val (m, mods) = load("gpio_leds.s", "gpio-board")
        val g = mods[0]
        m.runBlocking(maxInstructions = 200_000)
        assertEquals(1, g.leds.count { it.value() != 0L })
        g.button("b3", true)
        m.runBlocking(maxInstructions = 50_000_000)
        assertEquals(MachineState.HALTED, m.state)
        assertTrue(g.leds.all { it.value() == 0L })
    }

    @Test fun sbiKernel() {
        val out = run("sbi_kernel.s", sbi = true).first
        assertTrue(out, out.contains("SBI spec version 2.0") && out.contains("shutting down"))
    }
}

package com.rvemu.core

import com.rvemu.core.asm.Assembler
import com.rvemu.core.debug.Disassembler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AssemblerTest {
    private fun run(src: String, maxInstr: Long = 100_000): Machine {
        val res = Assembler().assemble(src)
        assertTrue("assembly errors: ${res.errors}", res.ok)
        val m = Machine(MachineConfig(ramSizeMb = 16, timeMode = TimeMode.INSTRUCTIONS))
        m.loadProgram(res.image, "test", res.base, res.entry)
        m.addSymbols(res.symbols)
        m.runBlocking(maxInstr)
        return m
    }

    @Test
    fun liProducesExactValues() {
        val rnd = Random(1234)
        val values = mutableListOf(
            0L, 1L, -1L, 2047L, -2048L, 2048L, -2049L, 0x7FFFFFFFL, -0x80000000L, 0x80000000L, 0xFFFFFFFFL,
            0x7FFFF800L, 0x7FFFF7FFL, Long.MAX_VALUE, Long.MIN_VALUE, 0x123456789ABCDEFL, 0x8000000000000001UL.toLong(),
            0xFFFFFFFF00000000UL.toLong(), 0x00000FFF00000FFFL, 0x7FF0000000000000L,
        )
        repeat(300) { values += rnd.nextLong() }
        repeat(100) { values += rnd.nextLong() shr rnd.nextInt(64) }
        val src = StringBuilder("_start:\n")
        src.append("  la t0, out\n")
        values.forEach { v -> src.append("  li a0, $v\n  sd a0, 0(t0)\n  addi t0, t0, 8\n") }
        src.append("  ebreak\n.data\n.align 3\nout: .zero ${values.size * 8}\n")
        val res = Assembler().assemble(src.toString())
        assertTrue(res.errors.toString(), res.ok)
        val m = run(src.toString(), 10_000_000)
        val out = res.symbols["out"]!!
        values.forEachIndexed { i, v -> assertEquals("li $v", v, m.bus.read(out + i * 8, 8)) }
    }

    @Test
    fun disassemblerRoundTrips() {
        val src = javaClass.getResource("/all_instructions.s")!!.readText()
        val res = Assembler().assemble(src, 0x10000)
        assertTrue(res.errors.toString(), res.ok)
        val text = res.sections.first { it.name == ".text" }
        var pc = text.address
        val lines = StringBuilder()
        val words = ArrayList<Int>()
        while (pc < text.address + text.size) {
            val o = (pc - res.base).toInt()
            val w = (res.image[o].toInt() and 0xFF) or ((res.image[o + 1].toInt() and 0xFF) shl 8) or
                ((res.image[o + 2].toInt() and 0xFF) shl 16) or ((res.image[o + 3].toInt() and 0xFF) shl 24)
            words += w
            val d = Disassembler.disassemble(w, pc).replace(Regex("""(0x[0-9a-f]+) <[^>]*>"""), "$1")
            lines.append(".org_check_${words.size}:\n  $d\n")
            pc += 4
        }
        // Reassemble each line at the same address and compare.
        pc = text.address
        for ((i, w) in words.withIndex()) {
            val d = Disassembler.disassemble(w, pc).replace(Regex("""(0x[0-9a-f]+) <[^>]*>"""), "$1")
            val r = Assembler().assemble(d, pc)
            assertTrue("'$d': ${r.errors}", r.ok)
            val w2 = (r.image[0].toInt() and 0xFF) or ((r.image[1].toInt() and 0xFF) shl 8) or
                ((r.image[2].toInt() and 0xFF) shl 16) or ((r.image[3].toInt() and 0xFF) shl 24)
            assertEquals("round trip of '$d' at index $i", "%08x".format(w), "%08x".format(w2))
            pc += 4
        }
    }

    @Test
    fun reportsErrorsWithLineNumbers() {
        val res = Assembler().assemble("nop\n  addi a0, a1\n  foo a0\n  li a0, undefined_sym\n  addi a0, a0, 5000\n")
        val lines = res.errors.map { it.line }.toSet()
        assertEquals(setOf(2, 3, 4, 5), lines)
    }

    @Test
    fun localLabelsAndExpressions() {
        val m = run(
            """
            .equ COUNT, 10
            _start:
                li a0, 0
                li a1, COUNT
            1:  add a0, a0, a1
                addi a1, a1, -1
                bnez a1, 1b
                li a2, (1 << 4) | 3 * 2
                la a3, data
                lw a4, 4(a3)
                li a5, end - data
                ebreak
            .data
            data: .word 1, 0x12345678
            end:
            """.trimIndent(),
        )
        assertEquals(55L, m.cpu.x[10])
        assertEquals(22L, m.cpu.x[12])
        assertEquals(0x12345678L, m.cpu.x[14])
        assertEquals(8L, m.cpu.x[15])
    }
}

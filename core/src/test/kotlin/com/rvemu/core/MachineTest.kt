package com.rvemu.core

import com.rvemu.core.asm.Assembler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MachineTest {
    private fun machine(src: String, config: MachineConfig = MachineConfig(ramSizeMb = 16, timeMode = TimeMode.INSTRUCTIONS)): Pair<Machine, StringBuilder> {
        val base = if (config.bootMode == BootMode.SUPERVISOR_SBI) 0x80200000L else 0x80000000L
        val res = Assembler().assemble(src, base)
        assertTrue(res.errors.toString(), res.ok)
        val m = Machine(config)
        m.loadProgram(res.image, "t", res.base, res.entry)
        m.addSymbols(res.symbols)
        val out = StringBuilder()
        m.listener = object : Machine.Listener {
            override fun onOutput(b: Int) { out.append(b.toChar()) }
        }
        return m to out
    }

    @Test
    fun uartHelloWorldAndPoweroff() {
        val (m, out) = machine(
            """
            _start:
                li t0, 0x10000000
                la t1, msg
            1:  lbu t2, 0(t1)
                beqz t2, 2f
                sb t2, 0(t0)
                addi t1, t1, 1
                j 1b
            2:  li t0, 0x100000
                li t1, 0x5555
                sw t1, 0(t0)
            .data
            msg: .asciz "Hello, RISC-V!\n"
            """.trimIndent(),
        )
        m.runBlocking(100_000)
        assertEquals("Hello, RISC-V!\n", out.toString())
        assertEquals(MachineState.HALTED, m.state)
        assertEquals(0, m.exitCode)
    }

    @Test
    fun linuxStyleSyscalls() {
        val (m, out) = machine(
            """
            _start:
                li a0, 1
                la a1, msg
                li a2, 3
                li a7, 64
                ecall
                li a0, 42
                li a7, 93
                ecall
            .data
            msg: .ascii "ok\n"
            """.trimIndent(),
        )
        m.runBlocking(10_000)
        assertEquals("ok\n", out.toString())
        assertEquals(42, m.exitCode)
    }

    @Test
    fun readSyscallGetsConsoleInput() {
        val (m, out) = machine(
            """
            _start:
                li a0, 0
                la a1, buf
                li a2, 16
                li a7, 63
                ecall
                mv a2, a0
                li a0, 1
                la a1, buf
                li a7, 64
                ecall
                li a7, 93
                li a0, 0
                ecall
            .bss
            buf: .zero 16
            """.trimIndent(),
        )
        m.sendInput("abc\n")
        m.runBlocking(10_000)
        assertEquals("abc\n", out.toString())
    }

    @Test
    fun machineTimerInterrupt() {
        val (m, _) = machine(
            """
            _start:
                la t0, handler
                csrw mtvec, t0
                li t0, 0x2004000      # mtimecmp
                li t1, 100
                sd t1, 0(t0)
                li t0, 0x80           # MTIE
                csrs mie, t0
                csrsi mstatus, 8      # MIE
            spin:
                wfi
                j spin
            handler:
                csrr a0, mcause
                li t0, 0x100000
                li t1, 0x5555
                sw t1, 0(t0)
            """.trimIndent(),
        )
        m.runBlocking(1_000_000)
        assertEquals(MachineState.HALTED, m.state)
        assertEquals(Long.MIN_VALUE or 7, m.cpu.x[10])
    }

    @Test
    fun builtInSbiConsoleAndTimer() {
        val (m, out) = machine(
            """
            _start:
                # sbi_console_putchar via DBCN write_byte
                li a7, 0x4442434E
                li a6, 2
                li a0, 'S'
                ecall
                # legacy putchar
                li a7, 1
                li a0, '\n'
                ecall
                # Supervisor timer via SBI TIME extension
                la t0, strap
                csrw stvec, t0
                rdtime a0
                addi a0, a0, 50
                li a7, 0x54494D45
                li a6, 0
                ecall
                li t0, 0x20           # STIE
                csrs sie, t0
                csrsi sstatus, 2      # SIE
            1:  wfi
                j 1b
            strap:
                csrr s0, scause
                li a7, 0x53525354     # SRST shutdown
                li a6, 0
                li a0, 0
                li a1, 0
                ecall
            """.trimIndent(),
            MachineConfig(ramSizeMb = 16, bootMode = BootMode.SUPERVISOR_SBI, timeMode = TimeMode.INSTRUCTIONS),
        )
        assertEquals(Cpu.PRIV_S, m.cpu.priv)
        m.runBlocking(1_000_000)
        assertEquals("S\n", out.toString())
        assertEquals(MachineState.HALTED, m.state)
        assertEquals(Long.MIN_VALUE or 5, m.cpu.x[8])
    }

    @Test
    fun unhandledTrapHaltsWithReason() {
        val (m, _) = machine("_start:\n  .word 0xffffffff\n")
        m.runBlocking(1000)
        assertEquals(MachineState.HALTED, m.state)
        assertTrue(m.haltReason!!, m.haltReason!!.contains("illegal instruction"))
    }

    @Test
    fun breakpointsPause() {
        val (m, _) = machine("_start:\n  li a0, 1\nbp:\n  li a0, 2\n  li a0, 3\n  ebreak\n")
        m.breakpoints += m.symbols["bp"]!!
        m.runBlocking(1000)
        assertEquals(MachineState.PAUSED, m.state)
        assertEquals(m.symbols["bp"], m.cpu.pc)
        assertEquals(1L, m.cpu.x[10])
        m.stepInstruction()
        assertEquals(2L, m.cpu.x[10])
    }

    @Test
    fun deviceTreeIsWellFormed() {
        val m = Machine(MachineConfig(ramSizeMb = 16))
        val dtb = m.dtb
        assertEquals(0xd00dfeed.toInt(), java.nio.ByteBuffer.wrap(dtb).int)
        assertEquals(dtb.size, java.nio.ByteBuffer.wrap(dtb, 4, 4).int)
        assertTrue(String(dtb, Charsets.ISO_8859_1).contains("riscv,clint0"))
    }
}

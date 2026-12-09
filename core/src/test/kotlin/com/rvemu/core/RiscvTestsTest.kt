package com.rvemu.core

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Runs the official riscv-tests ISA suite if built binaries are available.
 * Build them with scripts/build-riscv-tests.sh and pass -Drvemu.riscvTests=<dir>
 * (or set RISCV_TESTS_DIR). Skipped otherwise.
 */
class RiscvTestsTest {
    @Test
    fun isaSuite() {
        val dir = (System.getProperty("rvemu.riscvTests") ?: System.getenv("RISCV_TESTS_DIR"))?.let(::File)
        assumeTrue("riscv-tests binaries not provided", dir != null && dir.isDirectory)
        val failures = ArrayList<String>()
        val tests = dir!!.listFiles()!!.filter { it.isFile }.sortedBy { it.name }
        for (t in tests) {
            val m = Machine(MachineConfig(ramSizeMb = 64, emulateSyscalls = false, timeMode = TimeMode.INSTRUCTIONS))
            m.loadProgram(t.readBytes(), t.name)
            m.runBlocking(50_000_000)
            if (m.state != MachineState.HALTED || m.exitCode != 0) failures += "${t.name}: ${m.haltReason ?: "timeout at pc=0x%x".format(m.cpu.pc)}"
        }
        println("riscv-tests: ${tests.size - failures.size}/${tests.size} passed")
        assertTrue("Failures:\n" + failures.joinToString("\n"), failures.isEmpty())
    }
}

package com.rvemu.core.debug

import com.rvemu.core.Cpu
import com.rvemu.core.Csr
import com.rvemu.core.Machine
import com.rvemu.core.MachineState
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket

/**
 * GDB remote serial protocol stub. Connect with:
 *   riscv64-unknown-elf-gdb kernel.elf -ex "target remote <host>:<port>"
 * The machine must not be running on another thread while a debugger is attached.
 */
class GdbServer(private val machine: Machine, private val port: Int) : AutoCloseable {
    private var server: ServerSocket? = null
    @Volatile private var closed = false
    var log: (String) -> Unit = {}

    private val csrRegs = intArrayOf(
        Csr.MSTATUS, Csr.MISA, Csr.MEDELEG, Csr.MIDELEG, Csr.MIE, Csr.MTVEC, Csr.MSCRATCH, Csr.MEPC,
        Csr.MCAUSE, Csr.MTVAL, Csr.MIP, Csr.SSTATUS, Csr.SIE, Csr.STVEC, Csr.SSCRATCH, Csr.SEPC,
        Csr.SCAUSE, Csr.STVAL, Csr.SIP, Csr.SATP, Csr.MCYCLE, Csr.MINSTRET, Csr.MHARTID,
    )
    private val PRIV_REG = 68 + csrRegs.size

    private val targetXml: String by lazy {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\"?><!DOCTYPE target SYSTEM \"gdb-target.dtd\"><target version=\"1.0\">")
        sb.append("<architecture>riscv:rv64</architecture>")
        sb.append("<feature name=\"org.gnu.gdb.riscv.cpu\">")
        for (i in 0 until 32) {
            val type = when (i) { 1 -> "code_ptr"; 2, 8 -> "data_ptr"; else -> "int" }
            sb.append("<reg name=\"${Cpu.ABI_NAMES[i]}\" bitsize=\"64\" type=\"$type\" regnum=\"$i\"/>")
        }
        sb.append("<reg name=\"pc\" bitsize=\"64\" type=\"code_ptr\" regnum=\"32\"/>")
        sb.append("</feature><feature name=\"org.gnu.gdb.riscv.fpu\">")
        sb.append("<union id=\"riscv_double\"><field name=\"float\" type=\"ieee_single\"/><field name=\"double\" type=\"ieee_double\"/></union>")
        for (i in 0 until 32) sb.append("<reg name=\"${Cpu.FP_ABI_NAMES[i]}\" bitsize=\"64\" type=\"riscv_double\" regnum=\"${33 + i}\"/>")
        sb.append("<reg name=\"fflags\" bitsize=\"32\" type=\"int\" regnum=\"65\"/>")
        sb.append("<reg name=\"frm\" bitsize=\"32\" type=\"int\" regnum=\"66\"/>")
        sb.append("<reg name=\"fcsr\" bitsize=\"32\" type=\"int\" regnum=\"67\"/>")
        sb.append("</feature><feature name=\"org.gnu.gdb.riscv.csr\">")
        csrRegs.forEachIndexed { k, c -> sb.append("<reg name=\"${Csr.names[c]}\" bitsize=\"64\" type=\"int\" regnum=\"${68 + k}\"/>") }
        sb.append("</feature><feature name=\"org.gnu.gdb.riscv.virtual\">")
        sb.append("<reg name=\"priv\" bitsize=\"64\" type=\"int\" regnum=\"$PRIV_REG\"/>")
        sb.append("</feature></target>")
        sb.toString()
    }

    /** Accept one connection at a time and serve it until the machine halts or the socket closes. */
    fun serveBlocking() {
        val ss = ServerSocket(port)
        server = ss
        try {
            while (!closed) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                log("GDB connected from ${s.inetAddress.hostAddress}")
                try {
                    session(s)
                } catch (e: Exception) {
                    log("GDB session ended: ${e.message}")
                } finally {
                    s.close()
                }
                if (machine.state == MachineState.HALTED) break
            }
        } finally {
            ss.close()
        }
    }

    override fun close() {
        closed = true
        server?.close()
    }

    private fun hex64(v: Long): String {
        val sb = StringBuilder(16)
        for (i in 0 until 8) sb.append("%02x".format((v ushr (8 * i)) and 0xFF))
        return sb.toString()
    }

    private fun hex32(v: Long): String = hex64(v).substring(0, 8)

    private fun parseLe(hex: String): Long {
        var v = 0L
        var i = 0
        while (i + 1 < hex.length && i < 16) {
            v = v or (hex.substring(i, i + 2).toLong(16) shl (4 * i)); i += 2
        }
        return v
    }

    private fun readReg(n: Int): String? {
        val cpu = machine.cpu
        return when {
            n < 32 -> hex64(cpu.x[n])
            n == 32 -> hex64(cpu.pc)
            n < 65 -> hex64(cpu.f[n - 33])
            n == 65 -> hex32(cpu.debugReadCsr(Csr.FFLAGS) ?: 0)
            n == 66 -> hex32(cpu.debugReadCsr(Csr.FRM) ?: 0)
            n == 67 -> hex32(cpu.debugReadCsr(Csr.FCSR) ?: 0)
            n < PRIV_REG -> hex64(cpu.debugReadCsr(csrRegs[n - 68]) ?: 0)
            n == PRIV_REG -> hex64(cpu.priv.toLong())
            else -> null
        }
    }

    private fun writeReg(n: Int, v: Long): Boolean {
        val cpu = machine.cpu
        when {
            n == 0 -> {}
            n < 32 -> cpu.x[n] = v
            n == 32 -> cpu.pc = v
            n < 65 -> cpu.f[n - 33] = v
            n == 65 -> cpu.debugWriteCsr(Csr.FFLAGS, v)
            n == 66 -> cpu.debugWriteCsr(Csr.FRM, v)
            n == 67 -> cpu.debugWriteCsr(Csr.FCSR, v)
            n < PRIV_REG -> cpu.debugWriteCsr(csrRegs[n - 68], v)
            n == PRIV_REG -> cpu.setPrivilege((v and 3).toInt())
            else -> return false
        }
        return true
    }

    private fun session(s: Socket) {
        s.tcpNoDelay = true
        val input = s.getInputStream().buffered()
        val out = s.getOutputStream()
        var noAck = false
        while (true) {
            val pkt = readPacket(input, out, noAck) ?: return
            if (pkt == "\u0003") continue
            val reply = handle(pkt, input, out) ?: return
            if (pkt == "QStartNoAckMode") {
                send(out, reply); noAck = true; continue
            }
            send(out, reply)
            if (machine.state == MachineState.HALTED && reply.startsWith("W")) return
        }
    }

    private fun readPacket(input: InputStream, out: OutputStream, noAck: Boolean): String? {
        while (true) {
            val c = input.read()
            if (c < 0) return null
            if (c == 0x03) return "\u0003"
            if (c != '$'.code) continue
            val sb = StringBuilder()
            while (true) {
                val d = input.read()
                if (d < 0) return null
                if (d == '#'.code) break
                if (d == '}'.code) {
                    sb.append((input.read() xor 0x20).toChar())
                } else sb.append(d.toChar())
            }
            input.read(); input.read() // checksum (trusted over TCP)
            if (!noAck) { out.write('+'.code); out.flush() }
            return sb.toString()
        }
    }

    private fun send(out: OutputStream, data: String) {
        var sum = 0
        val sb = StringBuilder("$")
        for (ch in data) {
            if (ch == '$' || ch == '#' || ch == '}' || ch == '*') {
                sb.append('}'); sb.append((ch.code xor 0x20).toChar())
                sum += '}'.code + (ch.code xor 0x20)
            } else {
                sb.append(ch); sum += ch.code
            }
        }
        sb.append('#').append("%02x".format(sum and 0xFF))
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun stopReply(): String {
        if (machine.state == MachineState.HALTED) return "W%02x".format((machine.exitCode ?: 0) and 0xFF)
        return "T05thread:1;"
    }

    private fun handle(p: String, input: InputStream, out: OutputStream): String? {
        val cpu = machine.cpu
        when {
            p == "?" -> return stopReply()
            p.startsWith("qSupported") -> return "PacketSize=4000;qXfer:features:read+;swbreak+;hwbreak+;QStartNoAckMode+"
            p == "QStartNoAckMode" -> return "OK"
            p.startsWith("qXfer:features:read:target.xml:") -> {
                val (off, len) = p.substringAfterLast(':').split(',').map { it.toInt(16) }
                val xml = targetXml
                if (off >= xml.length) return "l"
                val end = minOf(xml.length, off + len)
                return (if (end == xml.length) "l" else "m") + xml.substring(off, end)
            }
            p == "qAttached" -> return "1"
            p == "qC" -> return "QC1"
            p == "qfThreadInfo" -> return "m1"
            p == "qsThreadInfo" -> return "l"
            p.startsWith("qThreadExtraInfo") -> return "hart0".toByteArray().joinToString("") { "%02x".format(it) }
            p.startsWith("H") -> return "OK"
            p.startsWith("T") -> return "OK"
            p == "vMustReplyEmpty" -> return ""
            p == "vCont?" -> return "vCont;c;s;C;S"
            p.startsWith("vCont;") -> {
                val action = p.substring(6).substringBefore(';').substringBefore(':')
                return if (action.startsWith("s") || action.startsWith("S")) doStep() else doContinue(input)
            }
            p == "g" -> {
                val sb = StringBuilder()
                for (i in 0..32) sb.append(readReg(i))
                return sb.toString()
            }
            p.startsWith("G") -> {
                val d = p.substring(1)
                for (i in 0..32) if ((i + 1) * 16 <= d.length) writeReg(i, parseLe(d.substring(i * 16, i * 16 + 16)))
                return "OK"
            }
            p.startsWith("p") -> return readReg(p.substring(1).toInt(16)) ?: "E01"
            p.startsWith("P") -> {
                val (n, v) = p.substring(1).split('=')
                return if (writeReg(n.toInt(16), parseLe(v))) "OK" else "E01"
            }
            p.startsWith("m") -> {
                val (a, l) = p.substring(1).split(',')
                val addr = java.lang.Long.parseUnsignedLong(a, 16)
                val data = machine.readMemory(addr, l.toInt(16)) ?: machine.readMemory(addr, l.toInt(16), virtual = false)
                    ?: return "E14"
                return data.joinToString("") { "%02x".format(it) }
            }
            p.startsWith("M") -> {
                val (head, hex) = p.substring(1).split(':')
                val (a, _) = head.split(',')
                val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                return if (machine.writeMemory(java.lang.Long.parseUnsignedLong(a, 16), bytes)) "OK" else "E14"
            }
            p.startsWith("Z0,") || p.startsWith("Z1,") -> {
                machine.breakpoints.add(java.lang.Long.parseUnsignedLong(p.split(',')[1], 16)); return "OK"
            }
            p.startsWith("z0,") || p.startsWith("z1,") -> {
                machine.breakpoints.remove(java.lang.Long.parseUnsignedLong(p.split(',')[1], 16)); return "OK"
            }
            p.startsWith("c") -> {
                if (p.length > 1) cpu.pc = java.lang.Long.parseUnsignedLong(p.substring(1), 16)
                return doContinue(input)
            }
            p.startsWith("s") -> {
                if (p.length > 1) cpu.pc = java.lang.Long.parseUnsignedLong(p.substring(1), 16)
                return doStep()
            }
            p.startsWith("qRcmd,") -> {
                val cmd = String(p.substring(6).chunked(2).map { it.toInt(16).toByte() }.toByteArray())
                val msg = monitor(cmd.trim())
                send(out, "O" + msg.toByteArray().joinToString("") { "%02x".format(it) })
                return "OK"
            }
            p == "D" || p.startsWith("D;") -> {
                send(out, "OK")
                return null
            }
            p == "k" -> return null
            else -> return ""
        }
    }

    private fun monitor(cmd: String): String = when (cmd.substringBefore(' ')) {
        "reset" -> { machine.reset(); "Machine reset\n" }
        "regs", "info" -> {
            val c = machine.cpu
            "pc=0x%x priv=%s instret=%d mstatus=0x%x satp=0x%x\n".format(
                c.pc, Cpu.PRIV_NAMES[c.priv], c.instret, c.debugReadCsr(Csr.MSTATUS), c.debugReadCsr(Csr.SATP),
            )
        }
        else -> "Commands: reset, info\n"
    }

    private fun doStep(): String {
        machine.stepInstruction()
        return stopReply()
    }

    private fun doContinue(input: InputStream): String {
        // Run in slices, checking for an interrupt (Ctrl-C) from GDB between slices.
        while (true) {
            machine.runBlocking(maxInstructions = 200_000L)
            if (machine.state == MachineState.HALTED) return stopReply()
            if (machine.breakpoints.contains(machine.cpu.pc)) return "T05swbreak:;thread:1;"
            if (input.available() > 0) {
                input.mark(1)
                val c = input.read()
                if (c == 0x03) return "T02thread:1;"
                input.reset()
            }
            if (machine.state == MachineState.PAUSED && machine.cpu.stopRequested && !machine.cpu.waitingForInterrupt) {
                // Paused by ebreak/other: report as a trap
                val inst = machine.readInstruction(machine.cpu.pc)
                if (inst == 0x00100073 || inst == 0x9002) return "T05swbreak:;thread:1;"
            }
        }
    }
}

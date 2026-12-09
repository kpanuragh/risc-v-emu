package com.rvemu.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal ELF64 (RISC-V, little-endian) loader. */
class ElfFile(val bytes: ByteArray) {
    class Segment(val paddr: Long, val vaddr: Long, val fileOffset: Long, val fileSize: Long, val memSize: Long, val flags: Int)
    class Symbol(val name: String, val value: Long, val size: Long, val type: Int)

    val entry: Long
    val segments = ArrayList<Segment>()
    val symbols = ArrayList<Symbol>()
    val is64: Boolean

    init {
        if (bytes.size < 64 || bytes[0] != 0x7F.toByte() || bytes[1] != 'E'.code.toByte() ||
            bytes[2] != 'L'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) throw IllegalArgumentException("Not an ELF file")
        is64 = bytes[4].toInt() == 2
        if (bytes[5].toInt() != 1) throw IllegalArgumentException("Only little-endian ELF is supported")
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val machine = bb.getShort(18).toInt() and 0xFFFF
        if (machine != 243) throw IllegalArgumentException("ELF is not for RISC-V (e_machine=$machine)")
        if (!is64) throw IllegalArgumentException("32-bit (RV32) ELF files are not supported; build with -march=rv64...")
        entry = bb.getLong(24)
        val phoff = bb.getLong(32)
        val shoff = bb.getLong(40)
        val phentsize = bb.getShort(54).toInt() and 0xFFFF
        val phnum = bb.getShort(56).toInt() and 0xFFFF
        val shentsize = bb.getShort(58).toInt() and 0xFFFF
        val shnum = bb.getShort(60).toInt() and 0xFFFF
        for (i in 0 until phnum) {
            val o = (phoff + i * phentsize).toInt()
            val type = bb.getInt(o)
            if (type != 1) continue // PT_LOAD
            segments += Segment(
                paddr = bb.getLong(o + 24), vaddr = bb.getLong(o + 16), fileOffset = bb.getLong(o + 8),
                fileSize = bb.getLong(o + 32), memSize = bb.getLong(o + 40), flags = bb.getInt(o + 4),
            )
        }
        // Symbol table (optional)
        try {
            for (i in 0 until shnum) {
                val o = (shoff + i * shentsize).toInt()
                val type = bb.getInt(o + 4)
                if (type != 2) continue // SHT_SYMTAB
                val off = bb.getLong(o + 24)
                val size = bb.getLong(o + 32)
                val link = bb.getInt(o + 40)
                val entsize = bb.getLong(o + 56).takeIf { it > 0 } ?: 24
                val so = (shoff + link * shentsize).toInt()
                val strOff = bb.getLong(so + 24)
                var p = off
                while (p + entsize <= off + size) {
                    val nameIdx = bb.getInt(p.toInt())
                    val info = bytes[p.toInt() + 4].toInt()
                    val value = bb.getLong(p.toInt() + 8)
                    val sz = bb.getLong(p.toInt() + 16)
                    val name = cstr((strOff + nameIdx).toInt())
                    val stype = info and 0xF
                    if (name.isNotEmpty() && (stype == 0 || stype == 1 || stype == 2) && !name.startsWith("\$")) {
                        symbols += Symbol(name, value, sz, stype)
                    }
                    p += entsize
                }
            }
        } catch (e: Exception) {
            // Ignore malformed symbol tables.
        }
    }

    private fun cstr(o: Int): String {
        var e = o
        while (e < bytes.size && bytes[e].toInt() != 0) e++
        return String(bytes, o, e - o, Charsets.UTF_8)
    }

    /** Load all PT_LOAD segments at their physical addresses. */
    fun load(bus: Bus) {
        for (s in segments) {
            if (s.fileSize > 0) bus.loadBytes(s.paddr, bytes, s.fileOffset.toInt(), s.fileSize.toInt())
            val bssStart = s.paddr + s.fileSize
            val bssLen = (s.memSize - s.fileSize).toInt()
            if (bssLen > 0) {
                if (bus.isRam(bssStart, bssLen)) {
                    val o = (bssStart - bus.ram.base).toInt()
                    java.util.Arrays.fill(bus.ram.data, o, o + bssLen, 0)
                } else for (i in 0 until bssLen) bus.write(bssStart + i, 1, 0)
            }
        }
    }

    /** Physical entry point (translates the virtual entry using the segment containing it). */
    val physicalEntry: Long
        get() {
            for (s in segments) if (entry >= s.vaddr && entry < s.vaddr + s.memSize) return entry - s.vaddr + s.paddr
            return entry
        }

    val lowestAddress: Long get() = segments.minOfOrNull { it.paddr } ?: entry
    val highestAddress: Long get() = segments.maxOfOrNull { it.paddr + it.memSize } ?: entry

    companion object {
        fun isElf(b: ByteArray) = b.size >= 4 && b[0] == 0x7F.toByte() && b[1] == 'E'.code.toByte() &&
            b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte()
    }
}

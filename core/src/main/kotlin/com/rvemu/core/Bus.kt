package com.rvemu.core

/**
 * A memory-mapped device. Offsets are relative to the device's base address.
 * Sizes are 1, 2, 4 or 8 bytes. Values are zero-extended on read.
 */
interface Device {
    val name: String
    val size: Long
    fun read(offset: Long, width: Int): Long
    fun write(offset: Long, width: Int, value: Long)

    /** Called periodically by the machine (from the CPU thread). */
    fun tick() {}
    fun reset() {}

    /** True for memory-like devices the debugger may read without side effects. */
    val peekable: Boolean get() = false
}

class BusFault(val addr: Long) : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

/** Main system RAM. Little-endian. */
class Ram(val base: Long, sizeBytes: Int) {
    val data = ByteArray(sizeBytes)
    val size: Long get() = data.size.toLong()
    val end: Long get() = base + data.size

    fun contains(addr: Long, width: Int): Boolean {
        val off = addr - base
        return off >= 0 && off + width <= data.size
    }

    fun read8(off: Int): Long = (data[off].toLong() and 0xFF)
    fun read16(off: Int): Long =
        (data[off].toLong() and 0xFF) or ((data[off + 1].toLong() and 0xFF) shl 8)

    fun read32(off: Int): Long =
        (data[off].toLong() and 0xFF) or
            ((data[off + 1].toLong() and 0xFF) shl 8) or
            ((data[off + 2].toLong() and 0xFF) shl 16) or
            ((data[off + 3].toLong() and 0xFF) shl 24)

    fun read64(off: Int): Long = read32(off) or (read32(off + 4) shl 32)

    fun write8(off: Int, v: Long) {
        data[off] = v.toByte()
    }

    fun write16(off: Int, v: Long) {
        data[off] = v.toByte(); data[off + 1] = (v shr 8).toByte()
    }

    fun write32(off: Int, v: Long) {
        data[off] = v.toByte(); data[off + 1] = (v shr 8).toByte()
        data[off + 2] = (v shr 16).toByte(); data[off + 3] = (v shr 24).toByte()
    }

    fun write64(off: Int, v: Long) {
        write32(off, v); write32(off + 4, v ushr 32)
    }

    fun clear() = data.fill(0)
}

/** Physical address space: RAM fast path plus a list of MMIO devices. */
class Bus(val ram: Ram) {
    private class Mapping(val base: Long, val device: Device) {
        val end = base + device.size
    }

    private var mappings = arrayOf<Mapping>()
    private var last: Mapping? = null

    fun map(base: Long, device: Device) {
        mappings = (mappings + Mapping(base, device)).sortedBy { it.base }.toTypedArray()
    }

    fun unmap(device: Device) {
        mappings = mappings.filter { it.device !== device }.toTypedArray()
        last = null
    }

    val devices: List<Pair<Long, Device>> get() = mappings.map { it.base to it.device }

    private fun find(addr: Long): Mapping? {
        val l = last
        if (l != null && addr >= l.base && addr < l.end) return l
        for (m in mappings) {
            if (addr >= m.base && addr < m.end) {
                last = m; return m
            }
        }
        return null
    }

    fun isRam(addr: Long, width: Int) = ram.contains(addr, width)

    /** Returns true if the address is backed by RAM or a device. */
    fun isMapped(addr: Long): Boolean = ram.contains(addr, 1) || find(addr) != null

    fun read(addr: Long, width: Int): Long {
        val off = addr - ram.base
        if (off >= 0 && off + width <= ram.data.size) {
            val o = off.toInt()
            return when (width) {
                1 -> ram.read8(o); 2 -> ram.read16(o); 4 -> ram.read32(o); else -> ram.read64(o)
            }
        }
        val m = find(addr) ?: throw BusFault(addr)
        if (addr + width > m.end) throw BusFault(addr)
        return m.device.read(addr - m.base, width)
    }

    fun write(addr: Long, width: Int, value: Long) {
        val off = addr - ram.base
        if (off >= 0 && off + width <= ram.data.size) {
            val o = off.toInt()
            when (width) {
                1 -> ram.write8(o, value); 2 -> ram.write16(o, value)
                4 -> ram.write32(o, value); else -> ram.write64(o, value)
            }
            return
        }
        val m = find(addr) ?: throw BusFault(addr)
        if (addr + width > m.end) throw BusFault(addr)
        m.device.write(addr - m.base, width, value)
    }

    /** Debugger/loader access: never throws, returns null for unmapped bytes. */
    fun peek8(addr: Long): Int? = try {
        if (ram.contains(addr, 1)) ram.read8((addr - ram.base).toInt()).toInt()
        else {
            val m = find(addr)
            if (m != null && (m.device is Rom || m.device.peekable)) read(addr, 1).toInt() else null
        }
    } catch (e: BusFault) {
        null
    }

    fun loadBytes(addr: Long, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        if (ram.contains(addr, length)) {
            System.arraycopy(bytes, offset, ram.data, (addr - ram.base).toInt(), length)
        } else {
            for (i in 0 until length) write(addr + i, 1, bytes[offset + i].toLong())
        }
    }

    fun readBytes(addr: Long, length: Int): ByteArray {
        if (ram.contains(addr, length)) {
            val o = (addr - ram.base).toInt()
            return ram.data.copyOfRange(o, o + length)
        }
        return ByteArray(length) { read(addr + it, 1).toByte() }
    }

    fun tick() {
        for (m in mappings) m.device.tick()
    }

    fun reset() {
        for (m in mappings) m.device.reset()
    }
}

/** Read-only memory (e.g. the boot ROM). */
class Rom(override val name: String, var bytes: ByteArray, override val size: Long = 0x1000L) : Device {
    override fun read(offset: Long, width: Int): Long {
        var v = 0L
        for (i in 0 until width) {
            val o = (offset + i).toInt()
            val b = if (o < bytes.size) bytes[o].toLong() and 0xFF else 0L
            v = v or (b shl (8 * i))
        }
        return v
    }

    override fun write(offset: Long, width: Int, value: Long) {
        throw BusFault(offset)
    }
}

package com.rvemu.core

import java.io.RandomAccessFile

/** Storage behind a virtual disk. */
interface BlockBackend {
    val sizeBytes: Long
    val readOnly: Boolean
    fun read(offset: Long, dst: ByteArray, dstOff: Int, len: Int)
    fun write(offset: Long, src: ByteArray, srcOff: Int, len: Int)
    fun flush() {}
    fun close() {}
}

class MemoryBlockBackend(val data: ByteArray, override val readOnly: Boolean = false) : BlockBackend {
    override val sizeBytes get() = data.size.toLong()
    override fun read(offset: Long, dst: ByteArray, dstOff: Int, len: Int) =
        System.arraycopy(data, offset.toInt(), dst, dstOff, len)

    override fun write(offset: Long, src: ByteArray, srcOff: Int, len: Int) =
        System.arraycopy(src, srcOff, data, offset.toInt(), len)
}

class FileBlockBackend(path: String, override val readOnly: Boolean = false) : BlockBackend {
    private val file = RandomAccessFile(path, if (readOnly) "r" else "rw")
    override val sizeBytes: Long = file.length()
    override fun read(offset: Long, dst: ByteArray, dstOff: Int, len: Int) {
        file.seek(offset); file.readFully(dst, dstOff, len)
    }

    override fun write(offset: Long, src: ByteArray, srcOff: Int, len: Int) {
        file.seek(offset); file.write(src, srcOff, len)
    }

    override fun flush() = file.fd.sync()
    override fun close() = file.close()
}

/**
 * virtio-mmio (version 2, "modern") block device with a single request queue.
 */
class VirtioBlock(private val bus: Bus, private val plic: Plic, private val irqId: Int) : Device {
    override val name = "virtio-blk"
    override val size = 0x1000L

    var backend: BlockBackend? = null

    private val queueMax = 256
    private var status = 0
    private var deviceFeatureSel = 0
    private var driverFeatureSel = 0
    private var driverFeatures = 0L
    private var queueSel = 0
    private var queueNum = 0
    private var queueReady = 0
    private var descAddr = 0L
    private var availAddr = 0L
    private var usedAddr = 0L
    private var interruptStatus = 0
    private var lastAvail = 0

    private val features: Long
        get() {
            var f = 1L shl 32 // VIRTIO_F_VERSION_1
            if (backend?.readOnly == true) f = f or (1L shl 5) // VIRTIO_BLK_F_RO
            f = f or (1L shl 9) // VIRTIO_BLK_F_FLUSH
            return f
        }

    override fun read(offset: Long, width: Int): Long {
        val o = offset.toInt()
        if (o >= 0x100) {
            // Config space: capacity (u64, sectors), then others = 0
            val cap = (backend?.sizeBytes ?: 0L) / 512
            val cfg = ByteArray(0x40)
            for (i in 0 until 8) cfg[i] = (cap ushr (8 * i)).toByte()
            // blk_size at 0x14
            cfg[0x14] = 0; cfg[0x15] = 2 // 512
            var v = 0L
            for (i in 0 until width) {
                val idx = o - 0x100 + i
                if (idx < cfg.size) v = v or ((cfg[idx].toLong() and 0xFF) shl (8 * i))
            }
            return v
        }
        val r: Long = when (o) {
            0x000 -> 0x74726976L
            0x004 -> 2
            0x008 -> if (backend != null) 2 else 0
            0x00c -> 0x554d4551L
            0x010 -> if (deviceFeatureSel == 0) features and 0xFFFFFFFFL else if (deviceFeatureSel == 1) features ushr 32 else 0
            0x034 -> if (queueSel == 0) queueMax.toLong() else 0
            0x044 -> if (queueSel == 0) queueReady.toLong() else 0
            0x060 -> interruptStatus.toLong()
            0x070 -> status.toLong()
            0x0fc -> 0
            else -> 0
        }
        return r
    }

    override fun write(offset: Long, width: Int, value: Long) {
        val v = value and 0xFFFFFFFFL
        when (offset.toInt()) {
            0x014 -> deviceFeatureSel = v.toInt()
            0x020 -> driverFeatures = if (driverFeatureSel == 0) (driverFeatures and 0xFFFFFFFFL.inv()) or v
            else (driverFeatures and 0xFFFFFFFFL) or (v shl 32)
            0x024 -> driverFeatureSel = v.toInt()
            0x030 -> queueSel = v.toInt()
            0x038 -> if (queueSel == 0) queueNum = v.toInt()
            0x044 -> if (queueSel == 0) queueReady = (v and 1).toInt()
            0x050 -> if (v.toInt() == 0) processQueue()
            0x064 -> {
                interruptStatus = interruptStatus and v.toInt().inv()
                plic.setSource(irqId, interruptStatus != 0)
            }
            0x070 -> {
                status = v.toInt()
                if (status == 0) resetDevice()
            }
            0x080 -> descAddr = (descAddr and 0xFFFFFFFFL.inv()) or v
            0x084 -> descAddr = (descAddr and 0xFFFFFFFFL) or (v shl 32)
            0x090 -> availAddr = (availAddr and 0xFFFFFFFFL.inv()) or v
            0x094 -> availAddr = (availAddr and 0xFFFFFFFFL) or (v shl 32)
            0x0a0 -> usedAddr = (usedAddr and 0xFFFFFFFFL.inv()) or v
            0x0a4 -> usedAddr = (usedAddr and 0xFFFFFFFFL) or (v shl 32)
        }
    }

    private fun resetDevice() {
        status = 0; driverFeatures = 0; queueSel = 0; queueNum = 0; queueReady = 0
        descAddr = 0; availAddr = 0; usedAddr = 0; interruptStatus = 0; lastAvail = 0
        plic.setSource(irqId, false)
    }

    override fun reset() = resetDevice()

    private fun r16(a: Long) = bus.read(a, 2).toInt()
    private fun r32(a: Long) = bus.read(a, 4)
    private fun r64(a: Long) = bus.read(a, 8)

    private fun processQueue() {
        if (queueReady == 0 || queueNum == 0) return
        val be = backend
        val availIdx = r16(availAddr + 2)
        var processed = false
        while (lastAvail != availIdx) {
            val head = r16(availAddr + 4 + 2L * (lastAvail % queueNum))
            val written = handleRequest(head, be)
            val usedIdx = r16(usedAddr + 2)
            val elem = usedAddr + 4 + 8L * (usedIdx % queueNum)
            bus.write(elem, 4, head.toLong())
            bus.write(elem + 4, 4, written.toLong())
            bus.write(usedAddr + 2, 2, ((usedIdx + 1) and 0xFFFF).toLong())
            lastAvail = (lastAvail + 1) and 0xFFFF
            processed = true
        }
        if (processed) {
            interruptStatus = interruptStatus or 1
            plic.setSource(irqId, true)
        }
    }

    /** Returns the number of bytes written into guest memory. */
    private fun handleRequest(head: Int, be: BlockBackend?): Int {
        // Collect descriptor chain
        data class Desc(val addr: Long, val len: Int, val flags: Int)

        val chain = ArrayList<Desc>()
        var idx = head
        var guard = 0
        while (guard++ < queueMax) {
            val d = descAddr + 16L * idx
            val addr = r64(d)
            val len = r32(d + 8).toInt()
            val flags = r16(d + 12)
            val next = r16(d + 14)
            chain += Desc(addr, len, flags)
            if (flags and 1 == 0) break
            idx = next
        }
        if (chain.size < 2) return 0
        val hdr = chain[0]
        val type = r32(hdr.addr).toInt()
        val sector = r64(hdr.addr + 8)
        val statusDesc = chain.last()
        if (System.getenv("RVEMU_TRACE_VIRTIO") != null) System.err.println("virtio req type=$type sector=$sector chain=${chain.map { "%x/%d/%x".format(it.addr, it.len, it.flags) }}")
        var written = 0
        var st = 0
        try {
            when (type) {
                0 -> { // IN (read)
                    var off = sector * 512
                    for (i in 1 until chain.size - 1) {
                        val d = chain[i]
                        val buf = ByteArray(d.len)
                        if (be == null || off + d.len > be.sizeBytes) throw IllegalStateException()
                        be.read(off, buf, 0, d.len)
                        bus.loadBytes(d.addr, buf)
                        off += d.len; written += d.len
                    }
                }
                1 -> { // OUT (write)
                    if (be == null || be.readOnly) throw IllegalStateException()
                    var off = sector * 512
                    for (i in 1 until chain.size - 1) {
                        val d = chain[i]
                        if (off + d.len > be.sizeBytes) throw IllegalStateException()
                        be.write(off, bus.readBytes(d.addr, d.len), 0, d.len)
                        off += d.len
                    }
                }
                4 -> be?.flush() // FLUSH
                8 -> { // GET_ID
                    val id = "rvemu-disk".toByteArray()
                    val d = chain[1]
                    val buf = ByteArray(minOf(20, d.len)); System.arraycopy(id, 0, buf, 0, minOf(id.size, buf.size))
                    bus.loadBytes(d.addr, buf); written += buf.size
                }
                else -> st = 2 // UNSUPP
            }
        } catch (e: Exception) {
            st = 1 // IOERR
        }
        bus.write(statusDesc.addr, 1, st.toLong())
        return written + 1
    }
}

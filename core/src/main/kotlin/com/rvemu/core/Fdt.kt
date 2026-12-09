package com.rvemu.core

import java.io.ByteArrayOutputStream

/** Flattened device tree (DTB) builder. */
class FdtBuilder {
    class Node(val name: String) {
        val props = ArrayList<Pair<String, ByteArray>>()
        val children = ArrayList<Node>()

        fun node(name: String, block: Node.() -> Unit = {}): Node {
            val n = Node(name); n.block(); children += n; return n
        }

        fun prop(name: String, value: ByteArray = ByteArray(0)) {
            props += name to value
        }

        fun str(name: String, vararg values: String) {
            val out = ByteArrayOutputStream()
            for (v in values) {
                out.write(v.toByteArray()); out.write(0)
            }
            prop(name, out.toByteArray())
        }

        fun u32(name: String, vararg values: Long) {
            val b = ByteArray(values.size * 4)
            values.forEachIndexed { i, v -> be32(b, i * 4, v.toInt()) }
            prop(name, b)
        }

        /** Cells of 64-bit values (each written as two 32-bit cells). */
        fun u64(name: String, vararg values: Long) {
            val b = ByteArray(values.size * 8)
            values.forEachIndexed { i, v ->
                be32(b, i * 8, (v ushr 32).toInt()); be32(b, i * 8 + 4, v.toInt())
            }
            prop(name, b)
        }
    }

    val root = Node("")

    fun build(): ByteArray {
        val strings = ByteArrayOutputStream()
        val stringOffsets = HashMap<String, Int>()
        val struct = ByteArrayOutputStream()

        fun w32(v: Int) {
            struct.write(v ushr 24); struct.write(v ushr 16); struct.write(v ushr 8); struct.write(v)
        }

        fun pad() {
            while (struct.size() % 4 != 0) struct.write(0)
        }

        fun strOff(s: String): Int = stringOffsets.getOrPut(s) {
            val o = strings.size(); strings.write(s.toByteArray()); strings.write(0); o
        }

        fun emit(n: Node) {
            w32(1) // FDT_BEGIN_NODE
            struct.write(n.name.toByteArray()); struct.write(0); pad()
            for ((k, v) in n.props) {
                w32(3) // FDT_PROP
                w32(v.size); w32(strOff(k))
                struct.write(v); pad()
            }
            for (c in n.children) emit(c)
            w32(2) // FDT_END_NODE
        }
        emit(root)
        w32(9) // FDT_END

        val headerSize = 40
        val rsvmapOff = headerSize
        val rsvmapSize = 16
        val structOff = rsvmapOff + rsvmapSize
        val structBytes = struct.toByteArray()
        val stringsOff = structOff + structBytes.size
        val stringBytes = strings.toByteArray()
        val total = (stringsOff + stringBytes.size + 7) and 7.inv()
        val out = ByteArray(total)
        be32(out, 0, 0xd00dfeed.toInt())
        be32(out, 4, total)
        be32(out, 8, structOff)
        be32(out, 12, stringsOff)
        be32(out, 16, rsvmapOff)
        be32(out, 20, 17) // version
        be32(out, 24, 16) // last compatible version
        be32(out, 28, 0) // boot cpu
        be32(out, 32, stringBytes.size)
        be32(out, 36, structBytes.size)
        System.arraycopy(structBytes, 0, out, structOff, structBytes.size)
        System.arraycopy(stringBytes, 0, out, stringsOff, stringBytes.size)
        return out
    }

    companion object {
        fun be32(b: ByteArray, o: Int, v: Int) {
            b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte()
            b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
        }
    }
}

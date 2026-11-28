/*
 * Always-on (AOD) screen tools for CMF Watch Pro 2 faces.
 * File layout per cmf-watch-utils' format notes (AGPL-3.0): 36-byte header, tree of
 * [tag u8][len u16][value] nodes (0x21 = main screen, 0x22 = always-on screen), resources,
 * 36-byte footer. Image references are absolute file offsets, so growing the tree means
 * moving every reference by the same amount.
 */
package com.midotheeng.pace

import java.io.ByteArrayOutputStream

enum class AodState { NONE, EMPTY, CLOCK }

object Aod {
    private const val HDR = 36
    private val LEAF = setOf(0x02, 0x40, 0x48, 0x5A, 0x5B, 0x5F)

    private class N(val tag: Int, val v: ByteArray)

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun u32(b: ByteArray, o: Int) =
        (b[o].toLong() and 0xff) or ((b[o + 1].toLong() and 0xff) shl 8) or
            ((b[o + 2].toLong() and 0xff) shl 16) or ((b[o + 3].toLong() and 0xff) shl 24)
    private fun put32(b: ByteArray, o: Int, v: Long) { for (i in 0..3) b[o + i] = (v shr (8 * i)).toByte() }

    private fun nodes(d: ByteArray): List<N>? {
        val out = ArrayList<N>(); var o = 0
        while (o + 3 <= d.size) {
            val t = d[o].toInt() and 0xff; val l = u16(d, o + 1)
            if (o + 3 + l > d.size) return null
            out.add(N(t, d.copyOfRange(o + 3, o + 3 + l))); o += 3 + l
        }
        return if (o == d.size) out else null
    }

    private fun tags(v: ByteArray, depth: Int = 0): Set<Int> {
        val s = HashSet<Int>()
        for (n in nodes(v) ?: return s) {
            s.add(n.tag)
            if (n.tag !in LEAF && depth < 12 && n.v.size >= 3) s.addAll(tags(n.v, depth + 1))
        }
        return s
    }

    private fun enc(list: List<N>): ByteArray {
        val o = ByteArrayOutputStream()
        for (n in list) { o.write(n.tag); o.write(n.v.size and 0xff); o.write(n.v.size shr 8); o.write(n.v) }
        return o.toByteArray()
    }

    private fun top(b: ByteArray): List<N>? {
        if (b.size < 2 * HDR + 3 || b[0x24].toInt() != 0x20) return null
        val tl = u16(b, 0x25)
        if (0x27 + tl > b.size) return null
        return nodes(b.copyOfRange(0x27, 0x27 + tl))
    }

    /** None / an empty always-on screen (just black) / one that shows the time. */
    fun state(b: ByteArray): AodState {
        val aod = top(b)?.firstOrNull { it.tag == 0x22 } ?: return AodState.NONE
        val t = tags(aod.v)
        return if (0x60 in t || 0x70 in t) AodState.CLOCK else AodState.EMPTY
    }

    /**
     * Builds an always-on screen from the face's own clock (hands and digits), without the
     * background, and returns the new file. Null if the face has no clock parts to reuse.
     */
    fun make(b: ByteArray): ByteArray? {
        val top = top(b) ?: return null
        val tl = u16(b, 0x25)
        val main = top.firstOrNull { it.tag == 0x21 }?.let { nodes(it.v) } ?: return null
        val preview = main.firstOrNull { it.tag == 0x28 } ?: return null // the watch needs a preview on every screen
        val keep = main.filter { n ->
            n.tag != 0x28 && (n.tag == 0x60 || n.tag == 0x70 || tags(n.v).let { (0x60 in it || 0x70 in it) && 0x30 !in it })
        }
        if (keep.isEmpty()) return null
        val aod = N(0x22, enc(listOf(preview) + keep))
        val out = ArrayList<N>()
        for (n in top) {
            if (n.tag == 0x22) continue
            out.add(n)
            if (n.tag == 0x21) out.add(aod)
        }
        val body = enc(out)
        if (body.size > 0xFFFF) return null
        val delta = body.size - tl

        // Resource start offsets (absolute), so we only move real image references.
        val res = HashSet<Long>()
        var off = 0x27 + tl
        val end = b.size - HDR
        while (off + 8 <= end) { res.add(off.toLong()); off += 8 + u32(b, off + 4).toInt() }
        if (off != end) return null

        val shifted = enc(out.map { N(it.tag, shift(it.tag, it.v, delta, res, 0)) })
        val tree = ByteArray(3 + shifted.size)
        tree[0] = 0x20; tree[1] = (shifted.size and 0xff).toByte(); tree[2] = (shifted.size shr 8).toByte()
        shifted.copyInto(tree, 3)
        val resources = b.copyOfRange(0x27 + tl, b.size - HDR)
        val hdr = b.copyOfRange(0, HDR)
        put32(hdr, 0x18, (tree.size + resources.size + HDR).toLong())
        put32(hdr, 0x00, crcRaw(hdr.copyOfRange(4, HDR) + tree))
        return hdr + tree + resources + hdr
    }

    private fun shift(tag: Int, v0: ByteArray, delta: Int, res: Set<Long>, depth: Int): ByteArray {
        val v = v0.copyOf()
        fun fixTail(o: Int) {
            if (o + 7 > v.size) return
            val kind = v[o].toInt() and 0xff; val cnt = u16(v, o + 1); val first = u32(v, o + 3)
            if (first !in res) return
            if (kind == 0x01 && cnt > 0 && o + 7 + 4 * (cnt - 1) == v.size) {
                put32(v, o + 3, first + delta)
                for (k in 1 until cnt) { val p = o + 7 + 4 * (k - 1); val x = u32(v, p); if (x in res) put32(v, p, x + delta) }
            } else if ((kind == 0x61 || kind == 0x71) && cnt > 0 && o + 7 + 2 * cnt == v.size) {
                put32(v, o + 3, first + delta)
            }
        }
        if (tag == 0x01 && v.size >= 25) { fixTail(18); return v }
        if (tag == 0x08 && v.size >= 12) { fixTail(5); return v }
        if (tag in LEAF || depth >= 12 || v.size < 3) return v
        val ns = nodes(v) ?: return v
        return enc(ns.map { N(it.tag, shift(it.tag, it.v, delta, res, depth + 1)) })
    }

    /** CRC32 as the watch computes it (reflected 0xEDB88320, init 0, no final XOR). */
    private fun crcRaw(d: ByteArray): Long {
        var c = 0L
        for (x in d) {
            c = c xor (x.toLong() and 0xff)
            repeat(8) { c = if (c and 1L != 0L) (c ushr 1) xor 0xEDB88320L else c ushr 1 }
        }
        return c and 0xFFFFFFFFL
    }
}

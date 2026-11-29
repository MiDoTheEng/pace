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

    /** Live data that changes every second (seconds hand/digits) or keeps the sensor busy (heart rate). */
    private val BUSY_IDS = setOf(0x12, 0x72, 0x0F, 0x1A)

    private fun ids(v: ByteArray, depth: Int = 0): Set<Int> {
        val s = HashSet<Int>()
        for (n in nodes(v) ?: return s) {
            if (n.tag == 0x01 && n.v.size >= 18) s.add(n.v[13].toInt() and 0xff)
            else if (n.tag !in LEAF && depth < 12 && n.v.size >= 3) s.addAll(ids(n.v, depth + 1))
        }
        return s
    }

    /** One literal unit, one long back-reference, 5 literal bytes at the end: a valid LZ4 block of [unit] repeated. */
    private fun lz4Repeat(unit: ByteArray, total: Int): ByteArray {
        val o = ByteArrayOutputStream()
        val tail = 5
        val ml = total - unit.size - tail - 4
        o.write((unit.size shl 4) or minOf(ml, 15))
        o.write(unit)
        o.write(unit.size); o.write(0)
        if (ml >= 15) { var x = ml - 15; while (x >= 255) { o.write(255); x -= 255 }; o.write(x) }
        o.write(tail shl 4)
        val rep = ByteArray(unit.size * 4) { unit[it % unit.size] }
        val start = (total - tail) % unit.size
        for (i in 0 until tail) o.write(rep[(start + i) % unit.size].toInt())
        return o.toByteArray()
    }

    /**
     * Builds a calm always-on screen from the face's own clock: preview + black background + hands/digits,
     * leaving out the background art, seconds and heart rate (those redraw constantly and flicker).
     * Null if the face has nothing suitable to reuse.
     */
    fun make(b: ByteArray): ByteArray? {
        val top = top(b) ?: return null
        val tl = u16(b, 0x25)
        val main = top.firstOrNull { it.tag == 0x21 }?.let { nodes(it.v) } ?: return null
        val preview = main.firstOrNull { it.tag == 0x28 } ?: return null // the watch needs a preview on every screen
        val keep = main.filter { n ->
            if (n.tag == 0x28) return@filter false
            val t = tags(n.v) + n.tag
            (0x60 in t || 0x70 in t) && (0x30 !in t || n.tag == 0x70) && (ids(n.v) intersect BUSY_IDS).isEmpty()
        }
        if (keep.isEmpty()) return null

        // Resources (absolute start -> cf, w, h).
        val res = HashMap<Long, IntArray>()
        var off = 0x27 + tl
        val end = b.size - HDR
        while (off + 8 <= end) {
            val h = u32(b, off)
            res[off.toLong()] = intArrayOf((h and 0x1F).toInt(), ((h shr 10) and 0x7FF).toInt(), ((h shr 21) and 0x7FF).toInt())
            off += 8 + u32(b, off + 4).toInt()
        }
        if (off != end) return null

        // Black background: copy the main screen's full-screen image node, pointed at a new black image.
        var bgNode: N? = null; var cf = 0; var w = 0; var h = 0
        for (n in main) {
            if (n.tag != 0x30) continue
            val s = nodes(n.v)?.firstOrNull() ?: continue
            val v = s.v
            val shapeOk = s.tag == 0x01 && ((v.size == 25 && v[18].toInt() == 0x01) || (v.size == 27 && v[18].toInt() == 0x61)) && u16(v, 19) == 1
            val r = if (shapeOk) res[u32(v, 21)] else null
            if (r != null && (r[0] == 4 || r[0] == 5) && r[1] >= 400 && r[2] >= 400) { bgNode = n; cf = r[0]; w = r[1]; h = r[2]; break }
        }
        val bg = bgNode ?: return null
        val unit = if (cf == 4) byteArrayOf(0, 0) else byteArrayOf(0, 0, 0xFF.toByte())
        val block = lz4Repeat(unit, w * h * unit.size)
        val newRes = ByteArray(8 + block.size)
        put32(newRes, 0, ((cf and 0x1F) or (w shl 10) or (h shl 21)).toLong())
        put32(newRes, 4, block.size.toLong())
        block.copyInto(newRes, 8)

        val aod = N(0x22, enc(listOf(preview, bg) + keep))
        val out = ArrayList<N>()
        for (n in top) {
            if (n.tag == 0x22) continue
            out.add(n)
            if (n.tag == 0x21) out.add(aod)
        }
        val body = enc(out)
        if (body.size > 0xFFFF) return null
        val delta = body.size - tl
        val newResAt = (end + delta).toLong() // appended after the existing images

        val shifted = out.map { N(it.tag, shift(it.tag, it.v, delta, res.keys, 0)) }.map { n ->
            if (n.tag != 0x22) return@map n
            val kids = nodes(n.v)!!.toMutableList()
            val img = kids[1]
            val sub = nodes(img.v)!!.toMutableList()
            val sv = sub[0].v.copyOf()
            put32(sv, 21, newResAt)
            if (sv[18].toInt() == 0x61) { sv[25] = ((block.size + 8) and 0xff).toByte(); sv[26] = ((block.size + 8) shr 8).toByte() }
            sub[0] = N(sub[0].tag, sv)
            kids[1] = N(img.tag, enc(sub))
            N(0x22, enc(kids))
        }
        val tb = enc(shifted)
        val tree = ByteArray(3 + tb.size)
        tree[0] = 0x20; tree[1] = (tb.size and 0xff).toByte(); tree[2] = (tb.size shr 8).toByte()
        tb.copyInto(tree, 3)
        val resources = b.copyOfRange(0x27 + tl, end) + newRes
        val hdr = b.copyOfRange(0, HDR)
        put32(hdr, 0x18, (tree.size + resources.size + HDR).toLong())
        put32(hdr, 0x1C, resources.size.toLong())
        put32(hdr, 0x20, crcRaw(resources))
        put32(hdr, 0x00, crcRaw(hdr.copyOfRange(4, HDR) + tree))
        return hdr + tree + resources + hdr
    }

    /**
     * True if the face's always-on screen was written by an earlier Pace build: either v2
     * (its background points at the last image in the file) or v1 (only preview + clock, no image).
     */
    fun madeByPace(b: ByteArray): Boolean {
        val top = top(b) ?: return false
        val kids = top.firstOrNull { it.tag == 0x22 }?.let { nodes(it.v) } ?: return false
        if (kids.isEmpty() || kids[0].tag != 0x28) return false
        if (kids.drop(1).none { it.tag == 0x30 }) return true // v1
        val img = kids.getOrNull(1)?.takeIf { it.tag == 0x30 }?.let { nodes(it.v)?.firstOrNull() } ?: return false
        if (img.tag != 0x01 || img.v.size < 25) return false
        val tl = u16(b, 0x25)
        var off = 0x27 + tl; var last = -1L
        while (off + 8 <= b.size - HDR) { last = off.toLong(); off += 8 + u32(b, off + 4).toInt() }
        return u32(img.v, 21) == last && last > 0
    }

    private val SECONDS = setOf(0x12, 0x72, 0x0F)

    /** A multi-frame picture (animation) becomes its first frame: same struct, count 1. */
    private fun freezeStruct(c: ByteArray): ByteArray {
        if (c.size < 21) return c
        val cnt = u16(c, 19)
        if (cnt <= 1) return c
        val kind = c[18].toInt() and 0xff
        val one = byteArrayOf(1, 0)
        return when {
            kind == 0x61 && c.size == 18 + 7 + 2 * cnt -> c.copyOfRange(0, 19) + one + c.copyOfRange(21, 27)
            kind == 0x01 && c.size == 18 + 7 + 4 * (cnt - 1) -> c.copyOfRange(0, 19) + one + c.copyOfRange(21, 25)
            else -> c
        }
    }

    /** Freezes animations inside picture nodes (digits and hands are left alone). */
    private fun freeze(tag: Int, v: ByteArray, depth: Int = 0): ByteArray {
        if (tag == 0x60 || tag == 0x70 || tag in LEAF || depth > 12) return v
        val ns = nodes(v) ?: return v
        return enc(ns.map { n -> if (n.tag == 0x01 && tag == 0x30) N(n.tag, freezeStruct(n.v)) else N(n.tag, freeze(n.tag, n.v, depth + 1)) })
    }

    /** Always-on screen without anything that keeps redrawing: seconds, heart rate, animations. */
    private fun calmKids(kids: List<N>): List<N> =
        kids.filter { it.tag == 0x28 || (ids(it.v) intersect BUSY_IDS).isEmpty() }
            .map { if (it.tag == 0x28) it else N(it.tag, freeze(it.tag, it.v)) }

    private fun withAod(b: ByteArray, aodKids: List<N>): ByteArray? {
        val top = top(b) ?: return null
        val tl = u16(b, 0x25)
        val out = ArrayList<N>()
        for (n in top) {
            if (n.tag == 0x22) continue
            out.add(n)
            if (n.tag == 0x21) out.add(N(0x22, enc(aodKids)))
        }
        val body = enc(out)
        if (body.size > 0xFFFF) return null
        val delta = body.size - tl
        val res = HashSet<Long>()
        var off = 0x27 + tl
        val end = b.size - HDR
        while (off + 8 <= end) { res.add(off.toLong()); off += 8 + u32(b, off + 4).toInt() }
        if (off != end) return null
        val tb = enc(out.map { N(it.tag, shift(it.tag, it.v, delta, res, 0)) })
        val tree = ByteArray(3 + tb.size)
        tree[0] = 0x20; tree[1] = (tb.size and 0xff).toByte(); tree[2] = (tb.size shr 8).toByte()
        tb.copyInto(tree, 3)
        val resources = b.copyOfRange(0x27 + tl, end)
        val hdr = b.copyOfRange(0, HDR)
        put32(hdr, 0x18, (tree.size + resources.size + HDR).toLong())
        put32(hdr, 0x00, crcRaw(hdr.copyOfRange(4, HDR) + tree))
        return hdr + tree + resources + hdr
    }

    /**
     * Always-on screen = the normal face itself (like the face editor's "add always-on", which
     * starts as a copy of the main screen). No new images: it points at the same ones, so it needs
     * the same watch memory as the face already uses. Seconds are left out (they'd freeze).
     */
    fun fullCopy(b: ByteArray): ByteArray? {
        val main = top(b)?.firstOrNull { it.tag == 0x21 }?.let { nodes(it.v) } ?: return null
        if (main.none { it.tag == 0x28 }) return null // the watch needs a preview on every screen
        return withAod(b, calmKids(main))
    }

    /** The face's own always-on screen, minus seconds, heart rate and animations. Null if nothing changes. */
    fun calm(b: ByteArray): ByteArray? {
        val kids = top(b)?.firstOrNull { it.tag == 0x22 }?.let { nodes(it.v) } ?: return null
        val calmed = calmKids(kids)
        if (calmed.size == kids.size && calmed.indices.all { calmed[it].v.contentEquals(kids[it].v) }) return null
        return withAod(b, calmed)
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

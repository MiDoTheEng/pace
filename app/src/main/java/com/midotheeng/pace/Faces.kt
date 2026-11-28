/*
 * Watch face install for the CMF Watch Pro 2.
 * File checks and transfer flow follow cmf-watch-utils (verified on hardware, AGPL-3.0) and
 * Gadgetbridge's CMF support (AGPL-3.0-or-later).
 */
package com.midotheeng.pace

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object FaceFile {
    /** Returns the face name if [b] is a CMF watch face file, else null. */
    fun name(b: ByteArray): String? {
        if (b.size < 64) return null
        if (!(b[4].toInt() == 1 && b[5].toInt() == 0 && b[6].toInt() == 0 && (b[7].toInt() == 0 || b[7].toInt() == 2))) return null
        val head = cstr(b, 8, 0x17) ?: return null
        val tail = cstr(b, b.size - 28, b.size - 13) ?: return null
        return if (head == tail) head else null
    }

    private fun cstr(b: ByteArray, from: Int, to: Int): String? {
        if (from < 0 || to > b.size || from >= to) return null
        var end = from
        while (end < to && b[end].toInt() != 0) end++
        if (end == from) return null
        return String(b, from, end - from, Charsets.UTF_8)
    }

    /** Face id the watch uses (fnv1a over UTF-16LE, same as the fmc tools). */
    fun dialId(seed: String): Long {
        var h = 0x811C9DC5L
        for (ch in seed) {
            h = h xor (ch.code.toLong() and 0xffff)
            h = (h * 0x01000193L) and 0xFFFFFFFFL
        }
        return 10000 + h % (0x7FFFFFFFL - 10000)
    }
}

/** Faces you've added are kept in Pace (with their preview) so you can switch between them. */
object FaceLibrary {
    fun dir(ctx: Context) = File(ctx.filesDir, "faces").apply { mkdirs() }
    fun list(ctx: Context): List<File> =
        dir(ctx).listFiles { f -> f.extension == "bin" }?.sortedByDescending { it.lastModified() } ?: emptyList()
    fun nameOf(f: File) = f.nameWithoutExtension
    fun preview(f: File) = File(f.parentFile, f.nameWithoutExtension + ".png")
    fun safe(name: String) = name.trim().replace(Regex("[^A-Za-z0-9 _.-]"), "_").take(60).ifBlank { "Face" }
    fun save(ctx: Context, name: String, bytes: ByteArray, preview: ByteArray? = null): File {
        val f = File(dir(ctx), "${safe(name)}.bin").apply { writeBytes(bytes) }
        preview?.let { preview(f).writeBytes(it) }
        return f
    }
}

/**
 * One transfer at a time. The Pro 2 has 6 face slots; Pace always replaces the face it installed
 * last, so the slots never fill up.
 */
class FaceUploader(
    private val watch: Watch,
    private val prefs: Prefs,
    private val onDone: (String, Boolean) -> Unit = { _, _ -> },
    private val onProgress: (String?) -> Unit,
) {
    private var bytes: ByteArray? = null
    private var name = ""
    private var label = ""
    private var newId = 0L
    private var oldId = 0L

    val busy get() = bytes != null

    fun start(data: ByteArray, label: String) {
        val n = FaceFile.name(data) ?: run { onProgress("That file isn't a Watch Pro 2 face."); return }
        bytes = data; name = n; this.label = label
        oldId = prefs.sp.getLong("pace_dial_id", 0L)
        newId = FaceFile.dialId(n + System.currentTimeMillis())
        watch.setFast(true)
        onProgress("Installing “$label”…")
        watch.sendData(Cmd.FACE_INIT_1_REQUEST, byteArrayOf(A5))
        bump()
    }

    private val timeout = Runnable {
        watch.setFast(false)
        if (bytes != null) { bytes = null; onProgress("The watch stopped responding. Wake the watch and try again.") }
    }

    private fun bump() { watch.handler.removeCallbacks(timeout); watch.handler.postDelayed(timeout, 45_000) }

    private fun sendInit() {
        val b = bytes ?: return
        val buf = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(3.toByte()); buf.putInt(oldId.toInt()); buf.putInt(newId.toInt()); buf.putInt(b.size)
        watch.sendData(Cmd.FACE_INIT_3_REQUEST, buf.array())
    }

    /** Handles face replies from either channel. Returns true if it was a face command. */
    fun onData(cmd: Cmd, p: ByteArray): Boolean {
        val b = bytes
        when (cmd) {
            Cmd.FACE_INIT_1_REPLY, Cmd.FACE_INIT_3_REPLY, Cmd.FACE_INIT_2_REPLY, Cmd.FACE_CHUNK_REQUEST, Cmd.FACE_FINISH_ACK_1 -> {}
            else -> return false
        }
        if (b == null) return true
        bump()
        val code = if (p.isNotEmpty()) p[0].toInt() and 0xff else -1
        when (cmd) {
            Cmd.FACE_INIT_1_REPLY -> if (code == 1) sendInit() else fail("The watch is busy. Try again in a moment.")
            Cmd.FACE_INIT_3_REPLY, Cmd.FACE_INIT_2_REPLY -> when {
                code == 1 -> onProgress("Installing “$label”… 0%")
                code == 0x0A && oldId != 0L -> {
                    // our old slot is gone (e.g. watch reset): add instead of replace
                    oldId = 0L; prefs.sp.edit().remove("pace_dial_id").apply()
                    watch.sendData(Cmd.FACE_INIT_1_REQUEST, byteArrayOf(A5))
                }
                code == 0x0A -> fail("The watch's 6 face slots are full. Remove a face on the watch and try again.")
                else -> fail("The watch refused the face (code $code).")
            }
            Cmd.FACE_CHUNK_REQUEST -> {
                if (p.size < 9) return true
                val buf = ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN)
                val offset = buf.int
                val length = buf.int
                val pct = buf.get().toInt() and 0xff
                if (length <= 0 || offset < 0 || offset + length > b.size) { fail("Bad chunk request from the watch."); return true }
                onProgress("Installing “$label”… $pct%")
                watch.sendData(Cmd.DATA_CHUNK_WRITE_WATCHFACE, b.copyOfRange(offset, offset + length))
            }
            Cmd.FACE_FINISH_ACK_1 -> {
                watch.sendData(Cmd.FACE_FINISH_ACK_2, byteArrayOf(A5))
                val ok = code == 1
                if (ok) prefs.sp.edit().putLong("pace_dial_id", newId).apply()
                bytes = null
                watch.handler.removeCallbacks(timeout)
                watch.setFast(false)
                onDone(label, ok)
                onProgress(if (ok) "“$label” is on your watch ✓" else "The watch didn't accept “$label” (code $code).")
            }
            else -> Log.d("PaceFace", "face cmd $cmd")
        }
        return true
    }

    private fun fail(msg: String) {
        watch.setFast(false)
        bytes = null
        watch.handler.removeCallbacks(timeout)
        onProgress(msg)
    }
}

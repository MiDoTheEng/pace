/*
 * Watch face upload. File format check and transfer flow ported from Gadgetbridge's
 * CmfFwHelper / CmfDataUploader (AGPL-3.0-or-later).
 */
package com.midotheeng.pace

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

object FaceFile {
    /** Returns the face name if [b] looks like a CMF watch face file, else null. */
    fun name(b: ByteArray): String? {
        if (b.size < 64) return null
        if (!(b[0].toInt() == 1 && b[1].toInt() == 0 && b[2].toInt() == 0 && b[3].toInt() == 2)) return null
        val head = cstr(b, 8) ?: return null
        val tail = cstr(b, b.size - 28) ?: return null
        return if (head == tail) head else null
    }

    private fun cstr(b: ByteArray, from: Int): String? {
        if (from < 0 || from >= b.size) return null
        var end = from
        while (end < b.size && b[end].toInt() != 0) end++
        if (end == from || end == b.size) return null
        return String(b, from, end - from, Charsets.UTF_8)
    }
}

/** Drives one watch face transfer over the data channel. */
/** Faces you've added are kept in Pace so you can switch between them later. */
object FaceLibrary {
    fun dir(ctx: android.content.Context) = java.io.File(ctx.filesDir, "faces").apply { mkdirs() }
    fun list(ctx: android.content.Context): List<java.io.File> =
        dir(ctx).listFiles { f -> f.extension == "bin" }?.sortedBy { it.name.lowercase() } ?: emptyList()
    fun nameOf(f: java.io.File) = f.nameWithoutExtension
    fun save(ctx: android.content.Context, name: String, bytes: ByteArray): java.io.File {
        val safe = name.replace(Regex("[^A-Za-z0-9 _.-]"), "_").take(60).ifBlank { "Face" }
        return java.io.File(dir(ctx), "$safe.bin").apply { writeBytes(bytes) }
    }
}

class FaceUploader(
    private val watch: Watch,
    private val onDone: (String, Boolean) -> Unit = { _, _ -> },
    private val onProgress: (String?) -> Unit,
) {
    private var bytes: ByteArray? = null
    private var name = ""

    val busy get() = bytes != null

    fun start(data: ByteArray, faceName: String) {
        bytes = data; name = faceName
        onProgress("Installing “$name”…")
        watch.setFast(true)
        watch.sendData(Cmd.FACE_INIT_1_REQUEST, byteArrayOf(A5))
        watch.handler.postDelayed(timeout, 60_000)
    }

    private val timeout = Runnable {
        watch.setFast(false)
        if (bytes != null) { bytes = null; onProgress("The watch stopped responding. Try again with the watch awake.") }
    }

    private fun bump() { watch.handler.removeCallbacks(timeout); watch.handler.postDelayed(timeout, 60_000) }

    fun onData(cmd: Cmd, p: ByteArray) {
        val b = bytes ?: return
        bump()
        when (cmd) {
            Cmd.FACE_INIT_1_REPLY -> {
                if (p.isEmpty() || p[0].toInt() != 1) return fail("The watch refused the face (step 1).")
                val buf = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
                buf.put(A5); buf.putInt(b.size); buf.putInt(SecureRandom().nextInt())
                watch.sendData(Cmd.FACE_INIT_2_REQUEST, buf.array())
            }
            Cmd.FACE_INIT_2_REPLY -> {
                if (p.isEmpty() || p[0].toInt() != 1) return fail("The watch refused the face (step 2). It may not have room.")
                onProgress("Installing “$name”… 0%")
            }
            Cmd.FACE_CHUNK_REQUEST -> {
                val buf = ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN)
                val offset = buf.int
                val length = buf.int
                val progress = if (buf.hasRemaining()) buf.get().toInt() and 0xff else 0
                onProgress("Installing “$name”… $progress%")
                val end = minOf(b.size, offset + length)
                if (offset < 0 || offset >= end) return fail("Bad chunk request from the watch.")
                watch.sendData(Cmd.DATA_CHUNK_WRITE_WATCHFACE, b.copyOfRange(offset, end))
            }
            Cmd.FACE_FINISH_ACK_1 -> {
                watch.sendData(Cmd.FACE_FINISH_ACK_2, byteArrayOf(A5))
                val ok = p.isNotEmpty() && p[0].toInt() == 1
                onDone(name, ok)
                bytes = null
                watch.handler.removeCallbacks(timeout)
                watch.setFast(false)
                onProgress(if (ok) "“$name” installed ✓  Long-press the watch face to pick it." else "The watch rejected “$name”.")
            }
            else -> Log.d("PaceFace", "data cmd $cmd")
        }
    }

    private fun fail(msg: String) {
        watch.setFast(false)
        bytes = null
        watch.handler.removeCallbacks(timeout)
        onProgress(msg)
    }
}

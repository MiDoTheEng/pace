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
    private val aodCache = HashMap<String, AodState>()
    fun aod(f: File): AodState = synchronized(aodCache) {
        aodCache.getOrPut(f.path + f.lastModified()) { try { Aod.state(f.readBytes()) } catch (_: Exception) { AodState.NONE } }
    }
    fun preview(f: File) = File(f.parentFile, f.nameWithoutExtension + ".png")
    fun safe(name: String) = name.trim().replace(Regex("[^A-Za-z0-9 _.-]"), "_").take(60).ifBlank { "Face" }
    fun save(ctx: Context, name: String, bytes: ByteArray, preview: ByteArray? = null): File {
        val f = File(dir(ctx), "${safe(name)}.bin").apply { writeBytes(bytes) }
        preview?.let { preview(f).writeBytes(it) }
        return f
    }
}

/**
 * Installs faces the way the watch expects (verified on hardware by cmf-watch-utils):
 * remove the face Pace put on last, then add the new one. If the watch is full (it only says so
 * at the very end), remove one more face and try once again.
 */
class FaceUploader(
    private val watch: Watch,
    private val prefs: Prefs,
    private val onDone: (String, Boolean) -> Unit = { _, _ -> },
    private val onFull: (String) -> Unit = {},
    private val onProgress: (String?) -> Unit,
) {
    private enum class Step { DELETE, APPEND }

    private var bytes: ByteArray? = null
    private var label = ""
    private var step = Step.APPEND
    private var oldId = 0L
    private var newId = 0L
    private var madeRoom = false
    private var deleteOnly = false
    /** Face ids the watch reported (Nothing X / stock faces). */
    private var listed: List<Long> = emptyList()

    val busy get() = bytes != null

    /** The face that didn't fit, kept until you pick which face to delete for it. */
    private var waiting: Pair<ByteArray, String>? = null

    /** Delete [victim] from the watch, then install the face that didn't fit. */
    fun replace(victim: Long): Boolean {
        val (data, l) = waiting ?: return false
        waiting = null
        bytes = data; label = l; madeRoom = true; deleteOnly = false
        newId = FaceFile.dialId((FaceFile.name(data) ?: l) + System.currentTimeMillis())
        watch.setFast(true)
        begin(Step.DELETE, victim)
        return true
    }

    fun cancelWaiting() { waiting = null }

    private fun paceIds(): MutableList<Long> =
        prefs.sp.getString("pace_dial_ids", "")!!.split(",").mapNotNull { it.toLongOrNull() }.toMutableList()
    private fun savePaceIds(l: List<Long>) = prefs.sp.edit().putString("pace_dial_ids", l.joinToString(",")).apply()

    /** Remove one face from the watch. [filler] is any valid face file (the watch still pulls data). */
    fun delete(id: Long, filler: ByteArray, label: String) {
        if (FaceFile.name(filler) == null) { onProgress("Couldn't prepare the delete."); return }
        bytes = filler; this.label = label; madeRoom = true; deleteOnly = true
        watch.setFast(true)
        begin(Step.DELETE, id)
    }

    /**
     * Adds a face next to the ones already on the watch. If this same face is already there,
     * it's re-sent (removed and added again) so it becomes the active face, without using a new slot.
     */
    fun start(data: ByteArray, label: String) {
        val n = FaceFile.name(data) ?: run { onProgress("That file isn't a Watch Pro 2 face."); return }
        bytes = data; this.label = label; madeRoom = false; deleteOnly = false
        newId = FaceFile.dialId(n + System.currentTimeMillis())
        watch.setFast(true)
        val same = paceIds().lastOrNull { prefs.sp.getString("dial_name_$it", null) == label }
        if (same != null) begin(Step.DELETE, same) else begin(Step.APPEND, 0)
    }

    private fun begin(s: Step, old: Long) {
        step = s; oldId = old
        onProgress(if (s == Step.DELETE) "Making room on the watch…" else "Sending “$label”…")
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
        buf.put(3.toByte()); buf.putInt(oldId.toInt())
        buf.putInt(if (step == Step.DELETE) 0 else newId.toInt())
        buf.putInt(b.size)
        watch.sendData(Cmd.FACE_INIT_3_REQUEST, buf.array())
    }

    /** Handles face replies from either channel. Returns true if it was a face command. */
    fun onData(cmd: Cmd, p: ByteArray): Boolean {
        when (cmd) {
            Cmd.FACE_LIST -> {
                if (p.size >= 4) {
                    val bb = ByteBuffer.wrap(p, 4, p.size - 4).order(ByteOrder.LITTLE_ENDIAN)
                    listed = buildList { while (bb.remaining() >= 4) { val v = bb.int.toLong() and 0xffffffffL; if (v != 0xffffffffL && v != 0L) add(v) } }
                    prefs.sp.edit().putString("watch_dials", listed.joinToString(",")).apply()
                    Live.bump()
                }
                return true
            }
            Cmd.FACE_INIT_1_REPLY, Cmd.FACE_INIT_3_REPLY, Cmd.FACE_INIT_2_REPLY, Cmd.FACE_CHUNK_REQUEST, Cmd.FACE_FINISH_ACK_1 -> {}
            else -> return false
        }
        val b = bytes ?: return true
        bump()
        val code = if (p.isNotEmpty()) p[0].toInt() and 0xff else -1
        when (cmd) {
            Cmd.FACE_INIT_1_REPLY -> if (code == 1) sendInit() else fail("The watch is busy. Try again in a moment.")
            Cmd.FACE_INIT_3_REPLY, Cmd.FACE_INIT_2_REPLY ->
                if (code != 1) fail("The watch refused to start (code $code). Try again.")
            Cmd.FACE_CHUNK_REQUEST -> {
                if (p.size < 9) return true
                val buf = ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN)
                val offset = buf.int
                val length = buf.int
                val pct = buf.get().toInt() and 0xff
                if (length <= 0 || offset < 0 || offset + length > b.size) { fail("Bad chunk request from the watch."); return true }
                if (step == Step.APPEND) onProgress("Sending “$label”… $pct%")
                watch.sendData(Cmd.DATA_CHUNK_WRITE_WATCHFACE, b.copyOfRange(offset, offset + length))
            }
            Cmd.FACE_FINISH_ACK_1 -> {
                watch.sendData(Cmd.FACE_FINISH_ACK_2, byteArrayOf(A5))
                if (step == Step.DELETE) {
                    // Either removed, or it wasn't there any more: forget it, then add the new face.
                    forget(oldId)
                    if (deleteOnly) finish(true, if (code == 1) "Removed “$label” from the watch ✓" else "“$label” was already gone from the watch.")
                    else watch.handler.postDelayed({ if (bytes != null) begin(Step.APPEND, 0) }, 600)
                } else if (code == 1) {
                    savePaceIds(paceIds().filter { it != newId } + newId)
                    prefs.sp.edit().putString("dial_name_$newId", label).apply()
                    finish(true, "“$label” is on your watch ✓")
                } else if (!madeRoom) {
                    // The watch is full (it only says so at the end). Ask which face to delete; never pick on our own.
                    waiting = b to label
                    finish(false, "Your watch is full. Pick a face to delete for “$label”.")
                    onFull(label)
                } else {
                    finish(false, "The watch is still full. Delete a face under “On your watch”, then try again.")
                }
            }
            else -> Log.d("PaceFace", "face cmd $cmd")
        }
        return true
    }

    private fun forget(id: Long) {
        savePaceIds(paceIds().filter { it != id })
        listed = listed.filter { it != id }
        prefs.sp.edit().putString("watch_dials", listed.joinToString(",")).remove("dial_name_$id").apply()
    }

    private fun finish(ok: Boolean, msg: String) {
        if (deleteOnly) { deleteOnly = false; bytes = null; watch.handler.removeCallbacks(timeout); watch.setFast(false); Live.bump(); onProgress(msg); return }
        bytes = null
        watch.handler.removeCallbacks(timeout)
        watch.setFast(false)
        onDone(label, ok)
        onProgress(msg)
    }

    private fun fail(msg: String) = finish(false, msg)
}


/** A face that's on the watch right now. */
data class WatchDial(val id: Long, val name: String, val builtIn: Boolean, val fromPace: Boolean)

object WatchDials {
    fun list(prefs: Prefs): List<WatchDial> {
        val listed = prefs.sp.getString("watch_dials", "")!!.split(",").mapNotNull { it.toLongOrNull() }
        val pace = prefs.sp.getString("pace_dial_ids", "")!!.split(",").mapNotNull { it.toLongOrNull() }
        var n = 0
        return (listed + pace).distinct().map { id ->
            val name = prefs.sp.getString("dial_name_$id", null)
            when {
                name != null -> WatchDial(id, name, builtIn = false, fromPace = true)
                id in 1..300 -> WatchDial(id, "Built-in face ${id}", builtIn = true, fromPace = false)
                else -> WatchDial(id, "Nothing X face ${++n}", builtIn = false, fromPace = id in pace)
            }
        }
    }
}

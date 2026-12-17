/*
 * Activity / workout sync. Record layouts ported from Gadgetbridge's CmfActivitySync (AGPL-3.0-or-later).
 */
package com.midotheeng.pace

import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

class Sync(private val ctx: Context, private val watch: Watch, private val onChange: () -> Unit) {
    private val db = Db.get(ctx)
    private val prefs = Prefs(ctx)
    private val newWorkouts = mutableListOf<Workout>()
    @Volatile var running = false
        private set
    private var startedAt = 0L

    fun start() {
        if (running && System.currentTimeMillis() - startedAt < 120_000) return
        running = true
        startedAt = System.currentTimeMillis()
        newWorkouts.clear()
        watch.setFast(true)
        watch.send(Cmd.ACTIVITY_FETCH_1, byteArrayOf(A5))
        onChange()
        // safety: never stay "syncing" forever
        watch.handler.postDelayed({ if (running && System.currentTimeMillis() - startedAt >= 115_000) finish() }, 120_000)
    }

    /** Returns true if the command was a sync command. */
    fun onCommand(cmd: Cmd, p: ByteArray): Boolean {
        when (cmd) {
            Cmd.ACTIVITY_FETCH_ACK_1 -> {
                if (p.isEmpty()) return true
                when (p[0].toInt()) {
                    1 -> watch.send(Cmd.ACTIVITY_FETCH_2, byteArrayOf(A5))
                    2 -> finish()
                }
            }
            Cmd.ACTIVITY_FETCH_ACK_2 -> {}
            Cmd.ACTIVITY_DATA -> records(p, 32) { b ->
                longArrayOf(b.int.toLong() * 1000, b.int.toLong(), b.int.toLong(), b.int.toLong()).also { b.position(b.position() + 16) }
            }.let { if (it.isNotEmpty()) db.addSteps(it) }
            Cmd.HEART_RATE_MANUAL_AUTO, Cmd.HEART_RATE_WORKOUT -> db.addMetric("hr", pairs(p))
            Cmd.SPO2 -> db.addMetric("spo2", pairs(p))
            Cmd.STRESS -> db.addMetric("stress", pairs(p))
            Cmd.HEART_RATE_RESTING, Cmd.SLEEP_DATA -> {}
            Cmd.WORKOUT_SUMMARY -> summaries(p)
            Cmd.WORKOUT_GPS -> records(p, 12) { b ->
                val ts = b.int.toLong() * 1000
                val lon = b.int / 1e7
                val lat = b.int / 1e7
                Triple(ts, lat, lon)
            }.filter { it.second != 0.0 || it.third != 0.0 }.let { if (it.isNotEmpty()) db.addGps(it) }
            else -> return false
        }
        return true
    }

    private fun pairs(p: ByteArray) = records(p, 8) { b -> b.int.toLong() * 1000 to b.int }

    private fun <T> records(p: ByteArray, size: Int, read: (ByteBuffer) -> T): List<T> {
        if (p.size % size != 0) { Log.w(TAG, "record size ${p.size} not multiple of $size"); return emptyList() }
        val b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        return buildList { while (b.remaining() >= size) add(read(b)) }
    }

    private fun summaries(p: ByteArray) {
        val size = when { p.size % 32 == 0 -> 32; p.size % 54 == 0 -> 54; else -> { Log.w(TAG, "summary size ${p.size}"); return } }
        val b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        while (b.remaining() >= size) {
            val raw = ByteArray(size); b.get(raw)
            val r = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val start = (r.int.toLong() and 0xffffffffL) * 1000
            val duration = r.short.toInt() and 0xffff
            val type = r.get().toInt() and 0xff
            r.position(r.position() + 19)
            val end = (r.int.toLong() and 0xffffffffL) * 1000
            val gps = r.get().toInt() == 1
            val status = if (prefs.stravaConnected && prefs.autoUpload && start >= prefs.uploadAfter) "queued" else "ready"
            val w = Workout(start, if (end > start) end else start + duration * 1000L, type, duration, gps, CmfCodec.hex(raw), status, null, null)
            if (db.addWorkout(w)) {
                newWorkouts.add(w)
                // No GPS (gym, treadmill…): remember where the phone was, for the workout's map pin.
                if (!gps && w.end > System.currentTimeMillis() - 3 * 3600_000L) {
                    Places.lastKnown(ctx)?.let { Places.save(ctx, w.start, it.latitude, it.longitude) }
                }
            }
        }
    }

    private fun finish() {
        if (!running) return
        running = false
        watch.setFast(false)
        prefs.lastSync = System.currentTimeMillis()
        val queued = newWorkouts.filter { it.status == "queued" }
        val fresh = newWorkouts.filter { it.status == "ready" && it.start > System.currentTimeMillis() - 3 * 86_400_000L }
        newWorkouts.clear()
        onChange()
        queued.forEach { Uploader.upload(ctx, it.start, onChange) }
        // Free route: send in the background with the saved Strava login; only ask if that fails.
        if (fresh.isNotEmpty() && !StravaAuto.start(ctx, fresh.map { it.start }) { left ->
                val db = Db.get(ctx); notifyNew(left.mapNotNull { db.workout(it) })
            }) notifyNew(fresh)
    }

    /** Free route: one tap opens Strava's upload page with the files ready. */
    private fun notifyNew(list: List<Workout>) {
        if (list.isEmpty()) return
        val starts = list.map { it.start }.toLongArray()
        val pi = android.app.PendingIntent.getActivity(
            ctx, 4, android.content.Intent(ctx, StravaWebActivity::class.java).putExtra(StravaWebActivity.EXTRA_STARTS, starts),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (list.size == 1) "New workout: ${list[0].name}" else "${list.size} new workouts"
        val n = androidx.core.app.NotificationCompat.Builder(ctx, WatchService.CH_ALERT)
            .setSmallIcon(R.drawable.ic_notif).setContentTitle(title).setContentText("Tap to send to Strava")
            .setContentIntent(pi).setAutoCancel(true).build()
        try { (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).notify(4, n) } catch (_: Exception) {}
    }

    companion object { const val TAG = "PaceSync" }
}

object Uploader {
    private val exec = Executors.newSingleThreadExecutor()

    fun upload(ctx: Context, start: Long, onChange: () -> Unit) {
        val db = Db.get(ctx)
        db.setWorkoutStatus(start, "uploading")
        onChange()
        exec.execute {
            try {
                val w = db.workout(start) ?: return@execute
                val file = Tcx.write(ctx, w)
                val id = Strava(ctx).upload(w, file)
                db.setWorkoutStatus(start, "uploaded", id, null)
            } catch (e: Exception) {
                Log.e("PaceUpload", "upload failed", e)
                db.setWorkoutStatus(start, "failed", null, e.message ?: e.javaClass.simpleName)
            }
            onChange()
        }
    }
}

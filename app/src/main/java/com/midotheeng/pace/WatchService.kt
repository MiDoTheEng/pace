package com.midotheeng.pace

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone

/** Shared state for the UI. */
object Live {
    val tick = MutableStateFlow(0L)
    @Volatile var state = LinkState.OFF
    @Volatile var syncing = false
    @Volatile var message: String? = null
    /** Face install progress has its own stream so the screen doesn't redraw on every chunk. */
    val face = MutableStateFlow<String?>(null)
    /** Name of a face that didn't fit on a full watch; the app asks which face to delete for it. */
    val full = MutableStateFlow<String?>(null)
    var faceStatus: String?
        get() = face.value
        set(v) { face.value = v }
    fun bump() { tick.value = System.nanoTime() }
}

class WatchService : Service(), WatchEvents {
    private lateinit var prefs: Prefs
    private lateinit var watch: Watch
    private lateinit var sync: Sync
    private lateinit var faces: FaceUploader
    private var music: Music? = null
    private val main = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<Pair<Long, ByteArray>>()
    private var ringtone: Ringtone? = null
    private var applyHealthOnReady = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        cleanLibraryOnce()
        createChannels()
        goForeground()
        watch = Watch(this, prefs, this)
        faces = FaceUploader(watch, prefs, onFull = { Live.full.value = it }, onDone = { name, ok -> if (ok) { prefs.sp.edit().putString("current_face", FaceLibrary.safe(name)).apply(); Live.bump() } }) { msg -> Live.faceStatus = msg }
        sync = Sync(this, watch) { Live.syncing = sync.running; Live.bump(); updateStatus() }
        ContextCompat.registerReceiver(this, btReceiver, IntentFilter().apply {
            addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED)
        }, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(this, timeReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        main.postDelayed(periodic, PERIOD)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            ACTION_SYNC -> if (watch.state == LinkState.READY) sync.start() else watch.connect()
            ACTION_FIND -> if (watch.state == LinkState.READY) watch.send(Cmd.FIND_WATCH, ByteArray(0))
            ACTION_REPAIR -> { watch.disconnect(); applyHealthOnReady = true; main.postDelayed({ watch.connect() }, 800) }
            ACTION_HEALTH -> applyHealth()
            ACTION_STOP_RING -> stopRing()
            ACTION_FACE -> intent?.data?.let {
                val full = if (intent.hasExtra(EXTRA_FULL_AOD)) intent.getBooleanExtra(EXTRA_FULL_AOD, false) else null
                installFace(it, intent.getStringExtra(EXTRA_LABEL), full)
            }
            ACTION_FACE_REPLACE -> {
                val id = intent?.getLongExtra(EXTRA_ID, 0L) ?: 0L
                Live.full.value = null
                watch.handler.post {
                    if (id == 0L) faces.cancelWaiting()
                    else if (watch.state == LinkState.READY && !faces.busy) faces.replace(id)
                    else Live.faceStatus = "Connect the watch first, then try again."
                }
            }
            ACTION_FACE_DELETE -> intent?.let { deleteFace(it.getLongExtra(EXTRA_ID, 0L), it.getStringExtra(EXTRA_LABEL) ?: "face") }
            ACTION_STOP -> { watch.disconnect(); stopSelf(); return START_NOT_STICKY }
            else -> watch.connect()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacksAndMessages(null)
        try { unregisterReceiver(timeReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(btReceiver) } catch (_: Exception) {}
        music?.stop()
        stopRing()
        watch.quit()
        Live.state = LinkState.OFF; Live.bump()
        super.onDestroy()
    }

    private val periodic = object : Runnable {
        override fun run() {
            if (watch.state == LinkState.READY && !sync.running && System.currentTimeMillis() - prefs.lastSync > 25 * 60_000) sync.start()
            if (watch.state == LinkState.OFF && prefs.address != null) watch.connect()
            // quiet health check: only if we haven't heard from the watch for a while
            if (watch.state == LinkState.READY && System.currentTimeMillis() - watch.lastRx > PERIOD) watch.checkAlive()
            main.postDelayed(this, PERIOD)
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED ->
                    when (i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)) {
                        android.bluetooth.BluetoothAdapter.STATE_ON -> watch.onBluetooth(true)
                        android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF, android.bluetooth.BluetoothAdapter.STATE_OFF -> watch.onBluetooth(false)
                    }
                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    @Suppress("DEPRECATION")
                    val d: android.bluetooth.BluetoothDevice? = i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                    if (d?.address.equals(prefs.address, ignoreCase = true)) watch.kick()
                }
            }
        }
    }

    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { if (watch.state == LinkState.READY) sendTime() }
    }

    // --- WatchEvents (called on the BLE thread) ---

    override fun onState(state: LinkState) {
        Live.state = state
        if (state != LinkState.READY) Live.syncing = false
        Live.bump()
        main.post { updateStatus() }
    }

    override fun onReady() {
        Live.message = null
        sendTime()
        watch.send(Cmd.FIRMWARE_VERSION_GET, ByteArray(0))
        sendLocation()
        if (applyHealthOnReady) { applyHealthOnReady = false; applyHealth() }
        flushPending()
        main.post {
            if (music == null && prefs.musicControl) music = Music(this) { sendMusic() }.also { it.start() }
            sendMusic()
        }
        watch.handler.postDelayed({ if (watch.state == LinkState.READY) sync.start() }, 3000)
    }

    override fun onData(cmd: Cmd, payload: ByteArray) { faces.onData(cmd, payload) }

    private fun installFace(uri: android.net.Uri, label: String?, fullAod: Boolean? = null) {
        val bytes = try { contentResolver.openInputStream(uri)?.use { it.readBytes() } } catch (e: Exception) { null }
        val name = bytes?.let { FaceFile.name(it) }
        val shown = label ?: name ?: "face"
        Live.faceStatus = when {
            bytes == null -> "Couldn't read that file."
            name == null -> "That file isn't a CMF Watch Pro 2 face (.bin)."
            watch.state != LinkState.READY -> "Connect the watch first, then try again."
            faces.busy -> "Already installing a face, please wait."
            else -> {
                var data = bytes!!
                // Faces are sent exactly as downloaded. (Pace's own always-on screens are switched off:
                // they were never verified on a real watch and are the likely cause of a watch reset.)
                if (Aod.madeByPace(data)) {
                    Live.faceStatus = "This copy of “$shown” has an always-on screen from an older Pace. Get it again from the Face Store."
                    return
                }
                try { if (uri.scheme != "file") FaceLibrary.save(this, shown, data) } catch (_: Exception) {}
                // Optional, off by default: keep the whole face on screen in always-on mode.
                // Only the copy sent to the watch is changed; the gallery keeps the original.
                // Faces are sent exactly as their creators made them, unless you switch on "Full-face
                // always-on" for that face: then the always-on screen becomes the normal face with its
                // OWN copies of every image (earlier versions shared images and made the watch reset).
                val key = "full_aod2_${FaceLibrary.safe(shown)}"
                if (fullAod != null) { prefs.sp.edit().putBoolean(key, fullAod).apply(); Live.bump() }
                if (prefs.sp.getBoolean(key, false)) {
                    val full = Aod.fullFace(data)
                    if (full == null) {
                        Live.faceStatus = "“$shown” can't get a full-face always-on screen; sending it as it is."
                        prefs.sp.edit().putBoolean(key, false).apply()
                    } else data = full
                }
                val send = data
                watch.handler.post { faces.start(send, shown) }
                "Starting…"
            }
        }
    }

    /** One-time: remove gallery copies that carry an always-on screen written by an older Pace build. */
    private fun cleanLibraryOnce() {
        if (prefs.sp.getBoolean("aod_cleanup_done", false)) return
        Thread {
            try {
                FaceLibrary.list(this).forEach { f ->
                    if (try { Aod.madeByPace(f.readBytes()) } catch (_: Exception) { false }) { f.delete(); FaceLibrary.preview(f).delete() }
                }
            } catch (_: Exception) {}
            prefs.sp.edit().putBoolean("aod_cleanup_done", true).putBoolean("auto_aod", false).apply()
            Live.bump()
        }.start()
    }

    private fun deleteFace(id: Long, label: String) {
        if (id == 0L) return
        if (watch.state != LinkState.READY) { Live.faceStatus = "Connect the watch first, then try again."; return }
        if (faces.busy) { Live.faceStatus = "Busy with another face, please wait."; return }
        Live.faceStatus = "Removing “$label”…"
        Thread {
            // The watch still pulls a file during a delete; any valid face works as filler.
            val filler = FaceLibrary.list(this).minByOrNull { it.length() }?.readBytes()
                ?: try { Catalog.all(this).sortedBy { it.downloads }.take(5).firstNotNullOfOrNull { f -> Catalog.get(f.binUrl).takeIf { FaceFile.name(it) != null } } } catch (_: Exception) { null }
            if (filler == null) Live.faceStatus = "Couldn't prepare the delete (needs internet once)."
            else watch.handler.post { faces.delete(id, filler, label) }
        }.start()
    }

    override fun onKey(keyHex: String) { applyHealthOnReady = true }

    override fun onAuthFailed(reason: String) {
        Live.message = reason; Live.bump()
        main.post {
            val n = NotificationCompat.Builder(this, CH_ALERT)
                .setSmallIcon(R.drawable.ic_notif).setContentTitle("Pace couldn't connect").setContentText(reason)
                .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
                .setContentIntent(openApp()).setAutoCancel(true).build()
            nm().notify(2, n)
        }
    }

    override fun onCommand(cmd: Cmd, payload: ByteArray) {
        if (sync.onCommand(cmd, payload)) return
        if (faces.onData(cmd, payload)) return
        when (cmd) {
            Cmd.BATTERY -> if (payload.size >= 2) {
                prefs.battery = payload[0].toInt() and 0xff
                prefs.charging = payload[1].toInt() == 1
                Live.bump(); main.post { updateStatus() }
            }
            Cmd.FIRMWARE_VERSION_RET -> { prefs.firmware = payload.joinToString(".") { (it.toInt() and 0xff).toString() }; Live.bump() }
            Cmd.FIND_PHONE -> main.post { if (payload.isNotEmpty() && payload[0].toInt() == 1) ring() else stopRing() }
            Cmd.MUSIC_BUTTON -> if (payload.size >= 2) main.post {
                // little-endian: 0x0101 play, 0x0001 pause, 0x0102 next, 0x0002 previous, 0x0103 vol+, 0x0003 vol-
                val code = (payload[0].toInt() and 0xff) or ((payload[1].toInt() and 0xff) shl 8)
                music?.button(code)
                main.postDelayed({ sendMusic() }, 400)
            }
            Cmd.MUSIC_INFO_ACK -> {}
            else -> Log.d(TAG, "unhandled $cmd")
        }
    }

    // --- outgoing ---

    private fun sendTime() {
        val now = System.currentTimeMillis()
        val b = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        b.putInt((now / 1000).toInt())
        b.putInt(TimeZone.getDefault().getOffset(now))
        watch.send(Cmd.TIME, b.array())
    }

    @SuppressLint("MissingPermission")
    private fun sendLocation() {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val loc = lm.getProviders(true).mapNotNull { try { lm.getLastKnownLocation(it) } catch (_: Exception) { null } }
            .maxByOrNull { it.time } ?: return
        val b = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        b.putInt((loc.time / 1000).toInt())
        b.putInt((loc.latitude * 1e7).toInt())
        b.putInt((loc.longitude * 1e7).toInt())
        watch.send(Cmd.GPS_COORDS, b.array())
    }

    private fun applyHealth() {
        if (watch.state != LinkState.READY) { applyHealthOnReady = true; return }
        fun on(v: Boolean): Byte = if (v) 1.toByte() else 0.toByte()
        watch.send(Cmd.HEART_MONITORING_ENABLED_SET, byteArrayOf(1, on(prefs.hrAllDay)))
        watch.send(Cmd.HEART_MONITORING_ENABLED_SET, byteArrayOf(2, on(prefs.spo2AllDay)))
        watch.send(Cmd.HEART_MONITORING_ENABLED_SET, byteArrayOf(4, on(prefs.stressAllDay)))
    }

    fun sendMusic() {
        if (watch.state != LinkState.READY || !prefs.musicControl) return
        val m = music
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val track = (m?.title ?: "").utf8Max(63)
        val artist = (m?.artist ?: "").utf8Max(63)
        val state: Byte = (when { m == null || m.title == null -> 0; m.playing -> 2; else -> 1 }).toByte()
        val b = ByteBuffer.allocate(131)
        b.put(state)
        b.put(am.getStreamVolume(AudioManager.STREAM_MUSIC).toByte())
        b.put(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).toByte())
        b.put(track); b.put(ByteArray(64 - track.size))
        b.put(artist); b.put(ByteArray(64 - artist.size))
        watch.send(Cmd.MUSIC_INFO_SET, b.array())
    }

    fun checkLink() { watch.checkAlive() }

    /** Called by the notification listener. */
    fun notifyWatch(icon: Int, title: String, body: String, whenMs: Long) {
        val t = title.utf8Max(20)
        val bd = body.utf8Max(128)
        val b = ByteBuffer.allocate(7 + t.size + bd.size).order(ByteOrder.BIG_ENDIAN)
        b.put(icon.toByte()); b.put(0.toByte())
        b.putInt((whenMs / 1000).toInt())
        b.put(t.size.toByte()); b.put(t); b.put(bd)
        val payload = b.array()
        watch.handler.post {
            if (watch.state == LinkState.READY) watch.send(Cmd.APP_NOTIFICATION, payload)
            else {
                pending.addLast(System.currentTimeMillis() to payload)
                while (pending.size > 15) pending.removeFirst()
                if (watch.state == LinkState.OFF) watch.connect()
            }
        }
    }

    private fun flushPending() = watch.handler.post {
        val cutoff = System.currentTimeMillis() - 10 * 60_000
        while (pending.isNotEmpty()) {
            val (ts, p) = pending.removeFirst()
            if (ts >= cutoff) watch.send(Cmd.APP_NOTIFICATION, p)
        }
    }

    // --- find my phone ---

    private fun ring() {
        stopRing()
        val uri = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
            audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            if (Build.VERSION.SDK_INT >= 28) isLooping = true
            play()
        }
        val vib = getSystemService(VIBRATOR_SERVICE) as Vibrator
        vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0))
        val n = NotificationCompat.Builder(this, CH_ALERT)
            .setSmallIcon(R.drawable.ic_notif).setContentTitle("Your watch is looking for this phone")
            .setContentText("Tap to stop").setOngoing(true).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(PendingIntent.getService(this, 3, Intent(this, WatchService::class.java).setAction(ACTION_STOP_RING), PendingIntent.FLAG_IMMUTABLE))
            .build()
        nm().notify(3, n)
        main.postDelayed(stopRingRunnable, 30_000)
    }

    private val stopRingRunnable = Runnable { stopRing() }

    private fun stopRing() {
        main.removeCallbacks(stopRingRunnable)
        ringtone?.stop(); ringtone = null
        (getSystemService(VIBRATOR_SERVICE) as Vibrator).cancel()
        nm().cancel(3)
    }

    // --- foreground notification ---

    private fun nm() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    private fun createChannels() {
        nm().createNotificationChannel(NotificationChannel(CH_STATUS, "Watch connection", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        nm().createNotificationChannel(NotificationChannel(CH_ALERT, "Alerts", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun statusNotification(): Notification {
        val text = when (Live.state) {
            LinkState.READY -> buildString {
                append("Connected")
                if (prefs.battery >= 0) append(" · ${prefs.battery}%")
                if (prefs.charging) append(" ⚡")
                if (Live.syncing) append(" · syncing")
            }
            LinkState.AUTHENTICATING -> "Pairing…"
            LinkState.CONNECTING -> "Looking for your watch…"
            LinkState.OFF -> "Disconnected"
        }
        return NotificationCompat.Builder(this, CH_STATUS)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(prefs.watchName ?: "CMF Watch Pro 2")
            .setContentText(text)
            .setOngoing(true).setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(openApp())
            .build()
    }

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try {
            ServiceCompat.startForeground(this, 1, statusNotification(), type)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
        }
    }

    private fun updateStatus() {
        try { nm().notify(1, statusNotification()) } catch (_: Exception) {}
        try { BatteryWidget.update(this) } catch (_: Exception) {}
    }

    companion object {
        const val TAG = "PaceService"
        const val PERIOD = 10 * 60_000L
        const val CH_STATUS = "status"
        const val CH_ALERT = "alerts"
        const val ACTION_SYNC = "sync"
        const val ACTION_FIND = "find"
        const val ACTION_REPAIR = "repair"
        const val ACTION_HEALTH = "health"
        const val ACTION_STOP_RING = "stop_ring"
        const val ACTION_STOP = "stop"
        const val ACTION_FACE = "face"
        const val EXTRA_LABEL = "label"
        const val EXTRA_ID = "id"
        const val EXTRA_FULL_AOD = "full_aod"
        const val ACTION_FACE_DELETE = "face_delete"
        const val ACTION_FACE_REPLACE = "face_replace"
        @Volatile var instance: WatchService? = null

        fun start(ctx: Context, action: String? = null) {
            if (Prefs(ctx).address == null) return
            val i = Intent(ctx, WatchService::class.java).setAction(action)
            try { ContextCompat.startForegroundService(ctx, i) } catch (e: Exception) { Log.e(TAG, "start failed", e) }
        }
    }
}

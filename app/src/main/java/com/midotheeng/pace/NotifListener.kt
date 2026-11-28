package com.midotheeng.pace

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

class NotifListener : NotificationListenerService() {
    private val recent = LinkedHashMap<String, Long>()

    override fun onListenerConnected() {
        connected = true
        WatchService.start(this)
    }

    override fun onListenerDisconnected() { connected = false }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try { handle(sbn) } catch (e: Exception) { Log.e("PaceNotif", "failed", e) }
    }

    private fun handle(sbn: StatusBarNotification) {
        val prefs = Prefs(this)
        if (!prefs.notifEnabled) return
        val pkg = sbn.packageName
        if (pkg == packageName) return
        val n = sbn.notification
        val isCall = n.category == Notification.CATEGORY_CALL
        if (isCall && !prefs.forwardCalls) return
        if (!isCall) {
            if (!prefs.notifAllApps && pkg !in prefs.notifApps) return
            if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
            if (sbn.isOngoing || n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0) return
            if (n.category == Notification.CATEGORY_TRANSPORT || n.category == Notification.CATEGORY_PROGRESS) return
        }
        if (prefs.notifOnlyScreenOff && (getSystemService(POWER_SERVICE) as PowerManager).isInteractive) return

        val ex = n.extras
        var title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString() ?: appName(pkg)
        var body = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""

        // Messaging apps: use the newest message only (WhatsApp otherwise repeats the whole thread)
        val msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (!msgs.isNullOrEmpty()) {
            val last = msgs.last() as? android.os.Bundle
            val text = last?.getCharSequence("text")?.toString()
            val sender = last?.getCharSequence("sender")?.toString()
            if (!text.isNullOrBlank()) {
                body = text
                val conv = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
                if (sender != null && conv != null && conv != sender) { title = conv; body = "$sender: $text" }
                else if (sender != null) title = sender
            }
        }
        if (title.isBlank() && body.isBlank()) return
        if (isCall) body = if (body.isBlank()) "Incoming call" else body

        // De-duplicate: many apps re-post the same notification
        val key = "$pkg|$title|$body"
        val now = System.currentTimeMillis()
        synchronized(recent) {
            recent.entries.removeAll { now - it.value > 5 * 60_000 }
            if (recent.containsKey(key)) return
            recent[key] = now
        }

        val icon = if (isCall) 11 else iconFor(pkg, n.category)
        WatchService.instance?.notifyWatch(icon, title.trim(), body.trim(), sbn.postTime)
            ?: WatchService.start(this)
    }

    private fun appName(pkg: String) = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    companion object {
        @Volatile var connected = false

        fun iconFor(pkg: String, category: String?): Int = when (pkg) {
            "com.whatsapp" -> 8
            "com.snapchat.android" -> 9
            "com.whatsapp.w4b" -> 10
            "com.truecaller" -> 11
            "org.telegram.messenger", "org.telegram.plus", "org.thunderdog.challegram" -> 12
            "com.facebook.orca" -> 13
            "com.imo.android.imoim" -> 14
            "com.facebook.katana" -> 17
            "com.instagram.android" -> 18
            "com.zhiliaoapp.musically", "com.ss.android.ugc.trill" -> 19
            "jp.naver.line.android" -> 20
            "com.discord" -> 21
            "com.google.android.apps.googlevoice" -> 22
            "com.google.android.gm" -> 27
            "com.microsoft.office.outlook" -> 29
            "com.google.android.apps.messaging", "com.nothing.messages", "com.android.mms" -> 0
            else -> when (category) {
                Notification.CATEGORY_MESSAGE -> 0
                Notification.CATEGORY_EMAIL -> 27
                Notification.CATEGORY_CALL, Notification.CATEGORY_MISSED_CALL -> 11
                else -> 255
            }
        }
    }
}

/** Tracks the active media session so the watch can show and control music. */
class Music(private val ctx: Context, private val onUpdate: () -> Unit) {
    private val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    private val main = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null

    var title: String? = null; private set
    var artist: String? = null; private set
    var playing = false; private set

    private val cb = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) { read(); onUpdate() }
        override fun onPlaybackStateChanged(state: PlaybackState?) { read(); onUpdate() }
        override fun onSessionDestroyed() { pick(msm.getActiveSessions(component())); onUpdate() }
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> pick(list ?: emptyList()); onUpdate() }

    private fun component() = ComponentName(ctx, NotifListener::class.java)

    fun start() {
        try {
            msm.addOnActiveSessionsChangedListener(sessionsListener, component(), main)
            pick(msm.getActiveSessions(component()))
        } catch (e: SecurityException) {
            Log.w("PaceMusic", "no notification access yet")
        }
    }

    fun stop() {
        try { msm.removeOnActiveSessionsChangedListener(sessionsListener) } catch (_: Exception) {}
        controller?.unregisterCallback(cb); controller = null
    }

    private fun pick(list: List<MediaController>) {
        val best = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
        if (best?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(cb)
            controller = best
            best?.registerCallback(cb, main)
        }
        read()
    }

    private fun read() {
        val c = controller
        val md = c?.metadata
        title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
        artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        playing = c?.playbackState?.state == PlaybackState.STATE_PLAYING
    }

    fun button(code: Int) {
        val t = controller?.transportControls
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (code) {
            0x0101 -> t?.play()
            0x0001 -> t?.pause()
            0x0102 -> t?.skipToNext()
            0x0002 -> t?.skipToPrevious()
            0x0103 -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            0x0003 -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
        }
    }
}

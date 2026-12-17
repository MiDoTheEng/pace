package com.midotheeng.pace

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient

/** Scripts that drive strava.com's own upload page, so no file picker or taps are needed. */
object StravaJs {
    /** Puts the workout file straight into the page's file box, as if it had been picked. */
    fun inject(ctx: Context, w: Workout): String {
        val f = Tcx.write(ctx, w)
        val b64 = Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
        return """(function(){var i=document.querySelector('input[type=file]');if(!i)return 'noinput';
            var s=atob('$b64');var u=new Uint8Array(s.length);for(var k=0;k<s.length;k++)u[k]=s.charCodeAt(k);
            var dt=new DataTransfer();dt.items.add(new File([u],'${f.name}',{type:'application/octet-stream'}));
            i.files=dt.files;i.dispatchEvent(new Event('change',{bubbles:true}));return 'ok'})()"""
    }

    /** Presses "Save & View" once Strava has read the file. */
    const val SAVE = """(function(){var t=(document.body&&document.body.innerText)||'';
        if(/duplicate of/i.test(t))return 'duplicate';
        var e=[].slice.call(document.querySelectorAll('button,input[type=submit],a'));
        for(var k=0;k<e.length;k++){var x=e[k];var s=((x.innerText||x.value||'')+'').trim();
        if(/save\s*(&|and)\s*view/i.test(s)&&!x.disabled){x.click();return 'clicked'}}return 'wait'})()"""

    fun activityId(url: String) = Regex("/activities/(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()
}

/**
 * Sends new workouts to Strava in the background using the Strava login saved in Pace's
 * browser. No screen opens. If anything goes wrong (logged out, Strava's daily limit, a page
 * change) it gives up after a short wait and Pace falls back to the "tap to send" notification.
 */
class StravaAuto private constructor(private val ctx: Context, private val queue: ArrayDeque<Long>, private val onFail: (List<Long>) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var web: WebView
    private var current: Long = 0
    private var injected = false
    private var polls = 0
    private val db = Db.get(ctx)

    @SuppressLint("SetJavaScriptEnabled")
    private fun begin() {
        web = WebView(ctx)
        web.measure(1280, 2400); web.layout(0, 0, 1280, 2400)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = StravaWebActivity.DESKTOP_UA
        CookieManager.getInstance().setAcceptCookie(true)
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) { onUrl(url) }
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) { onUrl(url) }
        }
        next()
    }

    private fun next() {
        main.removeCallbacksAndMessages(null)
        val s = queue.removeFirstOrNull() ?: return finish(emptyList())
        current = s; injected = false; polls = 0
        db.setWorkoutStatus(s, "uploading"); Live.bump()
        main.postDelayed({ fail() }, 120_000)
        web.loadUrl(StravaWebActivity.UPLOAD_URL)
    }

    private fun onUrl(url: String) {
        when {
            url.contains("/login") || url.contains("/session") -> fail()
            StravaJs.activityId(url) != null && injected -> {
                db.setWorkoutStatus(current, "uploaded", StravaJs.activityId(url), null)
                Live.bump()
                next()
            }
            url.contains("/upload/select") && !injected -> main.postDelayed({
                val w = db.workout(current) ?: return@postDelayed next()
                web.evaluateJavascript(StravaJs.inject(ctx, w)) { r ->
                    if (r?.contains("ok") == true) { injected = true; main.postDelayed(::poll, 3000) } else fail()
                }
            }, 1500)
        }
    }

    private fun poll() {
        if (!injected) return
        web.evaluateJavascript(StravaJs.SAVE) { r ->
            when {
                r?.contains("duplicate") == true -> { db.setWorkoutStatus(current, "uploaded", null, null); Live.bump(); next() }
                r?.contains("clicked") == true -> {} // the page moves on to /activities/<id>
                ++polls < 25 -> main.postDelayed(::poll, 2000)
                else -> fail()
            }
        }
    }

    private fun fail() {
        Log.w("PaceStrava", "background upload stopped at $current")
        db.setWorkoutStatus(current, "ready"); Live.bump()
        finish(listOf(current) + queue)
    }

    private fun finish(left: List<Long>) {
        main.removeCallbacksAndMessages(null)
        running = false
        try { web.stopLoading(); web.destroy() } catch (_: Exception) {}
        if (left.isNotEmpty()) onFail(left)
    }

    companion object {
        @Volatile private var running = false

        fun loggedIn(ctx: Context) = Prefs(ctx).sp.getBoolean("strava_web_login", false)

        /** Returns false if it can't start (then use the notification instead). */
        fun start(ctx: Context, starts: List<Long>, onFail: (List<Long>) -> Unit): Boolean {
            if (running || starts.isEmpty() || !loggedIn(ctx)) return false
            running = true
            Handler(Looper.getMainLooper()).post {
                try { StravaAuto(ctx.applicationContext, ArrayDeque(starts), onFail).begin() }
                catch (e: Exception) { running = false; onFail(starts) }
            }
            return true
        }
    }
}

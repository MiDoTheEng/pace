package com.midotheeng.pace

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider

/**
 * Free Strava upload: opens strava.com's own upload page (you stay logged in) and hands it
 * the workout files automatically, so there is no need for a paid API subscription.
 */
class StravaWebActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var banner: TextView
    private var starts: LongArray = LongArray(0)
    private var handedOver = false
    private var injecting = false
    private var index = 0
    private var polls = 0

    private fun pressSave() {
        web.evaluateJavascript(StravaJs.SAVE) { r ->
            when {
                r?.contains("duplicate") == true -> {
                    Db.get(this).setWorkoutStatus(starts[index], "uploaded", null, null); Live.bump()
                    banner.text = "Already on Strava ✓"
                }
                r?.contains("clicked") == true -> banner.text = "Saving…"
                ++polls < 25 -> web.postDelayed(::pressSave, 2000)
                else -> banner.text = "Check the page below and tap “Save & View”."
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        starts = intent.getLongArrayExtra(EXTRA_STARTS) ?: LongArray(0)

        banner = TextView(this).apply {
            setBackgroundColor(Color.BLACK); setTextColor(Color.WHITE); textSize = 14f
            setPadding(36, 110, 36, 24); gravity = Gravity.START
        }
        web = WebView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(banner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(FrameLayout(this).apply { addView(root) })

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            // Strava's upload page is desktop-only
            userAgentString = DESKTOP_UA
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                val host = request.url.host ?: return false
                if (host.contains("accounts.google.com") || host.contains("appleid.apple.com")) {
                    googleBlocked()
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if (Uri.parse(url).host?.contains("accounts.google.com") == true) { view.stopLoading(); googleBlocked(); view.goBack() }
            }

            override fun onPageFinished(view: WebView, url: String) {
                CookieManager.getInstance().flush()
                onUrl(url)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) { onUrl(url) }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                if (starts.isEmpty()) { callback.onReceiveValue(null); return true }
                val db = Db.get(this@StravaWebActivity)
                val uris = listOfNotNull(db.workout(starts.getOrElse(index) { starts[0] })).map { w ->
                    FileProvider.getUriForFile(this@StravaWebActivity, "$packageName.files", Tcx.write(this@StravaWebActivity, w))
                }
                callback.onReceiveValue(uris.toTypedArray())
                handedOver = true
                db.setWorkoutStatus(starts.getOrElse(index) { starts[0] }, "sent")
                Live.bump()
                banner.text = "Files handed to Strava ✓  Check the details below and tap “Save & View”."
                return true
            }
        }
        banner.text = if (starts.isEmpty()) "Log in to Strava once. Pace remembers it for uploads."
        else "Sending ${starts.size} workout${if (starts.size > 1) "s" else ""}. Log in if asked; Pace does the rest."
        web.loadUrl(if (starts.isEmpty()) "https://www.strava.com/login" else UPLOAD_URL)
    }

    private fun googleBlocked() {
        banner.text = "Google doesn't allow its sign-in inside apps. Type your Gmail address in the email box instead and choose “Email me a code”."
        android.app.AlertDialog.Builder(this)
            .setTitle("Use an email code instead")
            .setMessage(
                "Google blocks “Sign in with Google” inside apps, so it can't work here.\n\n" +
                    "Your Strava account works with a one-time code too:\n" +
                    "1. Type the Gmail address you use for Strava in the email box.\n" +
                    "2. Choose “Email me a code” (or “Use a code”).\n" +
                    "3. Paste the code from your inbox.\n\n" +
                    "Pace keeps you logged in after that."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun onUrl(url: String) {
        when {
            url.contains("/upload/select") && !injecting && index < starts.size -> {
                // Put the workout file straight into the page: no file picker, no tapping.
                injecting = true
                web.postDelayed({
                    val w = Db.get(this).workout(starts[index])
                    if (w == null) { injecting = false; return@postDelayed }
                    web.evaluateJavascript(StravaJs.inject(this, w)) { r ->
                        if (r?.contains("ok") == true) {
                            handedOver = true
                            banner.text = "Sending “${w.name}” to Strava…"
                            web.postDelayed(::pressSave, 3000)
                        } else { injecting = false; banner.text = "Tap “Choose file” to pick the workout." }
                    }
                }, 1200)
            }
            StravaJs.activityId(url) != null && handedOver -> {
                val db = Db.get(this)
                db.setWorkoutStatus(starts[index], "uploaded", StravaJs.activityId(url), null)
                Live.bump()
                index++; injecting = false; polls = 0
                if (index < starts.size) { banner.text = "Saved ✓  Sending the next one…"; web.loadUrl(UPLOAD_URL) }
                else banner.text = "Saved on Strava ✓  You can close this."
            }
            starts.isEmpty() && (url.contains("/dashboard") || url.contains("/onboarding") || url.contains("/athletes/")) -> {
                Prefs(this).sp.edit().putBoolean("strava_web_login", true).apply()
                Live.bump()
                banner.text = "Logged in ✓  New workouts will open straight on the upload page."
            }
            url.contains("/login") || url.contains("/session") -> {}
            starts.isNotEmpty() && !handedOver && url.contains("/dashboard") -> web.loadUrl(UPLOAD_URL)
        }
    }

    @Deprecated("Activity back handling")
    override fun onBackPressed() {
        if (web.canGoBack() && !handedOver) web.goBack() else super.onBackPressed()
    }

    companion object {
        const val EXTRA_STARTS = "starts"
        const val UPLOAD_URL = "https://www.strava.com/upload/select"
        const val DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun open(ctx: Context, starts: List<Long>) {
            (ctx.getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(4)
            ctx.startActivity(
                Intent(ctx, StravaWebActivity::class.java).putExtra(EXTRA_STARTS, starts.toLongArray())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

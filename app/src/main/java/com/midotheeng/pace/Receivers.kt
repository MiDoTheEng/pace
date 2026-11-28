package com.midotheeng.pace

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/** Restarts the watch connection after a reboot or app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WatchService.start(context)
    }
}

/** Receives pace://localhost?code=… from Strava after you approve access. */
class StravaCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        val code = uri?.getQueryParameter("code")
        val error = uri?.getQueryParameter("error")
        if (code == null) {
            Toast.makeText(this, "Strava: ${error ?: "no code returned"}", Toast.LENGTH_LONG).show()
            done(); return
        }
        val app = applicationContext
        Thread {
            val msg = try { Strava(app).exchange(code); "Strava connected" } catch (e: Exception) { "Strava error: ${e.message}" }
            runOnUiThread { Toast.makeText(app, msg, Toast.LENGTH_LONG).show(); Live.bump(); done() }
        }.start()
    }

    private fun done() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}

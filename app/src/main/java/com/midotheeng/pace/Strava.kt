package com.midotheeng.pace

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar

/**
 * Strava API: OAuth, upload, and setting the sport type.
 * Uses your own Strava API app (client id + secret entered in Pace) — nothing is sent anywhere else.
 */
class Strava(ctx: Context) {
    private val prefs = Prefs(ctx)

    fun authUrl(): Uri = Uri.parse("https://www.strava.com/oauth/mobile/authorize").buildUpon()
        .appendQueryParameter("client_id", prefs.stravaClientId?.trim())
        .appendQueryParameter("redirect_uri", REDIRECT)
        .appendQueryParameter("response_type", "code")
        .appendQueryParameter("approval_prompt", "auto")
        .appendQueryParameter("scope", "activity:write,activity:read_all")
        .build()

    /** Exchange the code from the redirect. Blocking. */
    fun exchange(code: String) {
        val json = post("https://www.strava.com/oauth/token", mapOf(
            "client_id" to (prefs.stravaClientId ?: "").trim(),
            "client_secret" to (prefs.stravaSecret ?: "").trim(),
            "code" to code,
            "grant_type" to "authorization_code",
        ))
        saveTokens(json)
        json.optJSONObject("athlete")?.let {
            prefs.stravaAthlete = listOf(it.optString("firstname"), it.optString("lastname")).filter { s -> s.isNotBlank() }.joinToString(" ")
        }
        // Don't push the watch's whole history; only workouts from now on upload automatically.
        if (prefs.uploadAfter == 0L) prefs.uploadAfter = System.currentTimeMillis() - 24 * 3600_000L
    }

    fun logout() {
        prefs.stravaAccess = null; prefs.stravaRefresh = null; prefs.stravaExpires = 0; prefs.stravaAthlete = null
    }

    private fun token(): String {
        val refresh = prefs.stravaRefresh ?: throw IllegalStateException("Strava not connected")
        if (prefs.stravaAccess != null && prefs.stravaExpires * 1000 > System.currentTimeMillis() + 120_000) return prefs.stravaAccess!!
        val json = post("https://www.strava.com/oauth/token", mapOf(
            "client_id" to (prefs.stravaClientId ?: "").trim(),
            "client_secret" to (prefs.stravaSecret ?: "").trim(),
            "refresh_token" to refresh,
            "grant_type" to "refresh_token",
        ))
        saveTokens(json)
        return prefs.stravaAccess!!
    }

    private fun saveTokens(json: JSONObject) {
        prefs.stravaAccess = json.getString("access_token")
        prefs.stravaRefresh = json.getString("refresh_token")
        prefs.stravaExpires = json.getLong("expires_at")
    }

    /** Uploads the workout; returns the Strava activity id. Blocking. */
    fun upload(w: Workout, file: File): Long {
        val (sport, indoor) = WorkoutTypes.strava(w.type)
        val name = activityName(w, sport)
        val upload = multipart(
            "https://www.strava.com/api/v3/uploads", token(),
            mapOf(
                "data_type" to "tcx",
                "name" to name,
                "description" to "CMF Watch Pro 2 · synced with Pace",
                "trainer" to if (indoor) "1" else "0",
                "external_id" to "pace-${w.start / 1000}",
            ),
            file,
        )
        val uploadId = upload.getLong("id")
        var activityId: Long? = null
        for (i in 0 until 20) {
            val s = get("https://www.strava.com/api/v3/uploads/$uploadId", token())
            val err = s.optString("error", "")
            if (err.isNotBlank() && err != "null") {
                Regex("activities/(\\d+)").find(err)?.let { return it.groupValues[1].toLong() } // duplicate
                throw RuntimeException(err.replace(Regex("<[^>]+>"), ""))
            }
            if (!s.isNull("activity_id")) { activityId = s.getLong("activity_id"); break }
            Thread.sleep(2500)
        }
        val id = activityId ?: throw RuntimeException("Strava is still processing — tap retry later")
        try {
            request("PUT", "https://www.strava.com/api/v3/activities/$id", token(),
                form(mapOf("sport_type" to sport, "trainer" to if (indoor) "true" else "false")))
        } catch (_: Exception) { /* activity exists either way */ }
        return id
    }

    private fun activityName(w: Workout, sport: String): String {
        val h = Calendar.getInstance().apply { timeInMillis = w.start }.get(Calendar.HOUR_OF_DAY)
        val part = when (h) { in 5..11 -> "Morning"; in 12..16 -> "Afternoon"; in 17..20 -> "Evening"; else -> "Night" }
        val label = when (sport) {
            "Workout" -> w.name
            "HighIntensityIntervalTraining" -> "HIIT"
            "WeightTraining" -> "Weight Training"
            "TrailRun" -> "Trail Run"
            "StairStepper" -> "Stair Stepper"
            "TableTennis" -> "Table Tennis"
            "InlineSkate" -> "Inline Skate"
            "IceSkate" -> "Ice Skate"
            else -> sport
        }
        return "$part $label"
    }

    // --- tiny HTTP helpers ---

    private fun form(m: Map<String, String>) = m.entries.joinToString("&") { "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}" }

    private fun post(url: String, m: Map<String, String>) = request("POST", url, null, form(m))

    private fun get(url: String, token: String) = request("GET", url, token, null)

    private fun request(method: String, url: String, token: String?, body: String?): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 20_000; c.readTimeout = 30_000
        token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        return read(c)
    }

    private fun multipart(url: String, token: String, fields: Map<String, String>, file: File): JSONObject {
        val boundary = "pace" + System.currentTimeMillis()
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 20_000; c.readTimeout = 60_000
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        DataOutputStream(c.outputStream).use { out ->
            fields.forEach { (k, v) ->
                out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n".toByteArray())
                out.write(v.toByteArray(Charsets.UTF_8)); out.write("\r\n".toByteArray())
            }
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"${file.name}\"\r\nContent-Type: application/xml\r\n\r\n".toByteArray())
            out.write(file.readBytes())
            out.write("\r\n--$boundary--\r\n".toByteArray())
        }
        return read(c)
    }

    private fun read(c: HttpURLConnection): JSONObject {
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val msg = try { JSONObject(text).optString("message", text) } catch (_: Exception) { text }
            throw RuntimeException("Strava $code: ${msg.take(200)}")
        }
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    companion object { const val REDIRECT = "pace://localhost" }
}

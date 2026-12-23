package com.midotheeng.pace

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar

class Prefs(ctx: Context) {
    val sp: SharedPreferences = ctx.getSharedPreferences("pace", Context.MODE_PRIVATE)

    var address: String? by str("address")
    var watchName: String? by str("watch_name")
    var authKey: String? by str("auth_key")
    var firmware: String? by str("firmware")
    var battery: Int
        get() = sp.getInt("battery", -1)
        set(v) = sp.edit().putInt("battery", v).apply()
    var charging: Boolean by bool("charging", false)
    var lastSync: Long
        get() = sp.getLong("last_sync", 0)
        set(v) = sp.edit().putLong("last_sync", v).apply()

    // notifications
    var notifEnabled: Boolean by bool("notif_enabled", true)
    var notifOnlyScreenOff: Boolean by bool("notif_screen_off", false)
    var notifApps: Set<String>
        get() = sp.getStringSet("notif_apps", DEFAULT_APPS) ?: DEFAULT_APPS
        set(v) = sp.edit().putStringSet("notif_apps", v).apply()
    var notifAllApps: Boolean by bool("notif_all_apps", false)
    var forwardCalls: Boolean by bool("forward_calls", true)
    var musicControl: Boolean by bool("music", true)
    var clock12: Boolean by bool("clock12", true)

    // health monitoring
    var hrAllDay: Boolean by bool("hr_all_day", true)
    var spo2AllDay: Boolean by bool("spo2_all_day", false)
    var stressAllDay: Boolean by bool("stress_all_day", false)

    // strava
    var stravaClientId: String? by str("strava_client_id")
    var stravaSecret: String? by str("strava_secret")
    var stravaAccess: String? by str("strava_access")
    var stravaRefresh: String? by str("strava_refresh")
    var stravaExpires: Long
        get() = sp.getLong("strava_expires", 0)
        set(v) = sp.edit().putLong("strava_expires", v).apply()
    var stravaAthlete: String? by str("strava_athlete")
    var autoUpload: Boolean by bool("auto_upload", true)
    var uploadAfter: Long
        get() = sp.getLong("upload_after", 0)
        set(v) = sp.edit().putLong("upload_after", v).apply()

    val stravaConnected get() = !stravaRefresh.isNullOrBlank()

    private fun str(key: String) = object : kotlin.properties.ReadWriteProperty<Any, String?> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getString(key, null)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: String?) {
            sp.edit().putString(key, value).apply()
        }
    }

    private fun bool(key: String, def: Boolean) = object : kotlin.properties.ReadWriteProperty<Any, Boolean> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getBoolean(key, def)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Boolean) {
            sp.edit().putBoolean(key, value).apply()
        }
    }

    companion object {
        val DEFAULT_APPS = setOf(
            "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "com.google.android.gm",
            "com.google.android.apps.messaging", "com.microsoft.office.outlook", "com.microsoft.teams",
            "com.instagram.android", "com.facebook.orca", "com.google.android.calendar", "com.slack",
            "com.discord", "com.snapchat.android", "com.linkedin.android", "com.nothing.messages",
        )
    }
}

data class Workout(
    val start: Long, val end: Long, val type: Int, val duration: Int, val gps: Boolean,
    val raw: String, val status: String, val stravaId: Long?, val error: String?,
) {
    val name get() = WorkoutTypes.name(type)
}

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "pace.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE metric(kind TEXT NOT NULL, ts INTEGER NOT NULL, value INTEGER NOT NULL, PRIMARY KEY(kind, ts))")
        db.execSQL("CREATE TABLE gps(ts INTEGER PRIMARY KEY, lat REAL NOT NULL, lon REAL NOT NULL)")
        db.execSQL("CREATE TABLE steps(ts INTEGER PRIMARY KEY, steps INTEGER, dist INTEGER, cal INTEGER)")
        db.execSQL(
            "CREATE TABLE workout(start INTEGER PRIMARY KEY, end_ts INTEGER, type INTEGER, duration INTEGER, " +
                "gps INTEGER, raw TEXT, status TEXT, strava_id INTEGER, error TEXT)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun addMetric(kind: String, samples: List<Pair<Long, Int>>) = tx { db ->
        samples.forEach { (ts, v) ->
            db.insertWithOnConflict("metric", null, ContentValues().apply {
                put("kind", kind); put("ts", ts); put("value", v)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun addGps(samples: List<Triple<Long, Double, Double>>) = tx { db ->
        samples.forEach { (ts, lat, lon) ->
            db.insertWithOnConflict("gps", null, ContentValues().apply {
                put("ts", ts); put("lat", lat); put("lon", lon)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun addSteps(samples: List<LongArray>) = tx { db ->
        samples.forEach { s ->
            db.insertWithOnConflict("steps", null, ContentValues().apply {
                put("ts", s[0]); put("steps", s[1]); put("dist", s[2]); put("cal", s[3])
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    /** Returns true if this workout is new. */
    fun addWorkout(w: Workout): Boolean {
        val exists = readableDatabase.rawQuery("SELECT 1 FROM workout WHERE start=?", arrayOf(w.start.toString())).use { it.moveToFirst() }
        if (exists) return false
        writableDatabase.insert("workout", null, ContentValues().apply {
            put("start", w.start); put("end_ts", w.end); put("type", w.type); put("duration", w.duration)
            put("gps", if (w.gps) 1 else 0); put("raw", w.raw); put("status", w.status)
        })
        return true
    }

    fun setWorkoutStatus(start: Long, status: String, stravaId: Long? = null, error: String? = null) {
        writableDatabase.update("workout", ContentValues().apply {
            put("status", status)
            if (stravaId != null) put("strava_id", stravaId)
            put("error", error)
        }, "start=?", arrayOf(start.toString()))
    }

    fun workouts(limit: Int = 100): List<Workout> =
        readableDatabase.rawQuery("SELECT start,end_ts,type,duration,gps,raw,status,strava_id,error FROM workout ORDER BY start DESC LIMIT $limit", null).use { c ->
            buildList {
                while (c.moveToNext()) add(
                    Workout(
                        c.getLong(0), c.getLong(1), c.getInt(2), c.getInt(3), c.getInt(4) == 1,
                        c.getString(5) ?: "", c.getString(6) ?: "", if (c.isNull(7)) null else c.getLong(7), c.getString(8)
                    )
                )
            }
        }

    fun workout(start: Long) = workouts(1000).firstOrNull { it.start == start }

    fun metrics(kind: String, from: Long, to: Long): List<Pair<Long, Int>> =
        readableDatabase.rawQuery("SELECT ts,value FROM metric WHERE kind=? AND ts>=? AND ts<=? ORDER BY ts", arrayOf(kind, from.toString(), to.toString())).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0) to c.getInt(1)) }
        }

    fun latest(kind: String): Pair<Long, Int>? =
        readableDatabase.rawQuery("SELECT ts,value FROM metric WHERE kind=? ORDER BY ts DESC LIMIT 1", arrayOf(kind)).use { c ->
            if (c.moveToFirst()) c.getLong(0) to c.getInt(1) else null
        }

    fun gps(from: Long, to: Long): List<Triple<Long, Double, Double>> =
        readableDatabase.rawQuery("SELECT ts,lat,lon FROM gps WHERE ts>=? AND ts<=? ORDER BY ts", arrayOf(from.toString(), to.toString())).use { c ->
            buildList { while (c.moveToNext()) add(Triple(c.getLong(0), c.getDouble(1), c.getDouble(2))) }
        }

    /** steps, distance (m), calories for today. */
    fun today(): LongArray {
        val cal = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        return readableDatabase.rawQuery("SELECT MAX(steps),MAX(dist),MAX(cal) FROM steps WHERE ts>=?", arrayOf(cal.timeInMillis.toString())).use { c ->
            if (c.moveToFirst()) longArrayOf(c.getLong(0), c.getLong(1), c.getLong(2)) else longArrayOf(0, 0, 0)
        }
    }

    private fun tx(block: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try { block(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    companion object {
        @Volatile private var inst: Db? = null
        fun get(ctx: Context) = inst ?: synchronized(this) { inst ?: Db(ctx.applicationContext).also { inst = it } }
    }
}

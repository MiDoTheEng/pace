package com.midotheeng.pace

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Builds a Garmin TCX file (GPS + heart rate) that Strava accepts, with or without GPS. */
object Tcx {
    private fun iso(ms: Long) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

    fun dir(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "workouts").apply { mkdirs() }

    fun fileFor(ctx: Context, w: Workout) = File(dir(ctx), "pace-${w.start / 1000}.tcx")

    fun write(ctx: Context, w: Workout): File {
        val db = Db.get(ctx)
        val gps = db.gps(w.start, w.end)
        val hr = db.metrics("hr", w.start, w.end)

        // Merge timelines: one point per GPS fix, plus HR-only points when there is no GPS.
        data class Pt(val ts: Long, val lat: Double?, val lon: Double?, var dist: Double?, var bpm: Int?)
        val points = if (gps.size >= 2) {
            var total = 0.0
            var prev: Triple<Long, Double, Double>? = null
            gps.map { g ->
                prev?.let { total += haversine(it.second, it.third, g.second, g.third) }
                prev = g
                Pt(g.first, g.second, g.third, total, nearest(hr, g.first))
            }
        } else {
            hr.map { Pt(it.first, null, null, null, it.second) }
        }
        val distance = points.lastOrNull()?.dist ?: 0.0
        val seconds = if (w.duration > 0) w.duration else ((w.end - w.start) / 1000).toInt()
        val avgHr = hr.map { it.second }.filter { it > 0 }.takeIf { it.isNotEmpty() }?.average()?.toInt()
        val maxHr = hr.maxOfOrNull { it.second }

        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        sb.append("""<TrainingCenterDatabase xmlns="http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2">""").append('\n')
        sb.append("<Activities><Activity Sport=\"${WorkoutTypes.tcxSport(w.type)}\">\n")
        sb.append("<Id>${iso(w.start)}</Id>\n")
        sb.append("<Lap StartTime=\"${iso(w.start)}\">\n")
        sb.append("<TotalTimeSeconds>$seconds</TotalTimeSeconds>\n")
        sb.append("<DistanceMeters>${"%.1f".format(Locale.US, distance)}</DistanceMeters>\n")
        sb.append("<Calories>0</Calories>\n")
        if (avgHr != null) sb.append("<AverageHeartRateBpm><Value>$avgHr</Value></AverageHeartRateBpm>\n")
        if (maxHr != null) sb.append("<MaximumHeartRateBpm><Value>$maxHr</Value></MaximumHeartRateBpm>\n")
        sb.append("<Intensity>Active</Intensity><TriggerMethod>Manual</TriggerMethod>\n<Track>\n")
        if (points.isEmpty()) {
            // Strava needs at least a start and end point
            listOf(w.start, w.end).forEach { sb.append("<Trackpoint><Time>${iso(it)}</Time></Trackpoint>\n") }
        }
        points.forEach { p ->
            sb.append("<Trackpoint><Time>${iso(p.ts)}</Time>")
            if (p.lat != null && p.lon != null) {
                sb.append("<Position><LatitudeDegrees>${"%.7f".format(Locale.US, p.lat)}</LatitudeDegrees>")
                sb.append("<LongitudeDegrees>${"%.7f".format(Locale.US, p.lon)}</LongitudeDegrees></Position>")
            }
            p.dist?.let { sb.append("<DistanceMeters>${"%.1f".format(Locale.US, it)}</DistanceMeters>") }
            p.bpm?.takeIf { it > 0 }?.let { sb.append("<HeartRateBpm><Value>$it</Value></HeartRateBpm>") }
            sb.append("</Trackpoint>\n")
        }
        sb.append("</Track>\n</Lap>\n<Creator xsi:type=\"Device_t\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"><Name>CMF Watch Pro 2</Name></Creator>\n")
        sb.append("</Activity></Activities>\n</TrainingCenterDatabase>\n")

        val f = fileFor(ctx, w)
        f.writeText(sb.toString())
        return f
    }

    fun distanceKm(ctx: Context, w: Workout): Double {
        val gps = Db.get(ctx).gps(w.start, w.end)
        var total = 0.0
        for (i in 1 until gps.size) total += haversine(gps[i - 1].second, gps[i - 1].third, gps[i].second, gps[i].third)
        return total / 1000
    }

    private fun nearest(hr: List<Pair<Long, Int>>, ts: Long): Int? {
        if (hr.isEmpty()) return null
        var lo = 0; var hi = hr.size - 1
        while (lo < hi) { val mid = (lo + hi) / 2; if (hr[mid].first < ts) lo = mid + 1 else hi = mid }
        val best = listOfNotNull(hr.getOrNull(lo), hr.getOrNull(lo - 1)).minBy { kotlin.math.abs(it.first - ts) }
        return if (kotlin.math.abs(best.first - ts) <= 60_000) best.second else null
    }

    private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }
}

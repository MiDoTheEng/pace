package com.midotheeng.pace

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

/** Where a workout happened, for workouts without GPS (phone position when it synced). */
object Places {
    fun save(ctx: Context, start: Long, lat: Double, lon: Double) =
        Prefs(ctx).sp.edit().putString("place_$start", "$lat,$lon").apply()

    fun get(ctx: Context, start: Long): Pair<Double, Double>? =
        Prefs(ctx).sp.getString("place_$start", null)?.split(",")?.let { p ->
            if (p.size == 2) p[0].toDoubleOrNull()?.let { a -> p[1].toDoubleOrNull()?.let { b -> a to b } } else null
        }

    @SuppressLint("MissingPermission")
    fun lastKnown(ctx: Context): Location? {
        if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return lm.getProviders(true).mapNotNull { try { lm.getLastKnownLocation(it) } catch (_: Exception) { null } }.maxByOrNull { it.time }
    }
}

/**
 * Draws a small OpenStreetMap picture of a workout (route, or a pin) once and keeps it as a PNG.
 */
object WorkoutMaps {
    private const val W = 720
    private const val H = 360
    private const val TILE = 256

    fun file(ctx: Context, w: Workout) = File(File(ctx.filesDir, "maps").apply { mkdirs() }, "${w.start}.png")

    /** Returns the cached map, drawing it first if needed. Blocking (network). Null if no place is known. */
    fun get(ctx: Context, w: Workout): File? {
        val f = file(ctx, w)
        if (f.exists()) return f
        val route = if (w.gps) Db.get(ctx).gps(w.start, w.end).map { it.second to it.third } else emptyList()
        val pts = if (route.size >= 2) route else listOfNotNull(Places.get(ctx, w.start) ?: route.firstOrNull())
        if (pts.isEmpty()) return null
        val bmp = render(ctx, pts) ?: return null
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return f
    }

    /** First point of the workout, for opening it in a maps app. */
    fun where(ctx: Context, w: Workout): Pair<Double, Double>? =
        (if (w.gps) Db.get(ctx).gps(w.start, w.end).firstOrNull()?.let { it.second to it.third } else null) ?: Places.get(ctx, w.start)

    private fun px(lon: Double, z: Int) = (lon + 180) / 360 * (TILE shl z)
    private fun py(lat: Double, z: Int): Double {
        val r = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        return (1 - ln(tan(r) + 1 / kotlin.math.cos(r)) / PI) / 2 * (TILE shl z)
    }

    private fun render(ctx: Context, pts: List<Pair<Double, Double>>): Bitmap? {
        val single = pts.size == 1
        var z = 16
        if (!single) {
            for (zz in 17 downTo 3) {
                val xs = pts.map { px(it.second, zz) }; val ys = pts.map { py(it.first, zz) }
                if (xs.max() - xs.min() <= W * 0.8 && ys.max() - ys.min() <= H * 0.75) { z = zz; break }
            }
        } else z = 15
        val xs = pts.map { px(it.second, z) }; val ys = pts.map { py(it.first, z) }
        val cx = (xs.max() + xs.min()) / 2; val cy = (ys.max() + ys.min()) / 2
        val ox = cx - W / 2; val oy = cy - H / 2

        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.rgb(230, 228, 224))
        val max = 1 shl z
        var any = false
        for (tx in floor(ox / TILE).toInt()..floor((ox + W) / TILE).toInt()) {
            for (ty in floor(oy / TILE).toInt()..floor((oy + H) / TILE).toInt()) {
                if (ty < 0 || ty >= max) continue
                val t = tile(ctx, z, ((tx % max) + max) % max, ty) ?: continue
                c.drawBitmap(t, (tx * TILE - ox).toFloat(), (ty * TILE - oy).toFloat(), null)
                any = true
            }
        }
        if (!any) return null // offline: try again later

        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        if (!single) {
            val path = Path()
            pts.forEachIndexed { i, p ->
                val x = (px(p.second, z) - ox).toFloat(); val y = (py(p.first, z) - oy).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            c.drawPath(path, line.apply { color = Color.WHITE; strokeWidth = 14f })
            c.drawPath(path, line.apply { color = Color.rgb(252, 76, 2); strokeWidth = 8f })
            fun mark(p: Pair<Double, Double>, col: Int) {
                val x = (px(p.second, z) - ox).toFloat(); val y = (py(p.first, z) - oy).toFloat()
                c.drawCircle(x, y, 12f, dot.apply { color = Color.WHITE }); c.drawCircle(x, y, 8f, dot.apply { color = col })
            }
            mark(pts.first(), Color.rgb(61, 220, 132)); mark(pts.last(), Color.rgb(215, 25, 33))
        } else {
            val x = (px(pts[0].second, z) - ox).toFloat(); val y = (py(pts[0].first, z) - oy).toFloat()
            c.drawCircle(x, y, 26f, dot.apply { color = Color.argb(70, 215, 25, 33) })
            c.drawCircle(x, y, 13f, dot.apply { color = Color.WHITE })
            c.drawCircle(x, y, 9f, dot.apply { color = Color.rgb(215, 25, 33) })
        }
        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 18f; color = Color.argb(200, 40, 40, 40) }
        val label = "© OpenStreetMap"
        val tw = txt.measureText(label)
        c.drawRect(W - tw - 14, H - 28f, W.toFloat(), H.toFloat(), Paint().apply { color = Color.argb(160, 255, 255, 255) })
        c.drawText(label, W - tw - 7, H - 9f, txt)
        return out
    }

    /** OpenStreetMap tile, cached on disk (OSM tile policy: identify the app, cache, light use only). */
    private fun tile(ctx: Context, z: Int, x: Int, y: Int): Bitmap? {
        val f = File(File(ctx.cacheDir, "tiles").apply { mkdirs() }, "$z-$x-$y.png")
        val bytes = if (f.exists()) f.readBytes() else try {
            val conn = URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection
            conn.setRequestProperty("User-Agent", "Pace/0.1 (CMF watch companion; github.com/MiDoTheEng/pace)")
            conn.connectTimeout = 15_000; conn.readTimeout = 20_000
            try {
                if (conn.responseCode != 200) return null
                conn.inputStream.use { it.readBytes() }.also { f.writeBytes(it) }
            } finally { conn.disconnect() }
        } catch (_: Exception) { return null }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }
}

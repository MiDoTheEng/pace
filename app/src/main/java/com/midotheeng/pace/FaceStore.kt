package com.midotheeng.pace

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A face from the community catalog (fmc.tools, previews via the GitHub mirror when possible). */
data class StoreFace(
    val id: String, val name: String, val downloads: Int, val binUrl: String, val previewUrl: String?,
    val author: String = "", val likes: Int = 0, val created: String = "",
)

enum class StoreSort(val label: String) { POPULAR("Popular"), LIKED("Most liked"), NEWEST("Newest"), CREATOR("Creator A–Z") }

object Catalog {
    private const val API = "https://fmc.tools"
    private const val MIRROR = "https://raw.githubusercontent.com/raunak51299/fmc-backup/main"
    @Volatile private var all: List<StoreFace>? = null

    /** Whole catalog (about a thousand faces), cached on the phone for 12 hours. */
    fun all(ctx: Context, refresh: Boolean = false): List<StoreFace> {
        all?.takeIf { !refresh }?.let { return it }
        val cache = File(ctx.filesDir, "catalog.json")
        if (!refresh && cache.exists() && System.currentTimeMillis() - cache.lastModified() < 12 * 3600_000L) {
            try { return fromJson(JSONArray(cache.readText())).also { all = it } } catch (_: Exception) {}
        }
        val mirror = try { loadMirror() } catch (_: Exception) { emptyList() }
        val previews = mirror.associate { it.id to it.previewUrl }
        val list = try {
            loadLive().map { f -> previews[f.id]?.let { f.copy(previewUrl = it) } ?: f }
        } catch (e: Exception) {
            if (mirror.isEmpty()) { if (cache.exists()) return fromJson(JSONArray(cache.readText())).also { all = it }; throw e }
            mirror
        }
        try { cache.writeText(toJson(list).toString()) } catch (_: Exception) {}
        all = list
        return list
    }

    fun sorted(list: List<StoreFace>, sort: StoreSort, query: String, author: String?): List<StoreFace> {
        val q = query.trim()
        val f = list.filter { (author == null || it.author == author) && (q.isEmpty() || it.name.contains(q, true) || it.author.contains(q, true)) }
        return when (sort) {
            StoreSort.POPULAR -> f.sortedByDescending { it.downloads }
            StoreSort.LIKED -> f.sortedWith(compareByDescending<StoreFace> { it.likes }.thenByDescending { it.downloads })
            StoreSort.NEWEST -> f.sortedByDescending { it.created }
            StoreSort.CREATOR -> f.sortedWith(compareBy<StoreFace> { it.author.ifBlank { "~" }.lowercase() }.thenByDescending { it.downloads })
        }
    }

    private fun loadLive(): List<StoreFace> {
        val out = ArrayList<StoreFace>()
        val fields = enc("id,name,bin,preview,downloads,likes_count,created,expand.owner.name")
        for (page in 1..30) {
            val url = "$API/api/collections/watchfaces/records?filter=${enc("(published = true)")}&sort=-downloads" +
                "&perPage=200&page=$page&skipTotal=1&expand=owner&fields=$fields"
            val text = get(url).toString(Charsets.UTF_8)
            val arr = if (text.trimStart().startsWith("[")) JSONArray(text) else JSONObject(text).getJSONArray("items")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.getString("id")
                out.add(StoreFace(
                    id, o.optString("name").trim().ifBlank { "Face" }, o.optInt("downloads"),
                    "$API/api/files/watchfaces/$id/${enc(o.getString("bin"))}",
                    o.optString("preview").takeIf { it.isNotBlank() }?.let { "$API/api/files/watchfaces/$id/${enc(it)}" },
                    o.optJSONObject("expand")?.optJSONObject("owner")?.optString("name")?.trim().orEmpty(),
                    o.optInt("likes_count"), o.optString("created"),
                ))
            }
            if (arr.length() < 200) break
        }
        if (out.isEmpty()) throw RuntimeException("empty catalog")
        return out
    }

    private fun loadMirror(): List<StoreFace> {
        val faces = JSONObject(get("$MIRROR/manifest.json").toString(Charsets.UTF_8)).getJSONObject("faces")
        return faces.keys().asSequence().map { k ->
            val o = faces.getJSONObject(k)
            StoreFace(
                o.getString("id"), o.optString("name").trim().ifBlank { "Face" }, o.optInt("downloads"),
                "$MIRROR/${path(o.getString("skinsPath"))}", o.optString("previewsPath").takeIf { it.isNotBlank() }?.let { "$MIRROR/${path(it)}" },
                o.optString("author").takeIf { it != "unknown" }.orEmpty(), 0, o.optString("created"),
            )
        }.toList()
    }

    private fun toJson(l: List<StoreFace>) = JSONArray().apply {
        l.forEach { f -> put(JSONObject().put("id", f.id).put("n", f.name).put("d", f.downloads).put("b", f.binUrl)
            .put("p", f.previewUrl ?: "").put("a", f.author).put("l", f.likes).put("c", f.created)) }
    }

    private fun fromJson(a: JSONArray) = (0 until a.length()).map { i ->
        val o = a.getJSONObject(i)
        StoreFace(o.getString("id"), o.getString("n"), o.optInt("d"), o.getString("b"), o.optString("p").ifBlank { null },
            o.optString("a"), o.optInt("l"), o.optString("c"))
    }

    private fun path(p: String) = p.split("/").joinToString("/") { enc(it) }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun get(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "Pace-Android")
        try {
            if (c.responseCode !in 200..299) throw RuntimeException("HTTP ${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }
}

/** Small image cache for previews (memory + disk). */
object Thumbs {
    private val mem = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    suspend fun load(ctx: Context, url: String, sample: Int): Bitmap? = withContext(Dispatchers.IO) {
        mem.get("$sample|$url")?.let { return@withContext it }
        try {
            val f = File(File(ctx.cacheDir, "thumbs").apply { mkdirs() }, url.hashCode().toUInt().toString() + ".img")
            val bytes = if (f.exists()) f.readBytes() else Catalog.get(url).also { f.writeBytes(it) }
            decode(bytes, sample)?.also { mem.put("$sample|$url", it) }
        } catch (_: Exception) { null }
    }

    suspend fun file(f: File, sample: Int): Bitmap? = withContext(Dispatchers.IO) {
        mem.get("$sample|${f.path}${f.lastModified()}") ?: try {
            decode(f.readBytes(), sample)?.also { mem.put("$sample|${f.path}${f.lastModified()}", it) }
        } catch (_: Exception) { null }
    }

    private fun decode(b: ByteArray, sample: Int) =
        BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

@Composable
fun FaceImage(url: String?, file: File?, size: Dp, sample: Int, fallback: String) {
    val ctx = LocalContext.current
    var bmp by remember(url, file) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url, file) {
        bmp = when {
            file != null && file.exists() -> Thumbs.file(file, sample)
            url != null -> Thumbs.load(ctx, url, sample)
            else -> null
        }
    }
    Box(Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(fallback.take(2).uppercase(), fontFamily = FontFamily.Monospace, fontSize = (size.value / 3.5f).sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FaceStoreDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by Live.face.collectAsState()
    val prefs = remember { Prefs(ctx) }
    var all by remember { mutableStateOf<List<StoreFace>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(StoreSort.POPULAR) }
    var author by remember { mutableStateOf<String?>(null) }
    var chosen by remember { mutableStateOf<StoreFace?>(null) }
    var installing by remember { mutableStateOf(false) }
    var autoAod by remember { mutableStateOf(prefs.sp.getBoolean("auto_aod", true)) }

    LaunchedEffect(Unit) {
        val got = withContext(Dispatchers.IO) { try { Catalog.all(ctx) } catch (e: Exception) { null } }
        if (got == null) error = "Couldn't load faces. Check your internet connection." else all = got
    }
    val shown = remember(all, sort, query, author) { all?.let { Catalog.sorted(it, sort, query, author) } ?: emptyList() }

    val pickFile = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) ctx.startService(Intent(ctx, WatchService::class.java).setAction(WatchService.ACTION_FACE).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("FACE STORE", fontFamily = FontFamily.Monospace, fontSize = 26.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { pickFile.launch(arrayOf("*/*")) }) { Text("From file") }
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Search faces or creators") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(StoreSort.entries.size) { i ->
                        val s = StoreSort.entries[i]
                        FilterChip(selected = sort == s, onClick = { sort = s }, label = { Text(s.label) })
                    }
                }
                author?.let { a ->
                    InputChip(selected = true, onClick = { author = null }, label = { Text("By $a  ✕") })
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("Add an always-on screen to faces that don't have one", fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Switch(autoAod, { autoAod = it; prefs.sp.edit().putBoolean("auto_aod", it).apply() })
                }
                status?.let { Text(it, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp)) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp)) }
                Spacer(Modifier.height(8.dp))
                if (all == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                LazyVerticalGrid(GridCells.Fixed(3), modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(shown, key = { it.id }) { f ->
                        Column(Modifier.clickable { chosen = f }, horizontalAlignment = Alignment.CenterHorizontally) {
                            FaceImage(f.previewUrl, null, 96.dp, 4, f.name)
                            Spacer(Modifier.height(4.dp))
                            Text(f.name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                            Text(
                                if (f.author.isNotBlank()) f.author else "↓ ${f.downloads}",
                                fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }

    chosen?.let { f ->
        // Fetch the face file right away so we can say what its always-on screen looks like.
        var bin by remember(f.id) { mutableStateOf<ByteArray?>(null) }
        var binFailed by remember(f.id) { mutableStateOf(false) }
        LaunchedEffect(f.id) {
            bin = withContext(Dispatchers.IO) { try { Catalog.get(f.binUrl) } catch (_: Exception) { null } }
            binFailed = bin == null
        }
        AlertDialog(
            onDismissRequest = { if (!installing) chosen = null },
            title = { Text(f.name) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    FaceImage(f.previewUrl, null, 220.dp, 1, f.name)
                    Spacer(Modifier.height(8.dp))
                    if (f.author.isNotBlank()) {
                        TextButton(onClick = { author = f.author; sort = StoreSort.POPULAR; query = ""; chosen = null }) { Text("by ${f.author} · more from them ›") }
                    }
                    Text("${f.downloads} downloads" + if (f.likes > 0) " · ${f.likes} likes" else "", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    val b = bin
                    val st = remember(b) { b?.let { Aod.state(it) } }
                    val canMake = remember(b) { b != null && Aod.state(b) != AodState.CLOCK && Aod.make(b) != null }
                    Text(
                        when {
                            st == AodState.CLOCK -> "Always-on display: included ✓"
                            st != null && canMake && autoAod -> "Always-on display: Pace will make one from this face ✓"
                            st == AodState.EMPTY -> "Always-on display: the face has an empty one (black screen)"
                            st == AodState.NONE -> "Always-on display: not included"
                            binFailed -> "Couldn't check the always-on display"
                            else -> "Checking always-on display…"
                        },
                        fontSize = 13.sp, textAlign = TextAlign.Center,
                    )
                    if (f.name.contains("3 pro", true)) Text("Made for the Watch 3 Pro — may not fit perfectly.", fontSize = 12.sp)
                }
            },
            confirmButton = {
                Button(enabled = !installing, onClick = {
                    installing = true
                    val fetched = bin
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            try {
                                val data = fetched ?: Catalog.get(f.binUrl)
                                val prev = f.previewUrl?.let { try { Catalog.get(it) } catch (_: Exception) { null } }
                                FaceFile.name(data)?.let { FaceLibrary.save(ctx, f.name, data, prev) }
                            } catch (_: Exception) { null }
                        }
                        installing = false
                        if (saved == null) Live.faceStatus = "Couldn't download “${f.name}”, or it isn't a Watch Pro 2 face."
                        else {
                            ctx.startService(Intent(ctx, WatchService::class.java).setAction(WatchService.ACTION_FACE)
                                .setData(Uri.fromFile(saved)).putExtra(WatchService.EXTRA_LABEL, FaceLibrary.nameOf(saved)))
                            chosen = null
                        }
                    }
                }) { Text(if (installing) "Downloading…" else "Put on my watch") }
            },
            dismissButton = { TextButton(onClick = { chosen = null }, enabled = !installing) { Text("Cancel") } },
        )
    }
}

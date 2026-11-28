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

/** A face from the community catalog (fmc.tools, mirrored on GitHub). */
data class StoreFace(val id: String, val name: String, val downloads: Int, val binUrl: String, val previewUrl: String?)

object Catalog {
    private const val API = "https://fmc.tools"
    private const val MIRROR = "https://raw.githubusercontent.com/raunak51299/fmc-backup/main"
    private var mirror: List<StoreFace>? = null

    /**
     * One page of faces, most popular first. Uses the GitHub mirror first (fast CDN),
     * and the fmc.tools site if the mirror can't be reached.
     */
    fun page(page: Int, query: String, perPage: Int = 60): List<StoreFace> {
        val all = mirror ?: try { loadMirror().also { mirror = it } } catch (e: Exception) { null }
        if (all != null) return all.filter { query.isBlank() || it.name.contains(query.trim(), true) }.drop((page - 1) * perPage).take(perPage)
        val q = query.trim().replace("'", "")
        val filter = if (q.isEmpty()) "(published = true)" else "(published = true && name ~ '$q')"
        val url = "$API/api/collections/watchfaces/records?filter=${enc(filter)}&sort=-downloads&perPage=$perPage&page=$page&skipTotal=1"
        val text = get(url).toString(Charsets.UTF_8)
        val arr = if (text.trimStart().startsWith("[")) JSONArray(text) else JSONObject(text).getJSONArray("items")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val id = o.getString("id")
            StoreFace(
                id, o.optString("name").trim().ifBlank { "Face" }, o.optInt("downloads"),
                "$API/api/files/watchfaces/$id/${enc(o.getString("bin"))}",
                o.optString("preview").takeIf { it.isNotBlank() }?.let { "$API/api/files/watchfaces/$id/${enc(it)}" },
            )
        }
    }

    private fun loadMirror(): List<StoreFace> {
        val faces = JSONObject(get("$MIRROR/manifest.json").toString(Charsets.UTF_8)).getJSONObject("faces")
        return faces.keys().asSequence().map { k ->
            val o = faces.getJSONObject(k)
            StoreFace(
                o.getString("id"), o.optString("name").trim().ifBlank { "Face" }, o.optInt("downloads"),
                "$MIRROR/${path(o.getString("skinsPath"))}", o.optString("previewsPath").takeIf { it.isNotBlank() }?.let { "$MIRROR/${path(it)}" },
            )
        }.sortedByDescending { it.downloads }.toList()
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

@Composable
fun FaceStoreDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by Live.face.collectAsState()
    var query by remember { mutableStateOf("") }
    val faces = remember { mutableStateListOf<StoreFace>() }
    var page by remember { mutableIntStateOf(1) }
    var loading by remember { mutableStateOf(false) }
    var end by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var chosen by remember { mutableStateOf<StoreFace?>(null) }
    var installing by remember { mutableStateOf(false) }
    val grid = rememberLazyGridState()

    fun loadMore(reset: Boolean = false) {
        if (loading || (end && !reset)) return
        if (reset) { faces.clear(); page = 1; end = false }
        loading = true; error = null
        val p = page
        scope.launch {
            val got = withContext(Dispatchers.IO) { try { Catalog.page(p, query) } catch (e: Exception) { null } }
            if (got == null) error = "Couldn't load faces. Check your internet connection."
            else { faces.addAll(got.filter { f -> faces.none { it.id == f.id } }); if (got.isEmpty()) end = true; page = p + 1 }
            loading = false
        }
    }
    LaunchedEffect(Unit) { loadMore(true) }
    LaunchedEffect(query) { kotlinx.coroutines.delay(400); loadMore(true) }
    val nearEnd by remember { derivedStateOf { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= faces.size - 9 } }
    LaunchedEffect(nearEnd, faces.size) { if (nearEnd && faces.isNotEmpty()) loadMore() }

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
                Text("Community faces for the CMF Watch Pro 2 from fmc.tools. Tap one to put it on your watch.",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Search faces") }, modifier = Modifier.fillMaxWidth())
                status?.let { Text(it, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp)) }
                Spacer(Modifier.height(8.dp))
                LazyVerticalGrid(GridCells.Fixed(3), state = grid, modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(faces, key = { it.id }) { f ->
                        Column(Modifier.clickable { chosen = f }, horizontalAlignment = Alignment.CenterHorizontally) {
                            FaceImage(f.previewUrl, null, 96.dp, 4, f.name)
                            Spacer(Modifier.height(4.dp))
                            Text(f.name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                            Text("↓ ${f.downloads}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }

    chosen?.let { f ->
        // Fetch the face file right away so we can say whether it has an always-on screen.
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
                    Text("${f.downloads} downloads", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    val b = bin
                    Text(
                        when {
                            b != null && FaceFile.hasAod(b) -> "Always-on display: included ✓"
                            b != null -> "Always-on display: not included"
                            binFailed -> "Couldn't check always-on display"
                            else -> "Checking always-on display…"
                        },
                        fontSize = 13.sp,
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

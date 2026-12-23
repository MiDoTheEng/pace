package com.midotheeng.pace

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Colours follow the phone's own theme (Material You wallpaper colours, light/dark mode).
private val Bg: Color @Composable get() = MaterialTheme.colorScheme.background
private val Card: Color @Composable get() = MaterialTheme.colorScheme.surfaceContainer
private val Line: Color @Composable get() = MaterialTheme.colorScheme.surfaceContainerHighest
private val Fg: Color @Composable get() = MaterialTheme.colorScheme.onSurface
private val Dim: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
private val Red: Color @Composable get() = MaterialTheme.colorScheme.primary
private val Danger: Color @Composable get() = MaterialTheme.colorScheme.error
private val Green = Color(0xFF3DDC84)
private val StravaOrange = Color(0xFFFC4C02)
private val Mono = FontFamily.Monospace

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val scheme = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(this)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = scheme) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Opening the app double-checks the link, so "Connected" is never a stale claim.
        WatchService.instance?.checkLink()
        val p = Prefs(this)
        if (p.address != null) {
            WatchService.start(this, if (System.currentTimeMillis() - p.lastSync > 5 * 60_000) WatchService.ACTION_SYNC else null)
        }
        Live.bump()
    }
}

@Composable
private fun App() {
    val ctx = LocalContext.current
    val tick by Live.tick.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var scanning by remember { mutableStateOf(false) }
    // Kept outside the refresh below, so updates never jump the page back to the top.
    val todayScroll = rememberScrollState()
    val workoutsScroll = androidx.compose.foundation.lazy.rememberLazyListState()
    var faceStore by remember { mutableStateOf(false) }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { Live.bump() }
    LaunchedEffect(Unit) { perms.launch(neededPermissions(ctx).toTypedArray()) }

    Scaffold(
        containerColor = Bg,
        bottomBar = {
            NavigationBar(containerColor = Card) {
                listOf("Today", "Workouts", "Settings").forEachIndexed { i, label ->
                    NavigationBarItem(
                        selected = tab == i, onClick = { tab = i },
                        icon = { Box(Modifier.size(8.dp).clip(CircleShape).background(if (tab == i) Red else Dim)) },
                        label = { Text(label.uppercase(), fontFamily = Mono, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(indicatorColor = Card, selectedTextColor = Fg, unselectedTextColor = Dim),
                    )
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> key(tick) { TodayTab(todayScroll, onScan = { scanning = true }, onStore = { faceStore = true }) }
                1 -> key(tick) { WorkoutsTab(workoutsScroll) }
                else -> SettingsTab(tick)
            }
        }
    }
    if (scanning) ScanDialog { scanning = false }
    if (faceStore) FaceStoreDialog { faceStore = false; Live.bump() }
    FullWatchDialog()
}

/** The watch is full: ask which face to delete for the new one. */
@Composable
private fun FullWatchDialog() {
    val ctx = LocalContext.current
    val pending by Live.full.collectAsState()
    val name = pending ?: return
    val prefs = remember { Prefs(ctx) }
    val dials = WatchDials.list(prefs)
    var pick by remember(name) { mutableStateOf<WatchDial?>(null) }
    fun send(id: Long) = ctx.startService(Intent(ctx, WatchService::class.java).setAction(WatchService.ACTION_FACE_REPLACE).putExtra(WatchService.EXTRA_ID, id))
    AlertDialog(
        onDismissRequest = { send(0L) },
        title = { Text("Your watch is full") },
        text = {
            Column {
                Text("Pick a face to delete so “$name” can go on.", fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(dials, key = { it.id }) { d ->
                        val lib = FaceLibrary.list(ctx).firstOrNull { FaceLibrary.nameOf(it) == FaceLibrary.safe(d.name) }
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .background(if (pick?.id == d.id) Red.copy(alpha = .18f) else Color.Transparent)
                                .clickable { pick = d }.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FaceImage(null, lib?.let { FaceLibrary.preview(it) }, 40.dp, 8, d.name)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(d.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (d.builtIn) "Came with the watch" else if (d.fromPace) "Added by Pace" else "Added by Nothing X", fontSize = 11.sp, color = Dim)
                            }
                            RadioButton(selected = pick?.id == d.id, onClick = { pick = d })
                        }
                    }
                }
                if (dials.isEmpty()) Text("The watch didn't list its faces. Reconnect the watch and try again.", color = Dim, fontSize = 13.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = pick != null, onClick = { pick?.let { send(it.id) } }) { Text("Delete & install", color = Danger) }
        },
        dismissButton = { TextButton(onClick = { send(0L) }) { Text("Cancel") } },
    )
}

// ---------------- Today ----------------

@Composable
private fun TodayTab(scroll: androidx.compose.foundation.ScrollState, onScan: () -> Unit, onStore: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val db = remember { Db.get(ctx) }

    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Header("PACE")

        Live.message?.let { Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.errorContainer).padding(14.dp)) { Text(it, color = MaterialTheme.colorScheme.onErrorContainer) } }

        SetupChecklist()

        if (prefs.address == null) {
            Panel {
                Text("No watch paired yet", color = Fg, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Spacer(Modifier.height(6.dp))
                Text("1. In Nothing X: My devices → Device settings → Unbind device.\n2. Turn off or uninstall Nothing X so it doesn't grab the watch.\n3. Keep the watch close and tap Find watch.", color = Dim, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                PillButton("FIND WATCH", Red) { onScan() }
            }
        } else {
            WatchCard(prefs)
            val today = db.today()
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Stat("STEPS", "%,d".format(today[0]), Modifier.weight(1f))
                Stat("KM", "%.2f".format(today[1] / 1000.0), Modifier.weight(1f))
                Stat("KCAL", "${today[2]}", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Stat("HEART", db.latest("hr")?.second?.toString() ?: "—", Modifier.weight(1f), db.latest("hr")?.first)
                Stat("SPO2 %", db.latest("spo2")?.second?.toString() ?: "—", Modifier.weight(1f), db.latest("spo2")?.first)
                Stat("STRESS", db.latest("stress")?.second?.toString() ?: "—", Modifier.weight(1f), db.latest("stress")?.first)
            }
            FaceGallery(prefs, onStore)
        }
    }
}

@Composable
private fun WatchCard(prefs: Prefs) {
    val ctx = LocalContext.current
    val (label, color) = when (Live.state) {
        LinkState.READY -> (if (Live.syncing) "SYNCING" else "CONNECTED") to Green
        LinkState.AUTHENTICATING -> "PAIRING" to Color(0xFFFFC107)
        LinkState.CONNECTING -> "SEARCHING" to Color(0xFFFFC107)
        LinkState.OFF -> "DISCONNECTED" to Danger
    }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(prefs.watchName ?: "CMF Watch Pro 2", color = Fg, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(color))
                    Spacer(Modifier.width(6.dp))
                    Text(label, color = color, fontFamily = Mono, fontSize = 12.sp)
                }
            }
            if (prefs.battery >= 0) Text("${prefs.battery}%" + if (prefs.charging) " ⚡" else "", color = Fg, fontFamily = Mono, fontSize = 28.sp)
        }
        Spacer(Modifier.height(8.dp))
        val last = if (prefs.lastSync == 0L) "never" else DateUtils.getRelativeTimeSpanString(prefs.lastSync).toString()
        Text("Last sync: $last" + (prefs.firmware?.let { " · fw $it" } ?: ""), color = Dim, fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton("SYNC NOW", Red, Modifier.weight(1f)) { WatchService.start(ctx, WatchService.ACTION_SYNC) }
            PillButton("FIND WATCH", Line, Modifier.weight(1f)) { WatchService.start(ctx, WatchService.ACTION_FIND) }
        }
    }
}

@Composable
private fun SetupChecklist() {
    val ctx = LocalContext.current
    val items = buildList {
        if (neededPermissions(ctx).any { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED && it != Manifest.permission.ACCESS_FINE_LOCATION && it != Manifest.permission.ACCESS_COARSE_LOCATION })
            add("Allow Bluetooth & notifications" to { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))) })
        if (!NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName))
            add("Give Pace notification access (needed to send notifications to the watch)" to {
                ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            })
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(ctx.packageName))
            add("Let Pace run in the background (stops Nothing OS from killing the connection)" to {
                @SuppressLint("BatteryLife")
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                ctx.startActivity(i)
            })
    }
    if (items.isEmpty()) return
    Panel {
        Text("FINISH SETUP", color = Red, fontFamily = Mono, fontSize = 12.sp)
        items.forEach { (text, action) ->
            Row(Modifier.fillMaxWidth().clickable { action() }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(Red))
                Spacer(Modifier.width(10.dp))
                Text(text, color = Fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text("›", color = Dim, fontSize = 20.sp)
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun ScanDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val found = remember { mutableStateMapOf<String, String>() }
    DisposableEffect(Unit) {
        val scanner = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: try { result.device.name } catch (_: Exception) { null } ?: return
                val uuids = result.scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
                if (Uuids.SERVICE_CMD in uuids || name.contains("CMF", true) || name.contains("Watch Pro", true)) found[result.device.address] = name
            }
        }
        try {
            scanner?.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        } catch (e: Exception) {
            Toast.makeText(ctx, "Can't scan: allow Bluetooth permission and turn Bluetooth on", Toast.LENGTH_LONG).show()
        }
        onDispose { try { scanner?.stopScan(cb) } catch (_: Exception) {} }
    }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Card,
        title = { Text("Looking for your watch…", color = Fg) },
        text = {
            Column {
                if (found.isEmpty()) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Red, trackColor = Line)
                    Spacer(Modifier.height(10.dp))
                    Text("Wake the watch screen and keep it next to the phone.", color = Dim)
                }
                found.forEach { (addr, name) ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable {
                        val p = Prefs(ctx)
                        p.address = addr; p.watchName = name; p.authKey = null; p.battery = -1; p.firmware = null
                        Live.message = null
                        WatchService.start(ctx, WatchService.ACTION_REPAIR)
                        onDismiss()
                    }.padding(12.dp)) {
                        Column { Text(name, color = Fg, fontWeight = FontWeight.Bold); Text(addr, color = Dim, fontFamily = Mono, fontSize = 12.sp) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Dim) } },
    )
}

// ---------------- Workouts ----------------

@Composable
private fun WorkoutsTab(listState: androidx.compose.foundation.lazy.LazyListState) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val list = remember { Db.get(ctx).workouts() }
    val fmt = remember { SimpleDateFormat("EEE d MMM · HH:mm", Locale.getDefault()) }
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Header("WORKOUTS") }
        val unsent = list.filter { it.status == "ready" || it.status == "failed" }
        if (!prefs.stravaConnected && unsent.isNotEmpty()) item {
            PillButton("SEND ${minOf(unsent.size, 25)} TO STRAVA", StravaOrange, Modifier.fillMaxWidth()) {
                StravaWebActivity.open(ctx, unsent.take(25).map { it.start })
            }
        }
        if (list.isEmpty()) item {
            Panel { Text("No workouts yet. Record one on the watch, then tap Sync now.", color = Dim) }
        }
        items(list, key = { it.start }) { w ->
            val hr = remember(w.start) { Db.get(ctx).metrics("hr", w.start, w.end).map { it.second }.filter { it > 0 } }
            val km = remember(w.start) { if (w.gps) Tcx.distanceKm(ctx, w) else 0.0 }
            Panel {
                WorkoutMap(w)
                Text(w.name, color = Fg, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Text(fmt.format(Date(w.start)), color = Dim, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Mini("TIME", DateUtils.formatElapsedTime(w.duration.toLong()))
                    if (km > 0) Mini("KM", "%.2f".format(km))
                    if (hr.isNotEmpty()) Mini("AVG HR", hr.average().toInt().toString())
                    if (hr.isNotEmpty()) Mini("MAX HR", hr.max().toString())
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (w.status) {
                        "uploaded" -> PillButton("OPEN IN STRAVA", StravaOrange) {
                            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.strava.com/activities/${w.stravaId}")))
                        }
                        "uploading", "queued" -> Text("Uploading to Strava…", color = StravaOrange, fontSize = 14.sp)
                        "sent" -> Text("Sent to Strava ✓", color = StravaOrange, fontSize = 14.sp)
                        else -> if (prefs.stravaConnected) PillButton(if (w.status == "failed") "RETRY UPLOAD" else "UPLOAD TO STRAVA", StravaOrange) {
                            Uploader.upload(ctx, w.start) { Live.bump() }
                        } else PillButton("SEND TO STRAVA", StravaOrange) { StravaWebActivity.open(ctx, listOf(w.start)) }
                    }
                    PillButton("SHARE FILE", Line) { share(ctx, w) }
                }
                if (w.status == "failed" && w.error != null) {
                    Spacer(Modifier.height(6.dp)); Text(w.error, color = Danger, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun OnWatchList(prefs: Prefs) {
    val ctx = LocalContext.current
    val dials = WatchDials.list(prefs)
    var confirm by remember { mutableStateOf<WatchDial?>(null) }
    Spacer(Modifier.height(14.dp))
    Text("ON YOUR WATCH  ·  tap one to use it", color = Red, fontFamily = Mono, fontSize = 11.sp)
    if (dials.isEmpty()) {
        Text("The list appears after the watch connects.", color = Dim, fontSize = 13.sp)
    }
    val current = prefs.sp.getString("current_face", null)
    dials.forEach { d ->
        val lib = FaceLibrary.list(ctx).firstOrNull { FaceLibrary.nameOf(it) == FaceLibrary.safe(d.name) }
        val inUse = lib != null && FaceLibrary.nameOf(lib) == current
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(if (inUse) Red.copy(alpha = .14f) else Color.Transparent)
                .clickable {
                    if (lib != null) {
                        // The watch switches to a face when it finishes receiving it, so re-send our copy.
                        ctx.startService(Intent(ctx, WatchService::class.java).setAction(WatchService.ACTION_FACE)
                            .setData(Uri.fromFile(lib)).putExtra(WatchService.EXTRA_LABEL, FaceLibrary.nameOf(lib)))
                    } else {
                        Live.faceStatus = "Pace can't switch to “${d.name}” from the phone (it doesn't have that face's file). " +
                            "On the watch: long-press the face, then swipe to it."
                    }
                }
                .padding(vertical = 4.dp, horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FaceImage(null, lib?.let { FaceLibrary.preview(it) }, 36.dp, 8, d.name)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(d.name + if (inUse) "  · IN USE" else "", color = if (inUse) Red else Fg, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val aod = lib?.let { FaceLibrary.aod(it) }
                Text(
                    (if (d.builtIn) "Came with the watch" else if (d.fromPace) "Added by Pace" else "Added by Nothing X") +
                        when (aod) { AodState.CLOCK -> " · AOD ✓"; AodState.EMPTY -> " · AOD empty"; AodState.NONE -> " · no AOD"; null -> "" },
                    color = Dim, fontSize = 11.sp,
                )
            }
            if (!d.builtIn) TextButton(onClick = { confirm = d }) { Text("Delete", color = Danger) }
        }
    }
    confirm?.let { d ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Delete “${d.name}” from the watch?") },
            text = {
                Text(
                    if (d.builtIn) "This face came with the watch. Nobody has tested removing built-in faces yet: the watch may refuse, and if it does remove it, only a watch reset may bring it back."
                    else "It's removed from the watch. If it came from the Face Store you can put it back any time."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    ctx.startService(Intent(ctx, WatchService::class.java).setAction(WatchService.ACTION_FACE_DELETE)
                        .putExtra(WatchService.EXTRA_ID, d.id).putExtra(WatchService.EXTRA_LABEL, d.name))
                    confirm = null
                }) { Text("Delete", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun FaceStatusLine() {
    val s by Live.face.collectAsState()
    s?.let { Spacer(Modifier.height(8.dp)); Text(it, color = Fg, fontSize = 13.sp) }
}

@Composable
private fun WorkoutMap(w: Workout) {
    val ctx = LocalContext.current
    var bmp by remember(w.start) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(w.start) {
        bmp = withContext(Dispatchers.IO) {
            try { WorkoutMaps.get(ctx, w)?.let { android.graphics.BitmapFactory.decodeFile(it.path) } } catch (_: Exception) { null }
        }
    }
    val b = bmp ?: return
    androidx.compose.foundation.Image(
        b.asImageBitmap(), "Map of ${w.name}",
        Modifier.fillMaxWidth().aspectRatio(2f).clip(RoundedCornerShape(14.dp)).clickable {
            WorkoutMaps.where(ctx, w)?.let { (lat, lon) ->
                try {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lon?q=$lat,$lon(${Uri.encode(w.name)})")))
                } catch (_: Exception) {}
            }
        },
        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
    )
    Spacer(Modifier.height(10.dp))
}

private fun share(ctx: Context, w: Workout) {
    val f = Tcx.write(ctx, w)
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
    val i = Intent(Intent.ACTION_SEND).setType("application/vnd.garmin.tcx+xml").putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    ctx.startActivity(Intent.createChooser(i, "Share workout"))
}

// ---------------- Settings ----------------

@Composable
private fun SettingsTab(tick: Long) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    var showApps by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Header("SETTINGS")
        key(tick) { StravaPanel(prefs) }

        Panel {
            Section("NOTIFICATIONS")
            Toggle("Send notifications to the watch", prefs.notifEnabled) { prefs.notifEnabled = it }
            Toggle("Incoming calls", prefs.forwardCalls) { prefs.forwardCalls = it }
            Toggle("Only when the phone screen is off", prefs.notifOnlyScreenOff) { prefs.notifOnlyScreenOff = it }
            Toggle("All apps", prefs.notifAllApps) { prefs.notifAllApps = it }
            if (!prefs.notifAllApps) {
                Spacer(Modifier.height(6.dp))
                PillButton("CHOOSE APPS (${prefs.notifApps.size})", Line) { showApps = true }
            }
        }

        Panel {
            Section("HEALTH MONITORING ON THE WATCH")
            Toggle("All-day heart rate", prefs.hrAllDay) { prefs.hrAllDay = it; WatchService.start(ctx, WatchService.ACTION_HEALTH) }
            Toggle("All-day SpO2", prefs.spo2AllDay) { prefs.spo2AllDay = it; WatchService.start(ctx, WatchService.ACTION_HEALTH) }
            Toggle("Stress", prefs.stressAllDay) { prefs.stressAllDay = it; WatchService.start(ctx, WatchService.ACTION_HEALTH) }
        }

        Panel {
            Section("ALWAYS-ON DISPLAY")
            Text(
                "For faces installed by an app, the watch shows its own always-on design instead of the face's, " +
                    "and no one has found a way to change that yet. Pace sends every face exactly as its creator made it. " +
                    "Turn always-on display on or off in the watch's own settings.",
                color = Dim, fontSize = 12.sp,
            )
        }

        Panel {
            Section("MUSIC")
            Toggle("Show & control music from the watch", prefs.musicControl) { prefs.musicControl = it }
        }

        Panel {
            Section("WATCH")
            Toggle("12-hour clock (AM/PM)", prefs.clock12) { prefs.clock12 = it; WatchService.start(ctx, WatchService.ACTION_TIME) }
            Spacer(Modifier.height(6.dp))
            Text(prefs.address?.let { "${prefs.watchName ?: "Watch"} · $it" } ?: "No watch paired", color = Dim, fontSize = 13.sp)
            if (prefs.address != null) {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton("RE-PAIR", Line) { prefs.authKey = null; WatchService.start(ctx, WatchService.ACTION_REPAIR) }
                    PillButton("FORGET", Line) {
                        ctx.startService(Intent(ctx, WatchService::class.java).setAction(WatchService.ACTION_STOP))
                        prefs.address = null; prefs.authKey = null; prefs.watchName = null; Live.bump()
                    }
                }
            }
        }

        if (prefs.address != null) Panel {
            Section("PHONE LINK (CALLS & BATTERY WIDGET)")
            PhoneLink(prefs)
        }

        Text(
            "Pace is free software (AGPL-3.0). The watch protocol comes from the Gadgetbridge project.",
            color = Dim, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
    if (showApps) AppPicker(prefs) { showApps = false; Live.bump() }
}

private fun isWatchName(n: String?, prefs: Prefs) =
    n != null && (n.contains("CMF", true) || n.contains("Watch Pro", true) || (prefs.watchName != null && n.equals(prefs.watchName, true)))

@android.annotation.SuppressLint("MissingPermission")
private fun linkedWatch(ctx: Context, prefs: Prefs): String? = try {
    (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bondedDevices
        ?.firstOrNull { isWatchName(it.name, prefs) }?.name
} catch (_: SecurityException) { null }

/** Classic Bluetooth bond with the watch, so Android lists it as a device (calls, battery widget). */
@android.annotation.SuppressLint("MissingPermission")
@Composable
private fun PhoneLink(prefs: Prefs) {
    val ctx = LocalContext.current
    var linked by remember { mutableStateOf(linkedWatch(ctx, prefs)) }
    var searching by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val adapter = remember { (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter }

    if (searching) DisposableEffect(Unit) {
        var asked = false
        val rx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    android.bluetooth.BluetoothDevice.ACTION_FOUND -> {
                        val d: android.bluetooth.BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33)
                            i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, android.bluetooth.BluetoothDevice::class.java)
                        else @Suppress("DEPRECATION") i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                        if (!asked && d != null && d.type != android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE && isWatchName(d.name, prefs)) {
                            asked = true
                            try { adapter?.cancelDiscovery() } catch (_: SecurityException) {}
                            note = "Accept the pairing on the phone and the watch"
                            d.createBond()
                        }
                    }
                    android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        linked = linkedWatch(ctx, prefs)
                        if (linked != null) { searching = false; note = null }
                    }
                    android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> if (!asked) {
                        searching = false
                        note = "Watch not found. Wake the watch screen, keep it close and try again."
                    }
                }
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction(android.bluetooth.BluetoothDevice.ACTION_FOUND)
            addAction(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        androidx.core.content.ContextCompat.registerReceiver(ctx, rx, f, androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        try { adapter?.startDiscovery() } catch (_: SecurityException) { searching = false }
        onDispose {
            try { adapter?.cancelDiscovery() } catch (_: SecurityException) {}
            ctx.unregisterReceiver(rx)
        }
    }

    Text(
        when {
            linked != null -> "Linked as \"$linked\". The watch shows in the phone's Bluetooth devices and battery widget."
            searching -> note ?: "Looking for the watch… wake its screen."
            else -> note ?: "Not linked. Link it so the phone lists the watch (calls and battery widget)."
        },
        color = Dim, fontSize = 13.sp,
    )
    if (linked == null && !searching) {
        Spacer(Modifier.height(10.dp))
        PillButton("LINK TO PHONE", Line) { note = null; searching = true }
    }
}

@Composable
private fun FaceGallery(prefs: Prefs, onStore: () -> Unit) {
    val ctx = LocalContext.current
    var faces by remember { mutableStateOf(FaceLibrary.list(ctx)) }
    var confirmDelete by remember { mutableStateOf<java.io.File?>(null) }
    val current = prefs.sp.getString("current_face", null)
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            ctx.startService(Intent(ctx, WatchService::class.java).setAction(WatchService.ACTION_FACE).setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }
    Panel {
        Section("WATCH FACES")
        PillButton("GET FACES", Red, Modifier.fillMaxWidth()) { onStore() }
        Spacer(Modifier.height(10.dp))
        if (faces.isEmpty()) {
            Text("Get faces from the Face Store. They're kept here so you can switch with one tap.", color = Dim, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
        }
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(faces, key = { it.name }) { f ->
                val name = FaceLibrary.nameOf(f)
                val active = name == current
                Column(
                    Modifier.width(104.dp).clip(RoundedCornerShape(18.dp))
                        .background(if (active) Red.copy(alpha = .18f) else Line)
                        .androidx_combinedClick(
                            onClick = {
                                ctx.startService(Intent(ctx, WatchService::class.java).setAction(WatchService.ACTION_FACE).setData(Uri.fromFile(f))
                                    .putExtra(WatchService.EXTRA_LABEL, name))
                            },
                            onLongClick = { confirmDelete = f },
                        )
                        .padding(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    FaceImage(null, FaceLibrary.preview(f), 64.dp, 4, name)
                    Spacer(Modifier.height(6.dp))
                    Text(name, color = Fg, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(if (active) "ON WATCH" else "TAP TO USE", color = if (active) Red else Dim, fontFamily = Mono, fontSize = 9.sp)
                    if (FaceLibrary.aod(f) == AodState.CLOCK) Text("AOD ✓", color = Green, fontFamily = Mono, fontSize = 9.sp)
                }
            }
        }
        FaceStatusLine()
        OnWatchList(prefs)
        if (faces.isNotEmpty()) Text("Long-press a face to remove it.", color = Dim, fontSize = 11.sp)
    }
    confirmDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Remove “${FaceLibrary.nameOf(f)}” from Pace?") },
            text = { Text("This only removes it from the gallery. It stays on the watch until you pick another face.") },
            confirmButton = { TextButton(onClick = { f.delete(); FaceLibrary.preview(f).delete(); faces = FaceLibrary.list(ctx); confirmDelete = null }) { Text("Remove", color = Danger) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun Modifier.androidx_combinedClick(onClick: () -> Unit, onLongClick: () -> Unit) =
    this.combinedClickable(onClick = onClick, onLongClick = onLongClick)

@Composable
private fun StravaPanel(prefs: Prefs) {
    val ctx = LocalContext.current
    var id by remember { mutableStateOf(prefs.stravaClientId ?: "") }
    var secret by remember { mutableStateOf(prefs.stravaSecret ?: "") }
    var showApi by remember { mutableStateOf(prefs.stravaConnected) }
    val webLogin = prefs.sp.getBoolean("strava_web_login", false)
    Panel {
        Section("STRAVA")
        if (prefs.stravaConnected) {
            Text("Automatic upload on" + (prefs.stravaAthlete?.let { " · $it" } ?: ""), color = StravaOrange, fontWeight = FontWeight.Bold)
            Toggle("Upload new workouts automatically", prefs.autoUpload) { prefs.autoUpload = it }
            Spacer(Modifier.height(6.dp))
            PillButton("DISCONNECT API", Line) { Strava(ctx).logout(); Live.bump() }
            return@Panel
        }
        Text(
            "Free mode: after each sync you get a notification. Tap it and Pace opens Strava's upload page with the workout files already picked; you just tap Save.",
            color = Dim, fontSize = 13.sp,
        )
        Spacer(Modifier.height(10.dp))
        PillButton(if (webLogin) "LOGGED IN ✓ (LOG IN AGAIN)" else "LOG IN TO STRAVA", StravaOrange) { StravaWebActivity.open(ctx, emptyList()) }
        Spacer(Modifier.height(14.dp))
        Text(
            if (showApi) "Fully automatic upload (needs a Strava subscription)" else "Have a Strava subscription? Tap for fully automatic upload ›",
            color = Fg, fontSize = 14.sp, modifier = Modifier.clickable { showApi = !showApi },
        )
        if (showApi) {
            Spacer(Modifier.height(6.dp))
            Text(
                "1. On strava.com open strava.com/settings/api.\n" +
                    "2. Create an app: any name, website http://localhost, Authorization Callback Domain: localhost\n" +
                    "3. Paste the Client ID and Client Secret here, then tap Connect.",
                color = Dim, fontSize = 13.sp,
            )
            Spacer(Modifier.height(8.dp))
            Field("Client ID", id, KeyboardType.Number) { id = it; prefs.stravaClientId = it.trim() }
            Field("Client Secret", secret, KeyboardType.Password, secretField = true) { secret = it; prefs.stravaSecret = it.trim() }
            Spacer(Modifier.height(10.dp))
            PillButton("CONNECT API", StravaOrange) {
                if (id.isBlank() || secret.isBlank()) {
                    Toast.makeText(ctx, "Enter the Client ID and Secret first", Toast.LENGTH_SHORT).show()
                } else {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Strava(ctx).authUrl()))
                }
            }
        }
    }
}

@Composable
private fun AppPicker(prefs: Prefs, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var selected by remember { mutableStateOf(prefs.notifApps) }
    var query by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(i, 0).map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .distinctBy { it.first }.filter { it.first != ctx.packageName }
                .sortedWith(compareBy({ it.first !in prefs.notifApps }, { it.second.lowercase() }))
        }
    }
    AlertDialog(
        onDismissRequest = { prefs.notifApps = selected; onDismiss() }, containerColor = Card,
        title = { Text("Apps that buzz the watch", color = Fg) },
        text = {
            Column {
                OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Search") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(apps.filter { query.isBlank() || it.second.contains(query, true) }, key = { it.first }) { (pkg, label) ->
                        Row(Modifier.fillMaxWidth().clickable {
                            selected = if (pkg in selected) selected - pkg else selected + pkg
                        }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(pkg in selected, null, colors = CheckboxDefaults.colors(checkedColor = Red))
                            Spacer(Modifier.width(8.dp))
                            Text(label, color = Fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { prefs.notifApps = selected; onDismiss() }) { Text("Done", color = Red) } },
    )
}

// ---------------- pieces ----------------

@Composable
private fun Header(t: String) = Text(t, color = Fg, fontFamily = Mono, fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))

@Composable
private fun Section(t: String) { Text(t, color = Red, fontFamily = Mono, fontSize = 12.sp); Spacer(Modifier.height(6.dp)) }

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) =
    Surface(color = Card, shape = RoundedCornerShape(20.dp), border = BorderStroke(1.dp, Line), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), content = content)
    }

@Composable
private fun Stat(label: String, value: String, modifier: Modifier, ts: Long? = null) {
    Surface(color = Card, shape = RoundedCornerShape(18.dp), border = BorderStroke(1.dp, Line), modifier = modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(label, color = Dim, fontFamily = Mono, fontSize = 11.sp)
            Text(value, color = Fg, fontFamily = Mono, fontSize = 24.sp, maxLines = 1)
            if (ts != null) Text(DateUtils.getRelativeTimeSpanString(ts, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString(), color = Dim, fontSize = 11.sp, maxLines = 1)
        }
    }
}

@Composable
private fun Mini(label: String, value: String) = Column {
    Text(label, color = Dim, fontFamily = Mono, fontSize = 10.sp)
    Text(value, color = Fg, fontFamily = Mono, fontSize = 18.sp)
}

@Composable
private fun PillButton(text: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Button(onClick = onClick, modifier = modifier, shape = RoundedCornerShape(50), colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = if (color.luminance() > 0.5f) Color.Black else Color.White)) {
        Text(text, fontFamily = Mono, fontSize = 12.sp, maxLines = 1)
    }

@Composable
private fun Toggle(label: String, initial: Boolean, onChange: (Boolean) -> Unit) {
    var v by remember { mutableStateOf(initial) }
    Row(Modifier.fillMaxWidth().clickable { v = !v; onChange(v) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Fg, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Switch(v, { v = it; onChange(it) }, colors = SwitchDefaults.colors())
    }
}

@Composable
private fun Field(label: String, value: String, type: KeyboardType, secretField: Boolean = false, onChange: (String) -> Unit) =
    OutlinedTextField(
        value, onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = type),
        visualTransformation = if (secretField) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
    )

private fun neededPermissions(ctx: Context): List<String> = buildList {
    if (Build.VERSION.SDK_INT >= 31) { add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT) }
    else add(Manifest.permission.ACCESS_FINE_LOCATION)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    // Optional: lets Pace give the watch a rough position so its GPS locks faster
    add(Manifest.permission.ACCESS_COARSE_LOCATION)
}

@Suppress("unused")
private fun listenerComponent(ctx: Context) = ComponentName(ctx, NotifListener::class.java)

package com.example.minimal

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color as AndroidColor
import android.graphics.PixelFormat
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings as SystemSettings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlin.math.abs
import kotlin.math.roundToInt

private fun battery(context: Context): Pair<Int, Float> {
    val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
    val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
    return level * 100 / scale.coerceAtLeast(1) to temp
}

class OverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var view: HudView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        if (view == null) {
            if (SystemSettings.canDrawOverlays(this)) show() else stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("overlay", "Overlay", NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, "overlay")
        } else @Suppress("DEPRECATION") Notification.Builder(this)
        startForeground(
            1,
            builder.setContentTitle("Magic Tuner overlay is on")
                .setSmallIcon(android.R.drawable.ic_menu_info_details).build()
        )
    }

    private fun show() {
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = 40; y = 80 }
        val text = HudView(this)
        text.prefs = OverlayPrefsStore.load(this)

        var dx = 0f
        var dy = 0f
        var startX = 0f
        var startY = 0f
        var moved = false
        text.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    dx = params.x - e.rawX
                    dy = params.y - e.rawY
                    startX = e.rawX
                    startY = e.rawY
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - startX) > 12 || abs(e.rawY - startY) > 12) moved = true
                    if (moved) {
                        params.x = (e.rawX + dx).toInt()
                        params.y = (e.rawY + dy).toInt()
                        manager.updateViewLayout(v, params)
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    // A tap toggles minimize and saves the choice
                    val p = text.prefs.copy(minimized = !text.prefs.minimized)
                    OverlayPrefsStore.save(this, p)
                    text.prefs = p
                    manager.updateViewLayout(v, params)
                }
            }
            true
        }
        manager.addView(text, params)
        view = text

        val method = SettingsStore(this).load().method
        val activity = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val sampler = HudSampler(method)
        scope.launch {
            while (isActive) {
                // Picks up size and style changes made in the app
                val latest = OverlayPrefsStore.load(this@OverlayService)
                if (latest != text.prefs) {
                    text.prefs = latest
                    manager.updateViewLayout(text, params)
                }
                val memory = ActivityManager.MemoryInfo().also { activity.getMemoryInfo(it) }
                val used = memory.totalMem - memory.availMem
                text.data = withContext(Dispatchers.IO) {
                    sampler.sample(used / 1_073_741_824f, (used * 100 / memory.totalMem).toInt())
                }
                delay(1000)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        view?.let { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) }
        view = null
        super.onDestroy()
    }
}

private fun boostCommands(pkg: String, p: Profile): List<String> {
    val (name, number) = when (p.mode) {
        "Performance" -> "performance" to 2
        "Battery" -> "battery" to 3
        else -> "standard" to 1
    }
    val scale = if (p.scale >= 1f) "disable" else p.scale.toString()
    return listOf(
        "am kill-all",
        "cmd game mode $name $pkg",
        "cmd game set --mode $number --downscale $scale --fps ${p.fps} $pkg"
    )
}

private fun restoreCommands(method: String, tuned: Set<String>): List<String> {
    val commands = tuned.map { "cmd game reset $it" } + listOf(
        "settings delete global angle_gl_driver_selection_pkgs",
        "settings delete global angle_gl_driver_selection_values",
        "settings delete global updatable_driver_production_opt_in_apps",
        "settings put global window_animation_scale 1",
        "settings put global transition_animation_scale 1",
        "settings put global animator_duration_scale 1",
        "settings delete system peak_refresh_rate",
        "settings delete system min_refresh_rate",
        "setprop debug.hwui.renderer \"\""
    )
    if (method != "Root") return commands
    // Uses the original governors that the Boost screen saved
    val d = '$'
    val governors = "for n in /sys/devices/system/cpu/cpufreq/policy*/scaling_governor " +
        "/sys/class/kgsl/kgsl-3d0/devfreq/governor /sys/class/devfreq/*mali*/governor /sys/class/devfreq/*gpu*/governor; " +
        "do b=/data/local/tmp/mt_$d(echo $d{n%/*} | tr / _); [ -f ${d}b ] && cat ${d}b > ${d}n; done; echo restored"
    val cap = "for p in /sys/devices/system/cpu/cpufreq/policy*; " +
        "do cat ${d}p/cpuinfo_max_freq > ${d}p/scaling_max_freq; done; echo restored"
    return commands + governors + cap
}

@Composable
fun ExtraCards() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { ProfileStore(context.applicationContext) }
    val method = remember { SettingsStore(context).load().method }
    var tuned by remember { mutableStateOf(store.tunedPackages()) }
    var power by remember { mutableStateOf(battery(context)) }
    var message by remember { mutableStateOf("") }
    var details by remember { mutableStateOf("") }
    var showDetails by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            power = battery(context)
            delay(3000)
        }
    }

    val hot = power.second >= 42f
    Card("Battery") {
        Text("${power.first}%  •  ${power.second}°C", fontSize = 28.sp, fontWeight = FontWeight.Bold,
            color = if (hot) Color(0xFFFFAB00) else Color.White)
        if (hot) Text("Your phone is hot. Take a break or restore defaults.", color = Color(0xFFFFAB00))
    }

    Card("Game Boost") {
        if (tuned.isEmpty()) Text("Apply a profile in Games first, then it appears here.")
        tuned.forEach { pkg ->
            val label = remember(pkg) {
                runCatching {
                    context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg)
            }
            Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                busy = true
                scope.launch {
                    if (method != "Normal") {
                        val results = withContext(Dispatchers.IO) {
                            boostCommands(pkg, store.load(pkg, Profile())).map { RootShell.run(it, method) }
                        }
                        details = results.filterNot { it.ok }.joinToString("\n") { it.report() }
                        message = if (details.isEmpty()) "Boosted $label"
                        else "Boost failed. Check $method access."
                    } else message = "Normal mode: launched without boost"
                    context.packageManager.getLaunchIntentForPackage(pkg)?.let { context.startActivity(it) }
                    busy = false
                }
            }) { Text("Boost and play $label") }
        }
    }

    Card("FPS overlay") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (SystemSettings.canDrawOverlays(context)) {
                    val intent = Intent(context, OverlayService::class.java)
                    if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                    else context.startService(intent)
                } else context.startActivity(
                    Intent(SystemSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                )
            }) { Text("Start") }
            OutlinedButton(onClick = { context.stopService(Intent(context, OverlayService::class.java)) }) { Text("Stop") }
        }
        Text("Drag to move. Tap to minimize or expand. FPS needs Root or Shizuku.", fontSize = 12.sp)
    }

    OverlayStyleCard()

    Card("Safety") {
        Button(enabled = !busy && method != "Normal", modifier = Modifier.fillMaxWidth(), onClick = {
            if (!confirm) confirm = true
            else {
                confirm = false
                busy = true
                message = "Restoring..."
                details = ""
                scope.launch {
                    if (!withContext(Dispatchers.IO) { RootShell.checkAccess(method) }) {
                        message = "Nothing was restored: $method access is not available."
                        busy = false
                        return@launch
                    }
                    val failed = withContext(Dispatchers.IO) {
                        restoreCommands(method, tuned).map { RootShell.run(it, method) }.filterNot { it.ok }
                    }
                    if (failed.isEmpty()) {
                        tuned.forEach { store.remove(it) }
                        tuned = emptySet()
                        message = "Everything restored"
                    } else {
                        message = "${failed.size} restore steps failed."
                        details = failed.joinToString("\n") { it.report() }
                    }
                    busy = false
                }
            }
        }) { Text(if (confirm) "Tap again to restore" else "Restore everything") }
        if (method == "Normal") Text("Needs Root or Shizuku.", fontSize = 12.sp)
    }

    if (message.isNotEmpty()) Text(message, fontSize = 12.sp)
    if (details.isNotEmpty()) {
        TextButton(onClick = { showDetails = !showDetails }) { Text(if (showDetails) "Hide details" else "Details") }
        if (showDetails) Text(details, fontSize = 12.sp)
    }
}

@Composable
fun OverlayStyleCard() {
    val context = LocalContext.current
    var prefs by remember { mutableStateOf(OverlayPrefsStore.load(context)) }

    fun update(p: OverlayPrefs) {
        prefs = p
        OverlayPrefsStore.save(context, p)
    }

    Card("FPS overlay style") {
        Text("Size: ${prefs.sizeName}")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Small", "Medium", "Large").forEachIndexed { i, name ->
                FilterChip(selected = prefs.size == i, onClick = { update(prefs.copy(size = i)) }, label = { Text(name) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = prefs.fpsOnly, onClick = { update(prefs.copy(fpsOnly = !prefs.fpsOnly)) },
                label = { Text("FPS only") })
            FilterChip(selected = prefs.minimized, onClick = { update(prefs.copy(minimized = !prefs.minimized)) },
                label = { Text("Minimized") })
        }
        Text("Changes apply to a running overlay within a second.", fontSize = 12.sp)
    }
}

@Composable
private fun Card(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().glass().padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(title, color = Color(0xFF7FD8FF), fontWeight = FontWeight.Bold)
        content()
    }
}

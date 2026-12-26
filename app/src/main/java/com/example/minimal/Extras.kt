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
import kotlin.math.roundToInt

private fun battery(context: Context): Pair<Int, Float> {
    val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
    val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
    return level * 100 / scale.coerceAtLeast(1) to temp
}

// The app in front. Newer Android says topResumedActivity, older says mResumedActivity
private fun foreground(method: String): String? {
    val out = RootShell.run("dumpsys activity activities | grep -m1 -E 'ResumedActivity[:=]'", method, 3000).out
    return Regex("\\s([a-zA-Z][\\w.]*)/").find(out)?.groupValues?.get(1)
}

// Frames shown on screen by each of the app's layers, games included
private fun layerFrames(method: String, pkg: String): Map<String, Long> {
    val out = RootShell.run(
        "dumpsys SurfaceFlinger --timestats -dump | grep -E '^ *(layerName|totalFrames) ='", method, 3000
    ).out
    val frames = mutableMapOf<String, Long>()
    var layer = ""
    out.lineSequence().forEach {
        val value = it.substringAfter("=").trim()
        if (it.trim().startsWith("layerName")) layer = value
        else if (pkg in layer) value.toLongOrNull()?.let { n -> frames[layer] = n }
    }
    return frames
}

class OverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var view: TextView? = null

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
        val text = TextView(this).apply {
            setTextColor(AndroidColor.WHITE)
            setBackgroundColor(0xB0000000.toInt())
            textSize = 12f
            setPadding(16, 8, 16, 8)
        }
        var dx = 0f
        var dy = 0f
        text.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                dx = params.x - e.rawX
                dy = params.y - e.rawY
            } else if (e.action == MotionEvent.ACTION_MOVE) {
                params.x = (e.rawX + dx).toInt()
                params.y = (e.rawY + dy).toInt()
                manager.updateViewLayout(v, params)
            }
            true
        }
        manager.addView(text, params)
        view = text

        val method = SettingsStore(this).load().method
        val activity = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        scope.launch {
            if (method != "Normal") withContext(Dispatchers.IO) {
                RootShell.run("dumpsys SurfaceFlinger --timestats -clear -enable", method, 3000)
            }
            var pkg: String? = null
            var last = emptyMap<String, Long>()
            var lastTime = 0L
            var tick = 0
            while (isActive) {
                var fps = "--"
                if (method == "Normal") fps = "needs Root/Shizuku"
                else {
                    if (tick % 3 == 0) pkg = withContext(Dispatchers.IO) { foreground(method) }
                    val p = pkg
                    if (p == null) fps = "no access"
                    else {
                        val frames = withContext(Dispatchers.IO) { layerFrames(method, p) }
                        val now = SystemClock.elapsedRealtime()
                        // The busiest layer is the one the game draws on
                        val drawn = frames.mapNotNull { (name, n) -> last[name]?.let { n - it } }.maxOrNull()
                        if (drawn != null && drawn >= 0 && now > lastTime) {
                            fps = (drawn * 1000f / (now - lastTime)).roundToInt().toString()
                        }
                        last = frames
                        lastTime = now
                    }
                }
                val memory = ActivityManager.MemoryInfo().also { activity.getMemoryInfo(it) }
                text.text = "FPS $fps  |  ${battery(this@OverlayService).second}°C  |  RAM ${100 - memory.availMem * 100 / memory.totalMem}%"
                tick++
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
                        message = if (results.all { it.ok }) "Boosted $label"
                        else results.filterNot { it.ok }.joinToString("\n") { it.report() }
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
        Text("Drag it to move it. FPS needs Root or Shizuku.", fontSize = 12.sp)
    }

    Card("Safety") {
        Button(enabled = !busy && method != "Normal", modifier = Modifier.fillMaxWidth(), onClick = {
            if (!confirm) confirm = true
            else {
                confirm = false
                busy = true
                message = "Restoring..."
                scope.launch {
                    val failed = withContext(Dispatchers.IO) {
                        restoreCommands(method, tuned).map { RootShell.run(it, method) }.filterNot { it.ok }
                    }
                    if (failed.isEmpty()) {
                        tuned.forEach { store.remove(it) }
                        tuned = emptySet()
                        message = "Everything restored"
                    } else message = "Some steps failed:\n" + failed.joinToString("\n") { it.report() }
                    busy = false
                }
            }
        }) { Text(if (confirm) "Tap again to restore" else "Restore everything") }
        if (method == "Normal") Text("Needs Root or Shizuku.", fontSize = 12.sp)
    }

    if (message.isNotEmpty()) Text(message, fontSize = 12.sp)
}

@Composable
private fun Card(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color(0xFF0D1015)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(title, color = Color(0xFF7FD8FF), fontWeight = FontWeight.Bold)
        content()
    }
}

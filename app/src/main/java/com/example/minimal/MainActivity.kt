package com.example.minimal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import rikka.shizuku.Shizuku
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import kotlin.math.roundToInt

data class AppItem(val name: String, val pkg: String, val icon: ImageBitmap, val isGame: Boolean)

// Kept for the life of the process, so the Games tab does not reload every visit
private val appCache = mutableMapOf<Boolean, List<AppItem>>()

data class Profile(val mode: String = "Performance", val scale: Float = 0.85f, val fps: Int = 60)

data class ShellResult(val command: String, val code: Int, val out: String, val err: String) {
    // cmd game can print an error and still exit with 0, so the output is checked too
    val ok: Boolean
        get() = code == 0 && listOf("error", "exception", "invalid", "not supported", "unknown", "failed", "permission denied", "no such file")
            .none { (out + err).contains(it, ignoreCase = true) }

    fun report(): String = buildString {
        append("$ su -c \"$command\"\nexit: $code")
        if (out.isNotBlank()) append("\nstdout: ${out.trim()}")
        if (err.isNotBlank()) append("\nstderr: ${err.trim()}")
    }
}

// Blocking: call only from Dispatchers.IO
object RootShell {
    // Every command goes through here, so the history shows the real outcome
    fun run(
        command: String,
        method: String = "Root",
        // Compiling a large game takes far longer than other commands
        timeoutMs: Long = if (command.startsWith("cmd package compile")) 600_000 else 30_000
    ): ShellResult {
        val start = System.currentTimeMillis()
        val result = execute(command, method, timeoutMs)
        CommandLog.add(result, method, start, System.currentTimeMillis() - start)
        return result
    }

    private fun execute(command: String, method: String, timeoutMs: Long): ShellResult = try {
        val process: Process = if (method == "Shizuku") shizukuProcess(command)
            else ProcessBuilder("su", "-c", command).start()
        process.outputStream.close()
        val out = StringBuffer()
        val err = StringBuffer()
        val outReader = thread(isDaemon = true) {
            runCatching { process.inputStream.bufferedReader().forEachLine { out.appendLine(it) } }
        }
        val errReader = thread(isDaemon = true) {
            runCatching { process.errorStream.bufferedReader().forEachLine { err.appendLine(it) } }
        }

        var code: Int? = null
        val waiter = thread(isDaemon = true) { runCatching { code = process.waitFor() } }
        waiter.join(timeoutMs)
        if (code == null) {
            process.destroy()
            err.appendLine("Timed out or lost the process")
        }
        outReader.join(1000)
        errReader.join(1000)
        ShellResult(command, code ?: -1, out.toString(), err.toString())
    } catch (e: Exception) {
        ShellResult(command, -1, "", e.message ?: e.toString())
    }

    // newProcess is private in Shizuku API 13, so it is reached by reflection
    private fun shizukuProcess(command: String): Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
        )
        method.isAccessible = true
        return method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
    }

    fun checkAccess(method: String): Boolean = when (method) {
        "Root" -> run("id").let { it.code == 0 && it.out.contains("uid=0") }
        "Shizuku" -> runCatching {
            if (!Shizuku.pingBinder()) false
            else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) true
            else {
                Shizuku.requestPermission(1)
                false
            }
        }.getOrDefault(false)
        else -> true
    }
}

data class Settings(
    val method: String = "Root",
    val launchAfterApply: Boolean = false,
    val showSystemApps: Boolean = false,
    val tunedOnly: Boolean = false,
    val showOutput: Boolean = true,
    val defaults: Profile = Profile()
)

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load() = Settings(
        prefs.getString("method", null)
            ?: if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) "Shizuku" else "Root",
        prefs.getBoolean("launch", false),
        prefs.getBoolean("system", false),
        prefs.getBoolean("tunedOnly", false),
        prefs.getBoolean("output", true),
        Profile(
            prefs.getString("mode", null) ?: "Performance",
            prefs.getFloat("scale", 0.85f),
            prefs.getInt("fps", 60)
        )
    )

    fun save(s: Settings) {
        prefs.edit()
            .putString("method", s.method)
            .putBoolean("launch", s.launchAfterApply)
            .putBoolean("system", s.showSystemApps)
            .putBoolean("tunedOnly", s.tunedOnly)
            .putBoolean("output", s.showOutput)
            .putString("mode", s.defaults.mode)
            .putFloat("scale", s.defaults.scale)
            .putInt("fps", s.defaults.fps)
            .apply()
    }
}

class ProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("profiles", Context.MODE_PRIVATE)

    fun tunedPackages(): Set<String> =
        prefs.all.keys.filter { it.endsWith("/mode") }.map { it.removeSuffix("/mode") }.toSet()

    fun load(pkg: String, d: Profile) = Profile(
        prefs.getString("$pkg/mode", null) ?: d.mode,
        prefs.getFloat("$pkg/scale", d.scale),
        prefs.getInt("$pkg/fps", d.fps)
    )

    fun save(pkg: String, p: Profile) {
        prefs.edit()
            .putString("$pkg/mode", p.mode)
            .putFloat("$pkg/scale", p.scale)
            .putInt("$pkg/fps", p.fps)
            .apply()
    }

    fun remove(pkg: String) {
        prefs.edit().remove("$pkg/mode").remove("$pkg/scale").remove("$pkg/fps").apply()
    }
}

// Android accepts downscale ratios up to 0.9; 100% is sent as "disable"
private val SCALES = listOf(0.3f, 0.35f, 0.4f, 0.45f, 0.5f, 0.55f, 0.6f, 0.65f, 0.7f, 0.75f, 0.8f, 0.85f, 0.9f, 1.0f)

private fun commandsFor(pkg: String, p: Profile): List<String> {
    val (modeName, modeNumber) = when (p.mode) {
        "Performance" -> "performance" to 2
        "Battery" -> "battery" to 3
        else -> "standard" to 1
    }
    val downscale = if (p.scale >= 1f) "disable" else p.scale.toString()
    return listOf(
        "cmd game mode $modeName $pkg",
        "cmd game set --mode $modeNumber --downscale $downscale --fps ${p.fps} $pkg"
    )
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Ask for the fastest refresh rate at the current resolution (120Hz where supported)
        @Suppress("DEPRECATION")
        val display = windowManager.defaultDisplay
        val current = display.mode
        display.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate }
            ?.let { best -> window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId } }
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF7C4DFF),
                    secondary = Color(0xFF00E5FF),
                    background = Color(0xFF0E1016),
                    surface = Color(0xFF171A24),
                    surfaceVariant = Color(0xFF222736)
                )
            ) {
                Box(Modifier.fillMaxSize().background(GlassBackground)) {
                    CompositionLocalProvider(LocalContentColor provides Color.White) {
                    AppRoot()
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MagicTunerScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { ProfileStore(ctx.applicationContext) }
    var apps by remember { mutableStateOf<List<AppItem>>(emptyList()) }
    var showAll by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<AppItem?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var rooted by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var tuned by remember { mutableStateOf(store.tunedPackages()) }
    val settingsStore = remember { SettingsStore(ctx.applicationContext) }
    var settings by remember { mutableStateOf(settingsStore.load()) }
    var showSettings by remember { mutableStateOf(false) }
    var showBoost by remember { mutableStateOf(false) }
    var recheck by remember { mutableIntStateOf(0) }

    fun update(new: Settings) {
        settings = new
        settingsStore.save(new)
    }

    LaunchedEffect(settings.method, recheck) {
        rooted = null
        rooted = withContext(Dispatchers.IO) { RootShell.checkAccess(settings.method) }
    }
    LaunchedEffect(settings.showSystemApps) {
        val system = settings.showSystemApps
        val cached = appCache[system]
        apps = cached ?: emptyList()
        loading = cached == null
        // The cached list shows at once, then picks up new installs
        val fresh = withContext(Dispatchers.IO) {
            getApps(ctx.packageManager, system).filter { it.pkg != ctx.packageName }
        }
        appCache[system] = fresh
        apps = fresh
        loading = false
    }

    fun execute(app: AppItem, commands: List<String>, onSuccess: () -> Unit) {
        if (busy) return
        picked = null
        if (settings.method == "Normal") {
            // No privileges: hand the commands to the user to run from a PC
            val text = commands.joinToString("\n") { "adb shell $it" }
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("commands", text))
            status = "Normal mode: nothing was applied. Copied:\n$text"
            return
        }
        busy = true
        val method = settings.method
        status = "Running for ${app.name}..."
        scope.launch {
            val results = withContext(Dispatchers.IO) { commands.map { RootShell.run(it, method) } }
            val ok = results.all { it.ok }
            if (ok) {
                onSuccess()
                tuned = store.tunedPackages()
            }
            val title = if (ok) "Success" else "Failed (profile not updated)"
            status = "$title: ${app.name}" +
                if (settings.showOutput || !ok) "\n\n" + results.joinToString("\n\n") { it.report() } else ""
            if (ok && settings.launchAfterApply) {
                ctx.packageManager.getLaunchIntentForPackage(app.pkg)?.let { ctx.startActivity(it) }
            }
            busy = false
        }
    }

    val shown = remember(apps, query, settings.tunedOnly, tuned, showAll) {
        apps.filter {
            (!settings.tunedOnly || it.pkg in tuned) &&
                (
                // Searching looks through every app, for games that do not declare themselves
                if (query.isBlank()) showAll || settings.tunedOnly || it.isGame || it.pkg in tuned
                else it.name.contains(query, true) || it.pkg.contains(query, true))
        }
    }

    Scaffold(containerColor = Color.Transparent, topBar = {
        Column(Modifier.statusBarsPadding().padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Magic Tuner",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.secondary
                )
                TextButton(onClick = { showBoost = true }) { Text("Boost") }
                TextButton(onClick = { showSettings = true }) { Text("Settings") }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RootBadge(settings.method, rooted)
                Spacer(Modifier.weight(1f))
                FilterChip(selected = showAll, onClick = { showAll = !showAll }, label = { Text("All apps") })
            }
            if (rooted == false) Text(
                "Profiles need Root or Shizuku. Change the run method in Settings.",
                style = MaterialTheme.typography.bodySmall, color = Color(0xFFFFAB00)
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("Search game or package...") },
                shape = RoundedCornerShape(12.dp)
            )
            status?.let {
                Spacer(Modifier.height(8.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        it,
                        Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        }
    }) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            if (loading) CircularProgressIndicator(Modifier.align(Alignment.Center))
            else LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 120.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(shown, key = { it.pkg }) { app ->
                    Card(
                        modifier = Modifier.fillMaxWidth().glass().clickable(enabled = !busy) { picked = app },
                        colors = CardDefaults.cardColors(containerColor = Color.Transparent, contentColor = Color.White),
                        shape = GlassShape
                    ) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Image(app.icon, app.name, Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(app.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(app.pkg, style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAB4C8), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (app.pkg in tuned) {
                                Spacer(Modifier.width(8.dp))
                                Pill("Active", Color(0xFF00E5FF))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showBoost) {
        BoostSheet(settings.method, rooted == true, busy, onDismiss = { showBoost = false }) { title, commands ->
            showBoost = false
            if (settings.method == "Normal") {
                val text = commands.joinToString("\n") { "adb shell $it" }
                val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("commands", text))
                status = "Copied, run from a PC:\n$text"
            } else {
                busy = true
                status = "Running $title..."
                val method = settings.method
                scope.launch {
                    val results = withContext(Dispatchers.IO) { commands.map { RootShell.run(it, method) } }
                    val head = if (results.all { it.ok }) "Success" else "Failed or partly applied"
                    status = "$head: $title\n\n" + results.joinToString("\n\n") { it.report() }
                    busy = false
                }
            }
        }
    }

    if (showSettings) {
        var confirmClear by remember { mutableStateOf(false) }
        ModalBottomSheet(onDismissRequest = { showSettings = false }) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Choices("Run method", listOf("Root", "Shizuku", "Normal"), settings.method, { it }) {
                    update(settings.copy(method = it))
                }
                OutlinedButton(onClick = { recheck++ }) { Text("Check access again") }
                Toggle("Launch game after apply", settings.launchAfterApply) { update(settings.copy(launchAfterApply = it)) }
                Toggle("Show system apps", settings.showSystemApps) { update(settings.copy(showSystemApps = it)) }
                Toggle("Show tuned apps only", settings.tunedOnly) { update(settings.copy(tunedOnly = it)) }
                Toggle("Show command output", settings.showOutput) { update(settings.copy(showOutput = it)) }
                val d = settings.defaults
                Choices("Default mode", listOf("Battery", "Balanced", "Performance"), d.mode, { it }) {
                    update(settings.copy(defaults = d.copy(mode = it)))
                }
                Choices("Default downscale", listOf(0.7f, 0.85f, 1.0f), d.scale, { "${(it * 100).roundToInt()}%" }) {
                    update(settings.copy(defaults = d.copy(scale = it)))
                }
                Choices("Default FPS", listOf(30, 60, 90, 120), d.fps, { "$it" }) {
                    update(settings.copy(defaults = d.copy(fps = it)))
                }
                OutlinedButton(onClick = {
                    if (confirmClear) {
                        tuned.forEach { store.remove(it) }
                        tuned = emptySet()
                    }
                    confirmClear = !confirmClear
                }) { Text(if (confirmClear) "Tap again to confirm" else "Forget all saved profiles") }
                Text(
                    "Forgetting profiles does not reset games on the phone. Use Reset to Default for that.",
                    style = MaterialTheme.typography.bodySmall, color = Color.Gray
                )
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    picked?.let { app ->
        val saved = remember(app.pkg) { store.load(app.pkg, settings.defaults) }
        var mode by remember(app.pkg) { mutableStateOf(saved.mode) }
        var scale by remember(app.pkg) { mutableFloatStateOf(saved.scale) }
        var fps by remember(app.pkg) { mutableIntStateOf(saved.fps) }

        ModalBottomSheet(
            onDismissRequest = { picked = null },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(app.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("Mode", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Battery", "Balanced", "Performance").forEach { m ->
                        FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m) })
                    }
                }
                Text("Downscale: ${(scale * 100).roundToInt()}%", fontWeight = FontWeight.SemiBold)
                Slider(
                    value = SCALES.indexOf(scale).coerceAtLeast(0).toFloat(),
                    onValueChange = { scale = SCALES[it.roundToInt()] },
                    valueRange = 0f..SCALES.lastIndex.toFloat(),
                    steps = SCALES.size - 2
                )
                Text("Target FPS", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(30, 60, 90, 120).forEach { f ->
                        FilterChip(selected = fps == f, onClick = { fps = f }, label = { Text("$f") })
                    }
                }
                Button(
                    onClick = {
                        val profile = Profile(mode, scale, fps)
                        execute(app, commandsFor(app.pkg, profile)) { store.save(app.pkg, profile) }
                    },
                    enabled = (settings.method == "Normal" || rooted == true) && !busy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) { Text(if (settings.method == "Normal") "Copy ADB Commands" else "Apply Profile") }
                OutlinedButton(
                    onClick = {
                        execute(app, listOf("cmd game reset ${app.pkg}")) { store.remove(app.pkg) }
                    },
                    enabled = (settings.method == "Normal" || rooted == true) && !busy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) { Text("Reset to Default") }
                Text("OpenGL driver for this game", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("ANGLE (Vulkan)" to "angle", "System default" to "default").forEach { (label, driver) ->
                        AssistChip(
                            enabled = (settings.method == "Normal" || rooted == true) && !busy,
                            onClick = { execute(app, angleCommands(app.pkg, driver)) {} },
                            label = { Text(label) }
                        )
                    }
                }
                GameTweaks(app.pkg, (settings.method == "Normal" || rooted == true) && !busy) { commands ->
                    execute(app, commands) {}
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GameTweaks(pkg: String, enabled: Boolean, run: (List<String>) -> Unit) {
    Text("Compile for faster loading (can take minutes)", fontWeight = FontWeight.SemiBold)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistChip(enabled = enabled, label = { Text("Compile") },
            onClick = { run(listOf("cmd package compile -m speed -f $pkg")) })
        AssistChip(enabled = enabled, label = { Text("Undo compile") },
            onClick = { run(listOf("cmd package compile --reset $pkg")) })
    }
    Text("Game driver (only on supported phones)", fontWeight = FontWeight.SemiBold)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistChip(enabled = enabled, label = { Text("Use game driver") },
            onClick = { run(listOf("settings put global updatable_driver_production_opt_in_apps $pkg", "am force-stop $pkg")) })
        AssistChip(enabled = enabled, label = { Text("System driver") },
            onClick = { run(listOf("settings delete global updatable_driver_production_opt_in_apps", "am force-stop $pkg")) })
    }
}

@Composable
private fun RootBadge(method: String, granted: Boolean?) {
    when {
        method == "Normal" -> Pill("Normal mode", Color.Gray)
        granted == null -> Pill("$method: Checking", Color.Gray)
        granted -> Pill("$method: Granted", Color(0xFF00E676))
        else -> Pill("$method: Denied / Not Found", Color(0xFFFFAB00))
    }
}

@Composable
private fun <T> Choices(title: String, options: List<T>, selected: T, label: (T) -> String, onPick: (T) -> Unit) {
    Text(title, fontWeight = FontWeight.SemiBold)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach {
            FilterChip(selected = it == selected, onClick = { onPick(it) }, label = { Text(label(it)) })
        }
    }
}

@Composable
private fun Toggle(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Pill(text: String, color: Color) {
    Surface(color = color.copy(alpha = 0.15f), shape = RoundedCornerShape(50)) {
        Text(
            text,
            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            color = color,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold
        )
    }
}

private fun getApps(pm: PackageManager, system: Boolean): List<AppItem> =
    pm.getInstalledApplications(PackageManager.GET_META_DATA)
        .filter { system || (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
        .map {
            @Suppress("DEPRECATION")
            val game = (it.flags and ApplicationInfo.FLAG_IS_GAME) != 0 ||
                (android.os.Build.VERSION.SDK_INT >= 26 && it.category == ApplicationInfo.CATEGORY_GAME)
            AppItem(pm.getApplicationLabel(it).toString(), it.packageName, toBitmap(pm.getApplicationIcon(it)), game)
        }
        .sortedBy { it.name.lowercase() }

private fun toBitmap(d: Drawable): ImageBitmap {
    if (d is BitmapDrawable && d.bitmap != null) return d.bitmap.asImageBitmap()
    val b = Bitmap.createBitmap(
        d.intrinsicWidth.coerceAtLeast(1),
        d.intrinsicHeight.coerceAtLeast(1),
        Bitmap.Config.ARGB_8888
    )
    val c = Canvas(b)
    d.setBounds(0, 0, c.width, c.height)
    d.draw(c)
    return b.asImageBitmap()
}

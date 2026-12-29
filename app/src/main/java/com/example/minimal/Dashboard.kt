package com.example.minimal

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

private val Accent = Color(0xFF7FD8FF)
private val Muted = Color(0xFFC6D0E2)
private val Edge = Color(0x33FFFFFF)
private val Night = Color(0xFF04060A)

private data class Stats(
    val ram: Int = 0,
    val storage: Int = 0,
    val ghz: Float? = null,
    val maxGhz: Float? = null,
    val ping: Long? = null
)

@Composable
fun AppRoot() {
    var tab by remember { mutableIntStateOf(0) }
    val appContext = LocalContext.current.applicationContext
    remember { CommandLog.init(appContext) }
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent, onPrimary = Night, secondary = Accent,
            secondaryContainer = Color(0x407FD8FF), onSecondaryContainer = Color.White,
            surface = Color(0xF2111726), surfaceVariant = Color(0x33FFFFFF), outline = Color(0x55FFFFFF)
        )
    ) {
    Box(Modifier.fillMaxSize().aurora()) {
        when (tab) {
            0 -> Dashboard()
            1 -> MagicTunerScreen()
            else -> HistoryScreen()
        }
        Row(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp)
                .fillMaxWidth()
                .shadow(20.dp, RoundedCornerShape(50))
                .clip(RoundedCornerShape(50)).background(Color(0xE6121A2B))
                .background(Brush.verticalGradient(listOf(Color(0x40FFFFFF), Color(0x08FFFFFF))))
                .border(1.dp, Brush.verticalGradient(listOf(Color(0x99FFFFFF), Color(0x1AFFFFFF))), RoundedCornerShape(50))
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("Home", "Games", "History").forEachIndexed { i, label ->
                Text(
                    label,
                    Modifier.weight(1f).clip(RoundedCornerShape(50))
                        .background(if (tab == i) Accent.copy(alpha = 0.18f) else Color.Transparent)
                        .clickable { tab = i }
                        .padding(vertical = 14.dp),
                    textAlign = TextAlign.Center,
                    color = if (tab == i) Accent else Muted,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
    }
}

// Soft coloured light behind the glass, so the panels have something to tint
private fun Modifier.aurora(): Modifier = drawBehind {
    drawRect(Night)
    fun glow(color: Color, x: Float, y: Float, radius: Float) {
        val center = Offset(size.width * x, size.height * y)
        val r = size.width * radius
        drawCircle(Brush.radialGradient(listOf(color, Color.Transparent), center, r), r, center)
    }
    glow(Color(0x666A3DFF), 0.05f, 0.08f, 0.9f)
    glow(Color(0x4400C2FF), 1.0f, 0.38f, 0.85f)
    glow(Color(0x2AFF3D9A), 0.1f, 0.72f, 0.8f)
    glow(Color(0x3300E5B0), 0.9f, 1.0f, 0.9f)
}

private fun readGhz(file: String): Float? =
    (0 until Runtime.getRuntime().availableProcessors()).mapNotNull {
        runCatching {
            File("/sys/devices/system/cpu/cpu$it/cpufreq/$file").readText().trim().toFloat() / 1_000_000f
        }.getOrNull()
    }.maxOrNull()

private fun readStats(context: Context): Stats {
    val memory = ActivityManager.MemoryInfo()
    (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
    val disk = StatFs(Environment.getDataDirectory().path)
    val ping = runCatching {
        val start = System.nanoTime()
        Socket().use { it.connect(InetSocketAddress("8.8.8.8", 53), 1500) }
        (System.nanoTime() - start) / 1_000_000
    }.getOrNull()
    return Stats(
        ram = (100 - memory.availMem * 100 / memory.totalMem).toInt(),
        storage = (100 - disk.availableBytes * 100 / disk.totalBytes).toInt(),
        ghz = readGhz("scaling_cur_freq"),
        maxGhz = readGhz("cpuinfo_max_freq"),
        ping = ping
    )
}

@Composable
private fun Dashboard() {
    val context = LocalContext.current
    var stats by remember { mutableStateOf(Stats()) }
    LaunchedEffect(Unit) {
        while (true) {
            stats = withContext(Dispatchers.IO) { readStats(context) }
            delay(2000)
        }
    }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())
           .padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Column {
            Text("Magic Tuner", fontSize = 34.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
            Text("${Build.MODEL}  •  Android ${Build.VERSION.RELEASE}", color = Accent)
        }

        Row(Modifier.height(210.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.weight(1f).fillMaxHeight().panel().padding(16.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Bottom) {
                    Text("RAM", color = Muted)
                    Value("${stats.ram}", "%", 40)
                }
                Box(
                    Modifier.width(10.dp).fillMaxHeight().clip(RoundedCornerShape(50)).background(Edge),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Box(Modifier.fillMaxWidth().fillMaxHeight(stats.ram / 100f).background(Accent))
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Small(Modifier.weight(1f), "Storage", "${stats.storage}", "%", stats.storage / 100f)
                val now = stats.ghz
                val max = stats.maxGhz
                Small(
                    Modifier.weight(1f), "CPU",
                    now?.let { "%.2f".format(it) } ?: "--", "GHz",
                    if (now != null && max != null) now / max else 0f
                )
            }
        }

        Row(Modifier.fillMaxWidth().panel().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Network", color = Muted)
                Text("8.8.8.8", color = Muted, fontSize = 12.sp)
            }
            Value(stats.ping?.toString() ?: "--", "ms", 30)
        }

        CoreCard()

        ExtraCards()
    }
}

private fun Modifier.panel(): Modifier = glass()

// Current and maximum GHz of each core; an offline core has no reading
private fun readCores(): List<Pair<Float?, Float?>> =
    (0 until Runtime.getRuntime().availableProcessors()).map { core ->
        fun read(file: String) = runCatching {
            File("/sys/devices/system/cpu/cpu$core/cpufreq/$file").readText().trim().toFloat() / 1_000_000f
        }.getOrNull()
        read("scaling_cur_freq") to read("cpuinfo_max_freq")
    }

@Composable
private fun CoreCard() {
    var cores by remember { mutableStateOf<List<Pair<Float?, Float?>>>(emptyList()) }
    var all by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            cores = withContext(Dispatchers.IO) { readCores() }
            delay(1500)
        }
    }
    Column(Modifier.fillMaxWidth().panel().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("CPU cores", color = Accent, fontWeight = FontWeight.Bold)
        cores.withIndex().take(if (all) cores.size else 4).chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                pair.forEach { (i, core) ->
                    val (now, max) = core
                    Column(Modifier.weight(1f)) {
                        Text("CPU $i  " + (now?.let { "%.2f GHz".format(it) } ?: "--"), fontSize = 12.sp)
                        LinearProgressIndicator(
                            progress = { if (now != null && max != null) now / max else 0f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
        if (cores.size > 4) TextButton(onClick = { all = !all }) { Text(if (all) "Show less" else "View all cores") }
    }
}

@Composable
private fun Value(number: String, unit: String, size: Int) {
    Row(verticalAlignment = Alignment.Bottom) {
        Text(number, fontSize = size.sp, fontWeight = FontWeight.Bold)
        Text(" $unit", color = Accent, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 4.dp))
    }
}

@Composable
private fun Small(modifier: Modifier, title: String, number: String, unit: String, fill: Float) {
    Column(modifier.fillMaxWidth().panel().padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Text(title, color = Muted)
        Value(number, unit, 26)
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)).background(Edge)) {
            Box(Modifier.fillMaxWidth(fill.coerceIn(0f, 1f)).fillMaxHeight().background(Accent))
        }
    }
}

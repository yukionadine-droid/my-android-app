package com.example.minimal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val command: String,
    val method: String,
    val ok: Boolean,
    val code: Int,
    val out: String,
    val err: String,
    val time: Long,
    val duration: Long
)

private fun commandName(command: String): String = when {
    command.startsWith("cmd game reset") -> "Reset game profile"
    command.startsWith("cmd game set") -> "Set game scale and FPS"
    command.startsWith("cmd game mode") -> "Set game mode"
    command.startsWith("am kill-all") -> "Close background apps"
    command.startsWith("am force-stop") -> "Restart app"
    command.startsWith("cmd package compile") -> "Compile app"
    "updatable_driver" in command -> "Change game driver"
    command.startsWith("setprop") -> "Change UI renderer"
    "angle_gl" in command -> "Change graphics driver"
    "animat" in command && command.startsWith("settings") -> "Change animation speed"
    "refresh_rate" in command -> "Change refresh rate"
    "scaling_max_freq" in command -> "CPU frequency limit"
    "scaling_governor" in command -> "CPU governor"
    "devfreq" in command -> "GPU governor"
    else -> command.substringBefore(" ")
}

object CommandLog {
    var entries by mutableStateOf(listOf<LogEntry>())
        private set
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.getSharedPreferences("history", Context.MODE_PRIVATE)
        prefs = p
        entries = runCatching {
            val array = JSONArray(p.getString("log", "[]"))
            (0 until array.length()).map {
                val o = array.getJSONObject(it)
                LogEntry(
                    o.getString("c"), o.getString("m"), o.getBoolean("ok"), o.getInt("code"),
                    o.getString("out"), o.getString("err"), o.getLong("t"), o.getLong("d")
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun add(result: ShellResult, method: String, time: Long, duration: Long) {
        // Read-only checks run every few seconds and would bury the real actions
        if (result.command == "id" || result.command.startsWith("dumpsys")) return
        val entry = LogEntry(
            result.command, method, result.ok, result.code,
            result.out.take(2000), result.err.take(2000), time, duration
        )
        save((listOf(entry) + entries).take(100))
    }

    @Synchronized
    fun clear() = save(emptyList())

    private fun save(list: List<LogEntry>) {
        entries = list
        val array = JSONArray()
        list.forEach {
            array.put(
                JSONObject().put("c", it.command).put("m", it.method).put("ok", it.ok).put("code", it.code)
                    .put("out", it.out).put("err", it.err).put("t", it.time).put("d", it.duration)
            )
        }
        prefs?.edit()?.putString("log", array.toString())?.apply()
    }
}

private fun LogEntry.report() = "$command\n$method, exit $code, $duration ms, ${if (ok) "success" else "failed"}" +
    (if (out.isNotBlank()) "\nstdout: ${out.trim()}" else "") +
    (if (err.isNotBlank()) "\nstderr: ${err.trim()}" else "")

@Composable
fun HistoryScreen() {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("All") }
    var open by remember { mutableStateOf<LogEntry?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val format = remember { SimpleDateFormat("d MMM HH:mm:ss", Locale.getDefault()) }

    val shown = CommandLog.entries.filter {
        (filter == "All" || it.ok == (filter == "Success")) &&
            (query.isBlank() || it.command.contains(query, true) || commandName(it.command).contains(query, true))
    }

    fun copy(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("command output", text))
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 16.dp)) {
        Text("Command Center", fontSize = 28.sp, fontWeight = FontWeight.ExtraBold,
            modifier = Modifier.padding(vertical = 12.dp))
        OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), placeholder = { Text("Search commands...") }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("All", "Success", "Failed").forEach {
                FilterChip(selected = filter == it, onClick = { filter = it }, label = { Text(it) })
            }
            Spacer(Modifier.weight(1f))
            TextButton(enabled = CommandLog.entries.isNotEmpty(), onClick = {
                if (confirmClear) CommandLog.clear()
                confirmClear = !confirmClear
            }) { Text(if (confirmClear) "Confirm" else "Clear") }
        }
        if (shown.isEmpty()) Text(
            if (CommandLog.entries.isEmpty()) "No commands yet. Apply a profile or use Boost." else "No matches.",
            Modifier.padding(top = 24.dp)
        )
        LazyColumn(
            contentPadding = PaddingValues(top = 8.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(shown) { entry ->
                Column(Modifier.fillMaxWidth().glass().clickable { open = if (open == entry) null else entry }.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(commandName(entry.command), Modifier.weight(1f), fontWeight = FontWeight.Bold)
                        Text(if (entry.ok) "Success" else "Failed", fontWeight = FontWeight.Bold,
                            color = if (entry.ok) Color(0xFF00E676) else Color(0xFFFF6B6B))
                    }
                    Text("${format.format(Date(entry.time))}  •  ${entry.duration} ms  •  ${entry.method}", fontSize = 12.sp)
                    if (!entry.ok) Text(
                        entry.err.ifBlank { entry.out }.trim().ifBlank { "Exit code ${entry.code}" }.take(200),
                        fontSize = 12.sp, color = Color(0xFFFFAB00)
                    )
                    if (open == entry) {
                        Text(entry.report(), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        TextButton(onClick = { copy(entry.report()) }) { Text("Copy output") }
                    }
                }
            }
        }
    }
}

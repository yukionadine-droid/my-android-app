package com.example.minimal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

val GlassShape = RoundedCornerShape(24.dp)

val GlassBackground = Brush.linearGradient(
    listOf(Color(0xFF241358), Color(0xFF0B1022), Color(0xFF063D4F), Color(0xFF2B0F3D))
)

// Frosted look made from a translucent fill and a lit edge (no real backdrop blur)
fun Modifier.glass(): Modifier = clip(GlassShape)
    .background(Brush.linearGradient(listOf(Color(0x33FFFFFF), Color(0x0DFFFFFF))))
    .border(1.dp, Brush.linearGradient(listOf(Color(0x80FFFFFF), Color(0x14FFFFFF), Color(0x4000E5FF))), GlassShape)

fun angleCommands(pkg: String, driver: String): List<String> =
    if (driver == "angle") listOf(
        "settings put global angle_gl_driver_selection_pkgs $pkg",
        "settings put global angle_gl_driver_selection_values angle",
        "am force-stop $pkg"
    ) else listOf(
        "settings delete global angle_gl_driver_selection_pkgs",
        "settings delete global angle_gl_driver_selection_values",
        "am force-stop $pkg"
    )

// In these scripts § stands for the shell's dollar sign
private fun sh(script: String) = listOf(script.replace('§', '$'))

private const val CPU = "/sys/devices/system/cpu/cpufreq/policy*"
private const val GPU = "/sys/class/kgsl/kgsl-3d0/devfreq /sys/class/devfreq/*mali* /sys/class/devfreq/*gpu*"

// Saves the original governor once, so that Restore can put it back
private fun governor(nodes: String, file: String, name: String) = sh(
    "found=0; for d in $nodes; do [ -e §d/$file ] || continue; found=1; " +
        "b=/data/local/tmp/mt_§(echo §d | tr / _); [ -f §b ] || cat §d/$file > §b; " +
        "echo $name > §d/$file; echo \"§d: §(cat §d/$file)\"; done; [ §found = 1 ] || { echo 'error: no node found'; exit 1; }"
)

private fun restore(nodes: String, file: String) = sh(
    "for d in $nodes; do b=/data/local/tmp/mt_§(echo §d | tr / _); [ -f §b ] && cat §b > §d/$file; done; echo restored"
)

private fun cpuCap(percent: Int) = sh(
    "for d in $CPU; do m=§(cat §d/cpuinfo_max_freq); echo §((m * $percent / 100)) > §d/scaling_max_freq; " +
        "echo \"§d: §(cat §d/scaling_max_freq) kHz\"; done"
)

private fun animations(v: String) = listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
    .map { "settings put global $it $v" }

private fun refresh(hz: Int) = listOf("peak_refresh_rate", "min_refresh_rate")
    .map { "settings put system $it $hz.0" }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoostSheet(
    method: String,
    granted: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    run: (String, List<String>) -> Unit
) {
    val shell = !busy && (method == "Normal" || granted)
    val root = !busy && method == "Root" && granted

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Color(0xF2151A2E), contentColor = Color.White) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Section("CPU (root only)", root, run, listOf(
                "Performance" to governor(CPU, "scaling_governor", "performance"),
                "Restore" to restore(CPU, "scaling_governor") + cpuCap(100),
                "Cap 60%" to cpuCap(60),
                "Cap 80%" to cpuCap(80),
                "Cap 100%" to cpuCap(100)
            ))
            Section("GPU (root only)", root, run, listOf(
                "Performance" to governor(GPU, "governor", "performance"),
                "Restore" to restore(GPU, "governor")
            ))
            Section("App UI renderer (not game engines)", shell, run, listOf(
                "Vulkan" to listOf("setprop debug.hwui.renderer skiavk"),
                "OpenGL" to listOf("setprop debug.hwui.renderer skiagl")
            ))
            Section("Refresh rate", shell, run, listOf(
                "60 Hz" to refresh(60),
                "90 Hz" to refresh(90),
                "120 Hz" to refresh(120),
                "Default" to listOf("settings delete system peak_refresh_rate", "settings delete system min_refresh_rate")
            ))
            Section("Animations", shell, run, listOf(
                "Off" to animations("0"),
                "0.5x" to animations("0.5"),
                "1x" to animations("1")
            ))
            Section("Memory", shell, run, listOf("Kill background apps" to listOf("am kill-all")))
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Section(
    title: String,
    enabled: Boolean,
    run: (String, List<String>) -> Unit,
    actions: List<Pair<String, List<String>>>
) {
    Column(Modifier.fillMaxWidth().glass().padding(16.dp)) {
        Text(title, fontWeight = FontWeight.Bold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            actions.forEach { (label, commands) ->
                FilledTonalButton(enabled = enabled, onClick = { run("$title: $label", commands) }) { Text(label) }
            }
        }
    }
}

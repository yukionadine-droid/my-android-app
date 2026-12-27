package com.example.minimal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.View

data class HudData(
    val fps: Int? = null,
    val frameMs: List<Float> = emptyList(),
    val cpuTemp: Int? = null,
    val cpuLoad: Int? = null,
    val gpuTemp: Int? = null,
    val gpuLoad: Int? = null,
    val ramUsedGb: Float = 0f,
    val ramPercent: Int = 0,
    val note: String = ""
)

data class OverlayPrefs(
    val size: Int = 0,
    val fpsOnly: Boolean = false,
    val minimized: Boolean = false
) {
    val factor: Float get() = when (size) {
        0 -> 0.8f
        1 -> 1f
        else -> 1.2f
    }
    val sizeName: String get() = listOf("Small", "Medium", "Large")[size.coerceIn(0, 2)]
}

object OverlayPrefsStore {
    private const val FILE = "overlay_prefs"

    fun load(context: Context): OverlayPrefs {
        val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return OverlayPrefs(
            size = p.getInt("size", 0),
            fpsOnly = p.getBoolean("fpsOnly", false),
            minimized = p.getBoolean("minimized", false)
        )
    }

    fun save(context: Context, prefs: OverlayPrefs) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt("size", prefs.size)
            .putBoolean("fpsOnly", prefs.fpsOnly)
            .putBoolean("minimized", prefs.minimized)
            .apply()
    }
}

class HudSampler(private val method: String) {
    private var lastTotal = 0L
    private var lastIdle = 0L
    private var lastFrames = emptyMap<String, Long>()
    private var lastTime = 0L
    private val history = ArrayDeque<Float>()
    private var timestats = false

    // Runs shell commands, so call it off the main thread
    fun sample(ramUsedGb: Float, ramPercent: Int): HudData {
        val base = HudData(ramUsedGb = ramUsedGb, ramPercent = ramPercent)
        if (method == "Normal") return base.copy(note = "Needs Root or Shizuku")

        val script = (
            "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'; " +
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n2; " +
            "echo STAT §(head -n1 /proc/stat); " +
            "for z in /sys/class/thermal/thermal_zone*; do t=§(cat §z/type 2>/dev/null); case §t in " +
            "*cpu*|*CPU*) echo CPUT §(cat §z/temp 2>/dev/null);; " +
            "*gpu*|*GPU*|*mfg*) echo GPUT §(cat §z/temp 2>/dev/null);; esac; done; " +
            "for f in /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage /sys/kernel/ged/hal/gpu_utilization " +
            "/sys/class/misc/mali0/device/utilization; do [ -r §f ] && { echo GPUL §(cat §f); break; }; done"
        ).replace('§', '$')

        val result = RootShell.run(script, method, 3000)
        if (result.out.isBlank()) return base.copy(note = "No $method access")
        val lines = result.out.lines()

        fun temp(tag: String): Int? = lines.filter { it.startsWith(tag) }
            .mapNotNull { it.substringAfter(tag).trim().toFloatOrNull() }
            .map { if (it > 1000) it / 1000 else it }
            .filter { it > 10 && it < 130 }
            .maxOrNull()?.toInt()

        var cpuLoad: Int? = null
        val stat = lines.firstOrNull { it.startsWith("STAT") }
            ?.split(Regex("\\s+"))?.drop(2)?.mapNotNull { it.toLongOrNull() }.orEmpty()
        if (stat.size >= 5) {
            val total = stat.take(8).sum()
            val idle = stat[3] + stat[4]
            if (lastTotal > 0 && total > lastTotal) {
                cpuLoad = (100 - (idle - lastIdle) * 100 / (total - lastTotal)).toInt().coerceIn(0, 100)
            }
            lastTotal = total
            lastIdle = idle
        }

        val gpuLoad = lines.firstOrNull { it.startsWith("GPUL") }
            ?.let { Regex("\\d+").find(it)?.value?.toIntOrNull() }?.coerceIn(0, 100)

        val pkg = findFocusedPackage(lines)
        val fps = pkg?.let { fps(it) }
        return base.copy(
            fps = fps,
            frameMs = history.toList(),
            cpuTemp = temp("CPUT"),
            cpuLoad = cpuLoad,
            gpuTemp = temp("GPUT"),
            gpuLoad = gpuLoad,
            note = if (pkg == null) "No app found" else ""
        )
    }

    private fun findFocusedPackage(lines: List<String>): String? {
        val pkgRegex = Regex("""([a-zA-Z]\w*(?:\.\w+)+)/""")
        val windowLine = lines.firstOrNull { "mCurrentFocus" in it || "mFocusedApp" in it }
        windowLine?.let { line ->
            pkgRegex.find(line)?.groupValues?.get(1)?.let { return it }
        }
        val activityLine = lines.firstOrNull { "ResumedActivity" in it }
        activityLine?.let { line ->
            pkgRegex.find(line)?.groupValues?.get(1)?.let { return it }
        }
        return null
    }

    private fun push(ms: Float) {
        history.addLast(ms)
        while (history.size > 60) history.removeFirst()
    }

    // First choice: real frame timestamps. Second: SurfaceFlinger's frame totals.
    private fun fps(pkg: String): Int? {
        val script = ("dumpsys SurfaceFlinger --list | grep -F '$pkg' | " +
            "sed -e 's/^RequestedLayerState{//' -e 's/ parentId=.*//' -e 's/}§//' | " +
            "while IFS= read -r l; do echo LAYER; dumpsys SurfaceFlinger --latency \"§l\"; done")
            .replace('§', '$')
        val now = System.nanoTime()
        val frames = RootShell.run(script, method, 3000).out.split("LAYER").map { block ->
            block.lineSequence()
                .mapNotNull { it.trim().split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() }
                .filter { it > now - 1_000_000_000L && it < now + 100_000_000L }
                .toList().sorted()
        }.maxByOrNull { it.size }.orEmpty()

        if (frames.size > 1) {
            frames.zipWithNext { a, b -> (b - a) / 1_000_000f }.takeLast(30).forEach { push(it) }
            return frames.size
        }

        if (!timestats) {
            RootShell.run("dumpsys SurfaceFlinger --timestats -clear -enable", method, 3000)
            timestats = true
        }
        val out = RootShell.run(
            "dumpsys SurfaceFlinger --timestats -dump | grep -E '^ *(layerName|totalFrames) ='", method, 3000
        ).out
        val totals = mutableMapOf<String, Long>()
        var layer = ""
        out.lineSequence().forEach {
            val value = it.substringAfter("=").trim()
            if (it.trim().startsWith("layerName")) layer = value
            else if (pkg in layer) value.toLongOrNull()?.let { n -> totals[layer] = n }
        }
        val time = System.nanoTime()
        val drawn = totals.mapNotNull { (name, n) -> lastFrames[name]?.let { n - it } }.maxOrNull()
        val fps = if (drawn != null && drawn >= 0 && time > lastTime) {
            (drawn * 1_000_000_000f / (time - lastTime)).toInt()
        } else null
        lastFrames = totals
        lastTime = time
        if (fps != null && fps > 0) push(1000f / fps)
        return fps
    }
}

class HudView(context: Context) : View(context) {
    var data = HudData()
        set(value) {
            field = value
            invalidate()
        }

    var prefs = OverlayPrefs()
        set(value) {
            field = value
            requestLayout()
            invalidate()
        }

    private val unit = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Layout grid size for the current style, before scaling
    private fun grid(): Pair<Float, Float> = when {
        prefs.minimized -> 96f to 30f
        prefs.fpsOnly -> 80f to 44f
        else -> 220f to 206f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val (w, h) = grid()
        val s = unit * prefs.factor
        setMeasuredDimension((w * s).toInt(), (h * s).toInt())
    }

    private fun box(c: Canvas, l: Float, t: Float, r: Float, b: Float, color: Long, radius: Float) {
        paint.style = Paint.Style.FILL
        paint.color = color.toInt()
        c.drawRoundRect(l, t, r, b, radius, radius, paint)
    }

    private fun text(
        c: Canvas, s: String, x: Float, y: Float, size: Float,
        color: Long = 0xFFFFFFFF, align: Paint.Align = Paint.Align.LEFT
    ) {
        paint.style = Paint.Style.FILL
        paint.color = color.toInt()
        paint.textSize = size
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        paint.textAlign = align
        c.drawText(s, x, y, paint)
    }

    private fun ring(c: Canvas, x: Float, y: Float, percent: Int?) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = 0x33FFFFFF
        c.drawCircle(x, y, 9f, paint)
        if (percent != null) {
            paint.color = when {
                percent >= 80 -> 0xFFFF453A.toInt()
                percent >= 55 -> 0xFFFFD60A.toInt()
                else -> 0xFF30D158.toInt()
            }
            c.drawArc(x - 9f, y - 9f, x + 9f, y + 9f, -90f, percent * 3.6f, false, paint)
        }
    }

    private fun fpsColor(fps: Int?): Long = when {
        fps == null -> 0xB3FFFFFF
        fps >= 55 -> 0xFF30D158
        fps >= 40 -> 0xFFFFD60A
        else -> 0xFFFF453A
    }

    private fun row(c: Canvas, top: Float, name: String, temp: Int?, load: Int?) {
        box(c, 5f, top, 215f, top + 36f, 0x40000000, 9f)
        text(c, name, 18f, top + 23f, 12f, 0xB3FFFFFF)
        ring(c, 70f, top + 18f, temp)
        text(c, temp?.let { "$it°C" } ?: "--", 86f, top + 24f, 18f)
        ring(c, 143f, top + 18f, load)
        text(c, load?.let { "$it%" } ?: "--", 159f, top + 24f, 18f)
    }

    // Each style is laid out on its own grid and scaled by density and the chosen size
    override fun onDraw(canvas: Canvas) {
        val s = unit * prefs.factor
        canvas.scale(s, s)
        when {
            prefs.minimized -> drawPill(canvas)
            prefs.fpsOnly -> drawFpsOnly(canvas)
            else -> drawFull(canvas)
        }
    }

    private fun drawPill(c: Canvas) {
        box(c, 0f, 0f, 96f, 30f, 0xD92A0E12, 15f)
        text(c, "FPS", 12f, 20f, 10f, 0xB3FFFFFF)
        text(c, data.fps?.toString() ?: "--", 84f, 20f, 14f, fpsColor(data.fps), Paint.Align.RIGHT)
    }

    private fun drawFpsOnly(c: Canvas) {
        box(c, 0f, 0f, 80f, 44f, 0xD92A0E12, 12f)
        text(c, data.fps?.toString() ?: "--", 40f, 26f, 22f, fpsColor(data.fps), Paint.Align.CENTER)
        text(c, "FPS", 40f, 39f, 9f, 0xB3FFFFFF, Paint.Align.CENTER)
    }

    private fun drawFull(canvas: Canvas) {
        box(canvas, 0f, 0f, 220f, 206f, 0xD92A0E12, 14f)
        box(canvas, 5f, 5f, 215f, 81f, 0x40000000, 10f)
        text(canvas, "FPS", 18f, 29f, 12f, 0xB3FFFFFF)
        text(canvas, data.fps?.toString() ?: "--", 62f, 32f, 24f)
        val last = data.frameMs.lastOrNull()
        val side = data.note.ifEmpty { last?.let { "%.1f ms".format(it) } ?: "-- ms" }
        text(canvas, side, 204f, 29f, if (data.note.isEmpty()) 12f else 10f, 0xB3FFFFFF, Paint.Align.RIGHT)

        // Frame time graph: spikes upward are slow frames
        if (data.frameMs.size > 1) {
            val typical = data.frameMs.sorted()[data.frameMs.size / 2]
            val path = Path()
            data.frameMs.forEachIndexed { i, ms ->
                val x = 18f + i * 186f / (data.frameMs.size - 1)
                val y = 66f - (ms - typical).coerceIn(-6f, 24f)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.4f
            paint.color = 0xFF30D158.toInt()
            canvas.drawPath(path, paint)
        }

        row(canvas, 86f, "CPU", data.cpuTemp, data.cpuLoad)
        row(canvas, 126f, "GPU", data.gpuTemp, data.gpuLoad)
        box(canvas, 5f, 166f, 215f, 201f, 0x40000000, 9f)
        text(canvas, "RAM", 18f, 188f, 12f, 0xB3FFFFFF)
        ring(canvas, 70f, 183.5f, data.ramPercent)
        text(canvas, "%.1f GB".format(data.ramUsedGb), 86f, 190f, 18f)
    }
}

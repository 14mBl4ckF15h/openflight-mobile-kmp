// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.openflight.companion.swingspike

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import dev.openflight.companion.SwingSpikeEvent
import dev.openflight.companion.core.data.AppLifecycle
import dev.openflight.companion.core.data.LifecycleConnectionPolicy
import dev.openflight.companion.core.data.PiSessionRepository
import dev.openflight.companion.core.data.ShotRepository
import dev.openflight.companion.swingSpikeEvents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform
import java.io.File
import java.util.Locale

/**
 * Swing camera Phase 0 spike (throwaway, debug builds only): can this phone hold high-frame-rate
 * capture for 30 minutes, and how long after impact does the Pi's shot event arrive? Uses the Pi
 * address saved in the main app's Settings. Results land in `cacheDir/exports/` for the share sheet.
 */
@Suppress("TooManyFunctions", "ReturnCount", "MagicNumber") // One throwaway screen.
class SwingSpikeActivity : ComponentActivity() {
    private var modes by mutableStateOf(emptyList<SpikeMode>())
    private var selected by mutableStateOf<SpikeMode?>(null)
    private var running by mutableStateOf(false)
    private var status by mutableStateOf("Idle")
    private var stats by mutableStateOf("")
    private val log = mutableStateListOf<String>()
    private val files = mutableStateListOf<File>()

    private var camera: SpikeCamera? = null
    private var surface: SurfaceHolder? = null
    private var sounds: SoundWatcher? = null
    private var jobs = emptyList<Job>()
    private var startedNs = 0L
    private var healthCsv: File? = null
    private var eventsCsv: File? = null
    private val seen = mutableSetOf<String>()
    private val exports by lazy { File(cacheDir, "exports/swingspike").apply { mkdirs() } }

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { loadModes() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            camera = SpikeCamera(this) { message -> runOnUiThread { stop(message) } }
            askPermissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        } else {
            status = "This test needs Android 9 or newer"
        }
        setContent { Screen() }
    }

    // The main app's shell isn't in this task, so this screen reports the foreground itself.
    override fun onStart() {
        super.onStart()
        val koin = KoinPlatform.getKoin()
        koin.get<LifecycleConnectionPolicy>().start()
        koin.get<AppLifecycle>().onForeground()
    }

    override fun onStop() {
        stop("Stopped: the app left the screen")
        KoinPlatform.getKoin().get<AppLifecycle>().onBackground()
        super.onStop()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) camera?.release()
        super.onDestroy()
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun loadModes() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (!granted(Manifest.permission.CAMERA)) {
            status = "Camera permission denied"
            return
        }
        modes = camera?.modes().orEmpty()
        selected = modes.firstOrNull { it.fps == 120 } ?: modes.firstOrNull()
        status = if (modes.isEmpty()) "No usable camera mode" else "Ready"
        sizePreview()
    }

    private fun sizePreview() {
        // High-speed sessions only accept a preview of exactly the video's size.
        selected?.let { surface?.setFixedSize(it.width, it.height) }
    }

    private fun nextMode() {
        if (running || modes.isEmpty()) return
        selected = modes[(modes.indexOf(selected) + 1) % modes.size]
        sizePreview()
    }

    private fun start() {
        val mode = selected ?: return
        val preview = surface?.surface ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        startedNs = System.nanoTime()
        seen.clear()
        val stamp = System.currentTimeMillis() / MS_PER_S
        healthCsv = newFile("health-$stamp.csv", HEALTH_HEADER)
        eventsCsv = newFile("events-$stamp.csv", EVENTS_HEADER)
        try {
            camera?.start(mode, preview)
        } catch (failure: IllegalStateException) {
            status = "Could not start: ${failure.message}"
            camera?.stop()
            return
        }
        if (granted(Manifest.permission.RECORD_AUDIO)) sounds = SoundWatcher().also { it.start() }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        running = true
        status = "Recording ${mode.label}"
        note("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${mode.label}")
        val koin = KoinPlatform.getKoin()
        jobs =
            listOf(
                lifecycleScope.launch { watchHealth(mode) },
                lifecycleScope.launch {
                    swingSpikeEvents(koin.get<ShotRepository>(), koin.get<PiSessionRepository>()).collect(::received)
                },
            )
    }

    private fun stop(reason: String) {
        if (!running) return
        running = false
        jobs.forEach { it.cancel() }
        sounds?.stop()
        sounds = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) camera?.stop()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status = reason
    }

    private suspend fun watchHealth(mode: SpikeMode) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val source = camera ?: return
        var lastFrames = 0
        var lastNs = System.nanoTime()
        var lastRow = -ROW_EVERY_S
        while (true) {
            delay(MS_PER_S)
            val now = System.nanoTime()
            val total = source.frames.get()
            val fps = (total - lastFrames) * NS_PER_S / (now - lastNs)
            lastFrames = total
            lastNs = now
            val elapsed = (now - startedNs) / NS_PER_S
            val mb = source.ring.bytes() / BYTES_PER_MB
            val battery = battery()
            val heat = thermal()
            val gaps = source.gaps.get()
            stats =
                "%02d:%02d  %.1f fps  gaps %d\n%s  battery %s  buffer %.1f MB"
                    .format(Locale.ROOT, elapsed.toInt() / 60, elapsed.toInt() % 60, fps, gaps, heat, battery, mb)
            if (elapsed - lastRow >= ROW_EVERY_S) {
                lastRow = elapsed
                val row =
                    "%.0f,%s,%.1f,%d,%d,%s,%s,%.1f\n"
                        .format(Locale.ROOT, elapsed, mode.label, fps, total, gaps, heat, battery, mb)
                withContext(Dispatchers.IO) { healthCsv?.appendText(row) }
            }
        }
    }

    private suspend fun received(event: SwingSpikeEvent) {
        val now = System.nanoTime()
        val elapsed = (now - startedNs) / NS_PER_S
        val heard =
            sounds?.recent(now - SOUND_WINDOW_NS).orEmpty().joinToString(" ") {
                "%.0f(%.2f)".format(Locale.ROOT, (now - it.timeNs) / NS_PER_MS, it.peak)
            }
        var clip = ""
        if (event.isShot && seen.add(event.timestamp)) {
            clip = "shot-${seen.size}"
            save(clip, now - PRE_NS, now + POST_NS)
        }
        note("%.1fs %s %s sounds[ms ago]: %s".format(Locale.ROOT, elapsed, event.kind, event.timestamp, heard))
        val detail = event.detail.replace(',', ';')
        val row =
            "%.3f,%s,%s,%s,%s,%s\n".format(Locale.ROOT, elapsed, event.kind, event.timestamp, detail, heard, clip)
        withContext(Dispatchers.IO) { eventsCsv?.appendText(row) }
    }

    private fun save(
        name: String,
        fromNs: Long,
        toNs: Long,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val source = camera ?: return
        lifecycleScope.launch {
            // The encoder runs a few frames behind the camera, so leave it time to catch up.
            delay(((toNs - System.nanoTime()) / NS_PER_MS).toLong() + ENCODER_LAG_MS)
            val file = File(exports, "$name-${System.currentTimeMillis() / MS_PER_S}.mp4")
            try {
                val summary = withContext(Dispatchers.IO) { source.save(file, fromNs, toNs) }
                files.add(file)
                note("saved $name: $summary")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: IllegalStateException) {
                note("save $name failed: ${failure.message}")
            }
        }
    }

    private fun newFile(
        name: String,
        header: String,
    ) = File(exports, name).also {
        it.writeText(header)
        files.add(it)
    }

    private fun note(line: String) {
        log.add(0, line)
        while (log.size > MAX_LOG) log.removeAt(log.lastIndex)
    }

    private fun battery(): String {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return "?"
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
        val charging = if (intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) "charging" else "unplugged"
        return "$level% $charging ${tenths / 10}C"
    }

    private fun thermal(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "thermal n/a"
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        return THERMAL.getOrElse(power.currentThermalStatus) { "unknown" }
    }

    private fun share() {
        val uris =
            ArrayList(
                files.filter { it.exists() }.map { FileProvider.getUriForFile(this, "$packageName.fileprovider", it) },
            )
        val send =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        startActivity(Intent.createChooser(send, "Share results"))
    }

    @Composable
    private fun Screen() {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .safeDrawingPadding()
                    .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AndroidView(
                modifier = Modifier.height(380.dp).aspectRatio(9f / 16f),
                factory = { context -> SurfaceView(context).also { it.holder.addCallback(surfaceCallback) } },
            )
            Line(status, 18)
            Line(stats, 13)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Press(selected?.label ?: "no mode", ::nextMode)
                Press(if (running) "Stop" else "Arm") { if (running) stop("Stopped") else start() }
                Press("Save last 5 s") {
                    if (running) save("manual", System.nanoTime() - MANUAL_NS, System.nanoTime())
                }
            }
            if (files.isNotEmpty() && !running) Press("Share results", ::share)
            Line("Recording stops if you leave the app.", 12)
            LazyColumn { items(log) { Line(it, 11) } }
        }
    }

    @Composable
    private fun Line(
        text: String,
        size: Int,
    ) {
        BasicText(text, style = TextStyle(Color.White, size.sp, fontFamily = FontFamily.Monospace))
    }

    @Composable
    private fun Press(
        label: String,
        onClick: () -> Unit,
    ) {
        BasicText(
            text = label,
            style = TextStyle(Color.Black, 15.sp),
            modifier = Modifier.background(Color(0xFFD4AF37)).clickable(onClick = onClick).padding(12.dp),
        )
    }

    private val surfaceCallback =
        object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surface = holder
                sizePreview()
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int,
            ) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surface = null
                stop("Stopped: the preview closed")
            }
        }

    private companion object {
        const val HEALTH_HEADER = "elapsed_s,mode,fps,frames,timestamp_gaps,thermal,battery,ring_mb\n"
        const val EVENTS_HEADER = "elapsed_s,kind,pi_timestamp,detail,delays_after_sounds_ms(peak),clip\n"
        const val MS_PER_S = 1000L
        const val NS_PER_S = 1e9
        const val NS_PER_MS = 1e6
        const val BYTES_PER_MB = 1_048_576.0
        const val ROW_EVERY_S = 10.0
        const val SOUND_WINDOW_NS = 10_000_000_000L
        const val PRE_NS = 4_000_000_000L
        const val POST_NS = 1_000_000_000L
        const val MANUAL_NS = 5_000_000_000L
        const val ENCODER_LAG_MS = 300L
        const val MAX_LOG = 60
        val THERMAL = listOf("none", "light", "moderate", "severe", "critical", "emergency", "shutdown")
    }
}

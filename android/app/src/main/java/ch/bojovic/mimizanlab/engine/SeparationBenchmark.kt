package ch.bojovic.mimizanlab.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import java.io.File

internal val List<Shot>.rollBusy: Boolean
    get() = any { it.status == ShotStatus.Saving || it.status == ShotStatus.Queued || it.status == ShotStatus.Developing }

/** The roll is newest first. A failed save may have no DNG. */
internal val List<Shot>.latestBenchmarkShot: Shot?
    get() = firstOrNull { it.status == ShotStatus.Cached || it.status is ShotStatus.Ready }

internal data class SeparationBenchmark(val name: String, val report: String? = null) {
    val running: Boolean get() = report == null
}

/** Sample around the blocking comparison, excluding the DNG read. Keep CPU-only reports intact. */
internal fun separationReport(context: Context, name: String, input: RawInput, params: DevelopParams): String {
    val before = deviceState(context)
    val result = try {
        benchmarkSeparation(input, params).ifBlank { "The engine returned no results." }
    } catch (e: Exception) {
        "Comparison failed: ${e.message ?: e.javaClass.simpleName}"
    }
    val after = deviceState(context)
    return buildString {
        appendLine("Mimizan Lab · Dubois separation")
        appendLine("$name.dng · ${input.width} × ${input.height}")
        appendLine("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Engine ${version()} · core ${coreVersion()} · ${workerThreads()} threads")
        appendLine()
        appendLine(result)
        appendLine()
        appendLine("Before: $before")
        append("After: $after")
    }
}

private fun deviceState(context: Context): String {
    val thermal = runCatching {
        val power = checkNotNull(context.getSystemService(PowerManager::class.java))
        when (power.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "none"
            PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
            else -> "unknown"
        }
    }.getOrDefault("unavailable")
    val available = runCatching {
        val memory = ActivityManager.MemoryInfo()
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(memory)
        "${memory.availMem / (1024 * 1024)} MiB"
    }.getOrDefault("unavailable")
    val pss = runCatching { "${Debug.getPss() / 1024} MiB" }.getOrDefault("unavailable")
    val peak = runCatching {
        File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmHWM:") }
                ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
    }.getOrNull()?.let { " · process peak RSS ${it / 1024} MiB" }.orEmpty()
    return "thermal $thermal · app PSS $pss · available RAM $available$peak"
}

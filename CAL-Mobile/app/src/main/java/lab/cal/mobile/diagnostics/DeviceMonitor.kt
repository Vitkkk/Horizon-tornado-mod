package lab.cal.mobile.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process

data class DeviceSnapshot(
    val device: String,
    val android: String,
    val abis: String,
    val cores: Int,
    val totalRam: Long,
    val availRam: Long,
    val lowMemory: Boolean,
    val lowMemoryThreshold: Long,
    val processPssKb: Long,
    val nativeHeapBytes: Long,
    val javaHeapBytes: Long,
    val batteryPercent: Int?,
    val batteryTempC: Double?,
    val thermalStatus: String,
)

/** Estimativa (não medição) de memória para carregar um GGUF com um dado contexto. */
data class MemoryEstimate(val weightsBytes: Long, val kvBytes: Long?, val overheadBytes: Long) {
    val totalBytes: Long get() = weightsBytes + (kvBytes ?: 0) + overheadBytes
}

object MemoryEstimator {
    /** Pesos ≈ tamanho do arquivo (mmap); KV cache f16 = n_ctx × bytes/token; ~15% + 150 MB de buffers. */
    fun estimate(fileBytes: Long, kvBytesPerToken: Long?, nCtx: Int): MemoryEstimate =
        MemoryEstimate(fileBytes, kvBytesPerToken?.let { it * nCtx }, (fileBytes * 0.15).toLong() + 150L * 1024 * 1024)

    /** Contexto máximo que cabe em [budgetBytes] (ou null se a arquitetura é desconhecida). */
    fun maxContextFor(budgetBytes: Long, fileBytes: Long, kvBytesPerToken: Long?): Int? {
        val kv = kvBytesPerToken ?: return null
        val free = budgetBytes - estimate(fileBytes, 0, 0).totalBytes
        return if (free <= 0) 0 else (free / kv).toInt()
    }
}

class DeviceMonitor(private val context: Context) {
    private val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    fun snapshot(): DeviceSnapshot {
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val pss = runCatching { am.getProcessMemoryInfo(intArrayOf(Process.myPid()))[0].totalPss.toLong() }.getOrDefault(-1L)
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "normal"
            PowerManager.THERMAL_STATUS_LIGHT -> "leve"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderado"
            PowerManager.THERMAL_STATUS_SEVERE -> "severo"
            PowerManager.THERMAL_STATUS_CRITICAL -> "crítico"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "emergência"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "desligamento"
            else -> "desconhecido"
        }
        val rt = Runtime.getRuntime()
        return DeviceSnapshot(
            device = "${Build.MANUFACTURER} ${Build.MODEL}",
            android = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            abis = Build.SUPPORTED_ABIS.joinToString(),
            cores = rt.availableProcessors(),
            totalRam = mi.totalMem,
            availRam = mi.availMem,
            lowMemory = mi.lowMemory,
            lowMemoryThreshold = mi.threshold,
            processPssKb = pss,
            nativeHeapBytes = Debug.getNativeHeapAllocatedSize(),
            javaHeapBytes = rt.totalMemory() - rt.freeMemory(),
            batteryPercent = if (level >= 0 && scale > 0) level * 100 / scale else null,
            batteryTempC = if (temp != Int.MIN_VALUE) temp / 10.0 else null,
            thermalStatus = thermal,
        )
    }

    fun availRam(): Long = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem

    /** Threads padrão: núcleos − 2, entre 2 e 6 (núcleos de eficiência pouco ajudam no decode). */
    fun defaultThreads(): Int = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
}

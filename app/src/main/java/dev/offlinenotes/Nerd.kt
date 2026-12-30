package dev.offlinenotes

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File

/**
 * Stats for nerds: what the speech model and the LLM are doing, as label → value rows in
 * the order they were first set. The pipeline and the live transcriber write
 * them; the UI shows them next to the device rows from [device].
 */
object Nerd {
    private val _rows = MutableStateFlow<Map<String, String>>(emptyMap())
    val rows: StateFlow<Map<String, String>> = _rows

    fun reset() {
        _rows.value = emptyMap()
    }

    fun set(label: String, value: String) {
        _rows.update { it + (label to value) } // a LinkedHashMap: new labels go last, known ones stay put
    }

    /** "×1.8" means 1.8 s of audio per second of work; below ×1 live text falls behind. */
    fun speed(audioMs: Long, workMs: Long): String =
        if (workMs <= 0) "–" else "×%.2f".format(audioMs.toDouble() / workMs)

    fun perSecond(n: Int, ms: Long, unit: String): String =
        if (ms <= 0) "–" else "%.1f %s/s".format(n * 1000.0 / ms, unit)

    private var lastCpuTicks = -1L
    private var lastCpuAt = 0L

    /** Process and phone rows, read fresh on each call (about once a second). */
    fun device(ctx: Context): List<Pair<String, String>> = buildList {
        add("Build" to "${BuildConfig.CPU_TARGET}, ${CpuInfo.threads} wątków")
        rssMb()?.let { add("Pamięć (RSS)" to "$it MB") }
        cpuPercent()?.let { add("CPU procesu" to "$it% (100% = 1 rdzeń)") }
        coreGhz()?.let { add("Zegar rdzeni" to it) }
        batteryTemp(ctx)?.let { add("Temp. baterii" to "%.1f °C".format(it)) }
    }

    private fun rssMb(): Long? = runCatching {
        File("/proc/self/status").readLines().first { it.startsWith("VmRSS:") }
            .split(Regex("\\s+"))[1].toLong() / 1024
    }.getOrNull()

    /** CPU time of this process since the previous call, as a share of one core. */
    private fun cpuPercent(): Int? = runCatching {
        // Fields 14 and 15 of /proc/self/stat (utime, stime), counted after the ")" that ends the name.
        val f = File("/proc/self/stat").readText().substringAfterLast(") ").split(' ')
        val ticks = f[11].toLong() + f[12].toLong()
        val now = SystemClock.elapsedRealtime()
        val prev = lastCpuTicks
        val prevAt = lastCpuAt
        lastCpuTicks = ticks; lastCpuAt = now
        if (prev < 0 || now <= prevAt) null
        else ((ticks - prev) * 1000 / (now - prevAt)).toInt() // 100 ticks a second = 100% of a core
    }.getOrNull()

    /** Current frequency of every core, in GHz. */
    private fun coreGhz(): String? {
        val cur = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { i ->
            runCatching { File("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq").readText().trim().toLong() }.getOrNull()
        }
        if (cur.isEmpty()) return null
        return cur.joinToString(" ") { "%.1f".format(it / 1_000_000.0) } + " GHz"
    }

    private fun batteryTemp(ctx: Context): Float? {
        val i: Intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val t = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return if (t == Int.MIN_VALUE) null else t / 10f
    }
}

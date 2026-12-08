package dev.offlinenotes

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val TAG = "OfflineNotes"

/** Installs the crash handler before any activity or service starts. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashReport.install(this)
    }
}

/**
 * A report the user can share after the app dies, for phones where adb is not
 * an option. It covers three ways to die:
 * - a Kotlin exception, caught by the default handler and written to disk;
 * - a native crash (SIGSEGV, SIGILL in Whisper or llama) or an out-of-memory
 *   kill, which no handler sees: Android reports those on the next start
 *   through [ActivityManager.getHistoricalProcessExitReasons];
 * - in both cases the app's own recent log lines, which still hold the
 *   pipeline steps and libc's "Fatal signal" line from the dead process.
 */
object CrashReport {
    private fun dir(ctx: Context) = File(ctx.filesDir, "crash").apply { mkdirs() }
    private fun javaFile(ctx: Context) = File(dir(ctx), "java.txt")
    private fun seenFile(ctx: Context) = File(dir(ctx), "seen")
    private val stamp get() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    fun install(ctx: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                javaFile(ctx).writeText("${stamp.format(Date())} wątek ${thread.name}\n${Log.getStackTraceString(e)}")
            } catch (_: Throwable) {
                // Nothing more to do while the process is dying.
            }
            previous?.uncaughtException(thread, e)
        }
    }

    /** Abnormal exits newer than the last one the user dismissed. */
    private fun newExits(ctx: Context): List<ApplicationExitInfo> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        val seen = seenFile(ctx).takeIf { it.exists() }?.readText()?.toLongOrNull() ?: 0L
        val am = ctx.getSystemService(ActivityManager::class.java)
        val bad = setOf(
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        )
        return am.getHistoricalProcessExitReasons(ctx.packageName, 0, 10)
            .filter { it.reason in bad && it.timestamp > seen }
    }

    /** True when there is a crash the user has not seen yet. */
    fun pending(ctx: Context): Boolean =
        (javaFile(ctx).exists() && javaFile(ctx).lastModified() > seenAt(ctx)) || newExits(ctx).isNotEmpty()

    private fun seenAt(ctx: Context) = seenFile(ctx).takeIf { it.exists() }?.readText()?.toLongOrNull() ?: 0L

    fun dismiss(ctx: Context) = seenFile(ctx).writeText(System.currentTimeMillis().toString())

    /** Plain-text report: device, abnormal exits, the last Kotlin crash and the app's log. */
    fun build(ctx: Context): String = buildString {
        appendLine("Notatki offline — raport diagnostyczny ${stamp.format(Date())}")
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        appendLine("Aplikacja ${pi.versionName} (${pi.longVersionCode})")
        appendLine("Telefon ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.SUPPORTED_ABIS.joinToString()}")
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        appendLine("RAM ${mem.totalMem / 1_000_000} MB, wolne ${mem.availMem / 1_000_000} MB, limit sterty ${am.largeMemoryClass} MB")
        // Not Native.systemInfo(): if loading the native library is what crashes, the report must not.
        val features = runCatching {
            File("/proc/cpuinfo").readLines().firstOrNull { it.startsWith("Features") }?.substringAfter(":")?.trim()
        }.getOrNull()
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
        appendLine("CPU ${Runtime.getRuntime().availableProcessors()} rdzeni, $soc: ${features ?: "?"}")
        appendLine("Build pod CPU: ${BuildConfig.CPU_TARGET} (${BuildConfig.CPU_FEATURES}), wątki ${CpuInfo.threads}")
        appendLine()

        if (Build.VERSION.SDK_INT >= 30) {
            appendLine("== Zakończenia procesu ==")
            am.getHistoricalProcessExitReasons(ctx.packageName, 0, 5).forEach { x ->
                appendLine(
                    "${stamp.format(Date(x.timestamp))} reason=${reasonName(x.reason)} status=${x.status} " +
                        "pss=${x.pss / 1000} MB rss=${x.rss / 1000} MB ${x.description ?: ""}",
                )
            }
            appendLine()
        }

        javaFile(ctx).takeIf { it.exists() }?.let {
            appendLine("== Ostatni wyjątek Kotlin ==")
            appendLine(it.readText().take(8000))
            appendLine()
        }

        appendLine("== Log aplikacji ==")
        // An app may read only its own UID's lines, which include the previous,
        // crashed process as long as they are still in the buffer.
        runCatching {
            val p = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "800").redirectErrorStream(true).start()
            p.inputStream.bufferedReader().readText()
        }.onSuccess { append(it.takeLast(60_000)) }.onFailure { appendLine("logcat niedostępny: ${it.message}") }
    }

    private fun reasonName(r: Int) = when (r) {
        ApplicationExitInfo.REASON_CRASH -> "CRASH (Kotlin)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        else -> "reason $r"
    }
}

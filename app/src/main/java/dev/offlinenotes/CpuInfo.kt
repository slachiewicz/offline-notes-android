package dev.offlinenotes

import java.io.File

/** What the phone's CPU offers, read once from /proc and /sys. */
object CpuInfo {
    val features: Set<String> by lazy {
        runCatching {
            File("/proc/cpuinfo").readLines().firstOrNull { it.startsWith("Features") }
                ?.substringAfter(":")?.trim()?.split(Regex("\\s+"))?.toSet()
        }.getOrNull() ?: emptySet()
    }

    /** Features the native library was compiled to use (build property cpuArch) that this phone lacks. */
    val missing: List<String> by lazy {
        BuildConfig.CPU_FEATURES.split(',').filter { it.isNotBlank() && features.isNotEmpty() && it !in features }
    }

    /**
     * Threads for Parakeet and the LLM: the fast cores, at most 6. Slow cores make
     * every step wait for the slowest thread, and more than 6 threads saturate
     * memory bandwidth on a phone without speeding anything up.
     */
    val threads: Int by lazy {
        val fast = if (freqs.isEmpty()) Runtime.getRuntime().availableProcessors() / 2
        else freqs.count { it >= freqs.max() * 7 / 10 }
        fast.coerceIn(2, 6)
    }

    /**
     * Threads for tinyasr: the fastest cluster, but at least 2. Its steps are short, and its
     * author measured no gain past the 2 prime cores of a Snapdragon 8 Elite.
     */
    val primeThreads: Int by lazy {
        if (freqs.isEmpty()) 2 else freqs.count { it >= freqs.max() * 9 / 10 }.coerceIn(2, 4)
    }

    /** Top frequency of each core, in kHz. */
    private val freqs: List<Long> by lazy {
        (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { i ->
            runCatching { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
        }
    }
}

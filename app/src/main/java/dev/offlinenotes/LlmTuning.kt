package dev.offlinenotes

/**
 * llama.cpp context settings for the note model. Reading the transcript (prompt
 * processing) is compute-bound and can use more threads than writing, which is
 * memory-bound; see DebugBench for how the values were measured on a phone.
 */
data class LlmTuning(
    val batch: Int = 512,
    val ubatch: Int = 512,
    /**
     * Every core: reading 2,043 tokens with Bielik Q5_K_M (Q4_0 alike: 10.0-10.8 s against 12.3 s) on a SM8850 (2026-12-19,
     * two alternating rounds) took 14.7 s with 8 threads against 18.6-22.6 s with 6.
     * Writing stays on the fast cores ([CpuInfo.threads]), where it was no slower.
     */
    val threadsBatch: Int = Runtime.getRuntime().availableProcessors(),
    /** llama_flash_attn_type: -1 auto, 0 off, 1 on. */
    val flashAttn: Int = -1,
) {
    override fun toString() = "batch $batch, ubatch $ubatch, threads $threadsBatch, fa $flashAttn"

    companion object {
        val current = LlmTuning()

        /** "512:512:6:-1" as written by the benchmark's variant list. */
        fun parse(s: String): LlmTuning {
            val v = s.trim().split(':').map { it.trim().toInt() }
            require(v.size == 4) { "expected batch:ubatch:threads:fa, got $s" }
            return LlmTuning(v[0], v[1], v[2], v[3])
        }
    }
}

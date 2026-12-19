package dev.offlinenotes

/** Callbacks from native code; both run on the thread that called into [Native]. */
interface NativeListener {
    /**
     * [stage] is [LOADING] (the model file) or [READING] (the prompt), with a
     * percentage; or [PROMPT_TOKENS] or [CONTEXT], with the value itself.
     */
    fun onStage(stage: Int, percent: Int)
    fun onText(bytes: ByteArray)

    companion object {
        const val LOADING = 0
        const val READING = 1
        const val PROMPT_TOKENS = 2
        const val CONTEXT = 3
    }
}

object Native {
    init {
        // The library is built for one CPU generation (build property cpuArch); on an
        // older phone its first vector instruction would kill the app with SIGILL.
        if (CpuInfo.missing.isNotEmpty()) {
            throw UnsupportedOperationException(
                "Ta wersja aplikacji wymaga nowszego procesora (brak: ${CpuInfo.missing.joinToString()}). " +
                    "Zbuduj ją z -PcpuArch=portable.",
            )
        }
        System.loadLibrary("offlinenotes")
    }

    /**
     * Returns the model's answer as UTF-8. Throws IllegalArgumentException with a
     * `PROMPT_TOO_LONG:` message when the prompt does not fit the context window.
     */
    external fun generate(
        modelPath: String,
        system: ByteArray,
        user: ByteArray,
        nCtx: Int,
        maxTokens: Int,
        threads: Int,
        nBatch: Int,
        nUbatch: Int,
        threadsBatch: Int,
        flashAttn: Int,
        listener: NativeListener,
    ): ByteArray

    /**
     * Loads the note model so a later [generate] with the same path skips loading.
     * Blocks; run it off the main thread. Returns the load time in ms, 0 when it
     * was loaded already, -1 when loading failed or was cancelled.
     */
    external fun llmPreload(modelPath: String): Long

    /** Frees the model [llmPreload] or [generate] kept; waits for a load or generation in progress. */
    external fun llmRelease()

    /** Makes the running and every later native call stop until [resetCancel]. */
    external fun cancel()

    /** Clears the cancel flag; called once when a job or a recording starts. */
    external fun resetCancel()

    /** Opens a Whisper model; returns a handle for [whisperChunk]. */
    external fun whisperOpen(modelPath: String): Long

    /**
     * Transcribes one chunk; lines are stamped relative to the start of the
     * recording. [beamSize] 1 is greedy (live), more is beam search (files).
     * Throws CancellationException after [cancel].
     */
    external fun whisperChunk(
        handle: Long,
        samples: FloatArray,
        language: String,
        threads: Int,
        prompt: ByteArray,
        offsetSec: Long,
        beamSize: Int,
    ): ByteArray

    external fun whisperClose(handle: Long)

    /** Percent done of the [whisperChunk] call in progress, 0..100. */
    external fun whisperProgress(): Int

    external fun systemInfo(): String
}

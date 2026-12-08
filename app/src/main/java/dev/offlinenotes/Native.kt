package dev.offlinenotes

/** Callbacks from native code; both run on the thread that called into [Native]. */
interface NativeListener {
    fun onProgress(percent: Int)
    fun onText(bytes: ByteArray)
}

object Native {
    init {
        System.loadLibrary("offlinenotes")
    }

    /** Returns the transcript as UTF-8; streams timestamped segments to [listener]. */
    external fun transcribe(
        modelPath: String,
        samples: FloatArray,
        language: String,
        threads: Int,
        listener: NativeListener,
    ): ByteArray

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
        listener: NativeListener,
    ): ByteArray

    external fun cancel()

    /** Opens a Whisper model for live use; returns a handle for [whisperChunk]. */
    external fun whisperOpen(modelPath: String): Long

    /** Transcribes one chunk; lines are stamped relative to the recording start. */
    external fun whisperChunk(
        handle: Long,
        samples: FloatArray,
        language: String,
        threads: Int,
        prompt: ByteArray,
        offsetSec: Long,
    ): ByteArray

    external fun whisperClose(handle: Long)

    external fun systemInfo(): String
}

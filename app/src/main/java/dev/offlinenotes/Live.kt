package dev.offlinenotes

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class LiveState(
    val active: Boolean = false,
    val text: String = "",      // timestamped lines, as shown on screen
    val queued: Int = 0,        // audio chunks waiting for the model; grows if the phone cannot keep up
    val error: String? = null,
    /** Tentative text of the sentence still being spoken; replaced when it is final. */
    val partial: String = "",
)

/** Transcript finished by [LiveSink.finish]; not [complete] when the model failed on the way. */
data class LiveTranscript(val timestamped: String, val complete: Boolean = true)

/** Takes the microphone stream during a recording and turns it into text; see [SpeechModel.liveSink]. */
interface LiveSink {
    /** Called from the recording thread; must not block it. */
    fun feed(pcm: ShortArray, n: Int)

    /** Transcribes what is left, stops, and returns the whole transcript. */
    fun finish(): LiveTranscript
}

/** The live text on screen: one place, whichever model writes it. */
object Live {
    internal val _state = MutableStateFlow(LiveState())
    val state: StateFlow<LiveState> = _state
}

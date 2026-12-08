package dev.offlinenotes

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

const val SAMPLE_RATE = 16_000

/**
 * Decodes any audio file Android can read (WAV, MP3, M4A/AAC, OGG/Opus — the
 * formats a Plaud export or a phone recorder produces) to 16 kHz mono float,
 * which is what Whisper expects. Decoding and resampling are streamed, so a
 * one-hour 48 kHz stereo file never sits in memory at its original rate.
 */
object AudioDecoder {
    fun decode(ctx: Context, uri: Uri, onProgress: (Float) -> Unit = {}): FloatArray {
        val extractor = MediaExtractor()
        ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { extractor.setDataSource(it.fileDescriptor) }
        try {
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("Plik nie zawiera ścieżki audio")
            extractor.selectTrack(track)
            val inFormat = extractor.getTrackFormat(track)
            val durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else 0L

            val codec = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(inFormat, null, null, 0)
            codec.start()

            var resampler: Resampler? = null
            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmFloat = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            if (durationUs > 0) onProgress(extractor.sampleTime.toFloat() / durationUs)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        resampler = Resampler(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), SAMPLE_RATE)
                    }
                    outIdx >= 0 -> {
                        val out = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.nativeOrder())
                        out.position(info.offset).limit(info.offset + info.size)
                        val r = resampler ?: Resampler(inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE), SAMPLE_RATE)
                            .also { resampler = it }
                        feedMono(out, channels, pcmFloat, r)
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            codec.stop()
            codec.release()
            onProgress(1f)
            return resampler?.result() ?: FloatArray(0)
        } finally {
            extractor.release()
        }
    }

    private fun feedMono(buf: ByteBuffer, channels: Int, pcmFloat: Boolean, r: Resampler) {
        if (pcmFloat) {
            val fb = buf.asFloatBuffer()
            while (fb.remaining() >= channels) {
                var s = 0f
                repeat(channels) { s += fb.get() }
                r.push(s / channels)
            }
        } else {
            val sb = buf.asShortBuffer()
            while (sb.remaining() >= channels) {
                var s = 0f
                repeat(channels) { s += sb.get() / 32768f }
                r.push(s / channels)
            }
        }
    }
}

/**
 * Streaming resampler. Downsampling averages the input samples that fall into
 * each output period (a crude low-pass that is enough for speech recognition);
 * upsampling interpolates linearly.
 */
private class Resampler(private val inRate: Int, private val outRate: Int) {
    private val chunks = ArrayList<FloatArray>()
    private var cur = FloatArray(1 shl 16)
    private var curLen = 0
    private var total = 0L

    private val step = inRate.toDouble() / outRate // input samples per output sample
    private var nextOut = 0.0                    // input position of the next output sample
    private var inPos = 0L
    private var acc = 0.0
    private var accN = 0
    private var prev = 0f

    fun push(x: Float) {
        if (inRate == outRate) {
            emit(x); return
        }
        if (step > 1.0) {
            acc += x; accN++
            if (inPos + 1 >= nextOut + step / 2) {
                emit((acc / accN).toFloat()); acc = 0.0; accN = 0; nextOut += step
            }
        } else {
            while (nextOut <= inPos) {
                val frac = (nextOut - (inPos - 1)).toFloat()
                emit(prev + (x - prev) * frac); nextOut += step
            }
            prev = x
        }
        inPos++
    }

    private fun emit(v: Float) {
        if (curLen == cur.size) {
            chunks.add(cur); cur = FloatArray(1 shl 16); curLen = 0
        }
        cur[curLen++] = v
        total++
    }

    fun result(): FloatArray {
        val out = FloatArray(total.toInt())
        var p = 0
        for (c in chunks) {
            c.copyInto(out, p); p += c.size
        }
        cur.copyInto(out, p, 0, curLen)
        return out
    }
}

/** Minimal 16-bit mono WAV writer used by the recorder. */
class WavWriter(val file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "rw").apply { setLength(0); write(ByteArray(44)) }
    private var dataBytes = 0L

    fun write(pcm: ShortArray, n: Int) {
        val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) bb.putShort(pcm[i])
        raf.write(bb.array())
        dataBytes += n * 2
    }

    override fun close() {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt((36 + dataBytes).toInt()).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        h.putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(dataBytes.toInt())
        raf.seek(0)
        raf.write(h.array())
        raf.close()
    }
}

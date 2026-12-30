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
 * formats a Plaud export or a phone recorder produces) to 16 kHz mono 16-bit
 * PCM in [out], which [PcmWindows] then reads for the speech model a minute
 * at a time. Nothing is held in memory, so the length of the meeting does not matter
 * (an hour is 115 MB on disk).
 */
object AudioDecoder {
    fun decodeToFile(ctx: Context, uri: Uri, out: File, onProgress: (Float) -> Unit = {}) {
        PcmSink(out).use { sink -> decode(ctx, uri, sink, onProgress) }
    }

    private fun decode(ctx: Context, uri: Uri, sink: PcmSink, onProgress: (Float) -> Unit) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            (ctx.contentResolver.openFileDescriptor(uri, "r") ?: error("Nie można otworzyć pliku"))
                .use { extractor.setDataSource(it.fileDescriptor) }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("Plik nie zawiera ścieżki audio")
            extractor.selectTrack(track)
            val inFormat = extractor.getTrackFormat(track)
            val durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else 0L

            codec = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME)!!)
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
                        resampler = Resampler(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), SAMPLE_RATE, sink::write)
                    }
                    outIdx >= 0 -> {
                        val out = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.nativeOrder())
                        out.limit(info.offset + info.size).position(info.offset)
                        val r = resampler ?: Resampler(inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE), SAMPLE_RATE, sink::write)
                            .also { resampler = it }
                        feedMono(out, channels, pcmFloat, r)
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            codec.stop()
            onProgress(1f)
        } finally {
            codec?.release() // also on an error or a cancel thrown from onProgress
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
private class Resampler(private val inRate: Int, private val outRate: Int, private val emit: (Float) -> Unit) {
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

}

/** Buffered writer of 16 kHz mono 16-bit little-endian PCM, without a header. */
internal class PcmSink(file: File) : AutoCloseable {
    private val out = java.io.BufferedOutputStream(java.io.FileOutputStream(file), 1 shl 16)

    fun write(x: Float) {
        val v = (x.coerceIn(-1f, 1f) * 32767f).toInt()
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }

    override fun close() = out.close()
}

/**
 * Reads raw 16 kHz mono PCM16 (from [AudioDecoder.decodeToFile]) as windows of
 * about [windowSec] seconds. Each window ends at the quietest 100 ms in its
 * last 10 seconds, so a cut rarely splits a word.
 */
class PcmWindows(private val file: File, private val windowSec: Int = 60) {
    val totalSamples: Long get() = file.length() / 2

    fun forEach(block: (samples: FloatArray, startSample: Long) -> Unit) {
        val window = windowSec * SAMPLE_RATE
        java.io.RandomAccessFile(file, "r").use { raf ->
            var pos = 0L
            val total = totalSamples
            while (pos < total) {
                val want = minOf(window.toLong(), total - pos).toInt()
                val bytes = ByteArray(want * 2)
                raf.seek(pos * 2)
                raf.readFully(bytes)
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val samples = FloatArray(want) { bb.get() / 32768f }
                val len = if (pos + want < total) quietestCut(samples) else want
                block(if (len == want) samples else samples.copyOf(len), pos)
                pos += len
            }
        }
    }

    private fun quietestCut(s: FloatArray): Int {
        val frame = SAMPLE_RATE / 10
        val from = maxOf(frame, s.size - 10 * SAMPLE_RATE)
        var best = s.size
        var bestEnergy = Double.MAX_VALUE
        var i = from
        while (i + frame <= s.size) {
            var e = 0.0
            for (j in i until i + frame) e += s[j] * s[j]
            if (e < bestEnergy) {
                bestEnergy = e; best = i + frame / 2
            }
            i += frame
        }
        return best
    }
}

/**
 * Minimal 16-bit mono WAV writer used by the recorder. The header is written
 * up front with the largest possible length and corrected on [close], so a
 * file cut short by a crash or a dead battery is still a WAV that decoders
 * read to the end of the file.
 */
class WavWriter(val file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "rw").apply { setLength(0); write(header(Int.MAX_VALUE - 43L)) }
    private var dataBytes = 0L

    private fun header(data: Long): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt((36 + data).toInt()).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        h.putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(data.toInt())
        return h.array()
    }

    fun write(pcm: ShortArray, n: Int) {
        val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) bb.putShort(pcm[i])
        raf.write(bb.array())
        dataBytes += n * 2
    }

    override fun close() {
        raf.seek(0)
        raf.write(header(dataBytes))
        raf.close()
    }
}

/**
 * Compresses a recorder WAV to Opus in OGG (about 11 MB per hour of speech at
 * 24 kb/s, against 115 MB for the WAV). Falls back to AAC in M4A on a phone
 * without an Opus encoder.
 */
object AudioCompressor {
    fun compress(wav: File): File = try {
        encode(wav, MediaFormat.MIMETYPE_AUDIO_OPUS, 24_000, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG, "ogg")
    } catch (e: Exception) {
        encode(wav, MediaFormat.MIMETYPE_AUDIO_AAC, 32_000, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, "m4a")
    }

    private fun encode(wav: File, mime: String, bitrate: Int, container: Int, ext: String): File {
        val out = File(wav.parentFile, wav.nameWithoutExtension + "." + ext)
        val format = MediaFormat.createAudioFormat(mime, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
        }
        val codec = MediaCodec.createEncoderByType(mime)
        var muxer: android.media.MediaMuxer? = null
        var input: java.io.InputStream? = null
        try {
            input = java.io.BufferedInputStream(wav.inputStream())
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = android.media.MediaMuxer(out.path, container)
            var track = -1
            val info = MediaCodec.BufferInfo()
            input.skip(44) // WAV header written by WavWriter
            var bytesRead = 0L
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        val chunk = ByteArray(minOf(buf.capacity(), 4096) and 1.inv())
                        val n = input.read(chunk)
                        val ptsUs = bytesRead / 2 * 1_000_000L / SAMPLE_RATE
                        if (n <= 0) {
                            codec.queueInputBuffer(i, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            buf.clear(); buf.put(chunk, 0, n)
                            codec.queueInputBuffer(i, 0, n, ptsUs, 0)
                            bytesRead += n
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat); muxer.start()
                    }
                    o >= 0 -> {
                        val data = codec.getOutputBuffer(o)!!
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!isConfig && info.size > 0 && track >= 0) muxer.writeSampleData(track, data, info)
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            muxer.stop()
            return out
        } catch (e: Exception) {
            out.delete()
            throw e
        } finally {
            input?.close()
            codec.release()
            muxer?.release()
        }
    }
}

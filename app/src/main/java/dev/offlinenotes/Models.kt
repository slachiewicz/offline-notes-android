package dev.offlinenotes

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * A model file pinned to a Hugging Face commit and checked by SHA-256 after
 * download. Downloading is the only time the app uses the network.
 */
data class ModelFile(
    val fileName: String,
    val repo: String,
    val revision: String,
    val sizeBytes: Long,
    val sha256: String,
    val label: String,
    /** Subfolder of the models folder, for models made of several files with generic names. */
    val dir: String = "",
    /** Path in the repository, when it differs from [fileName]. */
    val remotePath: String = fileName,
    /** Size once unpacked, for a gzip file; [sizeBytes] and [sha256] are of the download. */
    val unpackedBytes: Long? = null,
) {
    val url get() = "https://huggingface.co/$repo/resolve/$revision/$remotePath"
    fun file(ctx: Context): File {
        val base = File(ctx.filesDir, "models")
        return File(if (dir.isEmpty()) base else File(base, dir), fileName)
    }
    fun isReady(ctx: Context) = file(ctx).let { it.exists() && it.length() == (unpackedBytes ?: sizeBytes) }
}

object Models {
    val whisperTurbo = ModelFile(
        fileName = "ggml-large-v3-turbo-q5_0.bin",
        repo = "ggerganov/whisper.cpp",
        revision = "5359861c739e955e79d9a303bcbc70fb988958b1",
        sizeBytes = 574_041_195,
        sha256 = "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2",
        label = "Whisper large-v3-turbo (dokładny)",
    )
    val whisperSmall = ModelFile(
        fileName = "ggml-small-q5_1.bin",
        repo = "ggerganov/whisper.cpp",
        revision = "5359861c739e955e79d9a303bcbc70fb988958b1",
        sizeBytes = 190_085_487,
        sha256 = "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb",
        label = "Whisper small (szybki)",
    )
    // Q4_0, not Q5_K_M: on a SM8850 (2026-12-19) it noted the same 2,043-token
    // transcript in about 17 s against 32 s, and Q5_K_M's note there named Office
    // 365 and SharePoint, which the meeting never mentioned.
    val bielik = ModelFile(
        fileName = "Bielik-1.5B-v3.0-Instruct-Q4_0.gguf",
        repo = "second-state/Bielik-1.5B-v3.0-Instruct-GGUF",
        revision = "6c316d2be07dee472901150c3f3e9d4f725a4706",
        sizeBytes = 914_404_832,
        sha256 = "24caa4825d594d571c531f89d3d0d251c7d0b9a39804175779d6387475a14e67",
        label = "Bielik 1.5B v3 (polski)",
    )
    val gemma = ModelFile(
        fileName = "gemma-3-1b-it-Q4_K_M.gguf",
        repo = "ggml-org/gemma-3-1b-it-GGUF",
        revision = "f9c28bcd85737ffc5aef028638d3341d49869c27",
        sizeBytes = 806_058_240,
        sha256 = "8ccc5cd1f1b3602548715ae25a66ed73fd5dc68a210412eea643eb20eb75a135",
        label = "Gemma 3 1B (English)",
    )

    fun whisper(fast: Boolean) = if (fast) whisperSmall else whisperTurbo

    /** NVIDIA Parakeet TDT 0.6B v3 (CC-BY-4.0), int8, as exported for sherpa-onnx. */
    val parakeetFiles: List<ModelFile> = listOf(
        "encoder.int8.onnx" to (652_282_294L to "1afbe69c1ffdabee94755f42e4daf1d93549131a3da11356bda84fcef0f2c479"),
        "decoder.int8.onnx" to (11_845_274L to "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5"),
        "joiner.int8.onnx" to (6_355_277L to "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98"),
        "tokens.txt" to (93_939L to "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
    ).map { (name, meta) ->
        ModelFile(
            fileName = name,
            repo = "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
            revision = "ed5d745623472f97cfc2e6c2916ee248798fc5a8",
            sizeBytes = meta.first,
            sha256 = meta.second,
            label = "Parakeet v3 ($name)",
            dir = "parakeet-tdt-0.6b-v3",
        )
    }

    /** NVIDIA Nemotron 3.5 ASR Streaming 0.6B (OpenMDW-1.1), int8, 560 ms chunks, for sherpa-onnx. */
    val nemotronFiles: List<ModelFile> = listOf(
        "encoder.int8.onnx" to (657_601_403L to "012e9321373af99021415e0b0eb3ec827b4be3153be6f30d9b448fe65e896e68"),
        "decoder.int8.onnx" to (14_978_075L to "19f9c98fc6d0a2c33a65a43b36fdb2e914c26c0aa9764be3aebc502a1e982fb0"),
        "joiner.int8.onnx" to (9_504_438L to "4101c7c679a0bc30483794b27a059e34e79232aa2068d78d51231a22c8b0d7ce"),
        "tokens.txt" to (131_440L to "729cc103155bafa785f9cd45746cd41cabe97eab7182fc04d594129587958f8a"),
    ).map { (name, meta) ->
        ModelFile(
            fileName = name,
            repo = "csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11",
            revision = "ab43d895f5985b1bbab8b6eac8607fcdc05343f3",
            sizeBytes = meta.first,
            sha256 = meta.second,
            label = "Nemotron 3.5 ($name)",
            dir = "nemotron-3.5-asr-streaming-560ms",
        )
    }

    /** Telegram's tinyasr (Apache 2.0): two int4 language packs, and Silero VAD (MIT) which both use. */
    val tinyasrPolish = tinyasr("pl-cs-sk.tzf", 31_813_763, 39_697_123, "66ecf9a7b787e9dc77e8b1eb56357e38f309101ea8c531825b34961f8da891fd")
    val tinyasrEnglish = tinyasr("en-es-it-pt.tzf", 32_201_841, 36_923_569, "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20")
    val tinyasrVad = tinyasr("silero_vad.onnx", 1_936_861, 2_204_103, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13")

    private fun tinyasr(name: String, sizeBytes: Long, unpackedBytes: Long, sha256: String) = ModelFile(
        fileName = name,
        repo = "TelegramMessenger/TinyASR",
        revision = "0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239",
        sizeBytes = sizeBytes,
        sha256 = sha256,
        label = "tinyasr ($name)",
        dir = "tinyasr",
        remotePath = "models/$name.gz",
        unpackedBytes = unpackedBytes,
    )

    /**
     * Downloads [m] unless it is already present, resuming a partial file, then
     * verifies the hash and unpacks a gzip file. [onProgress] receives a fraction in 0..1.
     */
    suspend fun download(ctx: Context, m: ModelFile, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val target = m.file(ctx)
        if (m.isReady(ctx)) return@withContext
        target.parentFile!!.mkdirs()
        val part = File(target.path + ".part")
        var have = if (part.exists()) part.length() else 0L
        if (have > m.sizeBytes) {
            part.delete(); have = 0
        }

        // A complete .part is left behind when the app dies during the hash check;
        // asking for bytes past its end would only return HTTP 416.
        if (have < m.sizeBytes) fetch(m, part, have, onProgress)
        check(part.length() == m.sizeBytes) { "Pobieranie ${m.fileName} przerwane, spróbuj ponownie" }

        val digest = MessageDigest.getInstance("SHA-256")
        part.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (hex != m.sha256) {
            part.delete()
            error("Niezgodna suma SHA-256 dla ${m.fileName}; plik usunięty, spróbuj ponownie")
        }
        val done = if (m.unpackedBytes == null) part else unpack(part, File(target.path + ".unpacked"), m.unpackedBytes)
        check(done.renameTo(target)) { "Nie udało się zapisać ${target.name}" }
        if (done != part) part.delete()
        onProgress(1f)
    }

    internal fun unpack(gz: File, out: File, expectedBytes: Long): File {
        GZIPInputStream(gz.inputStream()).use { input -> out.outputStream().use { input.copyTo(it) } }
        check(out.length() == expectedBytes) { "Nieoczekiwany rozmiar ${out.name} po rozpakowaniu" }
        return out
    }

    private suspend fun fetch(m: ModelFile, part: File, resumeFrom: Long, onProgress: (Float) -> Unit) = coroutineScope {
        var have = resumeFrom
        var url = URL(m.url)
        var conn: HttpURLConnection
        // Hugging Face redirects to a CDN; follow manually so the Range header survives.
        while (true) {
            conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
            val code = conn.responseCode
            if (code in 300..399) {
                url = URL(url, conn.getHeaderField("Location"))
                conn.disconnect()
                continue
            }
            if (code == 200 && have > 0) {
                have = 0; part.delete() // server ignored Range; start over
            } else if (code != 200 && code != 206) {
                error("HTTP $code dla ${m.fileName}")
            }
            break
        }

        try {
            conn.inputStream.use { input ->
                java.io.FileOutputStream(part, have > 0).use { out ->
                    val buf = ByteArray(1 shl 16)
                    var done = have
                    var lastReport = 0L
                    while (true) {
                        ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport > 4_000_000) {
                            onProgress(done.toFloat() / m.sizeBytes); lastReport = done
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }
}

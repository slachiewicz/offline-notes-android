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
) {
    val url get() = "https://huggingface.co/$repo/resolve/$revision/$fileName"
    fun file(ctx: Context) = File(File(ctx.filesDir, "models"), fileName)
    fun isReady(ctx: Context) = file(ctx).let { it.exists() && it.length() == sizeBytes }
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
    val bielik = ModelFile(
        fileName = "Bielik-1.5B-v3.0-Instruct-Q5_K_M.gguf",
        repo = "second-state/Bielik-1.5B-v3.0-Instruct-GGUF",
        revision = "6c316d2be07dee472901150c3f3e9d4f725a4706",
        sizeBytes = 1_137_800_672,
        sha256 = "ab6ddbd18932ae34df487dc07532dba6fb5d4fac2cc1b66910e3565c556aec37",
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

    /**
     * Downloads [m] unless it is already present, resuming a partial file, then
     * verifies the hash. [onProgress] receives a fraction in 0..1.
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
        check(part.renameTo(target)) { "Nie udało się zapisać ${target.name}" }
        onProgress(1f)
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

package com.localdive.app.model

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ModelPreset(
    val id: String,
    val title: String,
    val subtitle: String,
    val fileName: String,
    val approxSizeLabel: String,
    val downloadUrl: String,
)

object ModelCatalog {
    val presets = listOf(
        ModelPreset(
            id = "gemma4_e2b",
            title = "Gemma 4 E2B (Recommended)",
            subtitle = "Text + Vision + Audio · Best latency on Snapdragon 8 Elite",
            fileName = "gemma-4-E2B-it.litertlm",
            approxSizeLabel = "~2.5 GB",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
        ),
        ModelPreset(
            id = "gemma4_e4b",
            title = "Gemma 4 E4B (Smart Mode)",
            subtitle = "Stronger multi-step reasoning · Fits 12–16 GB OnePlus Pad 3",
            fileName = "gemma-4-E4B-it.litertlm",
            approxSizeLabel = "~3.65 GB",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
        ),
        ModelPreset(
            id = "qwen3_06b",
            title = "Qwen3-0.6B (Ultra-Light)",
            subtitle = "Text-only fallback · Tiny footprint, very fast prefill",
            fileName = "Qwen3-0.6B.litertlm",
            approxSizeLabel = "~614 MB",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
        ),
    )
}

sealed interface DownloadState {
    data object Idle : DownloadState
    data class Downloading(val fileName: String, val downloadedBytes: Long, val totalBytes: Long) : DownloadState
    data class Completed(val filePath: String) : DownloadState
    data class Failed(val message: String) : DownloadState
}

/**
 * Built-in Hugging Face `.litertlm` downloader with streaming writes into app-private filesDir
 * (never bundles huge weights inside the APK). Supports resume via HTTP Range header
 * and validates available storage before downloading.
 */
class ModelDownloader(private val context: Context) {
    private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    @Volatile
    private var cancelFlag = false

    fun modelsDir(): File = File(context.getExternalFilesDir(null) ?: context.filesDir, "models").apply {
        mkdirs()
    }

    fun availableStorageBytes(): Long = runCatching {
        val stat = StatFs(modelsDir().absolutePath)
        stat.availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    fun hasEnoughStorage(requiredBytes: Long, reserveBytes: Long = 512L * 1024L * 1024L): Boolean {
        if (requiredBytes <= 0L) return availableStorageBytes() > reserveBytes
        return availableStorageBytes() >= requiredBytes + reserveBytes
    }

    suspend fun download(preset: ModelPreset): Result<String> = withContext(Dispatchers.IO) {
        cancelFlag = false
        val targetFile = File(modelsDir(), preset.fileName)
        val partFile = File(modelsDir(), "${preset.fileName}.part")

        runCatching {
            val existing = if (partFile.exists()) partFile.length() else 0L
            val conn = (URL(preset.downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                if (existing > 0L) {
                    setRequestProperty("Range", "bytes=$existing-")
                }
            }
            try {
                val code = conn.responseCode
                if (code !in listOf(HttpURLConnection.HTTP_OK, HttpURLConnection.HTTP_PARTIAL)) {
                    error("Download failed (HTTP $code). Check URL or download manually from Hugging Face.")
                }
                val isResume = code == HttpURLConnection.HTTP_PARTIAL
                val startOffset = if (isResume) existing else 0L
                val contentLen = conn.contentLengthLong
                val remainingBytes = if (contentLen > 0L) contentLen else 0L
                val totalBytes = if (contentLen > 0L) startOffset + contentLen else -1L

                if (remainingBytes > 0L && !hasEnoughStorage(remainingBytes)) {
                    val needMb = (remainingBytes + 512L * 1024L * 1024L) / (1024L * 1024L)
                    val freeMb = availableStorageBytes() / (1024L * 1024L)
                    error("Not enough free storage (need ~${needMb} MB including buffer, have ${freeMb} MB).")
                }

                var downloaded = startOffset
                var lastEmit = 0L
                _state.value = DownloadState.Downloading(preset.fileName, downloaded, totalBytes)

                conn.inputStream.use { input ->
                    FileOutputStream(partFile, isResume).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelFlag) error("Download canceled")
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 200L) {
                                lastEmit = now
                                _state.value = DownloadState.Downloading(preset.fileName, downloaded, totalBytes)
                            }
                        }
                    }
                }
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                _state.value = DownloadState.Completed(targetFile.absolutePath)
                targetFile.absolutePath
            } finally {
                conn.disconnect()
            }
        }.onFailure { err ->
            _state.value = DownloadState.Failed(err.message ?: "Download failed")
        }
    }

    fun cancel() {
        cancelFlag = true
    }

    fun reset() {
        _state.value = DownloadState.Idle
    }
}

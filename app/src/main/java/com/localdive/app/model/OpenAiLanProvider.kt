package com.localdive.app.model

import android.util.Base64
import com.localdive.app.core.SettingsSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Zero-dependency OpenAI-compatible LAN client (Ollama, LM Studio, llama.cpp server, vLLM).
 * Still 100% free and private over home Wi-Fi or Tailscale.
 */
class OpenAiLanProvider : ModelProvider {
    @Volatile
    private var activeConnection: HttpURLConnection? = null

    override suspend fun ensureReady(
        settings: SettingsSnapshot,
        onStatus: (ModelStatus) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        onStatus(ModelStatus.Loading("Checking LAN server…"))
        runCatching {
            val base = normalizeBaseUrl(settings.lanBaseUrl)
            val conn = (URL("$base/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 4000
                if (settings.lanApiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${settings.lanApiKey.trim()}")
                }
            }
            activeConnection = conn
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    error("LAN server returned HTTP $code at $base/models")
                }
                onStatus(ModelStatus.Ready("LAN · ${settings.lanModel}"))
            } finally {
                activeConnection = null
                conn.disconnect()
            }
        }.onFailure { err ->
            onStatus(ModelStatus.Error(err.message ?: "LAN connection failed"))
        }
    }

    override suspend fun generateNextAction(
        systemPrompt: String,
        userPrompt: String,
        imageJpeg: ByteArray?,
        settings: SettingsSnapshot,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(settings.lanBaseUrl)
            val payload = JSONObject().apply {
                put("model", settings.lanModel.trim())
                put("temperature", 0.1)
                put("max_tokens", if (settings.enableThinking) 512 else 180)
                put(
                    "messages",
                    JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", systemPrompt))
                        if (imageJpeg != null && imageJpeg.isNotEmpty() && settings.enableVisionFallback) {
                            val b64 = Base64.encodeToString(imageJpeg, Base64.NO_WRAP)
                            put(
                                JSONObject().put("role", "user").put(
                                    "content",
                                    JSONArray().apply {
                                        put(JSONObject().put("type", "text").put("text", userPrompt))
                                        put(
                                            JSONObject()
                                                .put("type", "image_url")
                                                .put(
                                                    "image_url",
                                                    JSONObject().put("url", "data:image/jpeg;base64,$b64"),
                                                )
                                        )
                                    }
                                )
                            )
                        } else {
                            put(JSONObject().put("role", "user").put("content", userPrompt))
                        }
                    }
                )
            }

            val conn = (URL("$base/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 6000
                readTimeout = 45000
                setRequestProperty("Content-Type", "application/json")
                if (settings.lanApiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${settings.lanApiKey.trim()}")
                }
            }
            activeConnection = conn
            try {
                conn.outputStream.use { os ->
                    os.write(payload.toString().toByteArray(Charsets.UTF_8))
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    error("HTTP $code: ${body.take(240)}")
                }
                val root = JSONObject(body)
                val content = root
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .optString("content", "")
                if (content.isBlank()) error("LAN server returned empty content")
                content
            } finally {
                activeConnection = null
                conn.disconnect()
            }
        }
    }

    override fun cancelCurrent() {
        runCatching { activeConnection?.disconnect() }
    }

    override fun release() {
        cancelCurrent()
    }

    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.endsWith("/v1")) trimmed else "$trimmed/v1"
    }
}

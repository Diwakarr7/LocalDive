package com.localdive.app.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ProviderMode(val label: String) {
    ON_DEVICE_LITERT("On-Device (LiteRT-LM)"),
    LAN_OPENAI("Local LAN (Ollama / LM Studio)"),
}

enum class ComputeBackend(val label: String) {
    GPU("GPU (OpenCL / Adreno 830)"),
    CPU("CPU (XNNPACK)"),
}

data class SettingsSnapshot(
    val providerMode: ProviderMode = ProviderMode.ON_DEVICE_LITERT,
    val modelPath: String = "",
    val backend: ComputeBackend = ComputeBackend.GPU,
    val enableMtp: Boolean = true,
    val enableThinking: Boolean = false,
    val enableVisionFallback: Boolean = true,
    val visionMaxEdge: Int = 768,
    val enableDeltaDiff: Boolean = true,
    val enableSkillCache: Boolean = true,
    val maxSteps: Int = 12,
    val maxPromptChars: Int = 5200, // Safely under Adreno FP16 ~2,048 token cliff
    val idleUnloadMinutes: Int = 5,
    val confirmRiskyActions: Boolean = true,
    val strictConfirmAllInputs: Boolean = false,
    val speakStatusTts: Boolean = false,
    val lanBaseUrl: String = "http://192.168.1.100:11434/v1",
    val lanModel: String = "qwen3.5:4b",
    val lanApiKey: String = "",
)

class AppSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("localdive_settings", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(load())
    val state: StateFlow<SettingsSnapshot> = _state.asStateFlow()

    val current: SettingsSnapshot get() = _state.value

    private fun load(): SettingsSnapshot {
        val provider = prefs.getString("provider_mode", null)
            ?.let { runCatching { ProviderMode.valueOf(it) }.getOrNull() }
            ?: ProviderMode.ON_DEVICE_LITERT
        val backend = prefs.getString("backend", null)
            ?.let { runCatching { ComputeBackend.valueOf(it) }.getOrNull() }
            ?: ComputeBackend.GPU

        return SettingsSnapshot(
            providerMode = provider,
            modelPath = prefs.getString("model_path", "") ?: "",
            backend = backend,
            enableMtp = prefs.getBoolean("enable_mtp", true),
            enableThinking = prefs.getBoolean("enable_thinking", false),
            enableVisionFallback = prefs.getBoolean("enable_vision_fallback", true),
            visionMaxEdge = prefs.getInt("vision_max_edge", 768).coerceIn(384, 1024),
            enableDeltaDiff = prefs.getBoolean("enable_delta_diff", true),
            enableSkillCache = prefs.getBoolean("enable_skill_cache", true),
            maxSteps = prefs.getInt("max_steps", 12).coerceIn(3, 30),
            maxPromptChars = prefs.getInt("max_prompt_chars", 5200).coerceIn(1600, 7200),
            idleUnloadMinutes = prefs.getInt("idle_unload_minutes", 5).coerceIn(0, 60),
            confirmRiskyActions = prefs.getBoolean("confirm_risky_actions", true),
            strictConfirmAllInputs = prefs.getBoolean("strict_confirm_all_inputs", false),
            speakStatusTts = prefs.getBoolean("speak_status_tts", false),
            lanBaseUrl = prefs.getString("lan_base_url", "http://192.168.1.100:11434/v1")
                ?: "http://192.168.1.100:11434/v1",
            lanModel = prefs.getString("lan_model", "qwen3.5:4b") ?: "qwen3.5:4b",
            lanApiKey = prefs.getString("lan_api_key", "") ?: "",
        )
    }

    fun update(transform: (SettingsSnapshot) -> SettingsSnapshot) {
        val next = transform(_state.value)
        _state.value = next
        prefs.edit()
            .putString("provider_mode", next.providerMode.name)
            .putString("model_path", next.modelPath)
            .putString("backend", next.backend.name)
            .putBoolean("enable_mtp", next.enableMtp)
            .putBoolean("enable_thinking", next.enableThinking)
            .putBoolean("enable_vision_fallback", next.enableVisionFallback)
            .putInt("vision_max_edge", next.visionMaxEdge)
            .putBoolean("enable_delta_diff", next.enableDeltaDiff)
            .putBoolean("enable_skill_cache", next.enableSkillCache)
            .putInt("max_steps", next.maxSteps)
            .putInt("max_prompt_chars", next.maxPromptChars)
            .putInt("idle_unload_minutes", next.idleUnloadMinutes)
            .putBoolean("confirm_risky_actions", next.confirmRiskyActions)
            .putBoolean("strict_confirm_all_inputs", next.strictConfirmAllInputs)
            .putBoolean("speak_status_tts", next.speakStatusTts)
            .putString("lan_base_url", next.lanBaseUrl.trim())
            .putString("lan_model", next.lanModel.trim())
            .putString("lan_api_key", next.lanApiKey)
            .apply()
    }
}

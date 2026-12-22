package com.localdive.app.model

import com.localdive.app.core.SettingsSnapshot

sealed interface ModelStatus {
    data object Unloaded : ModelStatus
    data class Loading(val detail: String) : ModelStatus
    data class Ready(val label: String) : ModelStatus
    data class Error(val message: String) : ModelStatus
}

interface ModelProvider {
    suspend fun ensureReady(settings: SettingsSnapshot, onStatus: (ModelStatus) -> Unit): Result<Unit>

    suspend fun generateNextAction(
        systemPrompt: String,
        userPrompt: String,
        imageJpeg: ByteArray?,
        settings: SettingsSnapshot,
    ): Result<String>

    fun cancelCurrent()
    fun release()
}

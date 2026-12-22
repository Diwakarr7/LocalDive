package com.localdive.app.model

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import com.localdive.app.core.ComputeBackend
import com.localdive.app.core.SettingsSnapshot
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/**
 * On-device LiteRT-LM inference provider tuned for OnePlus Pad 3 (Snapdragon 8 Elite / Adreno 830):
 *  - Single-thread executor owns Engine + Conversation (prevents JNI session races).
 *  - Close-once guards prevent IllegalStateException during teardown/reload.
 *  - GPU OpenCL backend with automatic CPU fallback.
 *  - MTP speculative decoding toggle for faster decode.
 *  - Fresh short-lived Conversation per step to keep context under ~2,048 tokens (Adreno FP16 safe).
 *  - Idle auto-unload releases multi-GB model RAM after inactivity.
 */
class LiteRtModelProvider(private val context: Context) : ModelProvider {
    private val tag = "LocalDive.LiteRT"
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "localdive-litert").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()

    private var engine: Engine? = null
    private var loadedModelPath: String? = null
    private var loadedBackend: ComputeBackend? = null
    private var loadedMtp: Boolean? = null
    private var loadedVision: Boolean? = null
    @Volatile
    private var activeConversation: Conversation? = null
    @Volatile
    private var lastUsedMs: Long = 0L

    override suspend fun ensureReady(
        settings: SettingsSnapshot,
        onStatus: (ModelStatus) -> Unit,
    ): Result<Unit> = withContext(dispatcher) {
        runCatching {
            val path = settings.modelPath.trim()
            if (path.isEmpty()) {
                error("No .litertlm model selected. Pick or download Gemma 4 E2B first.")
            }
            val file = File(path)
            if (!file.exists() || file.length() < 1024L * 1024L) {
                error("Model file not found or incomplete: $path")
            }

            val alreadyLoaded = engine != null &&
                loadedModelPath == path &&
                loadedBackend == settings.backend &&
                loadedMtp == settings.enableMtp &&
                loadedVision == settings.enableVisionFallback
            if (alreadyLoaded) {
                lastUsedMs = System.currentTimeMillis()
                return@runCatching
            }

            releaseInternal()
            val modelName = file.name
            onStatus(ModelStatus.Loading("Loading $modelName (${settings.backend.name})…"))

            val attempted = if (settings.backend == ComputeBackend.GPU) {
                listOf(ComputeBackend.GPU, ComputeBackend.CPU)
            } else {
                listOf(ComputeBackend.CPU)
            }

            var lastError: Throwable? = null
            for (backendChoice in attempted) {
                val created = tryInitEngine(path, backendChoice, settings)
                if (created.isSuccess) {
                    engine = created.getOrThrow()
                    loadedModelPath = path
                    loadedBackend = backendChoice
                    loadedMtp = settings.enableMtp
                    loadedVision = settings.enableVisionFallback
                    lastUsedMs = System.currentTimeMillis()
                    val fallbackNote = if (backendChoice != settings.backend) " (fallback)" else ""
                    val mtpNote = if (settings.enableMtp && backendChoice == ComputeBackend.GPU) " + MTP" else ""
                    onStatus(ModelStatus.Ready("$modelName · ${backendChoice.name}$mtpNote$fallbackNote"))
                    return@runCatching
                } else {
                    lastError = created.exceptionOrNull()
                    Log.w(tag, "Init failed on $backendChoice", lastError)
                    if (backendChoice == ComputeBackend.GPU) {
                        onStatus(ModelStatus.Loading("GPU init failed, falling back to CPU…"))
                    }
                }
            }
            throw (lastError ?: IllegalStateException("LiteRT-LM failed to initialize."))
        }.onFailure { err ->
            onStatus(ModelStatus.Error(err.message ?: "Model load error"))
        }
    }

    private fun tryInitEngine(
        path: String,
        backendChoice: ComputeBackend,
        settings: SettingsSnapshot,
    ): Result<Engine> = runCatching {
        val backend = if (backendChoice == ComputeBackend.GPU) Backend.GPU() else Backend.CPU()
        val visionBackend = if (settings.enableVisionFallback) {
            if (backendChoice == ComputeBackend.GPU) Backend.GPU() else Backend.CPU()
        } else {
            null
        }
        val cacheDir = File(context.cacheDir, "litert_cache").apply { mkdirs() }.absolutePath
        val specConfig = if (settings.enableMtp && backendChoice == ComputeBackend.GPU) {
            SpeculativeDecodingConfig(mode = SpeculativeDecodingMode.ADAPTIVE)
        } else {
            SpeculativeDecodingConfig(mode = SpeculativeDecodingMode.OFF)
        }

        val config = EngineConfig(
            modelPath = path,
            backend = backend,
            visionBackend = visionBackend,
            cacheDir = cacheDir,
            speculativeDecodingConfig = specConfig,
        )
        val instance = Engine(config)
        instance.initialize()
        instance
    }

    override suspend fun generateNextAction(
        systemPrompt: String,
        userPrompt: String,
        imageJpeg: ByteArray?,
        settings: SettingsSnapshot,
    ): Result<String> = withContext(dispatcher) {
        runCatching {
            val activeEngine = engine ?: error("Engine is not loaded.")
            lastUsedMs = System.currentTimeMillis()

            val convConfig = ConversationConfig(
                systemInstruction = Contents.of(systemPrompt),
                samplerConfig = SamplerConfig(
                    topK = 20,
                    topP = 0.9,
                    temperature = 0.1, // Deterministic JSON actions
                ),
                thinkingConfig = ThinkingConfig(
                    enableThinking = settings.enableThinking,
                    thinkingTokenBudget = if (settings.enableThinking) 512 else 0,
                ),
                automaticToolCalling = false, // Always route actions through Rust safety gate
            )

            activeEngine.createConversation(convConfig).use { conv ->
                activeConversation = conv
                try {
                    val reply = if (imageJpeg != null && imageJpeg.isNotEmpty() && loadedVision == true) {
                        val content = Contents.of(
                            Content.ImageBytes(imageJpeg),
                            Content.Text(userPrompt),
                        )
                        conv.sendMessage(content).toString()
                    } else {
                        conv.sendMessage(userPrompt).toString()
                    }
                    lastUsedMs = System.currentTimeMillis()
                    reply
                } finally {
                    activeConversation = null
                }
            }
        }
    }

    fun unloadIfIdle(idleMinutes: Int): Boolean {
        if (idleMinutes <= 0 || engine == null || activeConversation != null) return false
        val elapsedMs = System.currentTimeMillis() - lastUsedMs
        if (elapsedMs >= idleMinutes * 60_000L) {
            executor.execute { releaseInternal() }
            return true
        }
        return false
    }

    override fun cancelCurrent() {
        runCatching { activeConversation?.cancelProcess() }
    }

    override fun release() {
        executor.execute { releaseInternal() }
    }

    fun shutdown() {
        release()
        executor.shutdown()
    }

    private fun releaseInternal() {
        activeConversation = null
        val old = engine
        engine = null
        loadedModelPath = null
        loadedBackend = null
        loadedMtp = null
        loadedVision = null
        if (old != null) {
            runCatching { old.close() }
                .onFailure { Log.w(tag, "Error closing LiteRT-LM engine", it) }
        }
    }
}

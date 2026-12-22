package com.localdive.app.agent

import android.content.Context
import android.speech.tts.TextToSpeech
import com.localdive.app.accessibility.DiveAccessibilityService
import com.localdive.app.core.AppSettings
import com.localdive.app.core.NativeCore
import com.localdive.app.core.ProviderMode
import com.localdive.app.model.LiteRtModelProvider
import com.localdive.app.model.ModelDownloader
import com.localdive.app.model.ModelProvider
import com.localdive.app.model.ModelStatus
import com.localdive.app.model.OpenAiLanProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class StepLogEntry(
    val id: Long,
    val step: Int,
    val message: String,
    val detail: String = "",
    val kind: Kind = Kind.INFO,
) {
    enum class Kind { INFO, ACTION, FAST_PATH, SAFETY, ERROR, DONE }
}

data class PendingConfirmation(
    val actionLabel: String,
    val reason: String,
    val targetLabel: String,
    val blocked: Boolean,
)

data class AgentUiState(
    val running: Boolean = false,
    val currentGoal: String = "",
    val statusText: String = "Idle",
    val modelStatus: ModelStatus = ModelStatus.Unloaded,
    val pendingConfirmation: PendingConfirmation? = null,
    val logs: List<StepLogEntry> = emptyList(),
    val cachedSkillCount: Int = 0,
    val lastScreenTokens: Int = 0,
    val lastStepDeltaSaved: Boolean = false,
)

/**
 * Orchestrates the Skydive-style local control loop:
 * Observe -> Rust Prune/Diff -> Rust FastPath -> Skill Cache Replay -> Model ->
 * Rust Parse -> Stuck-Loop Guard -> Rust Safety Gate -> Confirm/Block -> Execute -> Learn Skill.
 */
class AgentController(
    private val context: Context,
    private val settings: AppSettings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val liteRtProvider = LiteRtModelProvider(context)
    private val lanProvider = OpenAiLanProvider()
    val downloader = ModelDownloader(context)

    private val skillCachePath: String = File(context.filesDir, "skill_cache.json").absolutePath
    private var activeJob: Job? = null
    private var idleJob: Job? = null
    private var confirmDeferred: CompletableDeferred<Boolean>? = null
    private var logIdCounter = 1L

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val _state = MutableStateFlow(
        AgentUiState(cachedSkillCount = NativeCore.countSkills(skillCachePath))
    )
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
                ttsReady = true
            }
        }
        startIdleWatchdog()
    }

    private fun activeProvider(): ModelProvider = when (settings.current.providerMode) {
        ProviderMode.ON_DEVICE_LITERT -> liteRtProvider
        ProviderMode.LAN_OPENAI -> lanProvider
    }

    fun preloadModel() {
        scope.launch {
            val snap = settings.current
            activeProvider().ensureReady(snap) { status ->
                _state.update { it.copy(modelStatus = status) }
            }
        }
    }

    fun unloadModel() {
        liteRtProvider.release()
        lanProvider.release()
        _state.update { it.copy(modelStatus = ModelStatus.Unloaded) }
        log(0, "Model unloaded to free RAM", kind = StepLogEntry.Kind.INFO)
    }

    fun clearSkillCache() {
        NativeCore.clearSkills(skillCachePath)
        _state.update { it.copy(cachedSkillCount = 0) }
        log(0, "Cleared local skill cache", kind = StepLogEntry.Kind.INFO)
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    fun resolveConfirmation(approved: Boolean) {
        confirmDeferred?.complete(approved)
        confirmDeferred = null
        _state.update { it.copy(pendingConfirmation = null) }
    }

    fun stop() {
        confirmDeferred?.complete(false)
        confirmDeferred = null
        activeJob?.cancel()
        activeJob = null
        liteRtProvider.cancelCurrent()
        lanProvider.cancelCurrent()
        _state.update {
            it.copy(
                running = false,
                pendingConfirmation = null,
                statusText = "Stopped",
            )
        }
        log(0, "Stopped by user", kind = StepLogEntry.Kind.SAFETY)
    }

    fun startGoal(goalRaw: String) {
        val goal = goalRaw.trim()
        if (goal.isEmpty()) return

        stop()
        val a11y = DiveAccessibilityService.instance
        if (a11y == null) {
            log(0, "Enable LocalDive Accessibility Service first", kind = StepLogEntry.Kind.ERROR)
            _state.update { it.copy(statusText = "Accessibility disabled") }
            return
        }
        if (!NativeCore.isLoaded) {
            log(0, "Rust core (liblocaldive_core.so) not loaded", kind = StepLogEntry.Kind.ERROR)
            _state.update { it.copy(statusText = "Rust core missing") }
            return
        }

        activeJob = scope.launch {
            val snap = settings.current
            _state.update {
                it.copy(
                    running = true,
                    currentGoal = goal,
                    statusText = "Thinking…",
                    pendingConfirmation = null,
                )
            }
            log(0, "Goal: \"$goal\"", kind = StepLogEntry.Kind.INFO)
            speakIfEnabled("Starting: $goal")

            try {
                // 1) Rust instant fast-path (<0.1 ms, zero LLM wake-up)
                val fastRaw = NativeCore.tryFastPath(goal, 1)
                if (fastRaw.isNotBlank()) {
                    val fastAction = AgentAction.fromJsonString(fastRaw).getOrNull()
                    if (fastAction != null) {
                        val snapScreen = a11y.captureRawScreen()
                        val pruned = PrunedScreenData.fromJson(
                            NativeCore.pruneUiTree(
                                snapScreen.packageName,
                                snapScreen.rawNodesJson,
                                snapScreen.screenW,
                                snapScreen.screenH,
                            )
                        ).getOrNull()
                        val approved = gateWithSafety(fastAction, pruned, snap)
                        if (approved) {
                            val ok = executeAction(a11y, fastAction, pruned)
                            log(
                                1,
                                "FastPath: ${fastAction.shortLabel}",
                                detail = if (ok) "ok" else "failed",
                                kind = StepLogEntry.Kind.FAST_PATH,
                            )
                            finishGoal(if (ok) "Done: ${fastAction.shortLabel}" else "Fast-path action failed")
                            return@launch
                        } else {
                            finishGoal("Canceled by safety gate")
                            return@launch
                        }
                    }
                }

                // 2) Rust local skill cache replay (zero LLM tokens on repeated safe tasks)
                val startRaw = a11y.captureRawScreen()
                if (snap.enableSkillCache) {
                    val cachedJson = NativeCore.lookupSkill(skillCachePath, startRaw.packageName, goal)
                    if (cachedJson.isNotBlank()) {
                        val obj = JSONObject(cachedJson)
                        val actsArr = obj.optJSONArray("actions") ?: JSONArray()
                        val acts = (0 until actsArr.length()).map {
                            AgentAction.fromJsonObject(actsArr.getJSONObject(it))
                        }
                        if (acts.isNotEmpty()) {
                            log(0, "Replaying cached skill (${acts.size} steps, 0 LLM tokens)", kind = StepLogEntry.Kind.FAST_PATH)
                            var allOk = true
                            for ((idx, act) in acts.withIndex()) {
                                val curRaw = a11y.captureRawScreen()
                                val pruned = PrunedScreenData.fromJson(
                                    NativeCore.pruneUiTree(
                                        curRaw.packageName,
                                        curRaw.rawNodesJson,
                                        curRaw.screenW,
                                        curRaw.screenH,
                                    )
                                ).getOrNull()
                                if (!gateWithSafety(act, pruned, snap)) {
                                    finishGoal("Skill replay stopped for safety")
                                    return@launch
                                }
                                if (!executeAction(a11y, act, pruned)) {
                                    allOk = false
                                    break
                                }
                                log(idx + 1, "Replay: ${act.shortLabel}", kind = StepLogEntry.Kind.FAST_PATH)
                                delay(550)
                            }
                            if (allOk) {
                                finishGoal("Replayed cached skill cleanly")
                                return@launch
                            }
                            log(0, "Cached skill drifted — falling back to live model", kind = StepLogEntry.Kind.INFO)
                        }
                    }
                }

                // 3) Ensure local model provider (LiteRT-LM GPU+MTP or LAN Ollama/LM Studio) is ready
                val provider = activeProvider()
                val ready = provider.ensureReady(snap) { status ->
                    _state.update { it.copy(modelStatus = status) }
                }
                if (ready.isFailure) {
                    val msg = ready.exceptionOrNull()?.message ?: "Model unavailable"
                    log(0, msg, kind = StepLogEntry.Kind.ERROR)
                    finishGoal(msg)
                    return@launch
                }

                val systemPrompt = NativeCore.systemPrompt()
                val historyLines = mutableListOf<String>()
                val historyPairs = mutableListOf<Pair<String, String>>()
                val recordedActions = mutableListOf<AgentAction>()
                var prevScreen: PrunedScreenData? = null

                for (step in 1..snap.maxSteps) {
                    if (!isActive) break
                    _state.update { it.copy(statusText = "Step $step/${snap.maxSteps}: Observing…") }

                    val rawScreen = a11y.captureRawScreen()
                    val pruned = PrunedScreenData.fromJson(
                        NativeCore.pruneUiTree(
                            packageName = rawScreen.packageName,
                            rawNodesJson = rawScreen.rawNodesJson,
                            screenW = rawScreen.screenW,
                            screenH = rawScreen.screenH,
                            maxElements = 60,
                            maxChars = 3400,
                        )
                    ).getOrElse { err ->
                        log(step, "UI prune error: ${err.message}", kind = StepLogEntry.Kind.ERROR)
                        break
                    }

                    // UI-tree delta diffing (saves 2-3x prefill tokens on repeated screens)
                    var screenText = pruned.compactText
                    var deltaUsed = false
                    if (snap.enableDeltaDiff && prevScreen != null) {
                        val diffJson = NativeCore.computeScreenDiff(
                            prevScreen.packageName,
                            prevScreen.elementsJson,
                            pruned.packageName,
                            pruned.elementsJson,
                            pruned.compactText,
                        )
                        val diffObj = runCatching { JSONObject(diffJson) }.getOrNull()
                        if (diffObj != null && diffObj.optBoolean("is_delta", false)) {
                            screenText = diffObj.optString("compact_text", pruned.compactText)
                            deltaUsed = true
                        }
                    }

                    _state.update {
                        it.copy(
                            lastScreenTokens = (screenText.length + 3) / 4,
                            lastStepDeltaSaved = deltaUsed,
                            statusText = "Step $step/${snap.maxSteps}: Reasoning…",
                        )
                    }

                    val attachShot = snap.enableVisionFallback && pruned.ambiguousVisualUi
                    val screenshotJpeg = if (attachShot) {
                        a11y.captureDownscaledScreenshot(snap.visionMaxEdge)
                    } else {
                        null
                    }

                    val histJson = JSONArray(historyLines).toString()
                    val userPrompt = NativeCore.buildTurnPrompt(
                        goal = goal,
                        step = step,
                        maxSteps = snap.maxSteps,
                        compactScreen = screenText,
                        historyJson = histJson,
                        maxHistory = 5,
                        maxPromptChars = snap.maxPromptChars,
                    )

                    val startMs = System.currentTimeMillis()
                    val rawReply = provider.generateNextAction(systemPrompt, userPrompt, screenshotJpeg, snap)
                    val latencyMs = System.currentTimeMillis() - startMs

                    if (rawReply.isFailure) {
                        log(step, "Model error: ${rawReply.exceptionOrNull()?.message}", kind = StepLogEntry.Kind.ERROR)
                        finishGoal("Model error")
                        return@launch
                    }

                    val parsedJson = NativeCore.parseAction(rawReply.getOrThrow())
                    val action = AgentAction.fromJsonString(parsedJson).getOrElse { err ->
                        log(step, "Parse error: ${err.message}", detail = rawReply.getOrThrow().take(120), kind = StepLogEntry.Kind.ERROR)
                        historyLines.add("invalid_json -> retry with single JSON object")
                        prevScreen = pruned
                        continue
                    }

                    if (action is AgentAction.Done) {
                        if (snap.enableSkillCache && recordedActions.isNotEmpty()) {
                            val saved = NativeCore.saveSkill(
                                skillCachePath,
                                startRaw.packageName,
                                goal,
                                AgentAction.listToJsonArray(recordedActions),
                            )
                            if (saved) {
                                _state.update { it.copy(cachedSkillCount = NativeCore.countSkills(skillCachePath)) }
                            }
                        }
                        log(step, "Done: ${action.summary}", detail = "${latencyMs}ms", kind = StepLogEntry.Kind.DONE)
                        speakIfEnabled(action.summary)
                        finishGoal(action.summary)
                        return@launch
                    }

                    if (action is AgentAction.AskUser) {
                        log(step, "Needs input: ${action.question}", kind = StepLogEntry.Kind.SAFETY)
                        speakIfEnabled(action.question)
                        finishGoal(action.question)
                        return@launch
                    }

                    // Stuck-loop guard in Rust
                    val pairsJson = JSONArray().apply {
                        historyPairs.forEach { (h, a) ->
                            put(JSONArray().put(h).put(a))
                        }
                    }.toString()
                    if (NativeCore.isStuckLoop(pairsJson, pruned.screenHash, action.shortLabel)) {
                        log(step, "Paused: repeated ${action.shortLabel} on unchanged screen", kind = StepLogEntry.Kind.SAFETY)
                        finishGoal("Stuck loop detected — paused")
                        return@launch
                    }

                    // Rust human-in-the-loop safety gate
                    val approved = gateWithSafety(action, pruned, snap)
                    if (!approved) {
                        log(step, "Blocked/Canceled: ${action.shortLabel}", kind = StepLogEntry.Kind.SAFETY)
                        finishGoal("Stopped at safety gate")
                        return@launch
                    }

                    val ok = executeAction(a11y, action, pruned)
                    val visionTag = if (screenshotJpeg != null) " · vision" else ""
                    val deltaTag = if (deltaUsed) " · delta" else ""
                    log(
                        step,
                        "${action.shortLabel} ${if (action.reason.isNotBlank()) "— ${action.reason}" else ""}",
                        detail = "${latencyMs}ms$visionTag$deltaTag · ${if (ok) "ok" else "failed"}",
                        kind = StepLogEntry.Kind.ACTION,
                    )

                    recordedActions.add(action)
                    historyLines.add("${action.shortLabel} -> ${if (ok) "ok" else "failed"}")
                    historyPairs.add(pruned.screenHash to action.shortLabel)
                    prevScreen = pruned
                    delay(if (action is AgentAction.Wait) action.ms else 650L)
                }

                finishGoal("Reached max steps (${snap.maxSteps})")
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                log(0, "Unexpected error: ${t.message}", kind = StepLogEntry.Kind.ERROR)
                finishGoal("Error: ${t.message}")
            }
        }
    }

    private suspend fun gateWithSafety(
        action: AgentAction,
        pruned: PrunedScreenData?,
        snap: com.localdive.app.core.SettingsSnapshot,
    ): Boolean {
        val verdictJson = NativeCore.evaluateSafety(
            actionJson = action.toJson().toString(),
            elementsJson = pruned?.elementsJson ?: "[]",
            packageName = pruned?.packageName ?: "",
            hasPasswordField = pruned?.hasPasswordField ?: false,
            confirmRiskyActions = snap.confirmRiskyActions,
            strictConfirmAllInputs = snap.strictConfirmAllInputs,
        )
        val verdict = SafetyVerdict.fromJson(verdictJson)
        return when (verdict.level) {
            RiskLevel.SAFE -> true
            RiskLevel.BLOCK -> {
                _state.update {
                    it.copy(
                        pendingConfirmation = PendingConfirmation(
                            actionLabel = action.shortLabel,
                            reason = verdict.reason,
                            targetLabel = verdict.targetLabel,
                            blocked = true,
                        ),
                        statusText = "Paused (password/OTP)",
                    )
                }
                speakIfEnabled("Paused for your privacy. Please enter the password or OTP yourself.")
                val wait = CompletableDeferred<Boolean>()
                confirmDeferred = wait
                wait.await()
                false // Never auto-execute blocked secret actions
            }
            RiskLevel.CONFIRM -> {
                _state.update {
                    it.copy(
                        pendingConfirmation = PendingConfirmation(
                            actionLabel = action.shortLabel,
                            reason = verdict.reason,
                            targetLabel = verdict.targetLabel,
                            blocked = false,
                        ),
                        statusText = "Waiting for approval…",
                    )
                }
                speakIfEnabled("Please confirm: ${verdict.reason}")
                val wait = CompletableDeferred<Boolean>()
                confirmDeferred = wait
                wait.await()
            }
        }
    }

    private suspend fun executeAction(
        a11y: DiveAccessibilityService,
        action: AgentAction,
        pruned: PrunedScreenData?,
    ): Boolean = when (action) {
        is AgentAction.Tap -> {
            val target = pruned?.elements?.firstOrNull { it.id == action.id } ?: return false
            a11y.tap(target.cx, target.cy)
        }
        is AgentAction.TapXy -> a11y.tap(action.x, action.y)
        is AgentAction.Type -> {
            val target = action.id?.let { id -> pruned?.elements?.firstOrNull { it.id == id } }
            a11y.typeText(target?.cx, target?.cy, action.text, action.submit)
        }
        is AgentAction.Scroll -> a11y.scroll(action.direction)
        is AgentAction.OpenApp -> a11y.openAppByName(action.app)
        is AgentAction.Global -> a11y.performGlobalKey(action.key)
        is AgentAction.Wait -> {
            delay(action.ms)
            true
        }
        is AgentAction.AskUser, is AgentAction.Done -> true
    }

    private fun finishGoal(status: String) {
        activeJob = null
        _state.update {
            it.copy(
                running = false,
                pendingConfirmation = null,
                statusText = status,
            )
        }
    }

    private fun log(
        step: Int,
        message: String,
        detail: String = "",
        kind: StepLogEntry.Kind = StepLogEntry.Kind.INFO,
    ) {
        val entry = StepLogEntry(logIdCounter++, step, message, detail, kind)
        _state.update { cur ->
            val updated = (listOf(entry) + cur.logs).take(60)
            cur.copy(logs = updated)
        }
    }

    private fun speakIfEnabled(text: String) {
        if (!settings.current.speakStatusTts || !ttsReady) return
        runCatching { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "localdive_tts") }
    }

    private fun startIdleWatchdog() {
        idleJob?.cancel()
        idleJob = scope.launch {
            while (isActive) {
                delay(60_000L)
                if (!_state.value.running && liteRtProvider.unloadIfIdle(settings.current.idleUnloadMinutes)) {
                    _state.update { it.copy(modelStatus = ModelStatus.Unloaded) }
                    log(0, "Auto-unloaded idle model to free RAM", kind = StepLogEntry.Kind.INFO)
                }
            }
        }
    }

    fun shutdown() {
        stop()
        idleJob?.cancel()
        liteRtProvider.shutdown()
        lanProvider.release()
        tts?.shutdown()
    }
}

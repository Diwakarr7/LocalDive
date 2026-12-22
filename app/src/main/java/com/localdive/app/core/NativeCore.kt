package com.localdive.app.core

import android.util.Log

/**
 * JNI bridge to `liblocaldive_core.so` (Rust + fast_image_resize NEON SIMD).
 * Keeps hot-path UI pruning, delta diffing, prompt budgeting, JSON parsing,
 * skill caching, and safety gating completely off the JVM GC path.
 */
object NativeCore {
    private const val TAG = "LocalDive.NativeCore"

    val isLoaded: Boolean = try {
        System.loadLibrary("localdive_core")
        true
    } catch (t: Throwable) {
        Log.e(TAG, "Failed to load liblocaldive_core.so", t)
        false
    }

    fun version(): String = if (isLoaded) nativeVersion() else "unavailable (JNI not loaded)"
    fun systemPrompt(): String = if (isLoaded) nativeSystemPrompt() else ""

    fun pruneUiTree(
        packageName: String,
        rawNodesJson: String,
        screenW: Int,
        screenH: Int,
        maxElements: Int = 60,
        maxChars: Int = 3400,
    ): String = nativePruneUiTree(packageName, rawNodesJson, screenW, screenH, maxElements, maxChars)

    fun computeScreenDiff(
        prevPackage: String,
        prevElementsJson: String,
        currPackage: String,
        currElementsJson: String,
        currCompactText: String,
    ): String = nativeComputeScreenDiff(
        prevPackage,
        prevElementsJson,
        currPackage,
        currElementsJson,
        currCompactText,
    )

    fun buildTurnPrompt(
        goal: String,
        step: Int,
        maxSteps: Int,
        compactScreen: String,
        historyJson: String,
        maxHistory: Int = 5,
        maxPromptChars: Int = 5200,
    ): String = nativeBuildTurnPrompt(
        goal,
        step,
        maxSteps,
        compactScreen,
        historyJson,
        maxHistory,
        maxPromptChars,
    )

    fun parseAction(rawModelOutput: String): String = nativeParseAction(rawModelOutput)

    fun tryFastPath(goal: String, step: Int): String = nativeTryFastPath(goal, step)

    fun evaluateSafety(
        actionJson: String,
        elementsJson: String,
        packageName: String,
        hasPasswordField: Boolean,
        confirmRiskyActions: Boolean,
        strictConfirmAllInputs: Boolean,
    ): String = nativeEvaluateSafety(
        actionJson,
        elementsJson,
        packageName,
        hasPasswordField,
        confirmRiskyActions,
        strictConfirmAllInputs,
    )

    fun isStuckLoop(
        historyPairsJson: String,
        currentHash: String,
        currentAction: String,
    ): Boolean = nativeIsStuckLoop(historyPairsJson, currentHash, currentAction)

    fun lookupSkill(cachePath: String, startPackage: String, goal: String): String =
        nativeLookupSkill(cachePath, startPackage, goal)

    fun saveSkill(
        cachePath: String,
        startPackage: String,
        goal: String,
        actionsJson: String,
    ): Boolean = nativeSaveSkill(cachePath, startPackage, goal, actionsJson)

    fun countSkills(cachePath: String): Int = if (isLoaded) nativeCountSkills(cachePath) else 0

    fun clearSkills(cachePath: String): Boolean = if (isLoaded) nativeClearSkills(cachePath) else false

    fun downscaleRgbaToJpeg(
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxEdge: Int = 768,
        quality: Int = 72,
    ): ByteArray = nativeDownscaleRgbaToJpeg(rgbaBytes, width, height, maxEdge, quality)

    private external fun nativeVersion(): String
    private external fun nativeSystemPrompt(): String
    private external fun nativePruneUiTree(
        packageName: String,
        rawNodesJson: String,
        screenW: Int,
        screenH: Int,
        maxElements: Int,
        maxChars: Int,
    ): String
    private external fun nativeComputeScreenDiff(
        prevPackage: String,
        prevElementsJson: String,
        currPackage: String,
        currElementsJson: String,
        currCompactText: String,
    ): String
    private external fun nativeBuildTurnPrompt(
        goal: String,
        step: Int,
        maxSteps: Int,
        compactScreen: String,
        historyJson: String,
        maxHistory: Int,
        maxPromptChars: Int,
    ): String
    private external fun nativeParseAction(rawModelOutput: String): String
    private external fun nativeTryFastPath(goal: String, step: Int): String
    private external fun nativeEvaluateSafety(
        actionJson: String,
        elementsJson: String,
        packageName: String,
        hasPasswordField: Boolean,
        confirmRiskyActions: Boolean,
        strictConfirmAllInputs: Boolean,
    ): String
    private external fun nativeIsStuckLoop(
        historyPairsJson: String,
        currentHash: String,
        currentAction: String,
    ): Boolean
    private external fun nativeLookupSkill(
        cachePath: String,
        startPackage: String,
        goal: String,
    ): String
    private external fun nativeSaveSkill(
        cachePath: String,
        startPackage: String,
        goal: String,
        actionsJson: String,
    ): Boolean
    private external fun nativeCountSkills(cachePath: String): Int
    private external fun nativeClearSkills(cachePath: String): Boolean
    private external fun nativeDownscaleRgbaToJpeg(
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxEdge: Int,
        quality: Int,
    ): ByteArray
}

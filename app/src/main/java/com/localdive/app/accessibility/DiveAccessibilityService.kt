package com.localdive.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.localdive.app.core.NativeCore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import kotlin.coroutines.resume

data class RawScreenSnapshot(
    val packageName: String,
    val rawNodesJson: String,
    val screenW: Int,
    val screenH: Int,
)

/**
 * Thin AccessibilityService bridging Android UI trees, multi-window Open Canvas split-screen,
 * gestures, global actions, and Android 11+ takeScreenshot() to the Rust core.
 */
class DiveAccessibilityService : AccessibilityService() {
    private var tapOverlay: TapIndicatorOverlay? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        tapOverlay = TapIndicatorOverlay(this)
        _isConnected.value = true
        Log.i(TAG, "LocalDive AccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Pull-based observation in AgentController keeps CPU idle when no task runs.
    }

    override fun onInterrupt() {
        Log.w(TAG, "AccessibilityService interrupted")
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            _isConnected.value = false
        }
        tapOverlay = null
        super.onDestroy()
    }

    fun currentDisplaySize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    /**
     * Captures interactive UI nodes across ALL application windows (excluding LocalDive's own
     * overlay pill), tagging split-screen panes as "L"/"R" (OnePlus Pad 3 Open Canvas aware).
     */
    fun captureRawScreen(): RawScreenSnapshot {
        val (screenW, screenH) = currentDisplaySize()
        val arr = JSONArray()
        var activePkg = ""

        val appWindows = windows
            ?.filter { w ->
                w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    w.root != null &&
                    w.root?.packageName?.toString() != packageName
            }
            .orEmpty()

        if (appWindows.size >= 2) {
            val sorted = appWindows.sortedBy {
                val r = Rect()
                it.getBoundsInScreen(r)
                r.left
            }
            for ((idx, win) in sorted.take(2).withIndex()) {
                val pane = if (idx == 0) "L" else "R"
                val root = win.root ?: continue
                if (activePkg.isEmpty()) activePkg = root.packageName?.toString().orEmpty()
                traverseNode(root, pane, arr, 0, 260)
            }
            activePkg = "split:${sorted.joinToString("+") { it.root?.packageName?.toString().orEmpty() }}"
        } else {
            val root = appWindows.firstOrNull()?.root ?: rootInActiveWindow
            if (root != null && root.packageName?.toString() != packageName) {
                activePkg = root.packageName?.toString().orEmpty()
                traverseNode(root, "", arr, 0, 260)
            }
        }

        return RawScreenSnapshot(
            packageName = activePkg,
            rawNodesJson = arr.toString(),
            screenW = screenW,
            screenH = screenH,
        )
    }

    private fun traverseNode(
        node: AccessibilityNodeInfo,
        pane: String,
        out: JSONArray,
        depth: Int,
        maxNodes: Int,
    ) {
        if (depth > 28 || out.length() >= maxNodes) return
        val rect = Rect()
        node.getBoundsInScreen(rect)

        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val hasSignal = node.isClickable || node.isScrollable || node.isEditable ||
            node.isPassword || text.isNotBlank() || desc.isNotBlank()

        if (hasSignal && node.isVisibleToUser) {
            val obj = JSONObject()
                .put("text", text)
                .put("desc", desc)
                .put("view_id", node.viewIdResourceName.orEmpty())
                .put("class_name", node.className?.toString().orEmpty())
                .put("package_name", node.packageName?.toString().orEmpty())
                .put("pane", pane)
                .put("bounds", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
                .put("clickable", node.isClickable)
                .put("scrollable", node.isScrollable)
                .put("editable", node.isEditable)
                .put("enabled", node.isEnabled)
                .put("password", node.isPassword)
                .put("focused", node.isFocused)
                .put("visible", true)
            if (node.isCheckable) {
                val checked = if (Build.VERSION.SDK_INT >= 36) {
                    node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
                } else {
                    @Suppress("DEPRECATION")
                    node.isChecked
                }
                obj.put("checked", checked)
            }
            out.put(obj)
        }

        for (i in 0 until node.childCount) {
            if (out.length() >= maxNodes) break
            val child = node.getChild(i) ?: continue
            traverseNode(child, pane, out, depth + 1, maxNodes)
        }
    }

    suspend fun tap(x: Int, y: Int): Boolean {
        val (w, h) = currentDisplaySize()
        val clampedX = x.coerceIn(1, w - 1).toFloat()
        val clampedY = y.coerceIn(1, h - 1).toFloat()
        tapOverlay?.showTap(clampedX.toInt(), clampedY.toInt())
        val path = Path().apply { moveTo(clampedX, clampedY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 70))
            .build()
        return dispatchGestureAwait(gesture)
    }

    suspend fun scroll(direction: String): Boolean {
        val (w, h) = currentDisplaySize()
        val cx = w / 2f
        val cy = h / 2f
        val (sx, sy, ex, ey) = when (direction.lowercase()) {
            "down" -> listOf(cx, h * 0.72f, cx, h * 0.28f)
            "up" -> listOf(cx, h * 0.28f, cx, h * 0.72f)
            "left" -> listOf(w * 0.78f, cy, w * 0.22f, cy)
            "right" -> listOf(w * 0.22f, cy, w * 0.78f, cy)
            else -> listOf(cx, h * 0.72f, cx, h * 0.28f)
        }
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 260))
            .build()
        return dispatchGestureAwait(gesture)
    }

    suspend fun typeText(targetX: Int?, targetY: Int?, text: String, submit: Boolean): Boolean {
        if (targetX != null && targetY != null) {
            tap(targetX, targetY)
            kotlinx.coroutines.delay(180)
        }
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok && submit) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
            }
            if (ok) return true
        }
        return false
    }

    fun performGlobalKey(key: String): Boolean {
        val action = when (key.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(action)
    }

    fun openAppByName(appName: String): Boolean {
        val target = appName.trim().lowercase()
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)

        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().trim().lowercase() == target
        } ?: apps.firstOrNull {
            it.loadLabel(pm).toString().trim().lowercase().contains(target)
        } ?: apps.firstOrNull {
            it.activityInfo.packageName.lowercase().contains(target)
        } ?: return false

        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return true
    }

    /**
     * Captures the screen via Android 11+ takeScreenshot() and downscales in Rust (NEON SIMD)
     * to a compact JPEG (default 768 px long edge) so OnePlus Pad 3 3.4K frames stay snappy.
     */
    suspend fun captureDownscaledScreenshot(maxEdge: Int): ByteArray? = suspendCancellableCoroutine { cont ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val jpeg = runCatching {
                        val hwBuffer = result.hardwareBuffer
                        val colorSpace = result.colorSpace
                        val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                        val soft = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                        hwBitmap?.recycle()
                        hwBuffer.close()
                        if (soft == null) return@runCatching null
                        val buf = ByteBuffer.allocate(soft.byteCount)
                        soft.copyPixelsToBuffer(buf)
                        val w = soft.width
                        val h = soft.height
                        soft.recycle()
                        NativeCore.downscaleRgbaToJpeg(buf.array(), w, h, maxEdge, 72)
                    }.getOrNull()
                    if (cont.isActive) cont.resume(jpeg?.takeIf { it.isNotEmpty() })
                }

                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "takeScreenshot failed: code=$errorCode")
                    if (cont.isActive) cont.resume(null)
                }
            }
        )
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null,
            )
            if (!dispatched && cont.isActive) cont.resume(false)
        }

    companion object {
        private const val TAG = "LocalDive.A11y"

        @Volatile
        var instance: DiveAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}

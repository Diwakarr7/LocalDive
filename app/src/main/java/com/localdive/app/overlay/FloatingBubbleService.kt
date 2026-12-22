package com.localdive.app.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.localdive.app.LocalDiveApp
import com.localdive.app.agent.AgentUiState
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Lightweight Skydive-style floating pill overlay with voice + text input, live status chip,
 * one-tap Stop button, and inline human-in-the-loop Confirmation / Block card.
 *
 * Uses native Android Views (not a Compose root) to keep overlay RAM footprint under ~5 MB!
 */
class FloatingBubbleService : LifecycleService() {
    private lateinit var wm: WindowManager
    private lateinit var rootContainer: LinearLayout
    private lateinit var pillView: TextView
    private lateinit var panelView: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var inputView: EditText
    private lateinit var stopButton: Button
    private lateinit var confirmCard: LinearLayout
    private lateinit var confirmTitle: TextView
    private lateinit var confirmReason: TextView
    private lateinit var approveButton: Button
    private lateinit var cancelConfirmButton: Button
    private lateinit var layoutParams: WindowManager.LayoutParams

    private var expanded = false
    private var speechRecognizer: SpeechRecognizer? = null

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundCompat()
        buildOverlay()
        observeState()
        isRunning = true
    }

    override fun onDestroy() {
        isRunning = false
        speechRecognizer?.destroy()
        speechRecognizer = null
        if (::rootContainer.isInitialized) {
            runCatching { wm.removeView(rootContainer) }
        }
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val channelId = "localdive_overlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "LocalDive Overlay",
                NotificationManager.IMPORTANCE_LOW,
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("LocalDive Active")
            .setContentText("Tap the floating pill to give a voice or text command.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        startForeground(101, notif)
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics,
    ).toInt()

    private fun roundedBg(hex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun buildOverlay() {
        val controller = LocalDiveApp.instance.controller

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }

        pillView = TextView(this).apply {
            text = "Dive"
            setTextColor(Color.parseColor("#E0F2FE"))
            textSize = 13f
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = roundedBg("#E60B1220", 24, "#38BDF8")
            elevation = dp(6).toFloat()
        }

        panelView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBg("#F20F172A", 18, "#334155")
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(320), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }

        statusView = TextView(this).apply {
            text = "Idle"
            setTextColor(Color.parseColor("#7DD3FC"))
            textSize = 12f
        }

        inputView = EditText(this).apply {
            hint = "Ask LocalDive (e.g. Open Settings)…"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14f
            imeOptions = EditorInfo.IME_ACTION_GO
            setSingleLine(true)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    val cmd = text.toString()
                    setText("")
                    controller.startGoal(cmd)
                    true
                } else false
            }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }

        val voiceBtn = Button(this).apply {
            text = "Mic"
            setTextColor(Color.WHITE)
            background = roundedBg("#0284C7", 12)
            setOnClickListener { startVoiceInput() }
        }
        val runBtn = Button(this).apply {
            text = "Run"
            setTextColor(Color.WHITE)
            background = roundedBg("#0EA5E9", 12)
            setOnClickListener {
                val cmd = inputView.text.toString()
                inputView.setText("")
                controller.startGoal(cmd)
            }
        }
        stopButton = Button(this).apply {
            text = "Stop"
            setTextColor(Color.WHITE)
            background = roundedBg("#DC2626", 12)
            setOnClickListener { controller.stop() }
        }
        val btnParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
            marginEnd = dp(6)
        }
        btnRow.addView(voiceBtn, btnParams)
        btnRow.addView(runBtn, btnParams)
        btnRow.addView(stopButton, LinearLayout.LayoutParams(0, dp(40), 1f))

        confirmCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBg("#2A1810", 12, "#F59E0B")
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(10)
            }
        }
        confirmTitle = TextView(this).apply {
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 13f
        }
        confirmReason = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(0, dp(4), 0, dp(8))
        }
        val confirmRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        approveButton = Button(this).apply {
            text = "Approve"
            setTextColor(Color.WHITE)
            background = roundedBg("#16A34A", 10)
            setOnClickListener { controller.resolveConfirmation(true) }
        }
        cancelConfirmButton = Button(this).apply {
            text = "Cancel"
            setTextColor(Color.WHITE)
            background = roundedBg("#475569", 10)
            setOnClickListener { controller.resolveConfirmation(false) }
        }
        confirmRow.addView(approveButton, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        confirmRow.addView(cancelConfirmButton, LinearLayout.LayoutParams(0, dp(38), 1f))
        confirmCard.addView(confirmTitle)
        confirmCard.addView(confirmReason)
        confirmCard.addView(confirmRow)

        panelView.addView(statusView)
        panelView.addView(inputView)
        panelView.addView(btnRow)
        panelView.addView(confirmCard)

        rootContainer.addView(pillView)
        rootContainer.addView(panelView)

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(20)
            y = dp(120)
        }

        setupDragAndTap()
        wm.addView(rootContainer, layoutParams)
    }

    private fun setupDragAndTap() {
        var initX = 0
        var initY = 0
        var downX = 0f
        var downY = 0f
        var dragged = false

        pillView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = layoutParams.x
                    initY = layoutParams.y
                    downX = event.rawX
                    downY = event.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (downX - event.rawX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) dragged = true
                    layoutParams.x = (initX + dx).coerceAtLeast(0)
                    layoutParams.y = (initY + dy).coerceAtLeast(0)
                    runCatching { wm.updateViewLayout(rootContainer, layoutParams) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        expanded = !expanded
                        panelView.visibility = if (expanded) View.VISIBLE else View.GONE
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            LocalDiveApp.instance.controller.state.collect { state ->
                render(state)
            }
        }
    }

    private fun render(state: AgentUiState) {
        statusView.text = state.statusText
        pillView.text = if (state.running) "Stop…" else "Dive"
        stopButton.visibility = if (state.running) View.VISIBLE else View.GONE

        val confirm = state.pendingConfirmation
        if (confirm != null) {
            expanded = true
            panelView.visibility = View.VISIBLE
            confirmCard.visibility = View.VISIBLE
            confirmTitle.text = if (confirm.blocked) "Paused for Privacy" else "Confirm Action: ${confirm.actionLabel}"
            confirmReason.text = confirm.reason
            approveButton.visibility = if (confirm.blocked) View.GONE else View.VISIBLE
            cancelConfirmButton.text = if (confirm.blocked) "OK, I'll Handle It" else "Cancel"
        } else {
            confirmCard.visibility = View.GONE
        }
    }

    private fun startVoiceInput() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusView.text = "Speech recognizer unavailable"
            return
        }
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    statusView.text = "Listening…"
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { statusView.text = "Processing speech…" }
                override fun onError(error: Int) { statusView.text = "Voice error ($error)" }
                override fun onResults(results: Bundle?) {
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    if (spoken.isNotBlank()) {
                        inputView.setText(spoken)
                        LocalDiveApp.instance.controller.startGoal(spoken)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        runCatching { speechRecognizer?.startListening(intent) }
    }

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set
    }
}

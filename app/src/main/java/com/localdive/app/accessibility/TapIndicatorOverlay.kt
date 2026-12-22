package com.localdive.app.accessibility

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Brief non-touchable visual ripple drawn at tap coordinates so users can watch
 * LocalDive operate apps in real time (Skydive-style transparency).
 */
class TapIndicatorOverlay(private val context: Context) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var rippleView: View? = null

    fun showTap(x: Int, y: Int) {
        handler.post {
            removeImmediate()
            val sizePx = (72 * context.resources.displayMetrics.density).toInt()
            val view = RippleView(context)
            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x - sizePx / 2
                this.y = y - sizePx / 2
            }
            runCatching {
                wm.addView(view, params)
                rippleView = view
                handler.postDelayed({ removeImmediate() }, 420L)
            }
        }
    }

    private fun removeImmediate() {
        val v = rippleView ?: return
        rippleView = null
        runCatching { wm.removeView(v) }
    }

    private class RippleView(context: Context) : View(context) {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#8822D3EE")
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = (width / 2f) - 8f
            canvas.drawCircle(cx, cy, r * 0.45f, dotPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
        }
    }
}

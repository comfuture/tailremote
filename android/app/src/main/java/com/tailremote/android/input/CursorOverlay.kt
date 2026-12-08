package com.tailremote.android.input

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Shows where the viewer's mouse is with a translucent circle centred on the spot a click would
 * touch, drawn over everything on the device. The circle is stronger while a button is held.
 *
 * It is an accessibility overlay, so it needs no extra permission and never takes touches. It
 * is only a picture: apps do not see a mouse or hover events. Android has no way to keep one
 * window out of a screen capture (FLAG_SECURE turns it into a black box in the stream), so the
 * circle is translucent to stay unobtrusive in the viewer's video as well.
 * It hides again shortly after the mouse stops.
 *
 * All methods must be called on the handler's thread.
 */
class CursorOverlay(private val service: AccessibilityService, private val handler: Handler) {

    private val windows = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = service.resources.displayMetrics.density
    private val size = (SIZE_DP * density).toInt()
    private var view: DotView? = null
    private var params: WindowManager.LayoutParams? = null
    private val hider = Runnable { hide() }

    /** Centres the circle on screen pixel ([x], [y]), showing it if needed. */
    fun moveTo(x: Float, y: Float, pressed: Boolean) {
        val left = (x - size / 2f).toInt()
        val top = (y - size / 2f).toInt()
        try {
            val current = view
            val p = params
            if (current == null || p == null) {
                show(left, top)
            } else if (p.x != left || p.y != top) {
                p.x = left
                p.y = top
                windows.updateViewLayout(current, p)
            }
            view?.setPressedState(pressed)
        } catch (_: Exception) {
            // The window can be refused or already gone (service shutting down); try again later.
            view = null
            params = null
        }
        handler.removeCallbacks(hider)
        handler.postDelayed(hider, HIDE_AFTER_MS)
    }

    fun hide() {
        handler.removeCallbacks(hider)
        val current = view ?: return
        view = null
        params = null
        try {
            windows.removeView(current)
        } catch (_: Exception) {
        }
    }

    private fun show(left: Int, top: Int) {
        val p = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = left
            y = top
            title = "TailRemote cursor"
            // Screen coordinates must include the cutout area, or the arrow lands off target.
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val dot = DotView(service, density)
        windows.addView(dot, p)
        view = dot
        params = p
    }

    /** A soft white disc with a thin dark ring, so it reads on light and dark content alike. */
    private class DotView(context: Context, density: Float) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        private var pressed = false

        init {
            apply(false)
        }

        fun setPressedState(value: Boolean) {
            if (pressed == value) return
            pressed = value
            apply(value)
            invalidate()
        }

        private fun apply(down: Boolean) {
            fill.color = Color.argb(if (down) 150 else 80, 255, 255, 255)
            ring.color = Color.argb(if (down) 170 else 100, 0, 0, 0)
        }

        override fun onDraw(canvas: Canvas) {
            val r = minOf(width, height) / 2f - ring.strokeWidth
            canvas.drawCircle(width / 2f, height / 2f, r, fill)
            canvas.drawCircle(width / 2f, height / 2f, r, ring)
        }
    }

    private companion object {
        const val SIZE_DP = 36
        const val HIDE_AFTER_MS = 3000L
    }
}

package com.tailremote.android.input

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.PointF
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import com.tailremote.android.host.HostSettings
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/**
 * Accessibility service that performs the viewer's mouse and keyboard on the device.
 *
 * It consumes the same DataChannel JSON as the desktop hosts (macos/PlatformInput.swift,
 * windows/host/Input.cpp) and maps it onto what a phone understands:
 *
 *  - left button      -> a finger: press, drag, release (so long-press and swipes just work)
 *  - right button     -> Back, middle button -> Home
 *  - wheel / trackpad -> a one-finger scroll that stays down while the wheel keeps turning
 *  - pinch (magnify)  -> a two-finger pinch around the pointer
 *  - keys and text    -> see [KeyInjector]
 *  - mouse position   -> a translucent on-screen circle, see [CursorOverlay]
 */
class InputService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var touch: TouchInjector
    private lateinit var keys: KeyInjector
    private lateinit var cursor: CursorOverlay
    private lateinit var settings: HostSettings
    private var slop = 24f
    private var density = 2f

    /** The viewer whose keys, buttons and gestures are currently held; null when idle. */
    private var owner: String? = null
    private var buttons = 0
    private var lastPointerSeq = 0L
    private var dragging = false

    private var scrolling = false
    private var scrollPos = PointF()
    private val endScroll = Runnable { finishScroll() }

    private var pinching = false
    private var pinchCenter = PointF()
    private var pinchScale = 1f

    override fun onServiceConnected() {
        super.onServiceConnected()
        touch = TouchInjector(this, main)
        keys = KeyInjector(this)
        cursor = CursorOverlay(this, main)
        settings = HostSettings(this)
        slop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        density = resources.displayMetrics.density
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        if (::cursor.isInitialized) cursor.hide()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /**
     * Entry point for DataChannel input messages; safe to call from any thread.
     * [source] identifies the viewer session, so two viewers cannot continue each other's drag.
     */
    fun receive(source: String, message: String) {
        if (message.length > 8192) return
        val event = try {
            JSONObject(message)
        } catch (_: Exception) {
            return
        }
        main.post {
            try {
                dispatch(source, event)
            } catch (_: Exception) {
                // A malformed event must never take the service down.
            }
        }
    }

    /** Lifts every finger and forgets held keys once no viewer is left. */
    fun releaseAll() {
        main.post {
            owner = null
            resetState()
        }
    }

    /** Releases whatever [source] was holding when that viewer disconnects. */
    fun release(source: String) {
        main.post {
            if (owner != source) return@post
            owner = null
            resetState()
        }
    }

    private fun resetState() {
        main.removeCallbacks(endScroll)
        scrolling = false
        pinching = false
        dragging = false
        buttons = 0
        lastPointerSeq = 0
        touch.reset()
        keys.release()
        cursor.hide()
    }

    private fun dispatch(source: String, e: JSONObject) {
        val action = e.optString("action")
        val type = e.optString("type")
        if (source != owner) {
            val hover = type == "pointer" && action == "move" && e.optInt("buttons", 0) == 0
            if (hover) {
                // Another viewer just pointing: show it unless the controller is mid-gesture.
                if (!dragging && !scrolling && !pinching) point(e)?.let { showCursor(it, false) }
                return
            }
            val starts = when (type) {
                "pointer", "key" -> action == "down"
                "magnify" -> e.optString("phase") == "begin"
                "text", "wheel" -> true
                else -> false
            }
            // The tail of a gesture this viewer began before losing control means nothing now.
            if (!starts) return
            resetState()
            owner = source
        }
        when (type) {
            "key" -> when (action) {
                "down" -> keys.key(e.optString("code"), true, e.optInt("modifiers", 0))
                "up" -> keys.key(e.optString("code"), false, e.optInt("modifiers", 0))
            }
            "text" -> keys.text(e.optString("text"))
            "pointer" -> pointer(e, action)
            "wheel" -> wheel(e)
            "magnify" -> magnify(e)
        }
    }

    private fun pointer(e: JSONObject, action: String) {
        val point = point(e) ?: return
        val seq = e.optLong("seq", 0)
        if (seq > 0) {
            // The unordered "mouse" channel can deliver stale hover moves; drop them.
            if (action == "move" && e.optInt("buttons", 0) == 0 && seq <= lastPointerSeq) return
            if (seq > lastPointerSeq) lastPointerSeq = seq
        }
        val button = e.optInt("button", 0)
        if (button !in 0..2) return
        val mask = 1 shl button
        // The left button is the finger; show it as pressed from "down" until "up".
        val held = when (action) {
            "down" -> button == 0 || dragging
            "up" -> dragging && button != 0
            else -> dragging
        }
        showCursor(point, held)
        when (action) {
            "down" -> {
                if (buttons and mask != 0) return
                buttons = buttons or mask
                if (button == 0) {
                    finishScroll()
                    finishPinch()
                    dragging = true
                    touch.down(listOf(point))
                }
            }
            "move" -> if (dragging) touch.move(listOf(point))
            "up" -> {
                if (buttons and mask == 0) return
                buttons = buttons and mask.inv()
                when (button) {
                    0 -> if (dragging) {
                        dragging = false
                        touch.move(listOf(point))
                        touch.up()
                    }
                    1 -> performGlobalAction(GLOBAL_ACTION_HOME)
                    2 -> performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }
        }
    }

    private fun wheel(e: JSONObject) {
        if (dragging || pinching) return
        if (scrolling && !touch.touching) scrolling = false // the system cancelled our finger
        val start = point(e) ?: return
        showCursor(start, false)
        // Wheel deltas are CSS pixels on the viewer; treat them as dp so one notch feels natural.
        var dx = -e.optDouble("dx", 0.0).toFloat().coerceIn(-2000f, 2000f) * density
        var dy = -e.optDouble("dy", 0.0).toFloat().coerceIn(-2000f, 2000f) * density
        if (dx == 0f && dy == 0f) return
        val size = screenSize()
        val w = size.x
        val h = size.y
        if (!scrolling) {
            scrolling = true
            scrollPos = PointF(start.x.coerceIn(w * 0.15f, w * 0.85f), start.y.coerceIn(h * 0.2f, h * 0.8f))
            touch.down(listOf(PointF(scrollPos.x, scrollPos.y)))
            // The first few pixels of a touch are swallowed as "slop"; add them back.
            if (abs(dy) >= abs(dx)) dy += sign(dy) * slop else dx += sign(dx) * slop
        }
        val target = PointF(scrollPos.x + dx, scrollPos.y + dy)
        val clamped = PointF(target.x.coerceIn(w * 0.04f, w * 0.96f), target.y.coerceIn(h * 0.06f, h * 0.94f))
        scrollPos = clamped
        touch.move(listOf(PointF(clamped.x, clamped.y)), SCROLL_SEGMENT_MS)
        main.removeCallbacks(endScroll)
        if (clamped.x != target.x || clamped.y != target.y) {
            // Ran out of screen: lift now; the next wheel event plants a fresh finger.
            finishScroll()
        } else {
            // Lifting only after the wheel rests leaves the finger still, so nothing flings.
            main.postDelayed(endScroll, SCROLL_IDLE_MS)
        }
    }

    private fun showCursor(point: PointF, pressed: Boolean) {
        if (settings.showCursor) cursor.moveTo(point.x, point.y, pressed) else cursor.hide()
    }

    private fun finishScroll() {
        main.removeCallbacks(endScroll)
        if (!scrolling) return
        scrolling = false
        touch.up()
    }

    private fun magnify(e: JSONObject) {
        if (dragging) return
        when (e.optString("phase")) {
            "begin" -> {
                val center = point(e) ?: return
                finishScroll()
                finishPinch()
                pinching = true
                pinchCenter = center
                pinchScale = 1f
                touch.down(pinchPoints())
            }
            "change" -> if (pinching && touch.touching) {
                pinchScale = (pinchScale * (1f + e.optDouble("amount", 0.0).toFloat())).coerceIn(0.2f, 4f)
                touch.move(pinchPoints())
            }
            "end" -> finishPinch()
        }
    }

    private fun finishPinch() {
        if (!pinching) return
        pinching = false
        touch.up()
    }

    private fun pinchPoints(): List<PointF> {
        val size = screenSize()
        val base = min(size.x, size.y) * 0.18f
        val radius = (base * pinchScale).coerceIn(slop * 1.5f, min(size.x, size.y) * 0.46f)
        val cx = pinchCenter.x.coerceIn(radius + 2f, max(radius + 2f, size.x - radius - 2f))
        val cy = pinchCenter.y.coerceIn(2f, size.y - 2f)
        return listOf(PointF(cx - radius, cy), PointF(cx + radius, cy))
    }

    /** Maps the viewer's normalized 0..1 coordinates onto the current (rotation-aware) screen. */
    private fun point(e: JSONObject): PointF? {
        val x = e.optDouble("x", Double.NaN)
        val y = e.optDouble("y", Double.NaN)
        if (x.isNaN() || y.isNaN()) return null
        val size = screenSize()
        return PointF(
            (x.coerceIn(0.0, 1.0) * (size.x - 1)).toFloat(),
            (y.coerceIn(0.0, 1.0) * (size.y - 1)).toFloat(),
        )
    }

    private fun screenSize(): PointF {
        val display = (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        return PointF(max(2, metrics.widthPixels).toFloat(), max(2, metrics.heightPixels).toFloat())
    }

    companion object {
        private const val SCROLL_SEGMENT_MS = 24L
        private const val SCROLL_IDLE_MS = 140L

        /** The connected service, or null while the user has not enabled it in Settings. */
        @Volatile
        var instance: InputService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val me = ComponentName(context, InputService::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}

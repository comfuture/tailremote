package com.tailremote.android.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.PointF
import android.os.Handler

/**
 * Turns a live pointer stream into real touches with AccessibilityService.dispatchGesture.
 *
 * A gesture is dispatched as a chain of short strokes: the first plants the finger(s) with
 * `willContinue`, each later one continues from where the previous ended, and the last lifts.
 * Only one segment may be in flight, so operations queue here and consecutive moves coalesce
 * to the newest position, which keeps dragging responsive however fast the viewer sends.
 *
 * All methods must be called on the handler's thread.
 */
class TouchInjector(private val service: AccessibilityService, private val handler: Handler) {

    private sealed class Op {
        class Down(val points: List<PointF>) : Op()
        class Move(var points: List<PointF>, val durationMs: Long) : Op()
        object Up : Op()
    }

    private val queue = ArrayDeque<Op>()
    private var strokes: List<StrokeDescription>? = null
    private var positions: List<PointF> = emptyList()
    private var inFlight = false
    private var recovering = false

    /** True from the moment a touch is requested until its lift has been queued. */
    var touching = false
        private set

    fun down(points: List<PointF>) {
        if (touching) queue += Op.Up
        touching = true
        queue += Op.Down(points)
        pump()
    }

    fun move(points: List<PointF>, durationMs: Long = MOVE_MS) {
        if (!touching) return
        val last = queue.lastOrNull()
        if (last is Op.Move && last.durationMs == durationMs && last.points.size == points.size) {
            last.points = points
        } else {
            queue += Op.Move(points, durationMs)
        }
        pump()
    }

    fun up() {
        if (!touching) return
        touching = false
        queue += Op.Up
        pump()
    }

    /** Drops queued work and lifts any finger that is down. */
    fun reset() {
        queue.clear()
        // A segment in flight may be the one that plants the finger; it still needs its lift.
        if (touching || strokes != null || inFlight) {
            touching = false
            queue += Op.Up
            pump()
        }
    }

    private fun pump() {
        while (!inFlight) {
            val op = queue.removeFirstOrNull() ?: return
            val current = strokes
            val next: List<StrokeDescription>
            val lift: Boolean
            when (op) {
                is Op.Down -> {
                    if (current != null) {
                        // A previous gesture never lifted (cancelled lift); end it first.
                        queue.addFirst(op)
                        queue.addFirst(Op.Up)
                        continue
                    }
                    next = op.points.map { StrokeDescription(line(it, it), 0, TAP_MS, true) }
                    positions = op.points
                    lift = false
                }
                is Op.Move -> {
                    if (current == null || current.size != op.points.size) continue
                    // A continued stroke that does not move produces no motion events, and the
                    // system reports such an empty gesture as failed. Nothing to do anyway.
                    if (op.points.indices.all { op.points[it].equals(positions[it].x, positions[it].y) }) continue
                    next = current.mapIndexed { i, s -> s.continueStroke(line(positions[i], op.points[i]), 0, op.durationMs, true) }
                    positions = op.points
                    lift = false
                }
                Op.Up -> {
                    if (current == null) continue
                    next = current.mapIndexed { i, s -> s.continueStroke(line(positions[i], positions[i]), 0, TAP_MS, false) }
                    lift = true
                }
            }
            val gesture = GestureDescription.Builder().apply { next.forEach(::addStroke) }.build()
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(description: GestureDescription?) {
                    inFlight = false
                    recovering = false
                    strokes = if (lift) null else next
                    pump()
                }

                override fun onCancelled(description: GestureDescription?) {
                    inFlight = false
                    while (queue.firstOrNull().let { it is Op.Move || it is Op.Up }) queue.removeFirst()
                    if (queue.isEmpty()) touching = false
                    if (lift || recovering) {
                        // Whether the lift ran or was refused, the system has released the pointers.
                        recovering = false
                        strokes = null
                    } else {
                        // A cancelled continuation can leave the finger planted. Ask for a lift:
                        // either it runs, or refusing it makes the system cancel the touch.
                        recovering = true
                        strokes = next
                        queue.addFirst(Op.Up)
                    }
                    pump()
                }
            }
            inFlight = true
            val accepted = try {
                service.dispatchGesture(gesture, callback, handler)
            } catch (_: Exception) {
                false
            }
            if (!accepted) {
                inFlight = false
                recovering = false
                strokes = null
                queue.clear()
                touching = false
                return
            }
        }
    }

    private fun line(from: PointF, to: PointF) = Path().apply {
        moveTo(from.x, from.y)
        lineTo(to.x, to.y)
    }

    private companion object {
        const val TAP_MS = 1L
        const val MOVE_MS = 8L
    }
}

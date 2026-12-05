package com.music.laya

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import kotlin.math.min

/**
 * Android TV has no touch screen, so the phone's screens get a pointer instead: an arrow drawn over
 * the window that the D-pad moves, with OK as a tap.
 *
 *  - OK taps at the pointer. Hold OK for a long press; hold OK and push a direction to drag.
 *  - Push a direction while the pointer is already at that edge of the screen to scroll that way.
 *  - Dialogs and bottom sheets are windows of their own and take the D-pad themselves, where
 *    Compose's own focus navigation moves between their buttons.
 *
 * Does nothing on a device that is not a television.
 */
internal object TvCursor {
    private var pointer: PointerView? = null
    private var x = 0f
    private var y = 0f
    private var pressed = false
    private var pressedAt = 0L
    private var scrolling = false
    private val handler = Handler(Looper.getMainLooper())

    private fun isTv(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
            Configuration.UI_MODE_TYPE_TELEVISION

    /** Draws the pointer over [activity]'s window. Call once its content is set. */
    fun attach(activity: Activity) {
        if (!isTv(activity) || pointer?.context === activity) return
        val metrics = activity.resources.displayMetrics
        x = metrics.widthPixels / 2f
        y = metrics.heightPixels / 2f
        val view = PointerView(activity)
        view.moveTo(x, y)
        activity.addContentView(
            view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        pointer = view
        pressed = false
        scrolling = false
    }

    /** True when the key was the pointer's and has been dealt with. */
    fun handle(activity: Activity, event: KeyEvent): Boolean {
        if (pointer?.context !== activity) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.action == KeyEvent.ACTION_DOWN) push(activity, event)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_BUTTON_A -> {
                press(activity, event)
                true
            }
            else -> false
        }
    }

    private fun push(activity: Activity, event: KeyEvent) {
        val metrics = activity.resources.displayMetrics
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()
        // Slow for a tap of the key, faster the longer it is held.
        val step = metrics.density * (5f + min(event.repeatCount, 20) * 2f)
        val dx = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> -step
            KeyEvent.KEYCODE_DPAD_RIGHT -> step
            else -> 0f
        }
        val dy = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> -step
            KeyEvent.KEYCODE_DPAD_DOWN -> step
            else -> 0f
        }
        val nextX = (x + dx).coerceIn(0f, width - 1f)
        val nextY = (y + dy).coerceIn(0f, height - 1f)
        val blocked = nextX == x && nextY == y
        x = nextX
        y = nextY
        pointer?.moveTo(x, y)

        val decor = activity.window.decorView
        if (pressed) {
            inject(decor, pressedAt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y)
        } else if (blocked) {
            scroll(decor, dx, dy, width, height)
        }
    }

    private fun press(activity: Activity, event: KeyEvent) {
        val decor = activity.window.decorView
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (pressed || event.repeatCount > 0) return
            pressed = true
            pressedAt = SystemClock.uptimeMillis()
            inject(decor, pressedAt, pressedAt, MotionEvent.ACTION_DOWN, x, y)
        } else if (event.action == KeyEvent.ACTION_UP && pressed) {
            pressed = false
            inject(decor, pressedAt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
        }
    }

    /**
     * A short drag the opposite way to the push, so pushing down shows what is below. A real drag
     * rather than a scroll-wheel event, so lists, pagers and web pages all take it alike.
     */
    private fun scroll(decor: View, dx: Float, dy: Float, width: Float, height: Float) {
        if (scrolling) return
        val vertical = dy != 0f
        val forward = if (vertical) dy > 0f else dx > 0f
        val fromX = if (vertical) x else if (forward) width * 0.7f else width * 0.3f
        val toX = if (vertical) x else if (forward) width * 0.3f else width * 0.7f
        val fromY = if (!vertical) y else if (forward) height * 0.65f else height * 0.35f
        val toY = if (!vertical) y else if (forward) height * 0.3f else height * 0.7f

        scrolling = true
        val start = SystemClock.uptimeMillis()
        val steps = 8
        val interval = 14L
        inject(decor, start, start, MotionEvent.ACTION_DOWN, fromX, fromY)
        for (i in 1..steps) {
            handler.postDelayed({
                val f = i / steps.toFloat()
                inject(
                    decor, start, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                    fromX + (toX - fromX) * f, fromY + (toY - fromY) * f,
                )
            }, interval * i)
        }
        handler.postDelayed({
            inject(decor, start, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, toX, toY)
            scrolling = false
        }, interval * (steps + 1))
    }

    private fun inject(decor: View, downTime: Long, eventTime: Long, action: Int, px: Float, py: Float) {
        val event = MotionEvent.obtain(downTime, eventTime, action, px, py, 0)
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN)
        decor.dispatchTouchEvent(event)
        event.recycle()
    }

    /** The arrow. It takes no touches of its own, so real ones fall through to the app below. */
    private class PointerView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 2f * context.resources.displayMetrics.density
            strokeJoin = Paint.Join.ROUND
        }
        private val arrow = Path()
        private var px = 0f
        private var py = 0f

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun moveTo(x: Float, y: Float) {
            px = x
            py = y
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent?): Boolean = false

        override fun onDraw(canvas: Canvas) {
            val s = density
            arrow.reset()
            arrow.moveTo(px, py)
            arrow.lineTo(px, py + 22f * s)
            arrow.lineTo(px + 6f * s, py + 17f * s)
            arrow.lineTo(px + 11f * s, py + 27f * s)
            arrow.lineTo(px + 15f * s, py + 25f * s)
            arrow.lineTo(px + 10f * s, py + 15f * s)
            arrow.lineTo(px + 17f * s, py + 15f * s)
            arrow.close()
            canvas.drawPath(arrow, fill)
            canvas.drawPath(arrow, outline)
        }
    }
}

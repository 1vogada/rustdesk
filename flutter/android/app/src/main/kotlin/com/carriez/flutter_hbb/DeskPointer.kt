package com.carriez.flutter_hbb

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.annotation.RequiresApi

/**
 * Desktop mouse for dock mode.
 *
 * On most Android 14/15 phones the system mouse pointer stays on the phone's
 * own screen even when this app is on the external monitor, so mouse events
 * never reach us there. We take the mouse with pointer capture, keep our own
 * cursor position, draw a cursor, and feed ordinary mouse MotionEvents into
 * the FlutterView, which then behaves exactly as with a normal physical mouse.
 */
@RequiresApi(Build.VERSION_CODES.O)
class DeskPointer(private val target: View, context: Context) {
    val cursorView = CursorView(context)

    var speed = 1.0f
    var remoteCursorPainted = false
        set(value) {
            field = value
            updateCursorVisibility()
        }

    private var enabled = false
    private var x = -1f
    private var y = -1f
    private var buttons = 0
    private var downTime = 0L
    private var lastPadX = Float.NaN
    private var lastPadY = Float.NaN

    init {
        target.setOnCapturedPointerListener { _, event -> onCaptured(event) }
    }

    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        if (on) {
            requestCapture()
        } else {
            releaseButtons()
            if (target.hasPointerCapture()) target.releasePointerCapture()
        }
        updateCursorVisibility()
    }

    fun requestCapture() {
        if (!enabled) return
        target.post {
            if (!enabled) return@post
            target.requestFocus()
            if (!target.hasPointerCapture()) target.requestPointerCapture()
        }
    }

    // --- input from the phone's touchpad screen (DockPadActivity) ---

    fun moveBy(dx: Float, dy: Float) {
        if (!enabled) return
        ensurePosition()
        x = (x + dx).coerceIn(0f, maxX())
        y = (y + dy).coerceIn(0f, maxY())
        placeCursor()
        if (buttons != 0) emit(MotionEvent.ACTION_MOVE, buttons)
        else emit(MotionEvent.ACTION_HOVER_MOVE, 0)
    }

    fun click(button: Int) {
        if (!enabled) return
        setButtons(buttons or button)
        setButtons(buttons and button.inv())
    }

    fun setButtonHeld(button: Int, held: Boolean) {
        if (!enabled) return
        setButtons(if (held) buttons or button else buttons and button.inv())
    }

    fun scroll(vertical: Float, horizontal: Float) {
        if (!enabled) return
        ensurePosition()
        emit(MotionEvent.ACTION_SCROLL, buttons, vertical, horizontal)
    }

    // --- captured physical mouse / touchpad ---

    private fun onCaptured(event: MotionEvent): Boolean {
        if (!enabled) return false
        ensurePosition()
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            emit(
                MotionEvent.ACTION_SCROLL, buttons,
                event.getAxisValue(MotionEvent.AXIS_VSCROLL),
                event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            )
            return true
        }

        var dx = 0f
        var dy = 0f
        if (event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            for (i in 0 until event.historySize) {
                dx += event.getHistoricalX(i)
                dy += event.getHistoricalY(i)
            }
            dx += event.x
            dy += event.y
        } else if (event.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
            // Captured touchpads report absolute finger positions.
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_POINTER_UP -> {
                    lastPadX = event.x; lastPadY = event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!lastPadX.isNaN()) {
                        dx = event.x - lastPadX
                        dy = event.y - lastPadY
                    }
                    lastPadX = event.x; lastPadY = event.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lastPadX = Float.NaN; lastPadY = Float.NaN
                }
            }
        }

        if (dx != 0f || dy != 0f) {
            x = (x + dx * speed).coerceIn(0f, maxX())
            y = (y + dy * speed).coerceIn(0f, maxY())
            placeCursor()
            if (buttons != 0) emit(MotionEvent.ACTION_MOVE, buttons)
            else emit(MotionEvent.ACTION_HOVER_MOVE, 0)
        }

        if (event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD)
        ) {
            setButtons(event.buttonState)
        }
        return true
    }

    private fun setButtons(newButtons: Int) {
        if (newButtons == buttons) return
        val old = buttons
        buttons = newButtons
        when {
            old == 0 -> {
                downTime = SystemClock.uptimeMillis()
                emit(MotionEvent.ACTION_DOWN, newButtons)
            }
            newButtons == 0 -> {
                emit(MotionEvent.ACTION_UP, 0)
                emit(MotionEvent.ACTION_HOVER_MOVE, 0)
            }
            else -> emit(MotionEvent.ACTION_MOVE, newButtons)
        }
    }

    private fun releaseButtons() {
        if (buttons != 0) setButtons(0)
    }

    private fun emit(action: Int, buttonState: Int, vScroll: Float = 0f, hScroll: Float = 0f) {
        val now = SystemClock.uptimeMillis()
        val props = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = this@DeskPointer.x
            this.y = this@DeskPointer.y
            pressure = if (buttonState != 0) 1f else 0f
            size = 1f
            if (vScroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
            if (hScroll != 0f) setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
        }
        val isTouchStream = action == MotionEvent.ACTION_DOWN ||
                action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP
        val event = MotionEvent.obtain(
            if (isTouchStream) downTime else now, now, action, 1,
            arrayOf(props), arrayOf(coords), 0, buttonState, 1f, 1f,
            DEVICE_ID, 0, InputDevice.SOURCE_MOUSE, 0
        )
        try {
            if (isTouchStream) target.dispatchTouchEvent(event)
            else target.dispatchGenericMotionEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun ensurePosition() {
        if (x < 0f || y < 0f) {
            x = maxX() / 2f
            y = maxY() / 2f
            placeCursor()
        }
        x = x.coerceIn(0f, maxX())
        y = y.coerceIn(0f, maxY())
    }

    private fun maxX() = (target.width - 1).coerceAtLeast(0).toFloat()
    private fun maxY() = (target.height - 1).coerceAtLeast(0).toFloat()

    private fun placeCursor() {
        cursorView.translationX = target.left + x
        cursorView.translationY = target.top + y
    }

    private fun updateCursorVisibility() {
        cursorView.visibility =
            if (enabled && !remoteCursorPainted) View.VISIBLE else View.GONE
    }

    /** A plain arrow cursor whose tip is at the view's (0, 0). */
    class CursorView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val path = Path().apply {
            moveTo(0f, 0f)
            lineTo(0f, 17f)
            lineTo(4.5f, 12.5f)
            lineTo(7.5f, 19.5f)
            lineTo(10f, 18.5f)
            lineTo(7f, 11.5f)
            lineTo(13f, 11.5f)
            close()
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.FILL
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.2f
            strokeJoin = Paint.Join.ROUND
        }

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = GONE
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val s = (22 * density).toInt()
            setMeasuredDimension(s, s)
        }

        @SuppressLint("CanvasSize")
        override fun onDraw(canvas: Canvas) {
            canvas.save()
            canvas.translate(1f, 1f)
            canvas.scale(density, density)
            canvas.drawPath(path, fill)
            canvas.drawPath(path, stroke)
            canvas.restore()
        }
    }

    companion object {
        private const val DEVICE_ID = 0x7d0c
    }
}

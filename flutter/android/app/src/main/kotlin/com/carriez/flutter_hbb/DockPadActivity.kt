package com.carriez.flutter_hbb

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Phone-screen companion while RustDesk runs on the external monitor:
 * a touchpad plus a few controls. Its window never takes input focus, so the
 * physical keyboard keeps typing into the session on the monitor.
 */
@SuppressLint("NewApi", "SetTextI18n", "ClickableViewAccessibility")
class DockPadActivity : Activity() {
    private var dimmed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DockController.padActivity = WeakReference(this)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        setContentView(buildUi())
    }

    override fun onDestroy() {
        if (DockController.padActivity?.get() === this) DockController.padActivity = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(label: String, onClick: (Button) -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor("#2A2F3A"))
        }
        setOnClickListener { onClick(this) }
        layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(4), dp(4), dp(4), dp(4))
        }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it) }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111318"))
            setPadding(dp(8), dp(24), dp(8), dp(8))
        }

        val title = TextView(this).apply {
            text = "RustDesk is on the external monitor"
            setTextColor(Color.parseColor("#C9CED8"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(title)

        val speedLabel = TextView(this).apply {
            setTextColor(Color.parseColor("#C9CED8"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        fun showSpeed() {
            speedLabel.text = "Mouse speed %.2f".format(DockController.mouseSpeed(this))
        }
        showSpeed()

        root.addView(row(
            button("Back to phone") { DockController.undock() },
            button("Toolbar") { DockController.toggleToolbar() },
            button("Dim screen") { b ->
                dimmed = !dimmed
                window.attributes = window.attributes.apply {
                    screenBrightness = if (dimmed) 0.01f
                    else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
                b.text = if (dimmed) "Undim" else "Dim screen"
            }
        ))
        root.addView(row(
            button("Slower") {
                DockController.setMouseSpeed(this, (DockController.mouseSpeed(this) - 0.25f).coerceAtLeast(0.25f))
                showSpeed()
            },
            speedLabel,
            button("Faster") {
                DockController.setMouseSpeed(this, (DockController.mouseSpeed(this) + 0.25f).coerceAtMost(5f))
                showSpeed()
            }
        ))
        root.addView(row(
            button(autoLabel()) { b ->
                DockController.setAutoDock(this, !DockController.autoDock(this))
                b.text = autoLabel()
            }
        ))

        val pad = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#1B1F27"))
                setStroke(dp(1), Color.parseColor("#3A4150"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { setMargins(dp(4), dp(8), dp(4), dp(4)) }
            setOnTouchListener(TouchPad())
        }
        root.addView(pad)

        val left = button("Left click") {}
        val right = button("Right click") {}
        left.setOnTouchListener(holdButton(MotionEvent.BUTTON_PRIMARY))
        right.setOnTouchListener(holdButton(MotionEvent.BUTTON_SECONDARY))
        root.addView(row(left, right))

        root.addView(TextView(this).apply {
            text = "Drag: move · Tap: click · Two-finger tap: right click · " +
                    "Two-finger drag: scroll · Hold then drag: select"
            setTextColor(Color.parseColor("#7D8594"))
            textSize = 11f
            gravity = Gravity.CENTER
        })
        return root
    }

    private fun autoLabel() =
        "Auto-move to monitor: " + if (DockController.autoDock(this)) "on" else "off"

    private fun holdButton(button: Int) = View.OnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.isPressed = true
                DockController.pointer()?.setButtonHeld(button, true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.isPressed = false
                DockController.pointer()?.setButtonHeld(button, false)
            }
        }
        true
    }

    private inner class TouchPad : View.OnTouchListener {
        private val handler = Handler(Looper.getMainLooper())
        private var lastX = 0f
        private var lastY = 0f
        private var downX = 0f
        private var downY = 0f
        private var downAt = 0L
        private var maxFingers = 0
        private var moved = false
        private var dragging = false
        private var scrollAcc = 0f
        private var hScrollAcc = 0f
        private val longPress = Runnable {
            if (!moved && maxFingers == 1) {
                dragging = true
                DockController.pointer()?.setButtonHeld(MotionEvent.BUTTON_PRIMARY, true)
            }
        }

        private fun avgX(e: MotionEvent): Float {
            var s = 0f
            for (i in 0 until e.pointerCount) s += e.getX(i)
            return s / e.pointerCount
        }

        private fun avgY(e: MotionEvent): Float {
            var s = 0f
            for (i in 0 until e.pointerCount) s += e.getY(i)
            return s / e.pointerCount
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val p = DockController.pointer() ?: return true
            val padSpeed = 1.6f * DockController.mouseSpeed(this@DockPadActivity)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = e.x; lastY = e.y; downX = e.x; downY = e.y
                    downAt = e.eventTime
                    maxFingers = 1
                    moved = false
                    dragging = false
                    scrollAcc = 0f; hScrollAcc = 0f
                    handler.postDelayed(longPress, 450)
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    maxFingers = maxOf(maxFingers, e.pointerCount)
                    lastX = avgX(e); lastY = avgY(e)
                    handler.removeCallbacks(longPress)
                }
                MotionEvent.ACTION_MOVE -> {
                    val x = avgX(e)
                    val y = avgY(e)
                    val dx = x - lastX
                    val dy = y - lastY
                    lastX = x; lastY = y
                    if (hypot(e.x - downX, e.y - downY) > dp(8)) {
                        moved = true
                        if (!dragging) handler.removeCallbacks(longPress)
                    }
                    if (e.pointerCount >= 2) {
                        scrollAcc += dy
                        hScrollAcc += dx
                        val step = dp(24).toFloat()
                        while (abs(scrollAcc) >= step) {
                            val dir = if (scrollAcc > 0) 1f else -1f
                            p.scroll(dir, 0f)
                            scrollAcc -= dir * step
                        }
                        while (abs(hScrollAcc) >= step) {
                            val dir = if (hScrollAcc > 0) -1f else 1f
                            p.scroll(0f, dir)
                            hScrollAcc += dir * step
                        }
                    } else {
                        p.moveBy(dx * padSpeed, dy * padSpeed)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    if (dragging) {
                        p.setButtonHeld(MotionEvent.BUTTON_PRIMARY, false)
                        dragging = false
                    } else if (e.actionMasked == MotionEvent.ACTION_UP && !moved &&
                        e.eventTime - downAt < 300
                    ) {
                        p.click(
                            if (maxFingers >= 2) MotionEvent.BUTTON_SECONDARY
                            else MotionEvent.BUTTON_PRIMARY
                        )
                    }
                }
            }
            return true
        }
    }
}

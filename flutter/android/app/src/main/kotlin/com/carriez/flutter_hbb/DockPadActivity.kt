package com.carriez.flutter_hbb

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display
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

/** Fallback host for the touchpad when the overlay permission is missing. */
@SuppressLint("NewApi")
class DockPadActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DockController.padActivity = WeakReference(this)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        setContentView(DockPadUi(this) { dim ->
            window.attributes = window.attributes.apply { screenBrightness = dim }
        }.build())
    }

    override fun onDestroy() {
        if (DockController.padActivity?.get() === this) DockController.padActivity = null
        super.onDestroy()
    }
}

/**
 * Touchpad overlay on the phone screen while RustDesk runs on the external
 * monitor. The window never takes input focus, so the physical keyboard keeps
 * typing into the session on the monitor, and phone keys (back) go to whatever
 * is under it instead of waiting for a focused window.
 */
@SuppressLint("NewApi")
object DockPadOverlay {
    private var view: View? = null
    private var wm: WindowManager? = null

    fun show(ctx: Context): Boolean {
        if (view != null) return true
        if (!Settings.canDrawOverlays(ctx)) return false
        return try {
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val phone = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return false
            val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            val wctx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                ctx.applicationContext.createWindowContext(phone, type, null)
            else ctx.applicationContext.createDisplayContext(phone)
            val w = wctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.OPAQUE
            )
            val v = DockPadUi(wctx) { dim ->
                p.screenBrightness = dim
                view?.let { runCatching { w.updateViewLayout(it, p) } }
            }.build()
            w.addView(v, p)
            view = v
            wm = w
            true
        } catch (e: Exception) {
            Log.w("DockPadOverlay", "overlay failed: ${e.message}")
            false
        }
    }

    fun hide() {
        val v = view ?: return
        runCatching { wm?.removeView(v) }
        view = null
        wm = null
    }
}

@SuppressLint("NewApi", "SetTextI18n", "ClickableViewAccessibility")
class DockPadUi(private val ctx: Context, private val setBrightness: (Float) -> Unit) {
    private var dimmed = false
    private val resources = ctx.resources

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(label: String, onClick: (Button) -> Unit) = Button(ctx).apply {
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

    private fun row(vararg views: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it) }
    }

    fun build(): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111318"))
            fitsSystemWindows = true
            setPadding(dp(8), dp(24), dp(8), dp(8))
        }

        val title = TextView(ctx).apply {
            text = "RustDesk is on the external monitor"
            setTextColor(Color.parseColor("#C9CED8"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(title)

        val speedLabel = TextView(ctx).apply {
            setTextColor(Color.parseColor("#C9CED8"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        fun showSpeed() {
            speedLabel.text = "Mouse speed %.2f".format(DockController.mouseSpeed(ctx))
        }
        showSpeed()

        root.addView(row(
            button("Back to phone") { DockController.undock() },
            button("Toolbar") { DockController.toggleToolbar() },
            button("Dim screen") { b ->
                dimmed = !dimmed
                setBrightness(
                    if (dimmed) 0.01f
                    else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                )
                b.text = if (dimmed) "Undim" else "Dim screen"
            }
        ))
        root.addView(row(
            button("Slower") {
                DockController.setMouseSpeed(ctx, (DockController.mouseSpeed(ctx) - 0.25f).coerceAtLeast(0.25f))
                showSpeed()
            },
            speedLabel,
            button("Faster") {
                DockController.setMouseSpeed(ctx, (DockController.mouseSpeed(ctx) + 0.25f).coerceAtMost(5f))
                showSpeed()
            }
        ))
        root.addView(row(
            button(autoLabel()) { b ->
                DockController.setAutoDock(ctx, !DockController.autoDock(ctx))
                b.text = autoLabel()
            }
        ))

        val pad = View(ctx).apply {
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

        root.addView(TextView(ctx).apply {
            text = "Drag: move · Tap: click · Two-finger tap: right click · " +
                    "Two-finger drag: scroll · Hold then drag: select"
            setTextColor(Color.parseColor("#7D8594"))
            textSize = 11f
            gravity = Gravity.CENTER
        })
        return root
    }

    private fun autoLabel() =
        "Auto-move to monitor: " + if (DockController.autoDock(ctx)) "on" else "off"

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

        private fun avgX(e: MotionEvent, skip: Int = -1): Float {
            var s = 0f
            var n = 0
            for (i in 0 until e.pointerCount) if (i != skip) { s += e.getX(i); n++ }
            return if (n == 0) e.x else s / n
        }

        private fun avgY(e: MotionEvent, skip: Int = -1): Float {
            var s = 0f
            var n = 0
            for (i in 0 until e.pointerCount) if (i != skip) { s += e.getY(i); n++ }
            return if (n == 0) e.y else s / n
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val p = DockController.pointer() ?: return true
            val padSpeed = 1.6f * DockController.mouseSpeed(ctx)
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
                    val skip = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
                    lastX = avgX(e, skip); lastY = avgY(e, skip)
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

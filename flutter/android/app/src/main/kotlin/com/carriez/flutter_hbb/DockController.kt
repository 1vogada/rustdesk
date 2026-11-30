package com.carriez.flutter_hbb

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.ViewGroup
import android.widget.FrameLayout
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.android.FlutterView
import java.lang.ref.WeakReference

/**
 * Dock mode: when an external monitor is plugged in, move the RustDesk window
 * onto it, take the mouse (DeskPointer) and turn the phone screen into a
 * touchpad (DockPad). Unplugging the monitor brings everything back.
 */
@SuppressLint("NewApi")
object DockController {
    private const val TAG = "DockController"
    private const val PREFS = "dock_mode"
    private const val KEY_AUTO = "auto_dock"
    private const val KEY_SPEED = "mouse_speed"

    private val handler = Handler(Looper.getMainLooper())
    private var activityRef: WeakReference<MainActivity>? = null
    private var displayManager: DisplayManager? = null
    private var pointer: DeskPointer? = null
    private var lastDocked: Boolean? = null
    private var remoteCursorPainted = false
    private var resumed = false

    /** Display we are moving to right now; blocks re-entry until the move is checked. */
    private var dockingTo = -1

    /** External display we left or could not use; no auto-dock to it until replugged. */
    private var suppressedDisplayId = -1
    var padActivity: WeakReference<Activity>? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            handler.postDelayed({ maybeAutoDock() }, 600)
        }

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == suppressedDisplayId) suppressedDisplayId = -1
            handler.postDelayed({ refresh() }, 600)
        }

        override fun onDisplayChanged(displayId: Int) {}
    }

    fun supported() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    // --- MainActivity hooks ---

    fun onCreate(activity: MainActivity) {
        activityRef = WeakReference(activity)
        if (!supported()) return
        val dm = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager = dm
        dm.registerDisplayListener(displayListener, handler)
    }

    fun onResume(activity: MainActivity) {
        activityRef = WeakReference(activity)
        resumed = true
        if (!supported()) return
        ensurePointer(activity)
        refresh()
        handler.postDelayed({ maybeAutoDock() }, 300)
    }

    fun onPause() {
        resumed = false
    }

    fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!supported()) return
        if (hasFocus) pointer?.requestCapture()
    }

    fun onDisplayMaybeChanged() {
        if (!supported()) return
        handler.post { refresh() }
    }

    fun onDestroy(activity: MainActivity) {
        if (activityRef?.get() !== activity) return
        displayManager?.unregisterDisplayListener(displayListener)
        pointer?.setEnabled(false)
        pointer = null
        activityRef = null
        lastDocked = null
        resumed = false
        closePad()
    }

    fun setRemoteCursorPainted(painted: Boolean) {
        remoteCursorPainted = painted
        pointer?.remoteCursorPainted = painted
    }

    // --- actions used by the phone touchpad ---

    fun pointer(): DeskPointer? = pointer

    fun autoDock(ctx: Context) = prefs(ctx).getBoolean(KEY_AUTO, true)

    fun setAutoDock(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_AUTO, on).apply()
        if (on) suppressedDisplayId = -1
    }

    fun mouseSpeed(ctx: Context) = prefs(ctx).getFloat(KEY_SPEED, 1.0f)

    fun setMouseSpeed(ctx: Context, speed: Float) {
        prefs(ctx).edit().putFloat(KEY_SPEED, speed).apply()
        pointer?.speed = speed
    }

    fun undock() {
        val activity = activityRef?.get() ?: return
        val current = displayIdOf(activity)
        if (current != Display.DEFAULT_DISPLAY) suppressedDisplayId = current
        closePad()
        moveMainTo(activity, Display.DEFAULT_DISPLAY)
    }

    fun toggleToolbar() {
        MainActivity.flutterMethodChannel?.invokeMethod("on_dock_toggle_toolbar", null)
    }

    // --- internals ---

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ensurePointer(activity: MainActivity) {
        if (!supported() || pointer != null) return
        val view = activity.findViewById<FlutterView>(FlutterActivity.FLUTTER_VIEW_ID) ?: return
        val p = DeskPointer(view, activity)
        p.speed = mouseSpeed(activity)
        p.remoteCursorPainted = remoteCursorPainted
        activity.addContentView(
            p.cursorView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        pointer = p
    }

    private fun displayIdOf(activity: Activity): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display?.displayId ?: Display.DEFAULT_DISPLAY
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.displayId
        }
    }

    private fun externalDisplay(ctx: Context): Display? {
        val dm = displayManager
            ?: (ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
        return dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull {
            it.displayId != Display.DEFAULT_DISPLAY &&
                    (it.flags and Display.FLAG_PRIVATE) == 0 &&
                    it.state != Display.STATE_OFF &&
                    it.name != "RustDeskVD"
        }
    }

    private fun maybeAutoDock() {
        if (!supported() || dockingTo != -1) return
        val activity = activityRef?.get() ?: return
        if (activity.isFinishing || !autoDock(activity)) return
        if (displayIdOf(activity) != Display.DEFAULT_DISPLAY) {
            refresh()
            return
        }
        // Only move when MainActivity itself is in front; otherwise Android would
        // start a second MainActivity (and a second Flutter engine) on the monitor.
        if (!resumed || !activity.isTaskRoot) return
        val display = externalDisplay(activity) ?: return
        if (display.displayId == suppressedDisplayId) return
        dock(activity, display.displayId)
    }

    private fun dock(activity: MainActivity, displayId: Int) {
        Log.i(TAG, "docking to display $displayId")
        dockingTo = displayId
        moveMainTo(activity, displayId)
        handler.postDelayed({
            val a = activityRef?.get()
            dockingTo = -1
            if (a == null) return@postDelayed
            if (displayIdOf(a) == Display.DEFAULT_DISPLAY) {
                Log.w(TAG, "system kept the window on the phone; not retrying display $displayId")
                suppressedDisplayId = displayId
            }
            refresh()
        }, 1200)
    }

    private fun moveMainTo(activity: Activity, displayId: Int) {
        try {
            // Same action/category as the launcher intent, so later launcher taps
            // still match this task's root intent.
            val intent = Intent(activity.applicationContext, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.applicationContext.startActivity(
                intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
            )
        } catch (e: Exception) {
            Log.e(TAG, "move to display $displayId failed: ${e.message}")
        }
    }

    private fun openPad(ctx: Context) {
        if (DockPadOverlay.show(ctx)) return
        // No overlay permission: fall back to a non-focusable activity on the phone.
        if (padActivity?.get() != null) return
        try {
            val pad = Intent(ctx.applicationContext, DockPadActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.applicationContext.startActivity(
                pad, ActivityOptions.makeBasic()
                    .setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not open touchpad: ${e.message}")
        }
    }

    private fun closePad() {
        DockPadOverlay.hide()
        padActivity?.get()?.finish()
    }

    private fun refresh() {
        if (!supported()) return
        val activity = activityRef?.get() ?: return
        ensurePointer(activity)
        val docked = displayIdOf(activity) != Display.DEFAULT_DISPLAY
        pointer?.setEnabled(docked)
        if (docked) {
            pointer?.requestCapture()
            if (lastDocked != true) openPad(activity)
        } else {
            closePad()
        }
        if (lastDocked != docked) {
            lastDocked = docked
            MainActivity.flutterMethodChannel?.invokeMethod(
                "on_dock_changed", mapOf("docked" to docked)
            )
        }
    }
}

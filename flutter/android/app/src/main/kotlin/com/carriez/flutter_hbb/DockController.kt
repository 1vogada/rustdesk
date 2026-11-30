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
 * touchpad (DockPadActivity). Unplugging the monitor brings everything back.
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

    /** External display the user moved away from; don't auto-dock to it again until replugged. */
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
        if (!supported()) return
        ensurePointer(activity)
        refresh()
        handler.postDelayed({ maybeAutoDock() }, 300)
    }

    fun onWindowFocusChanged(hasFocus: Boolean) {
        if (hasFocus) pointer?.requestCapture()
    }

    fun onDisplayMaybeChanged() {
        handler.post { refresh() }
    }

    fun onDestroy(activity: MainActivity) {
        if (activityRef?.get() !== activity) return
        displayManager?.unregisterDisplayListener(displayListener)
        pointer?.setEnabled(false)
        pointer = null
        activityRef = null
        lastDocked = null
    }

    fun setRemoteCursorPainted(painted: Boolean) {
        remoteCursorPainted = painted
        pointer?.remoteCursorPainted = painted
    }

    // --- actions used by the phone touchpad screen ---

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
        moveMainTo(activity, Display.DEFAULT_DISPLAY)
        padActivity?.get()?.finish()
    }

    fun dockNow() {
        val activity = activityRef?.get() ?: return
        val display = externalDisplay(activity) ?: return
        suppressedDisplayId = -1
        dock(activity, display.displayId)
    }

    fun toggleToolbar() {
        MainActivity.flutterMethodChannel?.invokeMethod("on_dock_toggle_toolbar", null)
    }

    fun isDocked(): Boolean = lastDocked == true

    // --- internals ---

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ensurePointer(activity: MainActivity) {
        if (pointer != null) return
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
        val activity = activityRef?.get() ?: return
        if (activity.isFinishing || !autoDock(activity)) return
        if (displayIdOf(activity) != Display.DEFAULT_DISPLAY) {
            refresh()
            return
        }
        val display = externalDisplay(activity) ?: return
        if (display.displayId == suppressedDisplayId) return
        dock(activity, display.displayId)
    }

    private fun dock(activity: MainActivity, displayId: Int) {
        Log.i(TAG, "docking to display $displayId")
        // Open the touchpad on the phone first, then move the main window last so
        // the external display ends up with input focus (keyboard goes there).
        try {
            val pad = Intent(activity, DockPadActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(
                pad, ActivityOptions.makeBasic()
                    .setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not open touchpad screen: ${e.message}")
        }
        handler.postDelayed({
            activityRef?.get()?.let { moveMainTo(it, displayId) }
            handler.postDelayed({ refresh() }, 800)
        }, 400)
    }

    private fun moveMainTo(activity: Activity, displayId: Int) {
        try {
            val intent = Intent(activity.applicationContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.applicationContext.startActivity(
                intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
            )
        } catch (e: Exception) {
            Log.e(TAG, "move to display $displayId failed: ${e.message}")
        }
    }

    private fun refresh() {
        val activity = activityRef?.get() ?: return
        ensurePointer(activity)
        val docked = displayIdOf(activity) != Display.DEFAULT_DISPLAY
        pointer?.setEnabled(docked)
        if (docked) pointer?.requestCapture()
        if (!docked) padActivity?.get()?.finish()
        if (lastDocked != docked) {
            lastDocked = docked
            MainActivity.flutterMethodChannel?.invokeMethod(
                "on_dock_changed", mapOf("docked" to docked)
            )
        }
    }
}

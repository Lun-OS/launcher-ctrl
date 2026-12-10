package vip.lunos.oplus.launcher_ctrl

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import de.robv.android.xposed.XposedHelpers
import java.util.ArrayDeque
import kotlin.math.hypot

/**
 * Detects "three taps on empty workspace" and arbitrates against the launcher's
 * built-in double-tap-to-sleep gesture.
 *
 * Runs on the main thread inside WorkspaceTouchListener#onTouch, which is only
 * reached when no icon/widget consumed the gesture (i.e. empty space).
 */
object TripleTapDetector {

    private const val TAP_WINDOW_MS = 900L
    private const val MAX_TAP_MS = 400L
    private const val TRIPLE = 3

    private val handler = Handler(Looper.getMainLooper())
    private val taps = ArrayDeque<Long>()

    private var downAt = 0L
    private var downX = 0f
    private var downY = 0f
    private var activeLauncher: Any? = null
    private var pendingSleep: Runnable? = null
    private var classLoader: ClassLoader? = null

    fun attachClassLoader(cl: ClassLoader) {
        classLoader = cl
    }

    fun onTouch(listener: Any, ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downAt = SystemClock.uptimeMillis()
                downX = ev.x
                downY = ev.y
                activeLauncher = try {
                    XposedHelpers.getObjectField(listener, "mLauncher")
                } catch (t: Throwable) {
                    null
                }
                // Start reading/pre-parsing the dance asset on the first touch
                // so a triple tap does not pay the JSON cost on the main thread.
                val ctx = activeLauncher as? Context
                if (ctx != null) {
                    try {
                        DanceData.preload(ctx)
                    } catch (t: Throwable) {
                        LauncherHook.log("dance preload request failed: $t")
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                if (ev.pointerCount > 1) return
                val launcher = activeLauncher ?: return
                val ctx = launcher as? Context ?: return
                val duration = SystemClock.uptimeMillis() - downAt
                val slop = ViewConfiguration.get(ctx).scaledTouchSlop * 2f
                val moved = hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble()).toFloat()
                val longPressed = try {
                    XposedHelpers.getBooleanField(listener, "mIsLongPress")
                } catch (t: Throwable) {
                    false
                }
                if (duration < 0L || duration > MAX_TAP_MS) return
                if (moved > slop || longPressed) return
                if (!isBlankTapAllowed(launcher)) return
                registerTap(launcher)
            }
        }
    }

    /**
     * Called from the before-hook of WorkspaceTouchListener#onDoubleTap.
     * Returns true when the original goToSleep must be skipped for now; a
     * delayed sleep is scheduled instead so normal double-tap still works
     * when no third tap follows.
     */
    fun shouldDelaySystemSleep(): Boolean {
        val launcher = activeLauncher ?: return false
        val ctx = launcher as? Context ?: return false
        if (!doubleClickLockEnabled(ctx)) return false
        val first = taps.peekFirst() ?: return false
        val now = SystemClock.uptimeMillis()
        if (now - first > TAP_WINDOW_MS) return false
        scheduleSleep(ctx, first + TAP_WINDOW_MS + 60L)
        return true
    }

    fun reset() {
        taps.clear()
        cancelPendingSleep()
        activeLauncher = null
    }

    private fun registerTap(launcher: Any) {
        val now = SystemClock.uptimeMillis()
        cancelPendingSleep()
        while (taps.isNotEmpty() && now - taps.peekFirst() > TAP_WINDOW_MS) {
            taps.pollFirst()
        }
        taps.addLast(now)
        if (taps.size >= TRIPLE) {
            taps.clear()
            DanceController.onTripleTap(launcher)
            return
        }
        // Two taps without a third one must still sleep: re-arm the delayed
        // sleep that was cancelled when this second tap completed.
        if (taps.size == 2) {
            val ctx = launcher as? Context
            if (ctx != null && doubleClickLockEnabled(ctx)) {
                scheduleSleep(ctx, taps.peekFirst() + TAP_WINDOW_MS + 60L)
            }
        }
    }

    private fun isBlankTapAllowed(launcher: Any): Boolean {
        val cl = classLoader ?: launcher.javaClass.classLoader
        try {
            if (launcher is Activity && launcher.isFinishing) return false
            val workspace = XposedHelpers.callMethod(launcher, "getWorkspace") ?: return false
            if (XposedHelpers.callMethod(workspace, "isPageInTransition") as? Boolean == true) return false
            val stateManager = XposedHelpers.callMethod(launcher, "getStateManager")
            val state = XposedHelpers.callMethod(stateManager, "getState")
            val stateClass = XposedHelpers.findClass("com.android.launcher3.LauncherState", cl)
            val normal = XposedHelpers.getStaticObjectField(stateClass, "NORMAL")
            if (state !== normal) return false
            val floatingClass = XposedHelpers.findClass("com.android.launcher3.AbstractFloatingView", cl)
            val topView = try {
                XposedHelpers.callStaticMethod(floatingClass, "getTopOpenView", launcher)
            } catch (t: Throwable) {
                null
            }
            if (topView != null) return false
            return true
        } catch (t: Throwable) {
            LauncherHook.log("blank-tap state check failed: $t")
            return false
        }
    }

    private fun doubleClickLockEnabled(ctx: Context): Boolean {
        val cl = classLoader ?: return false
        return try {
            val cls = XposedHelpers.findClass("com.android.launcher.settings.LauncherSettingsUtils", cl)
            XposedHelpers.callStaticMethod(cls, "isDoubleClickLock", ctx) as? Boolean ?: false
        } catch (t: Throwable) {
            false
        }
    }

    private fun scheduleSleep(ctx: Context, atUptimeMs: Long) {
        cancelPendingSleep()
        val runnable = Runnable {
            pendingSleep = null
            if (taps.size >= TRIPLE) return@Runnable
            if (DanceController.isRunning) return@Runnable
            try {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@Runnable
                // PowerManager.goToSleep is a hidden framework API.
                XposedHelpers.callMethod(pm, "goToSleep", SystemClock.uptimeMillis())
            } catch (t: Throwable) {
                LauncherHook.log("delayed goToSleep failed: $t")
            }
            taps.clear()
        }
        pendingSleep = runnable
        handler.postAtTime(runnable, atUptimeMs)
    }

    private fun cancelPendingSleep() {
        pendingSleep?.let { handler.removeCallbacks(it) }
        pendingSleep = null
    }
}

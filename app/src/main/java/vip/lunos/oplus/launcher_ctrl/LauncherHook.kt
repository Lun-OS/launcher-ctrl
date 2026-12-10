package vip.lunos.oplus.launcher_ctrl

import android.content.res.Configuration
import android.view.MotionEvent
import android.view.View
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed entry. Hooks the OPPO/OnePlus launcher (com.android.launcher 16.6.9).
 *
 * All state changes below are runtime-only (view visibility + a transient overlay).
 * No launcher database or preference is written.
 */
class LauncherHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        val cl = lpparam.classLoader
        DanceController.attachClassLoader(cl)
        TripleTapDetector.attachClassLoader(cl)
        hookWorkspaceTouch(cl)
        hookLauncherLifecycle(cl)
        log("module loaded in ${lpparam.packageName}")
    }

    private fun hookWorkspaceTouch(cl: ClassLoader) {
        try {
            val cls = XposedHelpers.findClass("com.android.launcher3.touch.WorkspaceTouchListener", cl)
            XposedHelpers.findAndHookMethod(
                cls, "onTouch", View::class.java, MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ev = param.args[1] as? MotionEvent ?: return
                        try {
                            TripleTapDetector.onTouch(param.thisObject, ev)
                        } catch (t: Throwable) {
                            log("TripleTapDetector.onTouch failed: $t")
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                cls, "onDoubleTap", MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            // Delay (instead of dropping) the built-in double-tap sleep
                            // so a third tap can still become a dance trigger.
                            if (TripleTapDetector.shouldDelaySystemSleep()) {
                                param.result = java.lang.Boolean.FALSE
                            }
                        } catch (t: Throwable) {
                            log("onDoubleTap hook failed: $t")
                        }
                    }
                }
            )
            log("workspace touch hooks installed")
        } catch (t: Throwable) {
            log("workspace touch hook failed: $t")
        }
    }

    private fun hookLauncherLifecycle(cl: ClassLoader) {
        try {
            val cls = XposedHelpers.findClass("com.android.launcher.Launcher", cl)
            val cancelHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        DanceController.cancelAndRestore()
                    } catch (t: Throwable) {
                        log("cancelAndRestore failed: $t")
                    }
                }
            }
            XposedHelpers.findAndHookMethod(cls, "onStop", cancelHook)
            XposedHelpers.findAndHookMethod(cls, "onPause", cancelHook)
            XposedHelpers.findAndHookMethod(cls, "onConfigurationChanged", Configuration::class.java, cancelHook)
            log("launcher lifecycle hooks installed")
        } catch (t: Throwable) {
            log("launcher lifecycle hook failed: $t")
        }
    }

    companion object {
        const val TARGET_PACKAGE = "com.android.launcher"
        const val TAG = "LauncherDance"

        fun log(msg: String) {
            XposedBridge.log("[$TAG] $msg")
        }
    }
}

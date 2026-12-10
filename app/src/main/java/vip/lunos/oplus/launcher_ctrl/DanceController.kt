package vip.lunos.oplus.launcher_ctrl

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import de.robv.android.xposed.XposedHelpers
import kotlin.math.hypot
import kotlin.math.min

/**
 * Drives the whole gesture -> animation lifecycle:
 *
 * IDLE --triple tap--> ENTER (2 s fly-in)
 * ENTER --2 s--> PLAY (single pass of the 33.4 s dance data)
 * PLAY --triple tap / data end--> RETURN (500 ms back to the real icons) --> IDLE
 * RETURN --triple tap--> ENTER again from the current overlay positions.
 *
 * The launcher layout itself is never touched: target icons and other desktop
 * items are temporarily INVISIBLE, while a non-interactive DragLayer overlay
 * draws icon tokens plus the stick skeleton. Everything is restored on exit.
 */
object DanceController {

    private const val ENTER_MS = 2000.0
    private const val RETURN_MS = 500.0
    private const val MARGIN_RATIO = 0.08f
    private const val MAX_TOTAL_MS = 60_000.0

    private enum class Phase { IDLE, ENTER, PLAY, RETURN }

    private class CollectedIcon(
        val view: View,
        val drawable: Drawable,
        val x: Float,
        val y: Float
    )

    private class IconRef(
        val view: View,
        val token: DanceOverlayView.Token,
        var slot: DanceData.Slot? = null,
        var startX: Float = 0f,
        var startY: Float = 0f,
        var entryX: Float = 0f,
        var entryY: Float = 0f,
        var returnX: Float = 0f,
        var returnY: Float = 0f
    )

    private var classLoader: ClassLoader? = null
    private var data: DanceData? = null
    private var overlay: DanceOverlayView? = null
    private var dragLayer: ViewGroup? = null
    private var tokens = ArrayList<IconRef>()
    private var hiddenViews = ArrayList<Pair<View, Int>>()
    private var phase = Phase.IDLE
    private var phaseStart = 0.0
    private var startTime = 0.0
    private var lastNow = 0.0
    private var jointsScratch = FloatArray(0)
    private var framePosted = false

    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }

    val isRunning: Boolean get() = phase != Phase.IDLE

    fun attachClassLoader(cl: ClassLoader) {
        classLoader = cl
    }

    fun onTripleTap(launcher: Any) {
        try {
            when (phase) {
                Phase.IDLE -> start(launcher)
                Phase.RETURN -> restart()
                else -> beginReturn(nowMs())
            }
        } catch (t: Throwable) {
            LauncherHook.log("onTripleTap failed: $t")
            finishNow()
        }
    }

    fun cancelAndRestore() {
        try {
            TripleTapDetector.reset()
        } catch (_: Throwable) {
        }
        if (phase == Phase.IDLE) return
        finishNow()
    }

    private fun start(launcher: Any) {
        if (phase != Phase.IDLE) return
        val ctx = launcher as? Context ?: return
        val cl = classLoader ?: launcher.javaClass.classLoader
        val d = DanceData.obtain(ctx) ?: run {
            LauncherHook.log("dance data unavailable")
            return
        }
        val workspace = XposedHelpers.callMethod(launcher, "getWorkspace") ?: return
        val dl = XposedHelpers.callMethod(launcher, "getDragLayer") as? ViewGroup ?: return
        if (dl.width <= 0 || dl.height <= 0) return

        d.prepare(dl.width, dl.height, MARGIN_RATIO)
        val refs = collectIcons(ctx, cl, workspace, dl)
        if (refs.isEmpty()) {
            LauncherHook.log("no app icons to animate")
            return
        }

        data = d
        dragLayer = dl
        tokens = refs
        jointsScratch = FloatArray(d.jointNames.size * 2)
        assignSlots(d)
        d.fillJoints(0, 0, 0f, jointsScratch)
        for (r in refs) {
            val slot = r.slot ?: continue
            r.startX = r.token.x
            r.startY = r.token.y
            r.entryX = d.targetX(jointsScratch, slot)
            r.entryY = d.targetY(jointsScratch, slot)
        }

        hideViews()

        val ov = DanceOverlayView(ctx)
        ov.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        ov.tokens = refs.map { it.token }
        ov.boneIndexes = d.bones
        ov.jointPoints = jointsScratch
        ov.showSkeleton = false
        dl.addView(ov)
        overlay = ov

        phase = Phase.ENTER
        val now = nowMs()
        phaseStart = now
        startTime = now
        lastNow = now
        scheduleFrame()
        LauncherHook.log("dance start: ${refs.size} icons")
    }

    private fun restart() {
        val d = data ?: return
        if (phase != Phase.RETURN) return
        if (jointsScratch.size != d.jointNames.size * 2) {
            jointsScratch = FloatArray(d.jointNames.size * 2)
        }
        d.fillJoints(0, 0, 0f, jointsScratch)
        for (r in tokens) {
            val slot = r.slot ?: continue
            r.startX = r.token.x
            r.startY = r.token.y
            r.entryX = d.targetX(jointsScratch, slot)
            r.entryY = d.targetY(jointsScratch, slot)
        }
        overlay?.jointPoints = jointsScratch
        overlay?.showSkeleton = false
        phase = Phase.ENTER
        phaseStart = nowMs()
        scheduleFrame()
    }

    private fun beginReturn(now: Double) {
        if (phase == Phase.IDLE || phase == Phase.RETURN) return
        val dl = dragLayer
        if (dl == null) {
            finishNow()
            return
        }
        val dlLoc = IntArray(2)
        dl.getLocationOnScreen(dlLoc)
        for (r in tokens) {
            r.startX = r.token.x
            r.startY = r.token.y
            try {
                if (r.view.isAttachedToWindow) {
                    val loc = IntArray(2)
                    r.view.getLocationOnScreen(loc)
                    r.returnX = loc[0] - dlLoc[0] + r.view.width / 2f
                    r.returnY = loc[1] - dlLoc[1] + r.view.height / 2f
                } else {
                    r.returnX = r.token.x
                    r.returnY = r.token.y
                }
            } catch (t: Throwable) {
                r.returnX = r.token.x
                r.returnY = r.token.y
            }
        }
        overlay?.showSkeleton = false
        phase = Phase.RETURN
        phaseStart = now
    }

    private fun finishNow() {
        phase = Phase.IDLE
        if (framePosted) {
            try {
                choreographer.removeFrameCallback(frameCallback)
            } catch (_: Throwable) {
            }
            framePosted = false
        }
        val ov = overlay
        overlay = null
        if (ov != null) {
            try {
                (ov.parent as? ViewGroup)?.removeView(ov)
            } catch (_: Throwable) {
            }
        }
        restoreViews()
        tokens.clear()
        data = null
        dragLayer = null
        jointsScratch = FloatArray(0)
    }

    // ---- frame loop ----

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            framePosted = false
            if (phase == Phase.IDLE) return
            val now = frameTimeNanos / 1_000_000.0
            lastNow = now
            try {
                update(now)
                overlay?.invalidate()
            } catch (t: Throwable) {
                LauncherHook.log("frame update failed: $t")
                finishNow()
                return
            }
            if (phase != Phase.IDLE) scheduleFrame()
        }
    }

    private fun scheduleFrame() {
        if (framePosted) return
        framePosted = true
        choreographer.postFrameCallback(frameCallback)
    }

    private fun update(now: Double) {
        val d = data ?: return
        if (now - startTime > MAX_TOTAL_MS) {
            finishNow()
            return
        }
        when (phase) {
            Phase.ENTER -> {
                val progress = ((now - phaseStart) / ENTER_MS).coerceIn(0.0, 1.0)
                val eased = easeOutCubic(progress)
                for (r in tokens) {
                    r.token.x = lerp(r.startX, r.entryX, eased)
                    r.token.y = lerp(r.startY, r.entryY, eased)
                }
                overlay?.showSkeleton = false
                if (progress >= 1.0) {
                    phase = Phase.PLAY
                    phaseStart = now
                }
            }

            Phase.PLAY -> {
                val elapsed = now - phaseStart
                if (elapsed >= d.durationMs.toDouble()) {
                    beginReturn(now)
                    return
                }
                val frameF = (elapsed / 1000.0 * d.fps).toFloat()
                val f0 = min(frameF.toInt(), d.frameCount - 1)
                val f1 = min(f0 + 1, d.frameCount - 1)
                val alpha = (frameF - f0).coerceIn(0f, 1f)
                d.fillJoints(f0, f1, alpha, jointsScratch)

                val ov = overlay
                if (ov != null) {
                    ov.jointPoints = jointsScratch
                    ov.showSkeleton = true
                    if (d.headIndex >= 0) {
                        ov.headCx = jointsScratch[d.headIndex * 2]
                        ov.headCy = jointsScratch[d.headIndex * 2 + 1]
                        ov.headR = lerp(d.headRadius(f0), d.headRadius(f1), alpha.toDouble()).toFloat()
                    }
                }
                for (r in tokens) {
                    val slot = r.slot ?: continue
                    r.token.x = d.targetX(jointsScratch, slot)
                    r.token.y = d.targetY(jointsScratch, slot)
                }
            }

            Phase.RETURN -> {
                val progress = ((now - phaseStart) / RETURN_MS).coerceIn(0.0, 1.0)
                val eased = easeOutCubic(progress)
                for (r in tokens) {
                    r.token.x = lerp(r.startX, r.returnX, eased)
                    r.token.y = lerp(r.startY, r.returnY, eased)
                }
                overlay?.showSkeleton = false
                if (progress >= 1.0) finishNow()
            }

            Phase.IDLE -> Unit
        }
    }

    // ---- icon collection / hiding ----

    private fun collectIcons(
        ctx: Context,
        cl: ClassLoader,
        workspace: Any,
        dl: ViewGroup
    ): ArrayList<IconRef> {
        val bubbleClass = XposedHelpers.findClass("com.android.launcher3.BubbleTextView", cl)
        val pageCount = XposedHelpers.callMethod(workspace, "getPageCount") as? Int ?: return ArrayList()
        val dlLoc = IntArray(2)
        dl.getLocationOnScreen(dlLoc)

        val collected = ArrayList<CollectedIcon>()
        val nonTargets = ArrayList<View>()
        for (p in 0 until pageCount) {
            val page = try {
                XposedHelpers.callMethod(workspace, "getPageAt", p) as? ViewGroup
            } catch (t: Throwable) {
                null
            } ?: continue
            val container = try {
                XposedHelpers.callMethod(page, "getShortcutsAndWidgets") as? ViewGroup
            } catch (t: Throwable) {
                null
            } ?: continue
            for (i in 0 until container.childCount) {
                val child = container.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                val tag = child.tag
                val isAppIcon = bubbleClass.isInstance(child) && tag != null && itemTypeOf(tag) == 0
                if (!isAppIcon) {
                    nonTargets.add(child)
                    continue
                }
                val drawable = try {
                    XposedHelpers.callMethod(tag, "newIcon", ctx, 0) as? Drawable
                } catch (t: Throwable) {
                    null
                } ?: continue
                val loc = IntArray(2)
                child.getLocationOnScreen(loc)
                collected.add(
                    CollectedIcon(
                        child, drawable,
                        loc[0] - dlLoc[0] + child.width / 2f,
                        loc[1] - dlLoc[1] + child.height / 2f
                    )
                )
            }
        }
        if (collected.isEmpty()) return ArrayList()

        val radius = tokenRadiusPx(ctx, collected.size)
        val refs = ArrayList<IconRef>(collected.size)
        for (c in collected) {
            val token = DanceOverlayView.Token(c.drawable, radius, c.x, c.y)
            refs.add(IconRef(c.view, token))
        }

        hiddenViews.clear()
        for (v in nonTargets) hiddenViews.add(v to v.visibility)
        return refs
    }

    private fun hideViews() {
        for (r in tokens) {
            val v = r.view
            if (v.visibility == View.VISIBLE) hiddenViews.add(v to v.visibility)
        }
        for ((view, _) in hiddenViews) {
            try {
                view.visibility = View.INVISIBLE
            } catch (_: Throwable) {
            }
        }
    }

    private fun restoreViews() {
        for ((view, visibility) in hiddenViews) {
            try {
                view.visibility = visibility
            } catch (_: Throwable) {
            }
        }
        hiddenViews.clear()
    }

    private fun assignSlots(d: DanceData) {
        val count = tokens.size
        val jointCount = d.jointNames.size
        val slots = ArrayList<DanceData.Slot>(count)
        val direct = min(count, jointCount)
        for (i in 0 until direct) slots.add(DanceData.Slot(joint = i))

        val extra = count - direct
        if (extra > 0) {
            val lengths = DoubleArray(d.bones.size)
            var total = 0.0
            for (bi in d.bones.indices) {
                val bone = d.bones[bi]
                val dx = (d.jointX(0, bone[1]) - d.jointX(0, bone[0])).toDouble()
                val dy = (d.jointY(0, bone[1]) - d.jointY(0, bone[0])).toDouble()
                lengths[bi] = hypot(dx, dy)
                total += lengths[bi]
            }
            val counts = IntArray(d.bones.size)
            if (total <= 0.0) {
                counts[0] = extra
            } else {
                var assigned = 0
                for (bi in d.bones.indices) {
                    counts[bi] = (lengths[bi] / total * extra).toInt()
                    assigned += counts[bi]
                }
                while (assigned < extra) {
                    var best = -1
                    var bestRemainder = -1.0
                    for (bi in d.bones.indices) {
                        if (lengths[bi] <= 0.0) continue
                        val remainder = lengths[bi] / total * extra - counts[bi]
                        if (remainder > bestRemainder) {
                            bestRemainder = remainder
                            best = bi
                        }
                    }
                    if (best < 0) break
                    counts[best]++
                    assigned++
                }
            }
            for (bi in d.bones.indices) {
                val n = counts[bi]
                for (k in 0 until n) {
                    slots.add(DanceData.Slot(bone = bi, t = (k + 1f) / (n + 1f)))
                }
            }
        }

        for (i in tokens.indices) {
            tokens[i].slot = slots.getOrNull(i)
        }
    }

    private fun itemTypeOf(tag: Any): Int {
        return try {
            XposedHelpers.getIntField(tag, "itemType")
        } catch (t: Throwable) {
            -1
        }
    }

    private fun tokenRadiusPx(ctx: Context, count: Int): Float {
        val dp = when {
            count <= 40 -> 22f
            count <= 80 -> 18f
            count <= 140 -> 15f
            else -> 12f
        }
        return dp * ctx.resources.displayMetrics.density
    }

    private fun nowMs(): Double = SystemClock.uptimeMillis().toDouble()

    private fun lerp(a: Float, b: Float, t: Double): Float = (a + (b - a) * t).toFloat()

    private fun easeOutCubic(t: Double): Double {
        val p = 1.0 - t
        return 1.0 - p * p * p
    }
}

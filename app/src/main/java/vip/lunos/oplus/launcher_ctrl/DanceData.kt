package vip.lunos.oplus.launcher_ctrl

import android.content.Context
import de.robv.android.xposed.XposedHelpers
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * Parsed + screen-mapped version of cxk_stick_200_700.json.
 *
 * Raw data lives in a 960x540 video space. [prepare] fits the global joint
 * bounding box into the given screen area (uniform scale, centered), so the
 * figure keeps its aspect ratio on any device.
 */
class DanceData private constructor(
    val fps: Float,
    val frameCount: Int,
    val jointNames: List<String>,
    val bones: List<IntArray>,
    private val jointXY: Array<FloatArray>,
    private val headRadiiRaw: FloatArray,
    private val bboxMinX: Float,
    private val bboxMinY: Float,
    private val bboxMaxX: Float,
    private val bboxMaxY: Float
) {

    /** Where an icon sits on the stick figure: a joint, or a point on a bone. */
    class Slot(val joint: Int = -1, val bone: Int = -1, val t: Float = 0f)

    val durationMs: Long = (frameCount * 1000L / fps).toLong()
    val headIndex: Int = jointNames.indexOf("head_center")

    var scaleFactor = 1f
        private set
    private var offX = 0f
    private var offY = 0f
    private var screenW = 0f
    private var screenH = 0f
    private var padX = 0f
    private var padY = 0f

    fun prepare(width: Int, height: Int, marginRatio: Float) {
        if (width <= 0 || height <= 0) return
        val bw = (bboxMaxX - bboxMinX).coerceAtLeast(1f)
        val bh = (bboxMaxY - bboxMinY).coerceAtLeast(1f)
        val widthFit = (width - 2f * width * marginRatio) / bw
        val heightFit = (height - 2f * height * marginRatio) / bh
        // Prefer filling the screen height on portrait phones; cap the
        // horizontal overflow so the figure never becomes absurdly wide.
        scaleFactor = minOf(heightFit, widthFit * 2.2f)
        offX = (width - bw * scaleFactor) / 2f
        offY = (height - bh * scaleFactor) / 2f
        screenW = width.toFloat()
        screenH = height.toFloat()
        padX = width * marginRatio
        padY = height * marginRatio
    }

    fun jointX(frame: Int, joint: Int): Float {
        val value = (jointXY[clamp(frame)][joint * 2] - bboxMinX) * scaleFactor + offX
        return value.coerceIn(padX, screenW - padX)
    }

    fun jointY(frame: Int, joint: Int): Float {
        val value = (jointXY[clamp(frame)][joint * 2 + 1] - bboxMinY) * scaleFactor + offY
        return value.coerceIn(padY, screenH - padY)
    }

    fun headRadius(frame: Int): Float = headRadiiRaw[clamp(frame)] * scaleFactor

    /** Interpolated joint positions (x,y pairs) between two data frames. */
    fun fillJoints(frameA: Int, frameB: Int, alpha: Float, out: FloatArray) {
        val a = clamp(frameA)
        val b = clamp(frameB)
        for (j in jointNames.indices) {
            val ax = jointX(a, j)
            val ay = jointY(a, j)
            val bx = jointX(b, j)
            val by = jointY(b, j)
            out[j * 2] = ax + (bx - ax) * alpha
            out[j * 2 + 1] = ay + (by - ay) * alpha
        }
    }

    fun targetX(joints: FloatArray, slot: Slot): Float {
        return if (slot.joint >= 0) {
            joints[slot.joint * 2]
        } else {
            val bone = bones[slot.bone]
            val ax = joints[bone[0] * 2]
            val bx = joints[bone[1] * 2]
            ax + (bx - ax) * slot.t
        }
    }

    fun targetY(joints: FloatArray, slot: Slot): Float {
        return if (slot.joint >= 0) {
            joints[slot.joint * 2 + 1]
        } else {
            val bone = bones[slot.bone]
            val ay = joints[bone[0] * 2 + 1]
            val by = joints[bone[1] * 2 + 1]
            ay + (by - ay) * slot.t
        }
    }

    private fun clamp(frame: Int): Int = frame.coerceIn(0, frameCount - 1)

    companion object {
        private const val ASSET_ENTRY = "assets/cxk_stick_200_700.json"
        private const val MODULE_PACKAGE = "vip.lunos.oplus.launcher_ctrl"

        @Volatile
        private var cached: DanceData? = null

        @Volatile
        private var loading = false

        fun preload(context: Context?) {
            if (cached != null || loading) return
            loading = true
            val ctx = context ?: currentApplication()
            val thread = Thread {
                var parsed: DanceData? = null
                try {
                    val text = readAsset(ctx)
                    if (text == null) {
                        LauncherHook.log("dance asset not found")
                    } else {
                        parsed = parse(text)
                        cached = parsed
                        if (parsed == null) LauncherHook.log("dance data parse returned null")
                    }
                } catch (t: Throwable) {
                    LauncherHook.log("dance data preload failed: $t")
                } finally {
                    loading = false
                }
                if (parsed != null) LauncherHook.log("dance data preloaded")
            }
            thread.name = "launcher-dance-preload"
            thread.start()
        }

        fun obtain(context: Context?): DanceData? {
            cached?.let { return it }
            return try {
                val text = readAsset(context ?: currentApplication()) ?: return null
                val parsed = parse(text)
                if (parsed != null) cached = parsed
                parsed
            } catch (t: Throwable) {
                LauncherHook.log("dance data load failed: $t")
                null
            }
        }

        private fun readAsset(context: Context?): String? {
            val candidates = ArrayList<File>()
            moduleApk()?.let { candidates.add(it) }
            if (context != null) {
                try {
                    val info = context.packageManager.getApplicationInfo(MODULE_PACKAGE, 0)
                    val file = File(info.sourceDir)
                    if (file.isFile) candidates.add(file)
                } catch (t: Throwable) {
                    LauncherHook.log("module apk lookup failed: $t")
                }
            }
            for (apk in candidates.distinct()) {
                val text = try {
                    ZipFile(apk).use { zip ->
                        val entry = zip.getEntry(ASSET_ENTRY)
                        if (entry == null) {
                            null
                        } else {
                            zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                        }
                    }
                } catch (t: Throwable) {
                    LauncherHook.log("read dance asset from $apk failed: $t")
                    null
                }
                if (text != null) return text
            }
            LauncherHook.log("module apk unavailable (candidates=${candidates.size}, context=${context != null})")
            return null
        }

        private fun currentApplication(): Context? {
            return try {
                val activityThread = XposedHelpers.findClass("android.app.ActivityThread", null)
                XposedHelpers.callStaticMethod(activityThread, "currentApplication") as? Context
            } catch (t: Throwable) {
                null
            }
        }

        private fun moduleApk(): File? {
            return try {
                val location = LauncherHook::class.java.protectionDomain?.codeSource?.location ?: return null
                val file = File(location.toURI())
                if (file.isFile) file else null
            } catch (t: Throwable) {
                null
            }
        }

        private fun parse(text: String): DanceData? {
            val root = JSONObject(text)
            val fps = root.optDouble("fps", 15.0).toFloat().takeIf { it > 0f } ?: 15f

            val jointsArray = root.getJSONArray("joints")
            val jointNames = ArrayList<String>(jointsArray.length())
            for (i in 0 until jointsArray.length()) jointNames.add(jointsArray.getString(i))
            if (jointNames.isEmpty()) return null

            val bonesArray = root.getJSONArray("bones")
            val bones = ArrayList<IntArray>(bonesArray.length())
            for (i in 0 until bonesArray.length()) {
                val pair = bonesArray.getJSONArray(i)
                val a = jointNames.indexOf(pair.getString(0))
                val b = jointNames.indexOf(pair.getString(1))
                if (a >= 0 && b >= 0) bones.add(intArrayOf(a, b))
            }
            if (bones.isEmpty()) return null

            val framesArray = root.getJSONArray("frames")
            val frameCount = minOf(root.optInt("frameCount", framesArray.length()), framesArray.length())
            if (frameCount <= 1) return null

            val jointXY = Array(frameCount) { FloatArray(jointNames.size * 2) }
            val radii = FloatArray(frameCount)
            var minX = Float.MAX_VALUE
            var minY = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE
            var maxY = -Float.MAX_VALUE
            var lastRadius = 0f
            var missing = 0

            for (f in 0 until frameCount) {
                val frameObj = framesArray.getJSONObject(f)
                val j = frameObj.optJSONObject("j") ?: JSONObject()
                val out = jointXY[f]
                for (k in jointNames.indices) {
                    val point = j.optJSONArray(jointNames[k])
                    var x = 0f
                    var y = 0f
                    if (point != null && point.length() >= 2) {
                        x = point.getDouble(0).toFloat()
                        y = point.getDouble(1).toFloat()
                        if (x < minX) minX = x
                        if (y < minY) minY = y
                        if (x > maxX) maxX = x
                        if (y > maxY) maxY = y
                    } else {
                        missing++
                    }
                    out[k * 2] = x
                    out[k * 2 + 1] = y
                }
                lastRadius = j.optDouble("head_radius", lastRadius.toDouble()).toFloat()
                radii[f] = lastRadius
            }

            if (missing > 0) LauncherHook.log("dance data has $missing missing joint samples")
            if (minX > maxX || minY > maxY) return null

            return DanceData(
                fps, frameCount, jointNames, bones, jointXY, radii,
                minX, minY, maxX, maxY
            )
        }
    }
}

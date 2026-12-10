package vip.lunos.oplus.launcher_ctrl

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.view.View

/**
 * Full-screen, non-interactive overlay hosted by the launcher DragLayer.
 * It never consumes touch events, so workspace taps keep flowing to
 * WorkspaceTouchListener while the dance is playing.
 */
class DanceOverlayView(context: Context) : View(context) {

    class Token(
        val drawable: Drawable,
        val radius: Float,
        var x: Float,
        var y: Float
    )

    var tokens: List<Token> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    var jointPoints: FloatArray? = null
    var boneIndexes: List<IntArray> = emptyList()
    var showSkeleton = false
    var headCx = 0f
    var headCy = 0f
    var headR = 0f

    private val bonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFF7EE0A5.toInt()
        strokeWidth = 2f * resources.displayMetrics.density
    }

    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFF0A33C.toInt()
        strokeWidth = 2f * resources.displayMetrics.density
    }

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val points = jointPoints
        if (showSkeleton && points != null) {
            for (bone in boneIndexes) {
                val a = bone[0]
                val b = bone[1]
                canvas.drawLine(
                    points[a * 2], points[a * 2 + 1],
                    points[b * 2], points[b * 2 + 1],
                    bonePaint
                )
            }
            if (headR > 0f) {
                canvas.drawCircle(headCx, headCy, headR, headPaint)
            }
        }
        for (token in tokens) {
            val r = token.radius
            token.drawable.setBounds(
                (token.x - r).toInt(), (token.y - r).toInt(),
                (token.x + r).toInt(), (token.y + r).toInt()
            )
            token.drawable.draw(canvas)
        }
    }
}

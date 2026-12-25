package com.antigravity.smartremote

import android.content.Context
import android.graphics.*
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.*

/**
 * Custom circular neon glassmorphism D-Pad wheel inspired by modern smart remotes.
 * Supports Up, Down, Left, Right, and center OK with smooth glow highlight & haptics.
 */
class DpadWheelView(
    context: Context,
    private val onDirection: (String) -> Unit
) : View(context) {

    private var activeZone: String? = null
    private var accentColor: Int = Color.parseColor("#38BDF8")
    private var accentSecondary: Int = Color.parseColor("#A855F7")

    fun setAccentColor(color: Int) {
        accentColor = color
        invalidate()
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val wedgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val okPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val okStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E0F2FE")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rectF = RectF()
    private val path = Path()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = (248 * resources.displayMetrics.density).toInt()
        val w = resolveSize(desired, widthMeasureSpec)
        val h = resolveSize(desired, heightMeasureSpec)
        val size = min(w, h)
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - 10f
        val innerR = r * 0.41f
        val okR = r * 0.34f

        // Outer ambient glow halo
        val haloAlpha = (accentColor and 0x00FFFFFF) or 0x24000000
        bgPaint.shader = RadialGradient(
            cx, cy, r + 8f,
            intArrayOf(haloAlpha, Color.parseColor("#00050811")),
            floatArrayOf(0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r + 8f, bgPaint)

        // Base dark glass disc
        bgPaint.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(Color.parseColor("#1E293B"), Color.parseColor("#0D1321")),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, bgPaint)

        // Outer dynamic gradient ring
        ringPaint.strokeWidth = 5f
        ringPaint.shader = LinearGradient(
            cx - r, cy - r, cx + r, cy + r,
            intArrayOf(accentColor, Color.parseColor("#818CF8"), accentSecondary),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, ringPaint)

        // Draw 4 directional wedges
        val zones = listOf(
            Triple("UP", -132f, 84f),
            Triple("RIGHT", -42f, 84f),
            Triple("DOWN", 48f, 84f),
            Triple("LEFT", 138f, 84f)
        )
        val outerWedgeR = r * 0.90f
        val wedgeRectOuter = RectF(cx - outerWedgeR, cy - outerWedgeR, cx + outerWedgeR, cy + outerWedgeR)
        val wedgeRectInner = RectF(cx - innerR, cy - innerR, cx + innerR, cy + innerR)

        for ((name, startAngle, sweep) in zones) {
            val isPressed = activeZone == name
            wedgePaint.color = if (isPressed) Color.parseColor("#5538BDF8") else Color.parseColor("#28334155")
            path.reset()
            path.arcTo(wedgeRectOuter, startAngle, sweep, true)
            path.arcTo(wedgeRectInner, startAngle + sweep, -sweep, false)
            path.close()
            canvas.drawPath(path, wedgePaint)

            // Subtle wedge border
            ringPaint.shader = null
            ringPaint.strokeWidth = if (isPressed) 3f else 1.5f
            ringPaint.color = if (isPressed) Color.parseColor("#38BDF8") else Color.parseColor("#3394A3B8")
            canvas.drawPath(path, ringPaint)

            // Directional triangle icon
            val midAngle = Math.toRadians((startAngle + sweep / 2f).toDouble())
            val iconR = (outerWedgeR + innerR) / 2f
            val ix = cx + (cos(midAngle) * iconR).toFloat()
            val iy = cy + (sin(midAngle) * iconR).toFloat()
            arrowPaint.color = if (isPressed) Color.WHITE else when (name) {
                "UP", "LEFT" -> Color.parseColor("#7DD3FC")
                else -> Color.parseColor("#C4B5FD")
            }
            drawTriangle(canvas, ix, iy, r * 0.085f, name)
        }

        // Center OK button with radial cyan-purple glow
        val okPressed = activeZone == "OK"
        okPaint.shader = RadialGradient(
            cx - okR * 0.2f, cy - okR * 0.2f, okR * 1.15f,
            if (okPressed) intArrayOf(Color.parseColor("#7DD3FC"), Color.parseColor("#38BDF8"), Color.parseColor("#6366F1"))
            else intArrayOf(Color.parseColor("#28557A"), Color.parseColor("#182C47"), Color.parseColor("#1E1B4B")),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, if (okPressed) okR * 0.94f else okR, okPaint)

        okStrokePaint.strokeWidth = 3.5f
        okStrokePaint.shader = LinearGradient(
            cx - okR, cy - okR, cx + okR, cy + okR,
            intArrayOf(accentColor, accentSecondary),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, if (okPressed) okR * 0.94f else okR, okStrokePaint)

        textPaint.textSize = okR * 0.62f
        val fm = textPaint.fontMetrics
        canvas.drawText("OK", cx, cy - (fm.ascent + fm.descent) / 2f, textPaint)
    }

    private fun drawTriangle(canvas: Canvas, x: Float, y: Float, size: Float, dir: String) {
        path.reset()
        when (dir) {
            "UP" -> {
                path.moveTo(x, y - size)
                path.lineTo(x - size, y + size * 0.7f)
                path.lineTo(x + size, y + size * 0.7f)
            }
            "DOWN" -> {
                path.moveTo(x, y + size)
                path.lineTo(x - size, y - size * 0.7f)
                path.lineTo(x + size, y - size * 0.7f)
            }
            "LEFT" -> {
                path.moveTo(x - size, y)
                path.lineTo(x + size * 0.7f, y - size)
                path.lineTo(x + size * 0.7f, y + size)
            }
            "RIGHT" -> {
                path.moveTo(x + size, y)
                path.lineTo(x - size * 0.7f, y - size)
                path.lineTo(x - size * 0.7f, y + size)
            }
        }
        path.close()
        canvas.drawPath(path, arrowPaint)
    }

    private fun hitTest(x: Float, y: Float): String? {
        val cx = width / 2f
        val cy = height / 2f
        val dx = x - cx
        val dy = y - cy
        val dist = hypot(dx, dy)
        val r = min(cx, cy) - 10f
        if (dist > r) return null
        if (dist <= r * 0.37f) return "OK"
        val angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
        return when {
            angle >= -135 && angle < -45 -> "UP"
            angle >= -45 && angle < 45 -> "RIGHT"
            angle >= 45 && angle < 135 -> "DOWN"
            else -> "LEFT"
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                val zone = hitTest(event.x, event.y)
                activeZone = zone
                if (zone != null) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val zone = activeZone
                activeZone = null
                invalidate()
                parent.requestDisallowInterceptTouchEvent(false)
                if (zone != null) onDirection(zone)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                activeZone = null
                invalidate()
                parent.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

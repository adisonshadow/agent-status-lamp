package com.vibelight.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * The PC connection lamp: one small coloured dot with a soft bloom, so it reads as a
 * status light floating on the colour field instead of a UI badge.
 */
class StatusDotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = context.resources.displayMetrics.density
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.1f
    }

    private var dotColor: Int = 0xFF8A8A8A.toInt()

    fun setColor(color: Int) {
        if (color == dotColor) return
        dotColor = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f * 0.40f
        val glowOuter = r * 2.2f

        // dark halo first: the lamp behind this dot can be any brightness, so the dot
        // needs its own separation or it disappears on a bright green field
        haloPaint.shader = RadialGradient(
            cx, cy, glowOuter * 1.18f,
            intArrayOf(
                withAlpha(0x000000, 120),
                withAlpha(0x000000, 70),
                withAlpha(0x000000, 0),
            ),
            floatArrayOf(0.0f, 0.62f, 1.0f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, glowOuter * 1.18f, haloPaint)

        // bloom in the status colour
        glowPaint.shader = RadialGradient(
            cx, cy, glowOuter,
            intArrayOf(
                withAlpha(dotColor, 130),
                withAlpha(dotColor, 45),
                withAlpha(dotColor, 0),
            ),
            floatArrayOf(0.0f, 0.55f, 1.0f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, glowOuter, glowPaint)

        corePaint.color = dotColor
        canvas.drawCircle(cx, cy, r, corePaint)

        // pale rim so the core reads as a lamp, not a sticker
        ringPaint.color = withAlpha(0xFFFFFF, 70)
        canvas.drawCircle(cx, cy, r * 0.98f, ringPaint)

        ringPaint.color = withAlpha(dotColor, 90)
        canvas.drawCircle(cx, cy, r * 1.55f, ringPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)
}

package com.vibelight.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.widget.Switch

/** Small shared helpers so the panel stays consistent without a design-system dependency. */
object Ui {

    const val ACCENT = 0xFF4ADE80.toInt()

    fun dp(context: Context, value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics,
        ).toInt()

    fun sp(context: Context, value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            value,
            context.resources.displayMetrics,
        )

    fun rounded(
        fill: Int,
        radiusPx: Float,
        strokeColor: Int? = null,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fill)
        if (strokeColor != null && strokeWidthPx > 0) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    fun pill(context: Context, fill: Int = 0x1FFFFFFF, stroke: Int? = 0x3DFFFFFF): GradientDrawable =
        rounded(fill, dp(context, 100f).toFloat(), stroke, if (stroke != null) dp(context, 1f) else 0)

    fun styleSwitch(view: Switch, accent: Int = ACCENT) {
        val checked = intArrayOf(android.R.attr.state_checked)
        val unchecked = intArrayOf()
        view.thumbTintList = ColorStateList(
            arrayOf(checked, unchecked),
            intArrayOf(accent, 0xFF8E8E93.toInt()),
        )
        view.trackTintList = ColorStateList(
            arrayOf(checked, unchecked),
            intArrayOf(0x664ADE80, 0x33FFFFFF),
        )
    }

    fun setVisible(view: View, visible: Boolean) {
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun fade(view: View, visible: Boolean, duration: Long = 180) {
        if (visible) {
            if (view.visibility != View.VISIBLE) {
                view.alpha = 0f
                view.visibility = View.VISIBLE
            }
            view.animate().alpha(1f).setDuration(duration).start()
        } else {
            view.animate().alpha(0f).setDuration(duration).withEndAction {
                view.visibility = View.GONE
            }.start()
        }
    }
}

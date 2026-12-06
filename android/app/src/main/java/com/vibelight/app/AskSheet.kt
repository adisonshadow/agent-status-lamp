package com.vibelight.app

import android.app.Activity
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Shown only when the PC asks the phone a question. The red light is the signal; this
 * sheet carries the choices. Everything else about the screen stays untouched.
 */
class AskSheet(private val activity: Activity) {

    val root: FrameLayout = FrameLayout(activity).apply {
        layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
        visibility = View.GONE
        isClickable = true
    }

    private val scrim = View(activity).apply {
        setBackgroundColor(0x4D000000)
        layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
    }

    private val card = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.rounded(0xFA0E1013.toInt(), Ui.dp(activity, 24f).toFloat(), 0x33FFFFFF, Ui.dp(activity, 1f))
        setPadding(Ui.dp(activity, 20f), Ui.dp(activity, 18f), Ui.dp(activity, 20f), Ui.dp(activity, 14f))
    }

    private val titleView = TextView(activity).apply {
        setTextColor(0xF5FFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
    }

    private val detailView = TextView(activity).apply {
        setTextColor(0x99FFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        includeFontPadding = false
        setPadding(0, Ui.dp(activity, 8f), 0, 0)
    }

    private val optionsBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    private var onAnswer: ((String?, Boolean) -> Unit)? = null


    init {
        card.addView(titleView, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(detailView, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(
            optionsBox,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 16f) },
        )
        val holder = FrameLayout(activity)
        holder.addView(
            card,
            FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply {
                setMargins(Ui.dp(activity, 14f), Ui.dp(activity, 14f), Ui.dp(activity, 14f), Ui.dp(activity, 18f))
            },
        )
        root.addView(scrim)
        root.addView(holder, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    fun show(ask: LightClient.Ask, onAnswer: (optionId: String?, dismissed: Boolean) -> Unit) {
        this.onAnswer = onAnswer
        titleView.text = ask.title
        if (ask.detail.isNullOrBlank()) {
            detailView.visibility = View.GONE
        } else {
            detailView.visibility = View.VISIBLE
            detailView.text = ask.detail
        }

        optionsBox.removeAllViews()
        for ((index, option) in ask.options.withIndex()) {
            val button = optionButton(option.label)
            button.setOnClickListener {
                hide()
                onAnswer(option.id, false)
            }
            optionsBox.addView(
                button,
                LinearLayout.LayoutParams(MATCH, WRAP).apply {
                    if (index > 0) topMargin = Ui.dp(activity, 9f)
                },
            )
        }
        val dismiss = TextView(activity).apply {
            text = activity.getString(R.string.dismiss)
            setTextColor(0x80FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, Ui.dp(activity, 12f), 0, Ui.dp(activity, 4f))
            isClickable = true
            setOnClickListener {
                hide()
                onAnswer(null, true)
            }
        }
        optionsBox.addView(dismiss, LinearLayout.LayoutParams(MATCH, WRAP))

        scrim.setOnClickListener { }
        root.visibility = View.VISIBLE
        scrim.alpha = 1f
        card.alpha = 1f
        card.translationY = Ui.dp(activity, 44f).toFloat()
        card.animate().translationY(0f).setDuration(240)
            .setInterpolator(DecelerateInterpolator(2f)).start()
    }

    fun hide() {
        if (root.visibility != View.VISIBLE) return
        scrim.animate().alpha(0f).setDuration(140).start()
        card.animate().translationY(Ui.dp(activity, 40f).toFloat()).alpha(0f).setDuration(140)
            .withEndAction { root.visibility = View.GONE }.start()
    }

    /** Back button: treat as "ignore", which still answers the PC. */
    fun dismiss() {
        if (!isShown) return
        val callback = onAnswer
        hide()
        callback?.invoke(null, true)
    }

    val isShown: Boolean get() = root.visibility == View.VISIBLE

    private fun optionButton(label: String): TextView = TextView(activity).apply {
        text = label
        setTextColor(0xF2FFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        gravity = Gravity.CENTER
        background = Ui.rounded(0x1FFFFFFF, Ui.dp(activity, 14f).toFloat(), 0x33FFFFFF, Ui.dp(activity, 1f))
        setPadding(Ui.dp(activity, 14f), Ui.dp(activity, 14f), Ui.dp(activity, 14f), Ui.dp(activity, 14f))
        isClickable = true
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}

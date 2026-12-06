package com.vibelight.app

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * The device panel: connection state, paired PCs, pairing entry points and the two
 * task-finished preferences. Built in code so it can be rendered with the same plain
 * Android primitives as the rest of the app and stay visually quiet over the light.
 */
class SettingsPanel(
    private val activity: Activity,
    private val prefs: Prefs,
    private val listener: Listener,
) {

    interface Listener {
        fun onScanRequested()
        fun onManualAddRequested()
        fun onPairsChanged()
        fun onLookChanged()
        fun onThemeChanged()
    }

    val root: FrameLayout = FrameLayout(activity).apply {
        layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
        visibility = View.GONE
        isClickable = true
    }

    private val scrim = View(activity).apply {
        setBackgroundColor(0xB3000000.toInt())
        layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
    }

    private val card: LinearLayout
    private val statusDot: StatusDotView
    private val statusTitle: TextView
    private val statusDetail: TextView
    private val pcRows: LinearLayout

    /** Must be declared before `init`: Kotlin initialises in declaration order. */
    private val swatchViews = ArrayList<View>()
    private val themeChips = ArrayList<TextView>()

    private var shown = false

    init {
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            isVerticalScrollBarEnabled = false
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            // tapping the empty area above the card closes the panel; the card consumes
            // its own taps below
            isClickable = true
            setOnClickListener { hide() }
        }
        card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(0xF214171A.toInt(), Ui.dp(activity, 26f).toFloat(), 0x26FFFFFF, Ui.dp(activity, 1f))
            setPadding(Ui.dp(activity, 20f), Ui.dp(activity, 0f), Ui.dp(activity, 20f), Ui.dp(activity, 16f))
            isClickable = true
            setOnClickListener { }
        }
        column.addView(
            card,
            LinearLayout.LayoutParams(MATCH, WRAP).apply {
                setMargins(Ui.dp(activity, 10f), Ui.dp(activity, 10f), Ui.dp(activity, 10f), Ui.dp(activity, 12f))
            },
        )
        scroll.addView(column, ViewGroup.LayoutParams(MATCH, WRAP))
        root.addView(scrim)
        root.addView(scroll)

        // drag handle
        card.addView(
            View(activity).apply {
                background = Ui.rounded(0x33FFFFFF, Ui.dp(activity, 2f).toFloat())
            },
            LinearLayout.LayoutParams(Ui.dp(activity, 36f), Ui.dp(activity, 4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = Ui.dp(activity, 8f)
            },
        )

        // title row
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(activity.getString(R.string.settings_title), 20f, 0xF2FFFFFF.toInt(), bold = true))
                addView(text(activity.getString(R.string.settings_subtitle), 12f, 0x80FFFFFF.toInt()).apply {
                    setPadding(0, Ui.dp(activity, 2f), 0, 0)
                })
            },
            LinearLayout.LayoutParams(0, WRAP, 1f),
        )
        val close = TextView(activity).apply {
            text = "✕"
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            background = Ui.rounded(0x1AFFFFFF, Ui.dp(activity, 100f).toFloat())
            isClickable = true
            setOnClickListener { hide() }
        }
        titleRow.addView(close, LinearLayout.LayoutParams(Ui.dp(activity, 32f), Ui.dp(activity, 32f)))
        card.addView(
            titleRow,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 14f) },
        )

        // connection status
        val statusCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(0x14FFFFFF, Ui.dp(activity, 16f).toFloat())
            setPadding(Ui.dp(activity, 14f), Ui.dp(activity, 12f), Ui.dp(activity, 14f), Ui.dp(activity, 12f))
        }
        statusDot = StatusDotView(activity)
        statusCard.addView(statusDot, LinearLayout.LayoutParams(Ui.dp(activity, 26f), Ui.dp(activity, 26f)))
        val statusTexts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        statusTitle = text(activity.getString(R.string.conn_disconnected), 15f, 0xF2FFFFFF.toInt(), bold = true)
        statusDetail = text("", 11.5f, 0x66FFFFFF.toInt())
        statusDetail.setPadding(0, Ui.dp(activity, 2f), 0, 0)
        statusTexts.addView(statusTitle)
        statusTexts.addView(statusDetail)
        statusCard.addView(
            statusTexts,
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = Ui.dp(activity, 12f) },
        )
        card.addView(
            statusCard,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 16f) },
        )

        // paired PCs
        card.addView(
            sectionLabel(activity.getString(R.string.section_pc)),
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 20f) },
        )
        pcRows = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(0x14FFFFFF, Ui.dp(activity, 16f).toFloat())
        }
        card.addView(pcRows, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 8f) })

        // add PC
        card.addView(
            sectionLabel(activity.getString(R.string.section_add)),
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 20f) },
        )
        val addRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        addRow.addView(pillButton(activity.getString(R.string.add_scan)) { listener.onScanRequested() }, pillParams(marginEnd = 8f))
        addRow.addView(pillButton(activity.getString(R.string.add_manual)) { listener.onManualAddRequested() }, pillParams())
        card.addView(addRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 8f) })

        // behaviour
        card.addView(
            sectionLabel(activity.getString(R.string.section_behavior)),
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 20f) },
        )
        val behaviour = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(0x14FFFFFF, Ui.dp(activity, 16f).toFloat())
        }
        behaviour.addView(
            switchRow(activity.getString(R.string.opt_flash), prefs.flashOnTaskDone) {
                prefs.flashOnTaskDone = it
            },
        )
        behaviour.addView(divider())
        behaviour.addView(
            switchRow(activity.getString(R.string.opt_vibrate), prefs.vibrateOnTaskDone) {
                prefs.vibrateOnTaskDone = it
            },
        )
        card.addView(behaviour, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 8f) })

        // theme
        card.addView(
            sectionLabel(activity.getString(R.string.section_theme)),
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 20f) },
        )
        val themeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        themeRow.addView(
            themeChip(LightTheme.FLOW, activity.getString(R.string.theme_flow)),
            LinearLayout.LayoutParams(WRAP, WRAP).apply { rightMargin = Ui.dp(activity, 9f) },
        )
        themeRow.addView(
            themeChip(LightTheme.LAMP, activity.getString(R.string.theme_lamp)),
            LinearLayout.LayoutParams(WRAP, WRAP),
        )
        card.addView(themeRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 8f) })
        refreshThemeChips()

        // look
        card.addView(
            sectionLabel(activity.getString(R.string.section_look)),
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 20f) },
        )
        val lookBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(0x14FFFFFF, Ui.dp(activity, 16f).toFloat())
            setPadding(0, Ui.dp(activity, 12f), 0, Ui.dp(activity, 6f))
        }
        lookBox.addView(swatchGrid(), LinearLayout.LayoutParams(MATCH, WRAP))
        lookBox.addView(
            sliderRow(
                activity.getString(R.string.look_brightness),
                60, 170, prefs.brightness,
            ) { prefs.brightness = it; listener.onLookChanged() },
        )
        lookBox.addView(
            sliderRow(
                activity.getString(R.string.look_saturation),
                80, 190, prefs.saturation,
            ) { prefs.saturation = it; listener.onLookChanged() },
        )
        card.addView(lookBox, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 8f) })

        // footer
        card.addView(
            text(activity.getString(R.string.status_keep_on) + "  ·  v" + BuildConfig.VERSION_NAME, 10.5f, 0x40FFFFFF.toInt()).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = Ui.dp(activity, 18f) },
        )

        scrim.setOnClickListener { hide() }
        rebuildPairs()
    }

    fun show() {
        if (shown) return
        shown = true
        rebuildPairs()
        root.visibility = View.VISIBLE
        scrim.alpha = 0f
        card.translationY = Ui.dp(activity, 56f).toFloat()
        scrim.animate().alpha(1f).setDuration(200).start()
        card.animate().translationY(0f).alpha(1f).setDuration(260)
            .setInterpolator(DecelerateInterpolator(2f)).start()
    }

    fun hide() {
        if (!shown) return
        shown = false
        scrim.animate().alpha(0f).setDuration(180).start()
        card.animate().translationY(Ui.dp(activity, 56f).toFloat()).setDuration(180)
            .withEndAction { root.visibility = View.GONE }.start()
    }

    val isShown: Boolean get() = shown

    fun setConnection(state: LightClient.ConnState, transport: LightClient.Transport?, server: String?) {
        val color = when (state) {
            LightClient.ConnState.CONNECTED -> 0xFF35E07A.toInt()
            LightClient.ConnState.CONNECTING -> 0xFFFFC24B.toInt()
            LightClient.ConnState.DISCONNECTED -> 0xFF8A8A8A.toInt()
        }
        statusDot.setColor(color)
        statusTitle.text = when {
            state == LightClient.ConnState.DISCONNECTED -> activity.getString(R.string.conn_disconnected)
            state == LightClient.ConnState.CONNECTING -> activity.getString(R.string.conn_connecting)
            transport == LightClient.Transport.USB -> activity.getString(R.string.conn_usb)
            else -> activity.getString(R.string.conn_lan)
        }
        statusDetail.text = when {
            state == LightClient.ConnState.CONNECTED && !server.isNullOrBlank() ->
                activity.getString(R.string.conn_detail_peer, server)
            state == LightClient.ConnState.CONNECTED -> activity.getString(R.string.conn_detail_generic)
            state == LightClient.ConnState.CONNECTING -> activity.getString(R.string.conn_hint_connecting)
            else -> activity.getString(R.string.conn_hint_idle)
        }
        if (shown) rebuildPairs()
    }

    fun rebuildPairs() {
        pcRows.removeAllViews()

        val usbRow = pairRow(
            title = activity.getString(R.string.usb_row_title),
            detail = activity.getString(R.string.usb_row_desc),
        ) {
            val sw = Switch(activity).apply {
                isChecked = prefs.usbEnabled
                Ui.styleSwitch(this)
                setOnCheckedChangeListener { _, checked ->
                    prefs.usbEnabled = checked
                    listener.onPairsChanged()
                }
            }
            sw
        }
        pcRows.addView(usbRow)

        val endpoints = prefs.endpoints
        if (endpoints.isEmpty()) {
            pcRows.addView(divider())
            pcRows.addView(
                text(activity.getString(R.string.empty_pc), 11.5f, 0x66FFFFFF.toInt()).apply {
                    setLineSpacing(Ui.dp(activity, 2f).toFloat(), 1f)
                    setPadding(
                        Ui.dp(activity, 14f), Ui.dp(activity, 12f),
                        Ui.dp(activity, 14f), Ui.dp(activity, 14f),
                    )
                },
            )
        } else {
            for (endpoint in endpoints) {
                pcRows.addView(divider())
                pcRows.addView(
                    pairRow(
                        title = endpoint.name,
                        detail = "${endpoint.host}:${endpoint.port}",
                    ) {
                        TextView(activity).apply {
                            text = activity.getString(R.string.action_delete)
                            setTextColor(0xFFFF7A7A.toInt())
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            setPadding(Ui.dp(activity, 10f), Ui.dp(activity, 6f), Ui.dp(activity, 4f), Ui.dp(activity, 6f))
                            isClickable = true
                            setOnClickListener {
                                prefs.removeEndpoint(endpoint.id)
                                listener.onPairsChanged()
                                rebuildPairs()
                            }
                        }
                    },
                )
            }
        }
    }

    // ---------------------------------------------------------------- builders

    private fun themeChip(theme: LightTheme, label: String): TextView {
        val chip = TextView(activity).apply {
            tag = theme
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
            setPadding(
                Ui.dp(activity, 18f), Ui.dp(activity, 11f),
                Ui.dp(activity, 18f), Ui.dp(activity, 11f),
            )
            isClickable = true
            setOnClickListener {
                if (prefs.theme == theme) return@setOnClickListener
                prefs.theme = theme
                refreshThemeChips()
                listener.onThemeChanged()
            }
        }
        themeChips.add(chip)
        return chip
    }

    private fun refreshThemeChips() {
        for (chip in themeChips) {
            val theme = chip.tag as? LightTheme ?: continue
            val selected = theme == prefs.theme
            chip.setTextColor(if (selected) 0xFF06130A.toInt() else 0xF2FFFFFF.toInt())
            chip.background = if (selected) {
                Ui.rounded(Ui.ACCENT, Ui.dp(activity, 100f).toFloat())
            } else {
                Ui.rounded(
                    0x1FFFFFFF,
                    Ui.dp(activity, 100f).toFloat(),
                    0x3DFFFFFF,
                    Ui.dp(activity, 1f),
                )
            }
        }
    }

    private fun swatchGrid(): View {        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(activity, 14f), 0, Ui.dp(activity, 14f), 0)
        }
        swatchViews.clear()
        var row: LinearLayout? = null
        for ((index, color) in HIGHLIGHTS.withIndex()) {
            if (index % 5 == 0) {
                row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    if (index > 0) setPadding(0, Ui.dp(activity, 10f), 0, 0)
                }
                column.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
            }
            val view = View(activity).apply {
                tag = color
                background = swatchDrawable(color)
                isClickable = true
                contentDescription = if (color == 0) {
                    activity.getString(R.string.look_auto)
                } else {
                    String.format("#%06X", color and 0xFFFFFF)
                }
                setOnClickListener { selectHighlight(color) }
            }
            swatchViews.add(view)
            row?.addView(
                view,
                LinearLayout.LayoutParams(Ui.dp(activity, 32f), Ui.dp(activity, 32f)).apply {
                    rightMargin = Ui.dp(activity, 13f)
                },
            )
        }
        refreshSwatches()
        return column
    }

    private fun selectHighlight(color: Int) {
        prefs.highlightColor = color
        listener.onLookChanged()
        refreshSwatches()
    }

    private fun refreshSwatches() {
        for (view in swatchViews) {
            val color = view.tag as? Int ?: continue
            view.background = swatchDrawable(color, color == prefs.highlightColor)
        }
    }

    private fun swatchDrawable(color: Int, selected: Boolean = false): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (color == 0) {
                // "auto": the three state colours in one dot
                gradientType = GradientDrawable.LINEAR_GRADIENT
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                colors = intArrayOf(0xFF2EE07A.toInt(), 0xFF3B82F6.toInt(), 0xFFEF4444.toInt())
            } else {
                setColor(color or 0xFF000000.toInt())
            }
            if (selected) {
                setStroke(Ui.dp(activity, 2.5f), 0xFFFFFFFF.toInt())
            } else {
                setStroke(Ui.dp(activity, 1f), 0x3DFFFFFF)
            }
        }

    private fun sliderRow(
        label: String,
        min: Int,
        max: Int,
        value: Int,
        onChange: (Int) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Ui.dp(activity, 14f), Ui.dp(activity, 6f),
                Ui.dp(activity, 14f), Ui.dp(activity, 6f),
            )
        }
        row.addView(text(label, 13f, 0xE6FFFFFF.toInt()))
        val valueText = text("$value%", 11.5f, 0x80FFFFFF.toInt()).apply {
            gravity = Gravity.END
        }
        val seek = SeekBar(activity).apply {
            this.max = (max - min).coerceAtLeast(1)
            progress = (value - min).coerceIn(0, this.max)
            progressTintList = ColorStateList.valueOf(Ui.ACCENT)
            thumbTintList = ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progressValue: Int, fromUser: Boolean) {
                val next = min + progressValue
                valueText.text = "$next%"
                if (fromUser) onChange(next)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit

            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        row.addView(seek, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = Ui.dp(activity, 10f) })
        row.addView(valueText, LinearLayout.LayoutParams(Ui.dp(activity, 42f), WRAP))
        return row
    }

    private fun pairRow(title: String, detail: String, trailing: () -> View): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Ui.dp(activity, 14f), Ui.dp(activity, 12f),
                Ui.dp(activity, 12f), Ui.dp(activity, 12f),
            )
        }
        val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(title, 14f, 0xF2FFFFFF.toInt()))
        texts.addView(text(detail, 11f, 0x66FFFFFF.toInt()).apply {
            setPadding(0, Ui.dp(activity, 2f), 0, 0)
            setLineSpacing(Ui.dp(activity, 1f).toFloat(), 1f)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(trailing())
        return row
    }

    private fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Ui.dp(activity, 14f), Ui.dp(activity, 10f),
                Ui.dp(activity, 8f), Ui.dp(activity, 10f),
            )
        }
        row.addView(text(label, 14f, 0xF2FFFFFF.toInt()), LinearLayout.LayoutParams(0, WRAP, 1f))
        val sw = Switch(activity).apply {
            isChecked = checked
            Ui.styleSwitch(this)
            setOnCheckedChangeListener { _, value -> onChange(value) }
        }
        row.addView(sw)
        return row
    }

    private fun pillButton(label: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = label
        setTextColor(0xF2FFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        gravity = Gravity.CENTER
        background = Ui.pill(activity)
        setPadding(Ui.dp(activity, 16f), Ui.dp(activity, 10f), Ui.dp(activity, 16f), Ui.dp(activity, 10f))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun pillParams(marginEnd: Float = 0f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(WRAP, WRAP).apply {
            rightMargin = Ui.dp(activity, marginEnd)
        }

    private fun sectionLabel(label: String): TextView = text(label, 11f, 0x66FFFFFF.toInt()).apply {
        letterSpacing = 0.06f
        setPadding(Ui.dp(activity, 4f), 0, 0, 0)
    }

    private fun divider(): View = View(activity).apply {
        setBackgroundColor(0x12FFFFFF)
    }.also {
        it.layoutParams = LinearLayout.LayoutParams(MATCH, Ui.dp(activity, 1f))
    }

    private fun text(value: String, sizeSp: Float, colorInt: Int, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = value
            setTextColor(colorInt)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            if (bold) setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
            includeFontPadding = false
        }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        /** 0 means "follow the state"; the rest are highlight presets. */
        private val HIGHLIGHTS = intArrayOf(
            0,
            0xFFFFFFFF.toInt(), // 纯白
            0xFFFFE6C2.toInt(), // 暖白
            0xFFFFCF5C.toInt(), // 金
            0xFF6FF2E0.toInt(), // 青
            0xFF9BFFB0.toInt(), // 薄荷
            0xFFA8D8FF.toInt(), // 冰蓝
            0xFFC9A6FF.toInt(), // 紫
            0xFFFF9EC4.toInt(), // 粉
        )
    }
}

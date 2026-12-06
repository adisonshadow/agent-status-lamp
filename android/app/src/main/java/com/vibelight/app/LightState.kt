package com.vibelight.app

/**
 * One light state. Wire values match docs/PROTOCOL.md.
 *
 * A palette is the set of colours the liquid shader mixes:
 * [deep] the shadow tone, [mid] the saturated body of the light, [hi] the flowing
 * highlight. [hi] is a saturated bright colour rather than near-white, so a highlight
 * reads as vivid light instead of a washed-out glow.
 */
enum class LightState(val wire: String) {
    IDLE("idle"),
    WORKING("working"),
    ATTENTION("attention"),

    /** A finished task: kept on screen for a while, settled and dimmer than idle. */
    DONE("done");

    val palette: Palette
        get() = when (this) {
            IDLE -> Palette(
                deep = floatArrayOf(0.004f, 0.055f, 0.022f),
                mid = floatArrayOf(0.015f, 0.620f, 0.200f),
                hi = floatArrayOf(0.300f, 1.000f, 0.420f),
                speed = 0.30f,
                attention = 0.0f,
            )
            WORKING -> Palette(
                deep = floatArrayOf(0.004f, 0.020f, 0.100f),
                mid = floatArrayOf(0.030f, 0.300f, 0.950f),
                hi = floatArrayOf(0.350f, 0.620f, 1.000f),
                speed = 0.62f,
                attention = 0.0f,
            )
            ATTENTION -> Palette(
                deep = floatArrayOf(0.100f, 0.008f, 0.014f),
                mid = floatArrayOf(0.920f, 0.050f, 0.100f),
                hi = floatArrayOf(1.000f, 0.280f, 0.220f),
                speed = 0.44f,
                attention = 1.0f,
            )
            // settled green: the same hue as idle but clearly calmer and dimmer, so a
            // finished band reads as "done" and the running bands stay the brightest
            DONE -> Palette(
                deep = floatArrayOf(0.002f, 0.026f, 0.010f),
                mid = floatArrayOf(0.009f, 0.280f, 0.090f),
                hi = floatArrayOf(0.130f, 0.460f, 0.190f),
                speed = 0.13f,
                attention = 0.0f,
            )
        }

    companion object {
        fun fromWire(value: String?): LightState = when (value) {
            "working" -> WORKING
            "attention" -> ATTENTION
            "done" -> DONE
            else -> IDLE
        }
    }
}

/** One horizontal band of the screen: a task and the colour it currently deserves. */
data class LaneSpec(
    val id: String,
    val state: LightState,
)

/** How the light is drawn: a flowing colour field, or physical looking dome lamps. */
enum class LightTheme(val wire: String) {
    FLOW("flow"),
    LAMP("lamp");

    companion object {
        fun fromWire(value: String?): LightTheme =
            if (value == LAMP.wire) LAMP else FLOW
    }
}

data class Palette(
    val deep: FloatArray,
    val mid: FloatArray,
    val hi: FloatArray,
    val speed: Float,
    val attention: Float,
)

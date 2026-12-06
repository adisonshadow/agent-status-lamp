package com.vibelight.app

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * The whole screen is the lamp: a fragment-shader liquid whose colours, speed and
 * turbulence follow the lanes it is given.
 *
 * With one lane the flow fills the screen. With N lanes the screen is cut into N equal
 * horizontal bands and each band runs its own colour and flow — one band per running
 * task — so three tasks show as three stacked lights.
 *
 * Rendering happens at a reduced fixed surface size (see [onSizeChanged]) and the
 * compositor upscales it; the image is a smooth gradient field, so the upscale is
 * invisible while the per-pixel noise cost drops to a fraction.
 */
class LiquidLightView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : GLSurfaceView(context, attrs) {

    private val renderer = LiquidRenderer()

    init {
        setEGLContextClientVersion(2)
        // No depth, no stencil: this is one full-screen pass per band.
        setEGLConfigChooser(8, 8, 8, 0, 16, 0)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    /** Render at a fraction of the view size; called from [onSizeChanged]. */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (w == lastFixedWidth && h == lastFixedHeight) return
        lastFixedWidth = w
        lastFixedHeight = h
        // The fixed surface MUST use the view's own dimensions. Deriving it from the
        // display metrics gives a slightly different aspect (the window is shorter than
        // the screen), and the compositor then stretches the surface — a circle comes
        // out as an ellipse.
        holder.setFixedSize(
            (w * RENDER_SCALE).toInt().coerceAtLeast(64),
            (h * RENDER_SCALE).toInt().coerceAtLeast(64),
        )
    }

    private var lastFixedWidth = 0
    private var lastFixedHeight = 0

    /** Show one band per lane, top to bottom, each with its own colour. */
    fun setLanes(lanes: List<LaneSpec>) {
        queueEvent { renderer.updateLanes(lanes) }
    }

    /** Liquid colour field, or physical dome lamps. */
    fun setTheme(theme: LightTheme) {
        queueEvent { renderer.theme = theme }
    }

    fun setLightState(state: LightState) {
        setLanes(listOf(LaneSpec("default", state)))
    }

    /**
     * Appearance controls from the device panel.
     * @param highlight replacement RGB for the flowing highlight, or null to follow the state.
     * @param gain overall exposure multiplier.
     * @param saturation saturation multiplier applied to the body.
     */
    fun setLook(highlight: FloatArray?, gain: Float, saturation: Float) {
        queueEvent {
            renderer.hiOverride = highlight
            renderer.targetGain = gain.coerceIn(0.4f, 2.5f)
            renderer.targetSat = saturation.coerceIn(0.4f, 2.2f)
        }
    }

    /** Quick green flash envelope: used when a task finishes. */
    fun flash() {
        queueEvent { renderer.triggerFlash() }
    }

    fun setFlowPaused(paused: Boolean) {
        queueEvent { renderer.paused = paused }
    }

    private class LiquidRenderer : Renderer {

        private val lanes = ArrayList<LaneRender>()

        @Volatile
        var paused: Boolean = false

        /** Which look to draw; read on the GL thread only. */
        @Volatile
        var theme: LightTheme = LightTheme.FLOW

        /** Optional replacement for the states' highlight colour. */
        @Volatile
        var hiOverride: FloatArray? = null

        @Volatile
        var targetGain: Float = 1.15f

        @Volatile
        var targetSat: Float = 1.30f

        private var program = 0
        private var aPos = 0
        private var uRes = 0
        private var uOrigin = 0
        private var uSeed = 0
        private var uBands = 0
        private var uTime = 0
        private var uDeep = 0
        private var uMid = 0
        private var uHi = 0
        private var uAttn = 0
        private var uFlash = 0
        private var uGain = 0
        private var uSat = 0
        private var uTheme = 0
        private var uMode = 0

        private var quad = 0

        private var curGain = 1.15f
        private var curSat = 1.30f

        private var animTime = 0f
        private var lastNanos = 0L
        private var flashStartNanos = -1L

        private var viewWidth = 1
        private var viewHeight = 1

        private val flashDurationNanos = 1_150_000_000L

        /** Swap the lane list while keeping the smoothed colour of lanes that persist. */
        fun updateLanes(specs: List<LaneSpec>) {
            val previous = HashMap<String, LaneRender>(lanes.size * 2)
            for (lane in lanes) previous[lane.id] = lane
            val source = specs.ifEmpty { listOf(LaneSpec("default", LightState.IDLE)) }
            val next = ArrayList<LaneRender>(source.size)
            for (spec in source) {
                val lane = previous[spec.id] ?: LaneRender(spec.id)
                lane.targetState = spec.state
                next.add(lane)
            }
            lanes.clear()
            lanes.addAll(next)
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            if (program != 0) return
            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            aPos = GLES20.glGetAttribLocation(program, "aPos")
            uRes = GLES20.glGetUniformLocation(program, "uRes")
            uOrigin = GLES20.glGetUniformLocation(program, "uOrigin")
            uSeed = GLES20.glGetUniformLocation(program, "uSeed")
            uBands = GLES20.glGetUniformLocation(program, "uBands")
            uTime = GLES20.glGetUniformLocation(program, "uTime")
            uDeep = GLES20.glGetUniformLocation(program, "uDeep")
            uMid = GLES20.glGetUniformLocation(program, "uMid")
            uHi = GLES20.glGetUniformLocation(program, "uHi")
            uAttn = GLES20.glGetUniformLocation(program, "uAttn")
            uFlash = GLES20.glGetUniformLocation(program, "uFlash")
            uGain = GLES20.glGetUniformLocation(program, "uGain")
            uSat = GLES20.glGetUniformLocation(program, "uSat")
            uTheme = GLES20.glGetUniformLocation(program, "uTheme")
            uMode = GLES20.glGetUniformLocation(program, "uMode")

            val buf = java.nio.ByteBuffer.allocateDirect(QUAD.size * 4)
                .order(java.nio.ByteOrder.nativeOrder())
                .asFloatBuffer()
            buf.put(QUAD).position(0)
            val ids = IntArray(1)
            GLES20.glGenBuffers(1, ids, 0)
            quad = ids[0]
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quad)
            GLES20.glBufferData(
                GLES20.GL_ARRAY_BUFFER,
                QUAD.size * 4,
                buf,
                GLES20.GL_STATIC_DRAW,
            )
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)

            lastNanos = 0L
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewWidth = width.coerceAtLeast(1)
            viewHeight = height.coerceAtLeast(1)
            GLES20.glViewport(0, 0, viewWidth, viewHeight)
        }

        fun triggerFlash() {
            flashStartNanos = System.nanoTime()
        }

        override fun onDrawFrame(gl: GL10?) {
            val now = System.nanoTime()
            if (lastNanos == 0L) lastNanos = now
            var dt = ((now - lastNanos) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.1f)
            lastNanos = now
            if (paused) dt = 0f

            animTime += dt * 0.55f
            val k = 1f - kotlin.math.exp(-dt / 0.28f)
            curGain += (targetGain - curGain) * k
            curSat += (targetSat - curSat) * k

            var flash = 0f
            if (flashStartNanos >= 0) {
                val e = (now - flashStartNanos).toFloat() / flashDurationNanos
                if (e >= 1f) {
                    flashStartNanos = -1L
                } else if (e >= 0f) {
                    val pulses = 3f
                    val local = (e * pulses) % 1f
                    val hump = sin(Math.PI * local.toDouble()).toFloat().coerceAtLeast(0f)
                    val decay = (1f - e).pow(0.55f)
                    flash = hump * decay * 1.45f
                }
            }

            val count = lanes.size.coerceAtLeast(1)
            if (lanes.isEmpty()) {
                // nothing said yet: show one idle band rather than a black screen
                lanes.add(LaneRender("default"))
            }

            GLES20.glUseProgram(program)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quad)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, 0)
            GLES20.glUniform1f(uTheme, if (theme == LightTheme.LAMP) 1f else 0f)

            for (index in 0 until count) {
                val lane = lanes.getOrNull(index) ?: continue
                smoothLane(lane, dt, k)

                // proportional split: no 1-pixel gap between bands
                val top = index * viewHeight / count
                val bottom = (index + 1) * viewHeight / count
                val bandH = (bottom - top).coerceAtLeast(1)
                val originY = viewHeight - bottom

                GLES20.glViewport(0, originY, viewWidth, bandH)
                GLES20.glUniform2f(uRes, viewWidth.toFloat(), bandH.toFloat())
                GLES20.glUniform1f(uOrigin, originY.toFloat())
                GLES20.glUniform1f(uSeed, lane.seed)
                GLES20.glUniform1f(uBands, count.toFloat())
                GLES20.glUniform1f(uTime, animTime + lane.timeOffset)
                GLES20.glUniform3fv(uDeep, 1, lane.deep, 0)
                GLES20.glUniform3fv(uMid, 1, lane.mid, 0)
                GLES20.glUniform3fv(uHi, 1, lane.hi, 0)
                GLES20.glUniform1f(uAttn, lane.attention)
                GLES20.glUniform1f(uFlash, flash)
                GLES20.glUniform1f(uGain, curGain)
                GLES20.glUniform1f(uSat, curSat)
                GLES20.glUniform1f(uMode, lane.targetState.ordinal.toFloat())
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }

            GLES20.glDisableVertexAttribArray(aPos)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        }

        private fun smoothLane(lane: LaneRender, dt: Float, k: Float) {
            val palette = lane.targetState.palette
            val hiTarget = hiOverride ?: palette.hi
            if (!lane.ready) {
                palette.deep.copyInto(lane.deep)
                palette.mid.copyInto(lane.mid)
                hiTarget.copyInto(lane.hi)
                lane.speed = palette.speed
                lane.attention = palette.attention
                lane.ready = true
                return
            }
            mixInto(lane.deep, palette.deep, k)
            mixInto(lane.mid, palette.mid, k)
            mixInto(lane.hi, hiTarget, k)
            lane.speed += (palette.speed - lane.speed) * k
            lane.attention += (palette.attention - lane.attention) * k
            lane.timeOffset += dt * lane.speed
        }

        private fun mixInto(acc: FloatArray, target: FloatArray, k: Float) {
            for (i in 0 until min(3, acc.size)) {
                acc[i] += (target[i] - acc[i]) * k
            }
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val v = compile(GLES20.GL_VERTEX_SHADER, vs)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, v)
            GLES20.glAttachShader(prog, f)
            GLES20.glLinkProgram(prog)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) {
                throw IllegalStateException("link failed: " + GLES20.glGetProgramInfoLog(prog))
            }
            GLES20.glDeleteShader(v)
            GLES20.glDeleteShader(f)
            return prog
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(s)
                GLES20.glDeleteShader(s)
                throw IllegalStateException("compile failed: $log\n$src")
            }
            return s
        }

        companion object {
            private val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        }
    }

    /** One band's smoothed render state; identity is the lane id so it survives reorders. */
    private class LaneRender(val id: String) {
        /**
         * Rotation of this band's noise field, in radians. Rotating (rather than
         * translating) keeps the sample domain small, so the hash never loses
         * precision, while making every band look clearly different.
         */
        val seed: Float = ((abs(id.hashCode()) % 1000) / 1000f) * 6.2831853f
        var targetState: LightState = LightState.IDLE
        val deep = FloatArray(3)
        val mid = FloatArray(3)
        val hi = FloatArray(3)
        var speed = 0.3f
        var attention = 0f
        var timeOffset = seed * 3.7f
        var ready = false
    }

    companion object {
        private const val RENDER_SCALE = 0.55f

        private const val VERTEX_SHADER = """
attribute vec2 aPos;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        /**
         * Domain-warped value-noise FBM. Three warp levels keep the per-pixel cost low
         * enough for continuous 60 fps while still reading as a slowly folding liquid
         * rather than a static gradient. Each band is drawn with its own viewport,
         * seed and palette.
         */
        private const val FRAGMENT_SHADER = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif

uniform vec2  uRes;
uniform float uOrigin;
uniform float uSeed;
uniform float uBands;
uniform float uTime;
uniform vec3  uDeep;
uniform vec3  uMid;
uniform vec3  uHi;
uniform float uAttn;
uniform float uFlash;
uniform float uGain;
uniform float uSat;
uniform float uTheme;
uniform float uMode;

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float vnoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + vec2(1.0, 0.0));
    float c = hash21(i + vec2(0.0, 1.0));
    float d = hash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm(vec2 p) {
    float v = 0.0;
    float a = 0.56;
    mat2 rot = mat2(0.80, 0.60, -0.60, 0.80);
    for (int i = 0; i < 4; i++) {
        v += a * vnoise(p);
        p = rot * p * 2.03 + 13.7;
        a *= 0.5;
    }
    return v;
}

/**
 * A ball that glows from the inside: the light is the body itself, saturated with the
 * lamp colour and hottest in the middle, with one soft highlight for the glossy shell.
 * [rimPhase]/[rimPower] add the travelling rim highlight used for the working state.
 */
vec3 domeBody(vec2 p, vec3 lampCol, float lvl, float rimPhase, float rimPower) {
    float r2 = dot(p, p);
    float r = sqrt(r2);
    float z = sqrt(max(0.0, 1.0 - r2));
    vec3 n = vec3(p, z);

    // The whole body is the light. Volume comes from a smooth radial falloff of the
    // lamp colour itself — no white core and no hard highlight blob.
    vec3 body = lampCol * (0.78 + 0.60 * (1.0 - r2)) * lvl;
    // the frosted shell adds the faintest milk, nothing more
    body += mix(vec3(0.90, 0.92, 0.95), lampCol, 0.45) * 0.04;

    // a broad, dim sheen instead of a bright spot: this reads as a glossy surface
    // without looking like a lamp sticker
    vec3 L = normalize(vec3(-0.45, 0.60, 0.66));
    float spec = pow(max(dot(reflect(-L, n), vec3(0.0, 0.0, 1.0)), 0.0), 18.0);
    body += vec3(1.0) * spec * 0.15;

    // a light chasing around the rim, hugging the edge
    if (rimPower > 0.001) {
        float ang = atan(p.y, p.x);
        float delta = abs(mod(ang - rimPhase + 3.14159265, 6.2831853) - 3.14159265);
        float arc = exp(-pow(delta / 0.62, 2.0));
        float edge = smoothstep(0.60, 1.0, r);
        body += (lampCol * 0.80 + vec3(0.45)) * arc * edge * rimPower;
    }

    // the edge only dips slightly so the silhouette closes without a visible dark ring
    return mix(body, body * 0.80, smoothstep(0.975, 1.0, r));
}

void main() {
    vec2 frag = gl_FragCoord.xy - vec2(0.0, uOrigin);
    float t = uTime;

    // ------------------------------------------------ 拟态圆灯 (physical dome)
    if (uTheme > 0.5) {
        // attention goes orange-red and flickers fast; blue breathes; green is steady
        vec3 lampCol = mix(uMid, vec3(1.0, 0.30, 0.04), uAttn * 0.78);
        float lvl;
        if (uMode > 2.5) {
            lvl = 0.30;                                                   // done
        } else if (uMode > 1.5) {
            lvl = 0.30 + 0.80 * pow(0.5 + 0.5 * sin(t * 11.0), 0.7);      // attention
        } else if (uMode > 0.5) {
            lvl = 0.52 + 0.48 * (0.5 + 0.5 * sin(t * 1.7));               // working
        } else {
            lvl = 0.93;                                                   // idle
        }
        // Task done: the ball BLINKS (dims three times) instead of getting brighter —
        // it is already near full brightness, so adding light would just clip.
        float blink = clamp(uFlash / 1.45, 0.0, 1.0);
        lvl = clamp(lvl * (1.0 - 0.85 * blink), 0.0, 2.0);

        // One radius for both axes — the ball is a circle by construction, whatever the
        // surface or window aspect happens to be.
        float Rpx = min(uRes.x * 0.30, uRes.y * 0.34);
        vec2 cpx = vec2(uRes.x * 0.5, uRes.y * 0.60);
        vec2 dpx = frag - cpx;
        float r = length(dpx) / Rpx;
        float aa = 1.5 / Rpx;
        vec2 p = dpx / Rpx;
        float contactY = cpx.y - Rpx;

        // empty space, no walls: a very soft vertical gradient
        vec3 scene = mix(
            vec3(0.006, 0.007, 0.010),
            vec3(0.018, 0.019, 0.024),
            clamp(frag.y / uRes.y, 0.0, 1.0)
        );

        // a blue lamp gets a highlight chasing around its rim
        float rimPower = 0.0;
        float rimPhase = 0.0;
        if (uMode > 0.5 && uMode < 1.5) {
            rimPower = 0.78 * (0.65 + 0.35 * lvl);
            rimPhase = t * 2.6;
        }

        // The light the ball leaves on the ground: a flattened ellipse centred exactly
        // on the contact point. Its upper half is hidden behind the ball, so what you
        // see is a pool on the floor — no edge to draw a line with.
        vec2 dp = vec2(dpx.x, (frag.y - contactY) * 2.0);
        float pool = exp(-dot(dp, dp) / (Rpx * Rpx * 0.30));
        scene += lampCol * pool * (0.55 + 0.45 * lvl) * 0.90;

        // halo: the light spilling into the dark room around the ball
        scene += lampCol * exp(-max(0.0, r - 1.0) * 2.4) * (0.42 + 0.60 * lvl);

        // the ball itself
        float orb = smoothstep(1.0, 1.0 - aa, r);
        if (orb > 0.001) {
            scene = mix(scene, domeBody(p, lampCol, lvl, rimPhase, rimPower), orb);
        }

        // the panel's 亮度 slider drives the lamp theme too
        scene *= uGain;

        gl_FragColor = vec4(clamp(scene, 0.0, 1.0), 1.0);
        return;
    }

    // aspect corrected, centred, band height = 1
    vec2 p = (frag - 0.5 * uRes) / uRes.y;
    // every band flows through its own orientation of the same field
    float rot = uSeed;
    p = mat2(cos(rot), -sin(rot), sin(rot), cos(rot)) * p;
    p += vec2(cos(rot * 1.7), sin(rot * 1.3)) * 0.6;

    // three-level domain warp: this is what makes it fold like a liquid
    float w1 = fbm(p * 1.65 + vec2(t * 0.100, -t * 0.062));
    float w2 = fbm(p * 2.85 + vec2(-t * 0.072, t * 0.090) + w1 * 1.65);
    float f  = fbm(p * 2.15 + vec2(w2, w1) * 1.90);

    float n = clamp((f - 0.22) / 0.58, 0.0, 1.0);

    // silk: thin bright filaments riding the warp
    float ridge = 1.0 - abs(w2 * 2.0 - 1.0);
    float silk = pow(clamp(ridge, 0.0, 1.0), 5.0);

    // emissive body: a saturated base with a bright highlight riding the folds
    vec3 col = uDeep * 0.55 + uMid * (0.26 + 1.05 * n) + uHi * pow(n, 4.0) * 0.45;
    col *= 0.90 + 0.20 * w2;

    // flowing highlight ribbons drifting up the band
    float flow = sin((p.y * 2.15 + n * 2.80 - t * 0.50) * 3.14159);
    float streak = pow(max(0.0, flow), 9.0);
    col += uHi * streak * (0.55 + 0.85 * silk);

    // silk filaments
    col += uHi * silk * 0.40;

    // soft pools of light
    float pool = smoothstep(0.62, 0.98, n + 0.18 * silk);
    col += uHi * pool * 0.18;

    // vertical depth so the flow reads as volume, not a flat wash
    float y = clamp(frag.y / uRes.y, 0.0, 1.0);
    col *= 0.88 + 0.22 * smoothstep(0.0, 1.0, 1.0 - y);

    // slow breath, plus the heartbeat while waiting for the user
    col *= 1.0 + 0.05 * sin(t * 0.70);
    col *= 1.0 + 0.13 * sin(t * 3.05) * uAttn;

    // task-finished flash
    col += mix(uHi, vec3(1.0), 0.25) * uFlash * (0.30 + 0.55 * n);

    // user-tunable punch: saturation before exposure keeps the highlights vivid
    float lum = dot(col, vec3(0.2126, 0.7152, 0.0722));
    col = mix(vec3(lum), col, uSat);
    col *= uGain;

    float vig = 1.0 - 0.30 * pow(length(p) * 1.12, 2.0);
    col *= vig;

    // crisp seam between stacked bands
    if (uBands > 1.0) {
        float edge = min(frag.y, uRes.y - frag.y);
        col *= smoothstep(0.0, 1.6, edge);
    }

    // filmic knee: bright cores glow toward white while the body keeps its hue
    col = vec3(1.0) - exp(-col * 1.9);

    col += (hash21(gl_FragCoord.xy) - 0.5) * 0.004;
    gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
"""
    }
}

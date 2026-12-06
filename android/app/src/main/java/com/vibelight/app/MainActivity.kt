package com.vibelight.app

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * The lamp. One full-screen liquid light, one connection dot, one settings icon.
 * The screen never sleeps while the app is in front.
 */
class MainActivity : ComponentActivity() {

    private lateinit var prefs: Prefs
    private lateinit var client: LightClient
    private lateinit var light: LiquidLightView
    private lateinit var dot: StatusDotView
    private lateinit var messageView: TextView
    private lateinit var settingsButton: ImageButton
    private lateinit var root: FrameLayout
    private lateinit var panel: SettingsPanel
    private lateinit var askSheet: AskSheet

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideMessageTask = Runnable { Ui.fade(messageView, false) }

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val raw = result.data?.getStringExtra(QrScanActivity.EXTRA_URI)
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val endpoint = Pairing.parse(raw)
            if (endpoint == null) {
                toast(getString(R.string.bad_qr))
                return@registerForActivityResult
            }
            prefs.addEndpoint(endpoint)
            panel.rebuildPairs()
            panel.setConnection(client.connState, client.transport, client.serverName)
            client.kick()
            toast(getString(R.string.paired_ok, endpoint.name))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        light = findViewById(R.id.light)
        dot = findViewById(R.id.statusDot)
        messageView = findViewById(R.id.message)
        settingsButton = findViewById(R.id.settingsButton)

        light.setLightState(LightState.IDLE)
        applyLook()
        light.setTheme(prefs.theme)

        panel = SettingsPanel(this, prefs, object : SettingsPanel.Listener {
            override fun onScanRequested() {
                panel.hide()
                scanLauncher.launch(Intent(this@MainActivity, QrScanActivity::class.java))
            }

            override fun onManualAddRequested() {
                panel.hide()
                showManualAddDialog()
            }

            override fun onPairsChanged() {
                client.kick()
            }

            override fun onLookChanged() {
                applyLook()
            }

            override fun onThemeChanged() {
                light.setTheme(prefs.theme)
            }
        })
        root.addView(panel.root)

        askSheet = AskSheet(this)
        root.addView(askSheet.root)

        settingsButton.setOnClickListener { panel.show() }
        dot.setOnClickListener { panel.show() }

        applyInsets()

        client = LightClient(prefs, connectionListener, ::batteryLevel)
        client.start()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    askSheet.isShown -> askSheet.dismiss()
                    panel.isShown -> panel.hide()
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })
    }

    private val connectionListener = object : LightClient.Listener {
        override fun onConnection(
            state: LightClient.ConnState,
            transport: LightClient.Transport?,
            serverName: String?,
        ) {
            dot.setColor(
                when (state) {
                    LightClient.ConnState.CONNECTED -> 0xFF35E07A.toInt()
                    LightClient.ConnState.CONNECTING -> 0xFFFFC24B.toInt()
                    LightClient.ConnState.DISCONNECTED -> 0xFF8A8A8A.toInt()
                }
            )
            panel.setConnection(state, transport, serverName)
            // Deliberately keep an open question on a transient drop: the PC replays a
            // pending ask when the phone reconnects, and a question that vanishes
            // mid-read is worse than one that waits a second.
        }

        override fun onLight(state: LightState, message: String?) {
            light.setLightState(state)
            if (state != LightState.ATTENTION) askSheet.hide()
            showMessage(message)
        }

        override fun onLanes(lanes: List<LightClient.Lane>) {
            light.setLanes(lanes.map { LaneSpec(it.id, it.state) })
        }

        override fun onAsk(ask: LightClient.Ask) {
            // the sheet carries the question, so drop the duplicate bottom caption
            mainHandler.removeCallbacks(hideMessageTask)
            Ui.fade(messageView, false)
            askSheet.show(ask) { optionId, dismissed ->
                client.submitAnswer(ask.id, optionId, dismissed)
            }
        }

        override fun onTaskDone(message: String?) {
            if (prefs.flashOnTaskDone) light.flash()
            if (prefs.vibrateOnTaskDone) vibrateOnce()
            if (!message.isNullOrBlank()) showMessage(message)
        }
    }

    /** Push the look controls from prefs into the shader. */
    private fun applyLook() {
        val rgb = prefs.highlightColor
        val highlight = if (rgb == 0) {
            null
        } else {
            floatArrayOf(
                ((rgb shr 16) and 0xFF) / 255f,
                ((rgb shr 8) and 0xFF) / 255f,
                (rgb and 0xFF) / 255f,
            )
        }
        light.setLook(highlight, prefs.brightness / 100f, prefs.saturation / 100f)
    }

    private fun showMessage(message: String?) {        mainHandler.removeCallbacks(hideMessageTask)
        if (message.isNullOrBlank()) {
            Ui.fade(messageView, false)
            return
        }
        messageView.text = message
        Ui.fade(messageView, true)
        mainHandler.postDelayed(hideMessageTask, 9_000)
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            (dot.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + dp(10)
            (settingsButton.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + dp(4)
            (messageView.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + dp(58)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun showManualAddDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(6), dp(22), 0)
        }
        val hostInput = input(getString(R.string.manual_hint_host), InputType.TYPE_CLASS_TEXT)
        val portInput = input(getString(R.string.manual_hint_port), InputType.TYPE_CLASS_NUMBER).apply {
            setText(Prefs.DEFAULT_PORT.toString())
        }
        val tokenInput = input(getString(R.string.manual_hint_token), InputType.TYPE_CLASS_TEXT)
        box.addView(hostInput, rowParams(top = 0))
        box.addView(portInput, rowParams(top = 10))
        box.addView(tokenInput, rowParams(top = 10))

        AlertDialog.Builder(this)
            .setTitle(R.string.manual_title)
            .setView(box)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_add) { _, _ ->
                val host = hostInput.text.toString().trim()
                if (host.isEmpty()) return@setPositiveButton
                val port = portInput.text.toString().trim().toIntOrNull() ?: Prefs.DEFAULT_PORT
                val endpoint = Endpoint(
                    id = java.util.UUID.randomUUID().toString(),
                    name = host,
                    host = host,
                    port = port,
                    token = tokenInput.text.toString().trim(),
                    usb = false,
                )
                prefs.addEndpoint(endpoint)
                panel.rebuildPairs()
                client.kick()
                toast(getString(R.string.paired_ok, endpoint.name))
            }
            .show()
    }

    private fun input(hintText: String, type: Int): EditText = EditText(this).apply {
        hint = hintText
        inputType = type
        setTextColor(0xF2FFFFFF.toInt())
        setHintTextColor(0x66FFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        background = Ui.rounded(0x1AFFFFFF, dp(12).toFloat(), 0x26FFFFFF, dp(1))
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }

    private fun rowParams(top: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(top) }

    private fun dp(value: Int): Int = Ui.dp(this, value.toFloat())

    private fun vibrateOnce() {
        val vibrator = getSystemService(Vibrator::class.java) ?: return
        if (!vibrator.hasVibrator()) return
        vibrator.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun batteryLevel(): Int? = try {
        val cm = getSystemService(BATTERY_SERVICE) as? android.os.BatteryManager
        val level = cm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (level in 0..100) level else null
    } catch (_: Exception) {
        null
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        light.onResume()
    }

    override fun onPause() {
        light.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(hideMessageTask)
        client.stop()
        super.onDestroy()
    }
}

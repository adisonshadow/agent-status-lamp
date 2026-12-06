package com.vibelight.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Size
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Camera QR scanner for the pairing payload the PC plugin shows. */
class QrScanActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var grant: TextView
    private var cameraProvider: ProcessCameraProvider? = null
    private lateinit var executor: ExecutorService
    private val reader = QRCodeReader()

    @Volatile
    private var handled = false

    @Volatile
    private var lastAttempt = 0L

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                grant.visibility = TextView.GONE
                startCamera()
            } else {
                grant.text = getString(R.string.scan_permission)
                grant.visibility = TextView.VISIBLE
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_qr_scan)
        previewView = findViewById(R.id.preview)
        grant = findViewById(R.id.grant)
        findViewById<TextView>(R.id.close).setOnClickListener { finish() }
        executor = Executors.newSingleThreadExecutor()

        grant.setOnClickListener {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull() ?: return@addListener
            cameraProvider = provider
            runCatching {
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                @Suppress("DEPRECATION")
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetResolution(Size(1280, 960))
                    .build()
                analysis.setAnalyzer(executor) { image -> analyze(image) }
                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
            }.onFailure {
                grant.text = getString(R.string.scan_permission)
                grant.visibility = TextView.VISIBLE
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(image: ImageProxy) {
        try {
            if (handled) return
            val now = System.currentTimeMillis()
            if (now - lastAttempt < 160) return
            lastAttempt = now
            val text = decode(image)
            if (text != null) {
                handled = true
                runOnUiThread {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_URI, text))
                    finish()
                }
            }
        } finally {
            image.close()
        }
    }

    private fun decode(image: ImageProxy): String? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (width <= 0 || height <= 0) return null

        val data: ByteArray
        if (pixelStride == 1 && rowStride == width) {
            data = ByteArray(buffer.remaining())
            buffer.get(data)
        } else {
            data = ByteArray(width * height)
            val row = ByteArray(rowStride)
            var out = 0
            var y = 0
            while (y < height && buffer.remaining() > 0) {
                val toRead = minOf(rowStride, buffer.remaining())
                buffer.get(row, 0, toRead)
                var x = 0
                while (x < width && out < data.size) {
                    data[out++] = row[x * pixelStride]
                    x++
                }
                y++
            }
            if (out < data.size) return null
        }

        val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val hints = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
        )
        return try {
            reader.decode(bitmap, hints).text
        } catch (_: NotFoundException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    override fun onDestroy() {
        cameraProvider?.unbindAll()
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URI = "com.vibelight.app.EXTRA_PAIR_URI"
    }
}

package com.scanx.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import java.io.File
import java.util.concurrent.Executors

/**
 * ScanX's own camera, used when Google Play services (or its scanner module) isn't on the phone,
 * as on most phones sold in mainland China. Documents: capture, auto-find the page, adjust the
 * corners, flatten; several pages per session. Codes: reads QR and barcodes live, on the phone.
 */
class CameraScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CODES = "codes"
        const val EXTRA_LIMIT = "limit"
        const val RESULT_PAGES = "pages"
        const val RESULT_CODE_RAW = "code_raw"
        const val RESULT_CODE_FORMAT = "code_format"
        const val RESULT_CODE_URL = "code_url"
        const val RESULT_WIFI_SSID = "wifi_ssid"
        const val RESULT_WIFI_PASS = "wifi_pass"

        /** True when Google's document scanner can be offered on this phone. */
        fun hasPlayServices(ctx: Context): Boolean = try {
            com.google.android.gms.common.GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(ctx) == com.google.android.gms.common.ConnectionResult.SUCCESS
        } catch (_: Throwable) {
            false
        }

        fun pagesIntent(ctx: Context, limit: Int) = Intent(ctx, CameraScanActivity::class.java).putExtra(EXTRA_LIMIT, limit)
        fun codesIntent(ctx: Context) = Intent(ctx, CameraScanActivity::class.java).putExtra(EXTRA_CODES, true)

        fun pageFiles(data: Intent?): List<File> =
            data?.getStringArrayListExtra(RESULT_PAGES).orEmpty().map { File(it) }.filter { it.exists() }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val analyzer = Executors.newSingleThreadExecutor()
    private lateinit var previewView: PreviewView
    private lateinit var hint: TextView
    private lateinit var count: TextView
    private lateinit var shutter: Button
    private lateinit var done: Button
    private lateinit var cropLayer: View
    private lateinit var cropView: CropView
    private lateinit var busy: View
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var torch = false
    private var codes = false
    private var limit = 20
    private var codeFound = false
    private var pending: Bitmap? = null
    private val pages = ArrayList<String>()
    private val outDir by lazy { File(cacheDir, "camscan").apply { mkdirs() } }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else {
            Toast.makeText(this, R.string.cam_permission, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)
        codes = intent.getBooleanExtra(EXTRA_CODES, false)
        limit = intent.getIntExtra(EXTRA_LIMIT, 20).coerceAtLeast(1)
        previewView = findViewById(R.id.preview)
        hint = findViewById(R.id.hint)
        count = findViewById(R.id.count)
        shutter = findViewById(R.id.shutterBtn)
        done = findViewById(R.id.doneBtn)
        cropLayer = findViewById(R.id.cropLayer)
        cropView = findViewById(R.id.cropView)
        busy = findViewById(R.id.busy)

        if (savedInstanceState == null) outDir.listFiles()?.forEach { it.delete() }
        savedInstanceState?.getStringArrayList(RESULT_PAGES)?.let { pages.addAll(it.filter { p -> File(p).exists() }) }

        hint.setText(if (codes) R.string.cam_hint_code else R.string.cam_hint_page)
        if (codes) {
            shutter.visibility = View.GONE
            findViewById<View>(R.id.bottomBar).visibility = View.GONE
        }
        findViewById<Button>(R.id.closeBtn).setOnClickListener { finishWithPages() }
        findViewById<Button>(R.id.torchBtn).setOnClickListener {
            torch = !torch
            camera?.cameraControl?.enableTorch(torch)
        }
        shutter.setOnClickListener { takePhoto() }
        done.setOnClickListener { finishWithPages() }
        findViewById<Button>(R.id.retakeBtn).setOnClickListener { closeCrop() }
        findViewById<Button>(R.id.keepBtn).setOnClickListener { keepPage() }
        Motion.press(shutter, done, findViewById(R.id.closeBtn), findViewById(R.id.torchBtn),
            findViewById(R.id.retakeBtn), findViewById(R.id.keepBtn))
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (cropLayer.visibility == View.VISIBLE) closeCrop() else finishWithPages()
            }
        })
        updateCount()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else permission.launch(Manifest.permission.CAMERA)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(RESULT_PAGES, pages)
    }

    override fun onDestroy() {
        worker.shutdown()
        analyzer.shutdown()
        pending?.recycle()
        super.onDestroy()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                provider.unbindAll()
                camera = if (codes) {
                    val scanner = BarcodeScanning.getClient()
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                    analysis.setAnalyzer(analyzer) { proxy -> readCode(scanner, proxy) }
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                } else {
                    capture = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                }
                camera?.cameraControl?.enableTorch(torch)
            } catch (_: Exception) {
                Toast.makeText(this, R.string.cam_failed, Toast.LENGTH_LONG).show()
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---- Codes ----

    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    private fun readCode(scanner: com.google.mlkit.vision.barcode.BarcodeScanner, proxy: ImageProxy) {
        val media = proxy.image
        if (media == null || codeFound) { proxy.close(); return }
        scanner.process(InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees))
            .addOnSuccessListener { list ->
                val code = list.firstOrNull { (it.rawValue ?: it.displayValue) != null } ?: return@addOnSuccessListener
                if (codeFound) return@addOnSuccessListener
                codeFound = true
                setResult(RESULT_OK, Intent()
                    .putExtra(RESULT_CODE_RAW, code.rawValue ?: code.displayValue)
                    .putExtra(RESULT_CODE_FORMAT, code.format)
                    .putExtra(RESULT_CODE_URL, code.url?.url)
                    .putExtra(RESULT_WIFI_SSID, code.wifi?.ssid)
                    .putExtra(RESULT_WIFI_PASS, code.wifi?.password))
                finish()
            }
            .addOnCompleteListener { proxy.close() }
    }

    // ---- Pages ----

    private fun takePhoto() {
        val cap = capture ?: return
        if (busy.visibility == View.VISIBLE) return
        busy.visibility = View.VISIBLE
        shutter.isEnabled = false
        cap.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bmp = try {
                    val raw = image.toBitmap()
                    val deg = image.imageInfo.rotationDegrees
                    val longSide = maxOf(raw.width, raw.height)
                    val s = if (longSide > 3200) 3200f / longSide else 1f
                    val m = Matrix().apply { postScale(s, s); postRotate(deg.toFloat()) }
                    if (deg == 0 && s == 1f) raw
                    else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also { if (it !== raw) raw.recycle() }
                } catch (_: Throwable) {
                    null
                } finally {
                    image.close()
                }
                val quad = bmp?.let { try { PageDetect.corners(it) } catch (_: Throwable) { null } } ?: PageDetect.fallback()
                runOnUiThread {
                    busy.visibility = View.GONE
                    shutter.isEnabled = true
                    if (bmp == null) { Toast.makeText(this@CameraScanActivity, R.string.cam_failed, Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                    openCrop(bmp, quad)
                }
            }

            override fun onError(exception: ImageCaptureException) {
                runOnUiThread {
                    busy.visibility = View.GONE
                    shutter.isEnabled = true
                    Toast.makeText(this@CameraScanActivity, R.string.cam_failed, Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    private fun openCrop(bmp: Bitmap, quad: List<PointF>) {
        pending?.recycle()
        pending = bmp
        cropView.show(bmp, quad)
        Motion.fade(cropLayer, true)
    }

    private fun closeCrop() {
        cropLayer.visibility = View.GONE
        cropView.clear()
        pending?.recycle()
        pending = null
    }

    private fun keepPage() {
        val bmp = pending ?: return
        if (busy.visibility == View.VISIBLE) return
        val quad = cropView.corners.map { PointF(it.x, it.y) }
        busy.visibility = View.VISIBLE
        worker.execute {
            val file = try {
                val flat = PageDetect.flatten(bmp, quad)
                val f = File(outDir, "page_${System.currentTimeMillis()}.jpg")
                f.outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                flat.recycle()
                f
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                busy.visibility = View.GONE
                if (file == null) { Toast.makeText(this, R.string.cam_failed, Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                pages.add(file.path)
                closeCrop()
                updateCount()
                if (pages.size >= limit) finishWithPages()
            }
        }
    }

    private fun updateCount() {
        count.text = if (pages.isEmpty()) "" else resources.getQuantityString(R.plurals.pages, pages.size, pages.size)
        done.text = getString(R.string.cam_done)
        done.visibility = if (pages.isEmpty()) View.INVISIBLE else View.VISIBLE
    }

    private fun finishWithPages() {
        if (!codes && pages.isNotEmpty()) setResult(RESULT_OK, Intent().putStringArrayListExtra(RESULT_PAGES, pages))
        else setResult(RESULT_CANCELED)
        finish()
    }
}

package com.example.procam

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

enum class CamFilter(val label: String) {
    NORMAL("Normal"), VIVID("Vivid"), BW("B&W"), WARM("Warm"), COOL("Cool"), CINEMA("Cinema"), RETRO("Retro")
}

class GridOverlayView(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#55FFFFFF"); strokeWidth = 2f }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        canvas.drawLine(w / 3f, 0f, w / 3f, h, p); canvas.drawLine(w * 2f / 3f, 0f, w * 2f / 3f, h, p)
        canvas.drawLine(0f, h / 3f, w, h / 3f, p); canvas.drawLine(0f, h * 2f / 3f, w, h * 2f / 3f, p)
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var viewfinder: ImageView
    private lateinit var flashView: View
    private lateinit var gridOverlay: GridOverlayView
    private lateinit var tvStats: TextView
    private lateinit var tvCaptureInfo: TextView

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private val camExecutor = Executors.newSingleThreadExecutor()

    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var flashMode = ImageCapture.FLASH_MODE_AUTO
    private var highQualityMode = true
    private var edgeMode = 2 // 0=Off, 1=Fast, 2=High Quality
    private var noiseMode = 2 // 0=Off, 1=Fast, 2=High Quality
    private var saturation = 1.0f
    private var definitionBoost = 1.0f // contrast/micro-definition
    private var activeFilter = CamFilter.NORMAL
    private var showGrid = true

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val camPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else Toast.makeText(this, "Camera permission required", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        viewfinder = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        root.addView(viewfinder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        gridOverlay = GridOverlayView(this)
        root.addView(gridOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        flashView = View(this).apply { setBackgroundColor(Color.WHITE); alpha = 0f; visibility = View.GONE }
        root.addView(flashView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#88000000")); setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        fun topBtn(text: String, onClick: (Button) -> Unit) = Button(this).apply {
            this.text = text; textSize = 11f; setTextColor(Color.WHITE); setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply { setColor(Color.parseColor("#33FFFFFF")); cornerRadius = dp(20).toFloat() }
            setOnClickListener { onClick(this) }
            topBar.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(6) })
        }

        topBtn("Flash: AUTO") { b ->
            flashMode = when (flashMode) {
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_OFF
                else -> ImageCapture.FLASH_MODE_AUTO
            }
            imageCapture?.flashMode = flashMode
            b.text = when (flashMode) {
                ImageCapture.FLASH_MODE_ON -> "Flash: ON"
                ImageCapture.FLASH_MODE_OFF -> "Flash: OFF"
                else -> "Flash: AUTO"
            }
        }
        topBtn("Quality: HQ") { b ->
            highQualityMode = !highQualityMode
            b.text = if (highQualityMode) "Quality: HQ" else "Quality: FAST"
            startCamera()
        }
        topBtn("Grid: ON") { b ->
            showGrid = !showGrid
            gridOverlay.visibility = if (showGrid) View.VISIBLE else View.GONE
            b.text = if (showGrid) "Grid: ON" else "Grid: OFF"
        }
        topBtn("Flip") {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            startCamera()
        }
        root.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Bottom Pro Controls Panel
        val bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#CC090D16"))
            setPadding(dp(12), dp(10), dp(12), dp(14))
        }

        tvStats = TextView(this).apply { textSize = 11f; setTextColor(Color.parseColor("#38BDF8")); gravity = Gravity.CENTER }
        bottomPanel.addView(tvStats)

        // Filter Chips
        val filterScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val filterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val filterBtns = mutableListOf<Button>()
        CamFilter.values().forEach { f ->
            val btn = Button(this).apply {
                text = f.label; textSize = 11f; setTextColor(Color.WHITE)
                background = GradientDrawable().apply { setColor(Color.parseColor("#1E293B")); cornerRadius = dp(16).toFloat() }
                setOnClickListener {
                    activeFilter = f
                    filterBtns.forEach { fb ->
                        (fb.background as GradientDrawable).setColor(Color.parseColor(if (fb == this) "#059669" else "#1E293B"))
                    }
                    applyLiveColorMatrix()
                }
            }
            filterBtns.add(btn)
            filterRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginEnd = dp(6) })
        }
        (filterBtns.first().background as GradientDrawable).setColor(Color.parseColor("#059669"))
        filterScroll.addView(filterRow)
        bottomPanel.addView(filterScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); bottomMargin = dp(6) })

        fun sliderRow(label: String, max: Int, init: Int, onChange: (Int) -> Unit) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            r.addView(TextView(this).apply { text = label; textSize = 11f; setTextColor(Color.WHITE); layoutParams = LinearLayout.LayoutParams(dp(74), ViewGroup.LayoutParams.WRAP_CONTENT) })
            val sb = SeekBar(this).apply {
                this.max = max; progress = init
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            r.addView(sb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            bottomPanel.addView(r)
        }

        sliderRow("Saturation", 200, 100) { p -> saturation = p / 100f; applyLiveColorMatrix(); updateStats() }
        sliderRow("Definition", 100, 30) { p ->
            definitionBoost = 0.85f + (p / 100f) * 0.5f
            val newEdge = when { p < 15 -> 0; p < 55 -> 1; else -> 2 }
            if (newEdge != edgeMode) { edgeMode = newEdge; startCamera() }
            applyLiveColorMatrix(); updateStats()
        }
        sliderRow("Noise Red.", 2, 2) { p -> if (p != noiseMode) { noiseMode = p; startCamera() }; updateStats() }
        sliderRow("Zoom", 100, 0) { p -> camera?.cameraControl?.setLinearZoom(p / 100f) }
        sliderRow("Exposure", 100, 50) { p ->
            val range = camera?.cameraInfo?.exposureState?.exposureCompensationRange ?: return@sliderRow
            val idx = range.lower + ((p / 100f) * (range.upper - range.lower)).toInt()
            camera?.cameraControl?.setExposureCompensationIndex(idx)
        }

        val shutterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        tvCaptureInfo = TextView(this).apply {
            text = "Ready"; textSize = 11f; setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnShutter = Button(this).apply {
            text = "CAPTURE"; setTextColor(Color.BLACK); setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(50).toFloat(); setStroke(dp(3), Color.parseColor("#10B981")) }
            setOnClickListener { takePhoto() }
        }
        shutterRow.addView(tvCaptureInfo)
        shutterRow.addView(btnShutter, LinearLayout.LayoutParams(dp(110), dp(46)))
        bottomPanel.addView(shutterRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        root.addView(bottomPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
        updateStats()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else camPermLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun buildColorMatrix(): ColorMatrix {
        val m = ColorMatrix()
        val sat = ColorMatrix().apply { setSaturation(if (activeFilter == CamFilter.BW) 0f else saturation) }
        m.postConcat(sat)

        // Definition/Contrast boost
        val c = definitionBoost
        val t = (1f - c) * 128f
        m.postConcat(ColorMatrix(floatArrayOf(
            c, 0f, 0f, 0f, t,
            0f, c, 0f, 0f, t,
            0f, 0f, c, 0f, t,
            0f, 0f, 0f, 1f, 0f
        )))

        when (activeFilter) {
            CamFilter.VIVID -> m.postConcat(ColorMatrix().apply { setScale(1.08f, 1.08f, 1.08f, 1f) })
            CamFilter.WARM -> m.postConcat(ColorMatrix().apply { setScale(1.12f, 1.02f, 0.88f, 1f) })
            CamFilter.COOL -> m.postConcat(ColorMatrix().apply { setScale(0.90f, 1.02f, 1.15f, 1f) })
            CamFilter.CINEMA -> m.postConcat(ColorMatrix(floatArrayOf(
                1.1f, 0f, 0f, 0f, -10f,
                0f, 1.05f, 0f, 0f, 0f,
                0f, 0f, 1.15f, 0f, 8f,
                0f, 0f, 0f, 1f, 0f
            )))
            CamFilter.RETRO -> m.postConcat(ColorMatrix(floatArrayOf(
                0.393f, 0.769f, 0.189f, 0f, 0f,
                0.349f, 0.686f, 0.168f, 0f, 0f,
                0.272f, 0.534f, 0.131f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )))
            else -> {}
        }
        return m
    }

    private fun applyLiveColorMatrix() {
        viewfinder.colorFilter = ColorMatrixColorFilter(buildColorMatrix())
    }

    private fun updateStats() {
        val nr = listOf("Off", "Fast", "HQ")[noiseMode]
        val ed = listOf("Off", "Fast", "HQ")[edgeMode]
        tvStats.text = "Sat: ${(saturation * 100).toInt()}%  •  Edge: $ed  •  NR: $nr  •  Filter: ${activeFilter.label}"
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider
            provider.unbindAll()

            val capBuilder = ImageCapture.Builder()
                .setCaptureMode(if (highQualityMode) ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setFlashMode(flashMode)

            Camera2Interop.Extender(capBuilder).apply {
                setCaptureRequestOption(CaptureRequest.EDGE_MODE, when (edgeMode) {
                    0 -> CaptureRequest.EDGE_MODE_OFF
                    1 -> CaptureRequest.EDGE_MODE_FAST
                    else -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
                })
                setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, when (noiseMode) {
                    0 -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
                    1 -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
                    else -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                })
            }
            imageCapture = capBuilder.build()

            val analysis = ImageAnalysis.Builder()
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(camExecutor) { proxy ->
                val bmp = proxy.toBitmap()
                val rot = proxy.imageInfo.rotationDegrees.toFloat()
                val mat = Matrix().apply {
                    postRotate(rot)
                    if (lensFacing == CameraSelector.LENS_FACING_FRONT) postScale(-1f, 1f)
                }
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, mat, true)
                runOnUiThread { viewfinder.setImageBitmap(rotated) }
                proxy.close()
            }

            val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
            camera = provider.bindToLifecycle(this, selector, imageCapture, analysis)
            applyLiveColorMatrix()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val cap = imageCapture ?: return
        flashView.visibility = View.VISIBLE; flashView.alpha = 0.8f
        flashView.animate().alpha(0f).setDuration(180L).withEndAction { flashView.visibility = View.GONE }.start()
        tvCaptureInfo.text = "Processing HQ..."

        cap.takePicture(camExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val buf = image.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                    val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    val rot = image.imageInfo.rotationDegrees.toFloat()
                    val mat = Matrix().apply {
                        postRotate(rot)
                        if (lensFacing == CameraSelector.LENS_FACING_FRONT) postScale(-1f, 1f)
                    }
                    val oriented = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, mat, true)

                    val finalBmp = Bitmap.createBitmap(oriented.width, oriented.height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(finalBmp)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { colorFilter = ColorMatrixColorFilter(buildColorMatrix()) }
                    canvas.drawBitmap(oriented, 0f, 0f, paint)

                    val name = "ProCam_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.jpg"
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ProCam")
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                    uri?.let { contentResolver.openOutputStream(it)?.use { out -> finalBmp.compress(Bitmap.CompressFormat.JPEG, 98, out) } }

                    runOnUiThread {
                        tvCaptureInfo.text = "Saved: $name"
                        Toast.makeText(this@MainActivity, "Saved to Pictures/ProCam", Toast.LENGTH_SHORT).show()
                    }
                } finally {
                    image.close()
                }
            }
            override fun onError(exc: ImageCaptureException) {
                runOnUiThread { tvCaptureInfo.text = "Error: ${exc.message}" }
            }
        })
    }

    override fun onDestroy() {
        camExecutor.shutdown()
        super.onDestroy()
    }
}

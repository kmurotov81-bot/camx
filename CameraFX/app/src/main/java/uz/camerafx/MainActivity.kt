package uz.camerafx

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: CameraRenderer
    private lateinit var sceneLabel: TextView
    private lateinit var infoLabel: TextView
    private lateinit var recLabel: TextView
    private lateinit var shutter: View
    private lateinit var tabPhoto: TextView
    private lateinit var tabVideo: TextView
    private lateinit var autoChip: TextView

    private var camera: Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var analyzer: SceneAnalyzer? = null
    private var front = false
    private val chipViews = mutableListOf<TextView>()
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private var auto = true
    private var videoMode = false
    private var recording: VideoRecorder? = null
    private var recStartMs = 0L
    private var audioAsked = false

    private var lastResult: SceneResult? = null
    private var appliedKey: String? = null
    private var candKey: String? = null
    private var candCount = 0
    private var lastCam: CamSettings = CamSettings.NEUTRAL

    private val timerTick = object : Runnable {
        override fun run() {
            val sec = (SystemClock.elapsedRealtime() - recStartMs) / 1000
            recLabel.text = String.format(Locale.US, "● %02d:%02d", sec / 60, sec % 60)
            ui.postDelayed(this, 500)
        }
    }

    private val requiredPermissions: Array<String>
        get() {
            val list = mutableListOf(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT <= 28) list += Manifest.permission.WRITE_EXTERNAL_STORAGE
            return list.toTypedArray()
        }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasCameraPermission()) startCamera() else toast("Kamera ruxsati kerak")
        }

    private val audioPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { beginRecording() }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        val panel = findViewById<View>(R.id.bottomPanel)
        ViewCompat.setOnApplyWindowInsetsListener(panel) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, bottom)
            insets
        }
        val top = findViewById<View>(R.id.topPanel)
        val topPad = top.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(top) { v, insets ->
            val t = insets.getInsets(WindowInsetsCompat.Type.systemBars()).top
            v.setPadding(v.paddingLeft, topPad + t, v.paddingRight, v.paddingBottom)
            insets
        }

        sceneLabel = findViewById(R.id.sceneLabel)
        infoLabel = findViewById(R.id.infoLabel)
        recLabel = findViewById(R.id.recLabel)
        shutter = findViewById(R.id.btnShutter)
        tabPhoto = findViewById(R.id.tabPhoto)
        tabVideo = findViewById(R.id.tabVideo)
        sceneLabel.background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(0x88000000.toInt())
        }
        sceneLabel.setPadding(dp(14), dp(7), dp(14), dp(7))

        // Kamera + GL
        renderer = CameraRenderer { runOnUiThread { startCamera() } }
        renderer.recordError = { msg ->
            runOnUiThread {
                toast("Video xatosi: $msg")
                stopRecordingUi()
            }
        }
        // boshlang'ich "umumiy" ko'rinish (tahlil natijasigacha)
        val start = Presets.base(Scene.GENERIC)
        System.arraycopy(start.fx, 0, renderer.fxTarget, 0, CameraRenderer.FX_COUNT)
        System.arraycopy(start.grade, 0, renderer.gradeTarget, 0, 4)

        glView = findViewById(R.id.glView)
        glView.setEGLContextClientVersion(2)
        glView.setEGLConfigChooser(RecordableConfigChooser())
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        buildChips()

        findViewById<TextView>(R.id.btnAll).setOnClickListener {
            if (auto) setAuto(false)
            for (i in 0 until CameraRenderer.FX_COUNT) renderer.fxTarget[i] = 1f
            for (i in 0 until 4) renderer.gradeTarget[i] = 0f
            refreshChips()
        }
        findViewById<TextView>(R.id.btnNone).setOnClickListener {
            if (auto) setAuto(false)
            for (i in 0 until CameraRenderer.FX_COUNT) renderer.fxTarget[i] = 0f
            for (i in 0 until 4) renderer.gradeTarget[i] = 0f
            refreshChips()
        }
        findViewById<TextView>(R.id.btnFlip).setOnClickListener {
            if (recording != null) {
                toast("Yozish vaqtida kamerani almashtirib bo'lmaydi")
            } else {
                front = !front
                startCamera()
            }
        }

        findViewById<SeekBar>(R.id.seek).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                renderer.strength = p / 100f * 1.5f
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        tabPhoto.setOnClickListener { setVideoMode(false) }
        tabVideo.setOnClickListener { setVideoMode(true) }
        shutter.setOnClickListener { if (videoMode) toggleRecording() else takePhoto() }

        val missing = requiredPermissions.any {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing) permLauncher.launch(requiredPermissions)
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
    }

    override fun onPause() {
        if (recording != null) stopRecording()
        cameraProvider?.unbindAll()
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        analysisExecutor.shutdown()
        analyzer?.close()
        super.onDestroy()
    }

    // ---------- Kamera ----------
    private fun startCamera() {
        if (!hasCameraPermission() || renderer.surfaceTexture == null) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider
            val executor = ContextCompat.getMainExecutor(this)

            val previewRes = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                )
                .build()
            val preview = Preview.Builder().setResolutionSelector(previewRes).build()
            preview.setSurfaceProvider(executor) { request ->
                val st = renderer.surfaceTexture
                if (st == null) {
                    request.willNotProvideSurface()
                    return@setSurfaceProvider
                }
                val size = request.resolution
                st.setDefaultBufferSize(size.width, size.height)
                renderer.bufW = size.width
                renderer.bufH = size.height
                val surface = Surface(st)
                request.provideSurface(surface, executor) { surface.release() }
                request.setTransformationInfoListener(executor) { info ->
                    renderer.rotationDeg = info.rotationDegrees
                }
            }

            // Sahnani tahlil qiluvchi oqim (kichik o'lcham, YUV)
            val analysisRes = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                )
                .build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisRes)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
            analyzer?.close()
            val newAnalyzer = SceneAnalyzer { r -> runOnUiThread { handleResult(r) } }
            analyzer = newAnalyzer
            analysis.setAnalyzer(analysisExecutor, newAnalyzer)

            renderer.mirror = front
            val selector =
                if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, selector, preview, analysis)
                applyCameraSettings(lastCam)
            } catch (e: Exception) {
                toast("Kamera ochilmadi: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---------- Avto rejim ----------
    private fun handleResult(r: SceneResult) {
        lastResult = r
        if (!auto) return
        val key = "${r.scene}|${r.light}|${r.backlit}"
        if (key == appliedKey) {
            candKey = null
            candCount = 0
            return
        }
        if (key == candKey) candCount++ else {
            candKey = key
            candCount = 1
        }
        // bir xil natija ~0.75 s turgandagina almashtiramiz (miltillashning oldini olish)
        if (candCount >= 3 || appliedKey == null) applyScene(r, key)
    }

    private fun applyScene(r: SceneResult, key: String) {
        appliedKey = key
        candKey = null
        candCount = 0
        val look = Presets.look(r)
        System.arraycopy(look.fx, 0, renderer.fxTarget, 0, CameraRenderer.FX_COUNT)
        System.arraycopy(look.grade, 0, renderer.gradeTarget, 0, 4)
        val cs = Presets.camera(r, videoMode)
        applyCameraSettings(cs)
        sceneLabel.text = "${r.scene.title} · ${r.light.title}" + if (r.backlit) " · orqadan yorug'lik" else ""
        infoLabel.text = cs.summary
        refreshChips()
    }

    private fun setAuto(on: Boolean) {
        auto = on
        if (on) {
            appliedKey = null
            candKey = null
            candCount = 0
            val r = lastResult
            if (r != null) handleResult(r) else sceneLabel.text = "✨ Avto: tahlil qilinmoqda…"
        } else {
            sceneLabel.text = "✋ Qo'lda rejim"
            infoLabel.text = ""
            applyCameraSettings(CamSettings.NEUTRAL)
        }
        refreshChips()
    }

    /** Apparat sozlamalari: ekspozitsiya, sahna rejimi (tun/HDR/yuz), oq balans, shovqin kamaytirish */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyCameraSettings(cs: CamSettings) {
        lastCam = cs
        val cam = camera ?: return
        try {
            val st = cam.cameraInfo.exposureState
            if (st.isExposureCompensationSupported) {
                val step = st.exposureCompensationStep.toFloat()
                if (step > 0f) {
                    val idx = Math.round(cs.evStops / step)
                        .coerceIn(st.exposureCompensationRange.lower, st.exposureCompensationRange.upper)
                    cam.cameraControl.setExposureCompensationIndex(idx)
                }
            }
        } catch (e: Exception) {
        }
        try {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val scenes = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
            val awbs = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            val nrs = info.getCameraCharacteristic(
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
            )
            val b = CaptureRequestOptions.Builder()
            val sm = cs.sceneMode
            val awb = cs.awbMode
            if (sm != null && scenes != null && scenes.contains(sm)) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE)
                b.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, sm)
            } else if (awb != null && awbs != null && awbs.contains(awb)) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, awb)
            }
            if (cs.highQualityNoise && nrs != null &&
                nrs.contains(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            ) {
                b.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY
                )
            }
            Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
        } catch (e: Exception) {
        }
    }

    // ---------- Effekt tugmalari ----------
    private fun buildChips() {
        val row = findViewById<LinearLayout>(R.id.chips)
        autoChip = chip("✨ AVTO")
        autoChip.setOnClickListener { setAuto(!auto) }
        row.addView(autoChip)
        CameraRenderer.FX_NAMES.forEachIndexed { i, name ->
            val tv = chip(name)
            tv.setOnClickListener {
                if (auto) setAuto(false)
                renderer.fxTarget[i] = if (renderer.fxTarget[i] > 0.3f) 0f else 1f
                refreshChips()
            }
            row.addView(tv)
            chipViews.add(tv)
        }
        refreshChips()
    }

    private fun chip(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 14f
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) }
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(20).toFloat()
        setColor(color)
        setStroke(dp(1), 0x55FFFFFF)
    }

    private fun refreshChips() {
        autoChip.background = pill(if (auto) 0xFF00C853.toInt() else 0x66000000)
        chipViews.forEachIndexed { i, tv ->
            val on = renderer.fxTarget[i] > 0.3f
            tv.background = pill(if (on) 0xFF7C4DFF.toInt() else 0x66000000)
        }
    }

    // ---------- Rasm / Video rejimi ----------
    private fun setVideoMode(video: Boolean) {
        if (recording != null) return
        videoMode = video
        tabPhoto.setTextColor(if (video) 0x99FFFFFF.toInt() else Color.WHITE)
        tabVideo.setTextColor(if (video) Color.WHITE else 0x99FFFFFF.toInt())
        shutter.setBackgroundResource(if (video) R.drawable.shutter_video else R.drawable.shutter)
        // video rejimida Tun/HDR sahna rejimlari o'chadi (kadr tezligi tushmasligi uchun)
        if (auto) lastResult?.let { applyScene(it, "${it.scene}|${it.light}|${it.backlit}") }
    }

    private fun takePhoto() {
        val flash = findViewById<View>(R.id.flash)
        flash.alpha = 0.85f
        flash.animate().alpha(0f).setDuration(250).start()
        renderer.captureCallback = { bmp -> saveImageToGallery(bmp) }
    }

    private fun toggleRecording() {
        if (recording != null) {
            stopRecording()
        } else if (!hasAudioPermission() && !audioAsked) {
            audioAsked = true
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            beginRecording()
        }
    }

    private fun beginRecording() {
        if (recording != null) return
        val vw = glView.width
        val vh = glView.height
        if (vw == 0 || vh == 0) return
        val scale = min(1f, 1920f / max(vw, vh))
        val w = ((vw * scale).toInt() / 16) * 16
        val h = ((vh * scale).toInt() / 16) * 16
        val file = File(cacheDir, "rec_${System.currentTimeMillis()}.mp4")
        try {
            val rec = VideoRecorder(file, w, h, hasAudioPermission())
            rec.start()
            renderer.recorder = rec
            recording = rec
            shutter.setBackgroundResource(R.drawable.shutter_rec)
            recLabel.visibility = View.VISIBLE
            recStartMs = SystemClock.elapsedRealtime()
            ui.post(timerTick)
            if (!hasAudioPermission()) toast("Mikrofon ruxsati yo'q — ovozsiz yoziladi")
        } catch (e: Exception) {
            toast("Video boshlanmadi: ${e.message}")
            file.delete()
        }
    }

    private fun stopRecording() {
        val rec = recording ?: return
        recording = null
        renderer.recorder = null
        stopRecordingUi()
        toast("Video saqlanmoqda…")
        rec.requestStop { ok ->
            if (ok) {
                saveVideoToGallery(rec.outputFile)
            } else {
                rec.outputFile.delete()
                runOnUiThread { toast("Video yozilmadi") }
            }
        }
    }

    private fun stopRecordingUi() {
        ui.removeCallbacks(timerTick)
        recLabel.visibility = View.GONE
        shutter.setBackgroundResource(if (videoMode) R.drawable.shutter_video else R.drawable.shutter)
    }

    // ---------- Galereyaga saqlash ----------
    private fun saveImageToGallery(bmp: Bitmap) {
        Thread {
            try {
                val values = mediaValues("CameraFX_${stamp()}.jpg", "image/jpeg", Environment.DIRECTORY_PICTURES)
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Fayl yaratilmadi")
                contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                } ?: throw IOException("Faylni ochib bo'lmadi")
                finishPending(uri)
                runOnUiThread { toast("Rasm galereyaga saqlandi ✓") }
            } catch (e: Exception) {
                runOnUiThread { toast("Saqlashda xatolik: ${e.message}") }
            }
        }.start()
    }

    private fun saveVideoToGallery(file: File) {
        try {
            val values = mediaValues("CameraFX_${stamp()}.mp4", "video/mp4", Environment.DIRECTORY_MOVIES)
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Fayl yaratilmadi")
            contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: throw IOException("Faylni ochib bo'lmadi")
            finishPending(uri)
            file.delete()
            runOnUiThread { toast("Video galereyaga saqlandi ✓") }
        } catch (e: Exception) {
            runOnUiThread { toast("Saqlashda xatolik: ${e.message}") }
        }
    }

    private fun mediaValues(name: String, mime: String, dir: String) = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        if (Build.VERSION.SDK_INT >= 29) {
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/CameraFX")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
    }

    private fun finishPending(uri: android.net.Uri) {
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            contentResolver.update(uri, v, null, null)
        }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}

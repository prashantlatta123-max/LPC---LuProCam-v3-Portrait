package com.luminapro.cam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaActionSound
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import com.luminapro.cam.camera.Camera2Controller
import com.luminapro.cam.data.PresetRepository
import com.luminapro.cam.databinding.ActivityMainBinding
import com.luminapro.cam.gl.CameraGLRenderer
import com.luminapro.cam.gl.CubeLutParser
import com.luminapro.cam.gl.GlVideoRecorder
import com.luminapro.cam.model.AccentTheme
import com.luminapro.cam.model.AppSettings
import com.luminapro.cam.model.AspectMode
import com.luminapro.cam.model.BokehStyle
import com.luminapro.cam.model.BracketingMode
import com.luminapro.cam.model.CaptureMode
import com.luminapro.cam.model.GridMode
import com.luminapro.cam.model.LensType
import com.luminapro.cam.model.MasterPreset
import com.luminapro.cam.model.PeakingColor
import com.luminapro.cam.portrait.PortraitBokehProcessor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: PresetRepository
    private lateinit var cameraController: Camera2Controller
    private lateinit var glRenderer: CameraGLRenderer
    private lateinit var videoRecorder: GlVideoRecorder
    private lateinit var portraitProcessor: PortraitBokehProcessor

    private var surfaceTexture: SurfaceTexture? = null
    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private val shutterSound = MediaActionSound()
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var activePreset: MasterPreset
    private lateinit var appSettings: AppSettings

    private var captureMode = CaptureMode.PHOTO
    private var selectedBokeh = BokehStyle.NATURAL
    private var portraitApertureF = 1.8f // f/1.4 to f/8.0
    private var isProcessingPortrait = false

    private var dualSaveRaw = true
    private var timerSeconds = 0
    private var aspectMode = AspectMode.RATIO_4_3
    private var bracketingMode = BracketingMode.OFF
    private var activeProParam = "ISO"
    private var activeTabIdx = 0
    private var activeLensIdx = 2 // 0=Macro, 1=0.5x, 2=1x, 3=2x, 4=3x, 5=5x
    private var selectedHslIndex = 0
    private var overlayCycleState = 0
    private var lastSavedUri: Uri? = null
    private var recStartMs = 0L

    private val hslNames = arrayOf("Red", "Orange", "Yellow", "Green", "Aqua", "Blue", "Purple", "Magenta")
    private val hslColors = intArrayOf(
        Color.parseColor("#FF453A"),
        Color.parseColor("#FF9F0A"),
        Color.parseColor("#FFD60A"),
        Color.parseColor("#30D158"),
        Color.parseColor("#64D2FF"),
        Color.parseColor("#0A84FF"),
        Color.parseColor("#BF5AF2"),
        Color.parseColor("#FF375F")
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.CAMERA] == true) {
            surfaceTexture?.let { cameraController.openCamera(it) }
        } else {
            Toast.makeText(this, getString(R.string.permission_camera_required), Toast.LENGTH_LONG).show()
        }
    }

    private val lutPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) loadCubeLut(uri)
    }

    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (videoRecorder.isRecording) {
                val sec = ((System.currentTimeMillis() - recStartMs) / 1000L).toInt()
                val m = sec / 60
                val s = sec % 60
                binding.tvRecTimer.text = String.format("● %02d:%02d", m, s)
                uiHandler.postDelayed(this, 500L)
            }
        }
    }

    private val hideHudRunnable = Runnable {
        binding.tvGestureHud.animate().alpha(0f).setDuration(180).withEndAction {
            binding.tvGestureHud.visibility = View.GONE
            binding.tvGestureHud.alpha = 1f
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = PresetRepository(this)
        appSettings = repo.loadSettings()
        activePreset = repo.getBuiltInPresets().first().deepCopy()
        videoRecorder = GlVideoRecorder(this)
        portraitProcessor = PortraitBokehProcessor()

        shutterSound.load(MediaActionSound.SHUTTER_CLICK)
        shutterSound.load(MediaActionSound.START_VIDEO_RECORDING)
        shutterSound.load(MediaActionSound.STOP_VIDEO_RECORDING)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        cameraController = Camera2Controller(
            context = this,
            onPreviewSizeChosen = { w, h ->
                glRenderer.updateCameraBufferSize(w, h)
            },
            onStatusMessage = { msg ->
                runOnUiThread { showHud(msg) }
            }
        )

        setupGLViewfinder()
        setupTopBar()
        setupPortraitControls()
        setupBottomDock()
        setupProDrawerTabs()
        setupProCamControls()
        setupAmbianceControls()
        setupHslControls()
        setupPresetControls()
        setupViewfinderGestures()
        applySettingsToEngine()
        applyPresetToEngine(activePreset)
        applyAccentTheme()
    }

    private fun setupGLViewfinder() {
        binding.glSurfaceView.setEGLContextClientVersion(3)
        glRenderer = CameraGLRenderer(
            context = this,
            onSurfaceTextureReady = { st ->
                surfaceTexture = st
                runOnUiThread { openCameraIfPermitted() }
            },
            onFrameAvailable = {
                binding.glSurfaceView.requestRender()
            },
            onHistogramReady = { r, g, b ->
                binding.cameraOverlay.updateHistogram(r, g, b)
            }
        )
        glRenderer.videoRecorder = videoRecorder
        binding.glSurfaceView.setRenderer(glRenderer)
        binding.glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
    }

    private fun openCameraIfPermitted() {
        val camOk = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (camOk) {
            surfaceTexture?.let { cameraController.openCamera(it) }
        } else {
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun setupTopBar() {
        binding.btnFlash.setOnClickListener { v ->
            pulseTap(v)
            cameraController.flashMode = (cameraController.flashMode + 1) % 3
            binding.btnFlash.text = when (cameraController.flashMode) {
                1 -> "⚡AUTO"
                2 -> if (captureMode == CaptureMode.VIDEO) "🔦ON" else "⚡ON"
                else -> "⚡OFF"
            }
            binding.btnFlash.setTextColor(if (cameraController.flashMode == 0) Color.WHITE else accentColor())
            cameraController.updatePreviewRequest()
        }

        binding.btnRawToggle.setOnClickListener { v ->
            pulseTap(v)
            if (captureMode == CaptureMode.VIDEO) {
                appSettings.eisEnabled = !appSettings.eisEnabled
                cameraController.eisEnabled = appSettings.eisEnabled
                cameraController.updatePreviewRequest()
                repo.saveSettings(appSettings)
                updateRawOrEisBadge()
                showHud(if (appSettings.eisEnabled) "Video EIS Stabilization: ON" else "Video EIS Stabilization: OFF")
            } else {
                dualSaveRaw = !dualSaveRaw
                updateRawOrEisBadge()
                showHud(if (dualSaveRaw) "Dual-Save: RAW (DNG) + Graded JPG" else "Graded JPG Only")
            }
        }

        binding.btnTimer.setOnClickListener { v ->
            pulseTap(v)
            timerSeconds = when (timerSeconds) {
                0 -> 3
                3 -> 10
                else -> 0
            }
            binding.btnTimer.text = "⏱${timerSeconds}s"
            binding.btnTimer.setTextColor(if (timerSeconds > 0) accentColor() else Color.WHITE)
        }

        binding.btnProChevron.setOnClickListener { v ->
            pulseTap(v)
            val open = binding.proDrawer.visibility != View.VISIBLE
            if (open) {
                if (captureMode == CaptureMode.PORTRAIT) {
                    binding.portraitBar.visibility = View.GONE
                }
                binding.proDrawer.alpha = 0f
                binding.proDrawer.translationY = 40f
                binding.proDrawer.visibility = View.VISIBLE
                binding.proDrawer.animate().alpha(1f).translationY(0f).setDuration(180).start()
            } else {
                binding.proDrawer.animate().alpha(0f).translationY(30f).setDuration(150).withEndAction {
                    binding.proDrawer.visibility = View.GONE
                    binding.proDrawer.translationY = 0f
                    if (captureMode == CaptureMode.PORTRAIT) {
                        binding.portraitBar.visibility = View.VISIBLE
                    }
                }.start()
            }
            binding.btnProChevron.text = if (open) "⌄" else "⌃"
            binding.btnProChevron.setTextColor(if (open) accentColor() else Color.WHITE)
        }

        binding.btnAspect.setOnClickListener { v ->
            pulseTap(v)
            if (videoRecorder.isRecording) {
                showHud("Stop recording to change aspect ratio")
                return@setOnClickListener
            }
            aspectMode = when (aspectMode) {
                AspectMode.RATIO_4_3 -> AspectMode.RATIO_16_9
                AspectMode.RATIO_16_9 -> AspectMode.RATIO_1_1
                AspectMode.RATIO_1_1 -> AspectMode.RATIO_4_3
            }
            applyAspectRatioUI(aspectMode)
            showHud("Aspect Ratio: ${aspectMode.label}")
        }

        binding.btnProOverlays.setOnClickListener { v ->
            pulseTap(v)
            overlayCycleState = (overlayCycleState + 1) % 5
            when (overlayCycleState) {
                0 -> {
                    glRenderer.showZebra = false
                    glRenderer.showFocusPeaking = false
                    glRenderer.showHistogram = false
                    binding.cameraOverlay.showHistogram = false
                    binding.btnProOverlays.text = "Z|FP|H"
                    binding.btnProOverlays.setTextColor(Color.parseColor("#9A9AA0"))
                    showHud("Pro Overlays: OFF")
                }
                1 -> {
                    glRenderer.showHistogram = true
                    binding.cameraOverlay.showHistogram = true
                    binding.btnProOverlays.text = "HIST"
                    binding.btnProOverlays.setTextColor(accentColor())
                    showHud("Live RGB Histogram: ON")
                }
                2 -> {
                    glRenderer.showZebra = true
                    binding.btnProOverlays.text = "Z+H"
                    showHud("Zebra Stripes + Histogram: ON")
                }
                3 -> {
                    glRenderer.showFocusPeaking = true
                    binding.btnProOverlays.text = "ALL"
                    showHud("Zebra + Focus Peaking + Histogram: ON")
                }
                4 -> {
                    glRenderer.showZebra = false
                    glRenderer.showHistogram = false
                    binding.cameraOverlay.showHistogram = false
                    glRenderer.showFocusPeaking = true
                    binding.btnProOverlays.text = "FP"
                    showHud("Focus Peaking: ON")
                }
            }
            binding.glSurfaceView.requestRender()
        }

        binding.btnSettings.setOnClickListener { v ->
            pulseTap(v)
            showSettingsDialog()
        }
    }

    private fun setupPortraitControls() {
        // Aperture slider: progress 0 (f/8.0 subtle) -> progress 66 (f/1.4 strongest bokeh)
        binding.seekAperture.progress = 62 // f/1.8 default
        binding.tvApertureVal.text = String.format("f/%.1f", portraitApertureF)
        glRenderer.portraitBlurStrength = ((8.0f - portraitApertureF) / 6.6f).coerceIn(0.1f, 1f)

        binding.seekAperture.setOnSeekBarChangeListener(simpleSeekListener { p ->
            portraitApertureF = (8.0f - (p / 10f)).coerceIn(1.4f, 8.0f)
            binding.tvApertureVal.text = String.format("f/%.1f", portraitApertureF)
            glRenderer.portraitBlurStrength = ((8.0f - portraitApertureF) / 6.6f).coerceIn(0.1f, 1f)
            updateProfileSubtitle()
            binding.glSurfaceView.requestRender()
        })

        val bokehButtons = listOf(
            binding.btnBokehCreamy to BokehStyle.NATURAL,
            binding.btnBokehSwirly to BokehStyle.SWIRLY,
            binding.btnBokehFlare to BokehStyle.CINEMATIC_FLARE,
            binding.btnBokehBubble to BokehStyle.SOAP_BUBBLE,
            binding.btnBokehHex to BokehStyle.HEXAGONAL
        )
        bokehButtons.forEach { (btn, style) ->
            btn.setOnClickListener { v ->
                pulseTap(v)
                selectedBokeh = style
                highlightActiveBokehChip()
                updateProfileSubtitle()
                showHud("Bokeh: ${style.label}")
            }
        }
        highlightActiveBokehChip()
    }

    private fun highlightActiveBokehChip() {
        val bokehButtons = listOf(
            binding.btnBokehCreamy to BokehStyle.NATURAL,
            binding.btnBokehSwirly to BokehStyle.SWIRLY,
            binding.btnBokehFlare to BokehStyle.CINEMATIC_FLARE,
            binding.btnBokehBubble to BokehStyle.SOAP_BUBBLE,
            binding.btnBokehHex to BokehStyle.HEXAGONAL
        )
        val activeBg = GradientDrawable().apply {
            setColor(accentColor())
            cornerRadius = 16 * resources.displayMetrics.density
        }
        bokehButtons.forEach { (btn, style) ->
            if (style == selectedBokeh) {
                btn.background = activeBg
                btn.setTextColor(Color.BLACK)
            } else {
                btn.setBackgroundResource(R.drawable.bg_glass_pill)
                btn.setTextColor(Color.WHITE)
            }
        }
    }

    private fun applyAspectRatioUI(mode: AspectMode) {
        binding.btnAspect.text = mode.label
        val lp = binding.glSurfaceView.layoutParams as ConstraintLayout.LayoutParams
        lp.dimensionRatio = mode.constraintRatio
        binding.glSurfaceView.layoutParams = lp
        binding.glSurfaceView.requestLayout()
        binding.glSurfaceView.requestRender()
    }

    private fun updateRawOrEisBadge() {
        when (captureMode) {
            CaptureMode.VIDEO -> {
                binding.btnRawToggle.text = if (appSettings.eisEnabled) "EIS ON" else "EIS OFF"
                binding.btnRawToggle.setTextColor(if (appSettings.eisEnabled) accentColor() else Color.GRAY)
            }
            CaptureMode.PORTRAIT -> {
                binding.btnRawToggle.text = "AI BOKEH"
                binding.btnRawToggle.setTextColor(accentColor())
            }
            CaptureMode.PHOTO -> {
                binding.btnRawToggle.text = if (dualSaveRaw) "RAW+JPG" else "JPG"
                binding.btnRawToggle.setTextColor(if (dualSaveRaw) accentColor() else Color.GRAY)
            }
        }
    }

    private fun setupBottomDock() {
        val lensPills = listOf(
            Triple(binding.btnLensMacro, LensType.MACRO, 1.0f),
            Triple(binding.btnZoom05, LensType.ULTRA_WIDE, 0.5f),
            Triple(binding.btnZoom1, LensType.MAIN, 1.0f),
            Triple(binding.btnZoom2, LensType.MAIN, 2.0f),
            Triple(binding.btnZoom3, LensType.MAIN, 3.0f),
            Triple(binding.btnZoom5, LensType.MAIN, 5.0f)
        )
        lensPills.forEachIndexed { idx, (btn, lens, zoom) ->
            btn.setOnClickListener { v ->
                pulseTap(v)
                val st = surfaceTexture ?: return@setOnClickListener
                activeLensIdx = idx
                cameraController.selectLensAndZoom(lens, zoom, st)
                highlightActiveLensPill()
            }
        }

        binding.btnModePhoto.setOnClickListener { v ->
            if (captureMode == CaptureMode.PHOTO || videoRecorder.isRecording) return@setOnClickListener
            pulseTap(v)
            switchCaptureMode(CaptureMode.PHOTO)
        }

        binding.btnModePortrait.setOnClickListener { v ->
            if (captureMode == CaptureMode.PORTRAIT || videoRecorder.isRecording) return@setOnClickListener
            pulseTap(v)
            switchCaptureMode(CaptureMode.PORTRAIT)
        }

        binding.btnModeVideo.setOnClickListener { v ->
            if (captureMode == CaptureMode.VIDEO) return@setOnClickListener
            pulseTap(v)
            switchCaptureMode(CaptureMode.VIDEO)
        }

        binding.btnShutter.setOnClickListener { v ->
            pulseTap(v)
            if (captureMode == CaptureMode.VIDEO) {
                toggleVideoRecording()
            } else {
                if (timerSeconds > 0) startTimerAndCapture(timerSeconds) else executePhotoCapture()
            }
        }

        binding.btnFlipCamera.setOnClickListener { v ->
            pulseTap(v)
            if (videoRecorder.isRecording) {
                showHud("Stop recording before flipping camera")
                return@setOnClickListener
            }
            surfaceTexture?.let { cameraController.switchCamera(it) }
            activeLensIdx = 2
            highlightActiveLensPill()
        }

        binding.btnGallery.setOnClickListener { v ->
            pulseTap(v)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                if (lastSavedUri != null) {
                    val mime = contentResolver.getType(lastSavedUri!!) ?: "image/*"
                    setDataAndType(lastSavedUri, mime)
                } else {
                    type = "image/*"
                }
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            runCatching { startActivity(intent) }
        }
    }

    private fun switchCaptureMode(mode: CaptureMode) {
        val prevMode = captureMode
        captureMode = mode

        // Reset Pro drawer if open while entering Portrait
        val proOpen = binding.proDrawer.visibility == View.VISIBLE
        binding.portraitBar.visibility = if (mode == CaptureMode.PORTRAIT && !proOpen) View.VISIBLE else View.GONE
        glRenderer.portraitPreview = (mode == CaptureMode.PORTRAIT)

        val inactive = Color.parseColor("#9A9AA0")
        binding.btnModePhoto.setTextColor(if (mode == CaptureMode.PHOTO) accentColor() else inactive)
        binding.btnModePortrait.setTextColor(if (mode == CaptureMode.PORTRAIT) accentColor() else inactive)
        binding.btnModeVideo.setTextColor(if (mode == CaptureMode.VIDEO) accentColor() else inactive)

        when (mode) {
            CaptureMode.VIDEO -> {
                aspectMode = AspectMode.RATIO_16_9
                applyAspectRatioUI(aspectMode)
                binding.btnShutter.setBackgroundResource(R.drawable.bg_shutter_video_idle)
                showHud("Video Mode • Live Presets + EIS Ready")
            }
            CaptureMode.PORTRAIT -> {
                aspectMode = AspectMode.RATIO_4_3
                applyAspectRatioUI(aspectMode)
                binding.btnShutter.setBackgroundResource(R.drawable.bg_shutter_photo)
                showHud("Portrait Mode • ${selectedBokeh.label} (${String.format("f/%.1f", portraitApertureF)})")
            }
            CaptureMode.PHOTO -> {
                aspectMode = AspectMode.RATIO_4_3
                applyAspectRatioUI(aspectMode)
                binding.btnShutter.setBackgroundResource(R.drawable.bg_shutter_photo)
                showHud("Photo Mode")
            }
        }

        updateRawOrEisBadge()
        updateProfileSubtitle()
        binding.glSurfaceView.requestRender()

        // Reopen Camera2 session only when switching to/from VIDEO (different template/preview size)
        if ((prevMode == CaptureMode.VIDEO) != (mode == CaptureMode.VIDEO)) {
            surfaceTexture?.let { cameraController.reopenForMode(mode, it) }
        } else {
            cameraController.captureMode = mode
        }
    }

    private fun toggleVideoRecording() {
        if (videoRecorder.isRecording) {
            val savedUri = videoRecorder.stop()
            uiHandler.removeCallbacks(recTimerRunnable)
            binding.tvRecTimer.visibility = View.GONE
            binding.btnShutter.setBackgroundResource(R.drawable.bg_shutter_video_idle)
            if (appSettings.shutterSound) shutterSound.play(MediaActionSound.STOP_VIDEO_RECORDING)
            if (savedUri != null) {
                lastSavedUri = savedUri
                showHud("Saved Live-Graded Video (DCIM/LuminaPro)")
            } else {
                showHud("Video recording stopped")
            }
            binding.glSurfaceView.requestRender()
        } else {
            val hasAudioPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val recW = 720
            val recH = when (aspectMode) {
                AspectMode.RATIO_16_9 -> 1280
                AspectMode.RATIO_4_3 -> 960
                AspectMode.RATIO_1_1 -> 720
            }
            val started = videoRecorder.start(recW, recH, recordAudio = hasAudioPerm)
            if (started) {
                recStartMs = System.currentTimeMillis()
                binding.tvRecTimer.text = "● 00:00"
                binding.tvRecTimer.visibility = View.VISIBLE
                binding.btnShutter.setBackgroundResource(R.drawable.bg_shutter_video_rec)
                if (appSettings.shutterSound) shutterSound.play(MediaActionSound.START_VIDEO_RECORDING)
                uiHandler.post(recTimerRunnable)
                showHud(if (appSettings.eisEnabled) "Recording Live-Graded Video + EIS" else "Recording Live-Graded Video")
            } else {
                showHud("Unable to start video encoder")
            }
        }
    }

    private fun startTimerAndCapture(sec: Int) {
        binding.tvCountdown.visibility = View.VISIBLE
        object : CountDownTimer(sec * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                binding.tvCountdown.text = ((millisUntilFinished / 1000L) + 1).toString()
            }
            override fun onFinish() {
                binding.tvCountdown.visibility = View.GONE
                executePhotoCapture()
            }
        }.start()
    }

    private fun executePhotoCapture() {
        if (captureMode == CaptureMode.PORTRAIT && isProcessingPortrait) {
            showHud("Processing previous portrait...")
            return
        }
        if (appSettings.shutterSound) shutterSound.play(MediaActionSound.SHUTTER_CLICK)

        if (captureMode == CaptureMode.PHOTO && ((dualSaveRaw && cameraController.supportsRaw) || bracketingMode != BracketingMode.OFF)) {
            cameraController.captureRawOrBracket(bracketingMode)
        }

        if (captureMode == CaptureMode.PORTRAIT) {
            isProcessingPortrait = true
            val style = selectedBokeh
            val fStop = portraitApertureF
            showHud("AI Portrait: ${style.label} (${String.format("f/%.1f", fStop)})...")

            glRenderer.requestProcessedSnapshot { sharpGradedBmp ->
                portraitProcessor.processPortrait(sharpGradedBmp, style, fStop) { portraitBmp ->
                    ioExecutor.execute {
                        val uri = saveBitmapAsJpeg(portraitBmp, prefix = "LUMINA_PORTRAIT_${style.shortLabel}")
                        val thumb = Bitmap.createScaledBitmap(portraitBmp, 128, 128, true)
                        if (portraitBmp != sharpGradedBmp) portraitBmp.recycle()
                        sharpGradedBmp.recycle()
                        runOnUiThread {
                            isProcessingPortrait = false
                            if (uri != null) {
                                lastSavedUri = uri
                                binding.btnGallery.setImageBitmap(thumb)
                                showHud("Saved ${style.shortLabel} Portrait (${String.format("f/%.1f", fStop)})")
                            } else {
                                thumb.recycle()
                                showHud("Failed to save portrait")
                            }
                        }
                    }
                }
            }
            return
        }

        // Standard Pro Photo Capture (GPU-graded JPEG + optional RAW DNG)
        glRenderer.requestProcessedSnapshot { bitmap ->
            ioExecutor.execute {
                val uri = saveBitmapAsJpeg(bitmap, prefix = "LUMINA")
                runOnUiThread {
                    if (uri != null) {
                        lastSavedUri = uri
                        binding.btnGallery.setImageBitmap(Bitmap.createScaledBitmap(bitmap, 128, 128, true))
                        val tag = if (dualSaveRaw && cameraController.supportsRaw) "Saved RAW + Graded JPG" else "Saved Graded JPG"
                        showHud(tag)
                    }
                    bitmap.recycle()
                }
            }
        }
    }

    private fun saveBitmapAsJpeg(bmp: Bitmap, prefix: String): Uri? {
        return try {
            val filename = "${prefix}_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/LuminaPro")
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 96, out)
                }
            }
            uri
        } catch (_: Exception) {
            null
        }
    }

    private fun setupProDrawerTabs() {
        val tabs = listOf(
            binding.tabProCam to binding.panelProCam,
            binding.tabAmbiance to binding.panelAmbiance,
            binding.tabHsl to binding.panelHsl,
            binding.tabPresets to binding.panelPresets
        )
        tabs.forEachIndexed { idx, (tab, panel) ->
            tab.setOnClickListener { v ->
                pulseTap(v)
                activeTabIdx = idx
                tabs.forEach { (t, p) ->
                    t.setTextColor(Color.parseColor("#9A9AA0"))
                    p.visibility = View.GONE
                }
                tab.setTextColor(accentColor())
                panel.visibility = View.VISIBLE
            }
        }
    }

    private fun setupProCamControls() {
        val selectors = listOf(
            binding.btnSelIso to "ISO",
            binding.btnSelShutter to "SEC",
            binding.btnSelEv to "EV",
            binding.btnSelWb to "WB",
            binding.btnSelFocus to "MF"
        )
        selectors.forEach { (btn, key) ->
            btn.setOnClickListener { v ->
                pulseTap(v)
                activeProParam = key
                selectors.forEach { (b, _) -> b.setTextColor(Color.WHITE) }
                btn.setTextColor(accentColor())
                syncProSliderUI()
            }
        }

        binding.btnBracketMode.setOnClickListener { v ->
            pulseTap(v)
            bracketingMode = when (bracketingMode) {
                BracketingMode.OFF -> BracketingMode.EXPOSURE
                BracketingMode.EXPOSURE -> BracketingMode.FOCUS
                BracketingMode.FOCUS -> BracketingMode.OFF
            }
            binding.btnBracketMode.text = bracketingMode.label
            binding.btnBracketMode.setTextColor(if (bracketingMode == BracketingMode.OFF) Color.WHITE else accentColor())
        }

        binding.btnResetPro.setOnClickListener { v ->
            pulseTap(v)
            cameraController.manualIso = null
            cameraController.manualShutterNs = null
            cameraController.evSteps = 0
            cameraController.wbManual = false
            cameraController.manualFocusDist = null
            activePreset.iso = null
            activePreset.shutterNs = null
            activePreset.evSteps = 0
            activePreset.wbManual = false
            activePreset.focusDistance = null
            glRenderer.softEvOffset = 0f
            glRenderer.showLoupe = false
            cameraController.updatePreviewRequest()
            binding.glSurfaceView.requestRender()
            syncProSliderUI()
            showHud("Manual Controls Reset to AUTO")
        }

        binding.seekProValue.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val frac = progress / 100f
                when (activeProParam) {
                    "ISO" -> {
                        val low = cameraController.isoRange.lower
                        val high = cameraController.isoRange.upper
                        val iso = (low + (high - low) * frac).toInt()
                        cameraController.manualIso = iso
                        activePreset.iso = iso
                        binding.tvParamLabel.text = "ISO: $iso"
                    }
                    "SEC" -> {
                        val minNs = maxOf(cameraController.exposureTimeRangeNs.lower, 250_000L)
                        val maxNs = minOf(cameraController.exposureTimeRangeNs.upper, 1_000_000_000L)
                        val ns = (minNs * Math.pow((maxNs.toDouble() / minNs.toDouble()), frac.toDouble())).toLong()
                        cameraController.manualShutterNs = ns
                        activePreset.shutterNs = ns
                        val denom = (1_000_000_000L / ns.coerceAtLeast(1L)).coerceAtLeast(1L)
                        binding.tvParamLabel.text = if (ns >= 500_000_000L) "SEC: %.1fs".format(ns / 1e9f) else "SEC: 1/${denom}s"
                    }
                    "EV" -> {
                        val ev = ((frac - 0.5f) * 24f).toInt()
                        cameraController.evSteps = ev
                        activePreset.evSteps = ev
                        glRenderer.softEvOffset = (frac - 0.5f) * 2.0f
                        binding.tvParamLabel.text = "EV: %+.1f".format((frac - 0.5f) * 4f)
                    }
                    "WB" -> {
                        val k = (2200 + frac * 7800).toInt()
                        cameraController.wbManual = true
                        cameraController.wbKelvin = k
                        activePreset.wbManual = true
                        activePreset.wbKelvin = k
                        binding.tvParamLabel.text = "WB: ${k}K"
                    }
                    "MF" -> {
                        val d = frac * cameraController.minFocusDistance
                        cameraController.manualFocusDist = d
                        activePreset.focusDistance = d
                        glRenderer.showLoupe = true
                        binding.tvParamLabel.text = "MF: %.1f diopters".format(d)
                    }
                }
                cameraController.updatePreviewRequest()
                binding.glSurfaceView.requestRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                if (activeProParam == "MF") {
                    binding.glSurfaceView.postDelayed({
                        glRenderer.showLoupe = false
                        binding.glSurfaceView.requestRender()
                    }, 1200)
                }
            }
        })
    }

    private fun syncProSliderUI() {
        binding.tvParamLabel.text = when (activeProParam) {
            "ISO" -> "ISO: ${cameraController.manualIso ?: "AUTO"}"
            "SEC" -> "SEC: ${cameraController.manualShutterNs?.let { "1/${(1_000_000_000L / it).coerceAtLeast(1)}s" } ?: "AUTO"}"
            "EV" -> "EV: ${cameraController.evSteps}"
            "WB" -> if (cameraController.wbManual) "WB: ${cameraController.wbKelvin}K" else "WB: AUTO"
            "MF" -> cameraController.manualFocusDist?.let { "MF: %.1f".format(it) } ?: "MF: AUTO"
            else -> ""
        }
    }

    private fun setupAmbianceControls() {
        binding.seekAmbiance.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.ambiance = (p - 100) / 100f
            binding.tvAmbianceVal.text = "Ambiance: ${p - 100}"
            binding.glSurfaceView.requestRender()
        })
        binding.seekGrain.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.grain = p / 100f
            binding.tvGrainVal.text = "Film Grain: $p%"
            binding.glSurfaceView.requestRender()
        })
        binding.seekVignette.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.vignette = p / 100f
            binding.tvVignetteVal.text = "Vignette: $p%"
            binding.glSurfaceView.requestRender()
        })
        binding.seekSplitHi.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.splitHiSat = p / 100f
            binding.tvSplitHi.text = "Split Highlights: $p%"
            binding.glSurfaceView.requestRender()
        })
        binding.seekSplitSh.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.splitShSat = p / 100f
            binding.tvSplitSh.text = "Split Shadows: $p%"
            binding.glSurfaceView.requestRender()
        })
    }

    private fun setupHslControls() {
        binding.hslColorRow.removeAllViews()
        val sizePx = (24 * resources.displayMetrics.density).toInt()
        val marginPx = (6 * resources.displayMetrics.density).toInt()

        for (i in 0 until 8) {
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                    setMargins(marginPx, 0, marginPx, 0)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(hslColors[i])
                    if (i == selectedHslIndex) setStroke(5, Color.WHITE)
                }
                setOnClickListener {
                    selectedHslIndex = i
                    setupHslControls()
                    syncHslSliders()
                }
            }
            binding.hslColorRow.addView(dot)
        }

        binding.seekHslHue.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.hslBands[selectedHslIndex].hue = (p - 100) / 100f
            binding.tvHslHue.text = "${hslNames[selectedHslIndex]} Hue: ${p - 100}"
            binding.glSurfaceView.requestRender()
        })
        binding.seekHslSat.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.hslBands[selectedHslIndex].saturation = (p - 100) / 100f
            binding.tvHslSat.text = "${hslNames[selectedHslIndex]} Saturation: ${p - 100}"
            binding.glSurfaceView.requestRender()
        })
        binding.seekHslLum.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.hslBands[selectedHslIndex].luminance = (p - 100) / 100f
            binding.tvHslLum.text = "${hslNames[selectedHslIndex]} Luminance: ${p - 100}"
            binding.glSurfaceView.requestRender()
        })
        syncHslSliders()
    }

    private fun syncHslSliders() {
        val band = activePreset.hslBands[selectedHslIndex]
        val h = (band.hue * 100).toInt()
        val s = (band.saturation * 100).toInt()
        val l = (band.luminance * 100).toInt()
        binding.seekHslHue.progress = h + 100
        binding.seekHslSat.progress = s + 100
        binding.seekHslLum.progress = l + 100
        binding.tvHslHue.text = "${hslNames[selectedHslIndex]} Hue: $h"
        binding.tvHslSat.text = "${hslNames[selectedHslIndex]} Saturation: $s"
        binding.tvHslLum.text = "${hslNames[selectedHslIndex]} Luminance: $l"
    }

    private fun setupPresetControls() {
        binding.btnSavePreset.setOnClickListener { v ->
            pulseTap(v)
            val input = EditText(this).apply { hint = "Preset Name (e.g. Golden +35)" }
            AlertDialog.Builder(this)
                .setTitle("Save Master Preset")
                .setMessage("Saves Hardware + Ambiance + 8-Color HSL + Split Tone together.")
                .setView(input)
                .setPositiveButton("Save") { _, _ ->
                    val name = input.text.toString().trim().ifEmpty { "Custom ${System.currentTimeMillis() % 100}" }
                    val newPreset = activePreset.deepCopy(
                        newId = "custom_${System.currentTimeMillis()}",
                        newName = name,
                        builtIn = false
                    )
                    repo.saveCustomPreset(newPreset)
                    activePreset = newPreset
                    refreshPresetChips()
                    showHud("Saved Preset: $name")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.btnLoadLut.setOnClickListener { v ->
            pulseTap(v)
            lutPickerLauncher.launch(arrayOf("*/*"))
        }

        binding.btnExportPresets.setOnClickListener { v ->
            pulseTap(v)
            val json = repo.exportAllAsJson()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LuminaProPresets", json))
            showHud("All Presets JSON copied to clipboard")
        }

        refreshPresetChips()
    }

    private fun refreshPresetChips() {
        binding.presetChipsContainer.removeAllViews()
        val padH = (12 * resources.displayMetrics.density).toInt()
        val padV = (7 * resources.displayMetrics.density).toInt()
        val marginEnd = (8 * resources.displayMetrics.density).toInt()
        val activeBg = GradientDrawable().apply {
            setColor(accentColor())
            cornerRadius = 20 * resources.displayMetrics.density
        }

        repo.getAllPresets().forEach { preset ->
            val isActive = preset.id == activePreset.id
            val chip = TextView(this).apply {
                text = preset.name
                textSize = 11f
                setPadding(padH, padV, padH, padV)
                setTextColor(if (isActive) Color.BLACK else Color.WHITE)
                if (isActive) {
                    background = activeBg
                } else {
                    setBackgroundResource(R.drawable.bg_glass_pill)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, marginEnd, 0) }

                setOnClickListener {
                    pulseTap(this)
                    activePreset = preset.deepCopy()
                    applyPresetToEngine(activePreset)
                    refreshPresetChips()
                }
                if (!preset.isBuiltIn) {
                    setOnLongClickListener {
                        repo.deleteCustomPreset(preset.id)
                        refreshPresetChips()
                        showHud("Deleted ${preset.name}")
                        true
                    }
                }
            }
            binding.presetChipsContainer.addView(chip)
        }
    }

    private fun applyPresetToEngine(p: MasterPreset) {
        glRenderer.currentPreset = p
        cameraController.manualIso = p.iso
        cameraController.manualShutterNs = p.shutterNs
        cameraController.evSteps = p.evSteps
        cameraController.wbKelvin = p.wbKelvin
        cameraController.wbManual = p.wbManual
        cameraController.manualFocusDist = p.focusDistance
        cameraController.updatePreviewRequest()

        updateProfileSubtitle()
        binding.seekAmbiance.progress = (p.ambiance * 100).toInt() + 100
        binding.tvAmbianceVal.text = "Ambiance: ${(p.ambiance * 100).toInt()}"
        binding.seekGrain.progress = (p.grain * 100).toInt()
        binding.tvGrainVal.text = "Film Grain: ${(p.grain * 100).toInt()}%"
        binding.seekVignette.progress = (p.vignette * 100).toInt()
        binding.tvVignetteVal.text = "Vignette: ${(p.vignette * 100).toInt()}%"
        binding.seekSplitHi.progress = (p.splitHiSat * 100).toInt()
        binding.tvSplitHi.text = "Split Highlights: ${(p.splitHiSat * 100).toInt()}%"
        binding.seekSplitSh.progress = (p.splitShSat * 100).toInt()
        binding.tvSplitSh.text = "Split Shadows: ${(p.splitShSat * 100).toInt()}%"
        syncHslSliders()
        syncProSliderUI()
        binding.glSurfaceView.requestRender()
    }

    private fun updateProfileSubtitle() {
        val extra = when (captureMode) {
            CaptureMode.VIDEO -> if (appSettings.eisEnabled) "EIS Active" else "EIS Off"
            CaptureMode.PORTRAIT -> "${selectedBokeh.shortLabel} ${String.format("f/%.1f", portraitApertureF)}"
            CaptureMode.PHOTO -> aspectMode.label
        }
        binding.tvActiveProfile.text = "${activePreset.name} • $extra"
    }

    private fun loadCubeLut(uri: Uri) {
        ioExecutor.execute {
            try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val lut = CubeLutParser.parse(stream)
                    runOnUiThread {
                        if (lut != null) {
                            glRenderer.setCubeLut(lut)
                            activePreset.lutUri = uri.toString()
                            binding.glSurfaceView.requestRender()
                            showHud("Loaded ${lut.size}x 3D .cube LUT")
                        } else {
                            showHud("Invalid .cube LUT file")
                        }
                    }
                }
            } catch (_: Exception) {
                runOnUiThread { showHud("Failed to read .cube LUT") }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupViewfinderGestures() {
        var downX = 0f
        var downY = 0f
        var gestureMode = 0

        binding.glSurfaceView.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    gestureMode = 0
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX
                    val dy = downY - event.y
                    if (gestureMode == 0 && (abs(dx) > 30f || abs(dy) > 30f)) {
                        gestureMode = if (abs(dy) >= abs(dx)) 1 else 2
                    }
                    if (gestureMode == 1) {
                        val deltaEv = (dy / v.height) * 2.5f
                        glRenderer.softEvOffset = deltaEv.coerceIn(-2f, 2f)
                        cameraController.evSteps = (deltaEv * 6f).toInt()
                        cameraController.updatePreviewRequest()
                        binding.glSurfaceView.requestRender()
                        showHud("☀ EV: %+.1f".format(deltaEv))
                    } else if (gestureMode == 2) {
                        val frac = ((dx / v.width) + 0.5f).coerceIn(0f, 1f)
                        cameraController.manualFocusDist = frac * cameraController.minFocusDistance
                        cameraController.updatePreviewRequest()
                        glRenderer.showLoupe = true
                        binding.glSurfaceView.requestRender()
                        showHud("MF Focus: ${(frac * 100).toInt()}%")
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (gestureMode == 0) {
                        val normX = (event.x / v.width).coerceIn(0f, 1f)
                        val normY = (event.y / v.height).coerceIn(0f, 1f)
                        glRenderer.focusPointX = normX
                        glRenderer.focusPointY = 1f - normY
                        cameraController.triggerTapToFocus(normX, normY)

                        val absX = v.x + event.x - binding.focusIndicator.width / 2f
                        val absY = v.y + event.y - binding.focusIndicator.height / 2f
                        binding.focusIndicator.x = absX
                        binding.focusIndicator.y = absY
                        binding.focusIndicator.scaleX = 1.25f
                        binding.focusIndicator.scaleY = 1.25f
                        binding.focusIndicator.visibility = View.VISIBLE
                        binding.focusIndicator.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(150).withEndAction {
                            binding.focusIndicator.postDelayed({ binding.focusIndicator.visibility = View.GONE }, 1500)
                        }.start()

                        if (event.eventTime - event.downTime > 450L) {
                            cameraController.aeAfLocked = !cameraController.aeAfLocked
                            binding.tvAeAfLock.visibility = if (cameraController.aeAfLocked) View.VISIBLE else View.GONE
                            cameraController.updatePreviewRequest()
                        }
                    } else if (gestureMode == 2) {
                        binding.glSurfaceView.postDelayed({
                            glRenderer.showLoupe = false
                            binding.glSurfaceView.requestRender()
                        }, 1000)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val rgAccent = view.findViewById<RadioGroup>(R.id.rgAccentTheme)
        val swEis = view.findViewById<Switch>(R.id.swVideoEis)
        val rgGrid = view.findViewById<RadioGroup>(R.id.rgGrid)
        val swHorizon = view.findViewById<Switch>(R.id.swHorizonLevel)
        val swSound = view.findViewById<Switch>(R.id.swShutterSound)
        val swMirror = view.findViewById<Switch>(R.id.swMirrorFront)
        val rgPeak = view.findViewById<RadioGroup>(R.id.rgPeakingColor)
        val tvWarmth = view.findViewById<TextView>(R.id.tvSensorWarmth)
        val seekWarmth = view.findViewById<SeekBar>(R.id.seekSensorWarmth)
        val tvTint = view.findViewById<TextView>(R.id.tvSensorTint)
        val seekTint = view.findViewById<SeekBar>(R.id.seekSensorTint)
        val btnAbout = view.findViewById<TextView>(R.id.btnOpenAbout)

        rgAccent.check(
            when (appSettings.accentTheme) {
                AccentTheme.YELLOW -> R.id.rbThemeYellow
                AccentTheme.WHITE -> R.id.rbThemeWhite
                AccentTheme.LIGHT_GRAY -> R.id.rbThemeGray
                AccentTheme.GREEN -> R.id.rbThemeGreen
                AccentTheme.ICE_BLUE -> R.id.rbThemeBlue
            }
        )
        swEis.isChecked = appSettings.eisEnabled
        rgGrid.check(
            when (appSettings.gridMode) {
                GridMode.OFF -> R.id.rbGridOff
                GridMode.RULE_OF_THIRDS -> R.id.rbGrid3x3
                GridMode.GOLDEN_RATIO -> R.id.rbGridGolden
            }
        )
        swHorizon.isChecked = appSettings.horizonLevel
        swSound.isChecked = appSettings.shutterSound
        swMirror.isChecked = appSettings.mirrorFrontCamera
        rgPeak.check(
            when (appSettings.peakingColor) {
                PeakingColor.GREEN -> R.id.rbPeakGreen
                PeakingColor.RED -> R.id.rbPeakRed
                PeakingColor.YELLOW -> R.id.rbPeakYellow
            }
        )
        seekWarmth.progress = ((appSettings.sensorWarmthOffset * 100f) + 50f).toInt().coerceIn(0, 100)
        tvWarmth.text = "Warmth Offset: ${seekWarmth.progress - 50}"
        seekTint.progress = ((appSettings.sensorTintOffset * 100f) + 50f).toInt().coerceIn(0, 100)
        tvTint.text = "Tint Offset: ${seekTint.progress - 50}"

        seekWarmth.setOnSeekBarChangeListener(simpleSeekListener { p ->
            appSettings.sensorWarmthOffset = (p - 50) / 100f
            tvWarmth.text = "Warmth Offset: ${p - 50}"
            binding.glSurfaceView.requestRender()
        })
        seekTint.setOnSeekBarChangeListener(simpleSeekListener { p ->
            appSettings.sensorTintOffset = (p - 50) / 100f
            tvTint.text = "Tint Offset: ${p - 50}"
            binding.glSurfaceView.requestRender()
        })

        btnAbout.setOnClickListener { showAboutDialog() }

        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Apply") { _, _ ->
                appSettings.accentTheme = when (rgAccent.checkedRadioButtonId) {
                    R.id.rbThemeWhite -> AccentTheme.WHITE
                    R.id.rbThemeGray -> AccentTheme.LIGHT_GRAY
                    R.id.rbThemeGreen -> AccentTheme.GREEN
                    R.id.rbThemeBlue -> AccentTheme.ICE_BLUE
                    else -> AccentTheme.YELLOW
                }
                appSettings.eisEnabled = swEis.isChecked
                appSettings.gridMode = when (rgGrid.checkedRadioButtonId) {
                    R.id.rbGridOff -> GridMode.OFF
                    R.id.rbGridGolden -> GridMode.GOLDEN_RATIO
                    else -> GridMode.RULE_OF_THIRDS
                }
                appSettings.horizonLevel = swHorizon.isChecked
                appSettings.shutterSound = swSound.isChecked
                appSettings.mirrorFrontCamera = swMirror.isChecked
                appSettings.peakingColor = when (rgPeak.checkedRadioButtonId) {
                    R.id.rbPeakRed -> PeakingColor.RED
                    R.id.rbPeakYellow -> PeakingColor.YELLOW
                    else -> PeakingColor.GREEN
                }
                repo.saveSettings(appSettings)
                applySettingsToEngine()
                applyAccentTheme()
            }
            .show()
    }

    private fun showAboutDialog() {
        val aboutView = LayoutInflater.from(this).inflate(R.layout.dialog_about, null)
        AlertDialog.Builder(this)
            .setView(aboutView)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun applySettingsToEngine() {
        glRenderer.appSettings = appSettings
        cameraController.eisEnabled = appSettings.eisEnabled
        cameraController.updatePreviewRequest()
        binding.cameraOverlay.gridMode = appSettings.gridMode
        binding.cameraOverlay.showHorizon = appSettings.horizonLevel
        updateRawOrEisBadge()
        updateProfileSubtitle()
    }

    private fun accentColor(): Int = appSettings.accentTheme.colorInt()

    private fun applyAccentTheme() {
        val col = accentColor()
        val csl = ColorStateList.valueOf(col)
        val inactive = Color.parseColor("#9A9AA0")

        binding.cameraOverlay.accentColor = col
        binding.tvGestureHud.setTextColor(col)
        binding.tvAmbianceVal.setTextColor(col)
        binding.tvApertureVal.setTextColor(col)
        binding.btnResetPro.setTextColor(col)
        binding.btnExportPresets.setTextColor(col)

        binding.seekProValue.progressTintList = csl
        binding.seekAmbiance.progressTintList = csl
        binding.seekAperture.progressTintList = csl
        binding.seekHslHue.progressTintList = csl
        binding.seekHslSat.progressTintList = csl
        binding.seekHslLum.progressTintList = csl

        binding.focusIndicator.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 4 * resources.displayMetrics.density
            setStroke((1.8f * resources.displayMetrics.density).toInt(), col)
            setColor(Color.TRANSPARENT)
        }

        val activePill = GradientDrawable().apply {
            setColor(col)
            cornerRadius = 20 * resources.displayMetrics.density
        }
        binding.btnSavePreset.background = activePill
        binding.tvAeAfLock.background = activePill

        binding.btnModePhoto.setTextColor(if (captureMode == CaptureMode.PHOTO) col else inactive)
        binding.btnModePortrait.setTextColor(if (captureMode == CaptureMode.PORTRAIT) col else inactive)
        binding.btnModeVideo.setTextColor(if (captureMode == CaptureMode.VIDEO) col else inactive)

        val tabViews = listOf(binding.tabProCam, binding.tabAmbiance, binding.tabHsl, binding.tabPresets)
        tabViews.forEachIndexed { idx, tv ->
            tv.setTextColor(if (idx == activeTabIdx) col else inactive)
        }

        highlightActiveLensPill()
        highlightActiveBokehChip()
        updateRawOrEisBadge()
        refreshPresetChips()
    }

    private fun highlightActiveLensPill() {
        val lensViews = listOf(
            binding.btnLensMacro,
            binding.btnZoom05,
            binding.btnZoom1,
            binding.btnZoom2,
            binding.btnZoom3,
            binding.btnZoom5
        )
        lensViews.forEachIndexed { idx, tv ->
            if (idx == activeLensIdx) {
                tv.setBackgroundResource(R.drawable.bg_glass_circle)
                tv.setTextColor(accentColor())
            } else {
                tv.background = null
                tv.setTextColor(Color.WHITE)
            }
        }
    }

    private fun pulseTap(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        v.animate().scaleX(0.90f).scaleY(0.90f).setDuration(60).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
        }.start()
    }

    private fun showHud(msg: String) {
        binding.tvGestureHud.text = msg
        binding.tvGestureHud.alpha = 1f
        binding.tvGestureHud.visibility = View.VISIBLE
        binding.tvGestureHud.removeCallbacks(hideHudRunnable)
        binding.tvGestureHud.postDelayed(hideHudRunnable, 1700)
    }

    private fun simpleSeekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }

    override fun onResume() {
        super.onResume()
        binding.glSurfaceView.onResume()
        accelerometer?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        if (surfaceTexture != null) openCameraIfPermitted()
    }

    override fun onPause() {
        if (videoRecorder.isRecording) toggleVideoRecording()
        sensorManager?.unregisterListener(this)
        cameraController.closeCamera()
        cameraController.stopBackgroundThread()
        binding.glSurfaceView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        portraitProcessor.close()
        ioExecutor.shutdown()
        super.onDestroy()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_ACCELEROMETER) {
            val ax = event.values[0]
            val ay = event.values[1]
            val roll = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat()
            binding.cameraOverlay.rollDegrees = roll
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

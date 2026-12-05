package com.luminapro.cam.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.RggbChannelVector
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import com.luminapro.cam.model.BracketingMode
import com.luminapro.cam.model.CaptureMode
import com.luminapro.cam.model.LensType
import java.io.OutputStream

class Camera2Controller(
    private val context: Context,
    private val onPreviewSizeChosen: (Int, Int) -> Unit,
    private val onStatusMessage: (String) -> Unit
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var rawImageReader: ImageReader? = null
    private var characteristics: CameraCharacteristics? = null

    // Multi-Lens IDs auto-detected for Moto G31 (50MP Main + 8MP Ultra-Wide + 2MP Macro)
    private var mainBackId: String? = null
    private var ultraWideBackId: String? = null
    private var macroBackId: String? = null
    private var frontId: String? = null
    private var activeCameraId: String? = null

    var lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK
        private set
    var activeLensType: LensType = LensType.MAIN
        private set
    var captureMode: CaptureMode = CaptureMode.PHOTO
    var eisEnabled: Boolean = true

    var supportsRaw: Boolean = false
        private set
    var supportsManualSensor: Boolean = false
        private set
    var supportsEis: Boolean = false
        private set

    var isoRange: Range<Int> = Range(100, 3200)
        private set
    var exposureTimeRangeNs: Range<Long> = Range(125_000L, 1_000_000_000L)
        private set
    var evRange: Range<Int> = Range(-12, 12)
        private set
    var minFocusDistance: Float = 10f
        private set
    var minZoomRatio: Float = 1f
        private set
    var maxDigitalZoom: Float = 8f
        private set

    // Active Controls
    var manualIso: Int? = null
    var manualShutterNs: Long? = null
    var evSteps: Int = 0
    var wbKelvin: Int = 5500
    var wbManual: Boolean = false
    var manualFocusDist: Float? = null
    var zoomRatio: Float = 1f
    var flashMode: Int = 0 // 0=OFF, 1=AUTO, 2=ON
    var aeAfLocked: Boolean = false

    private var tapFocusHoldActive = false
    private val resumeAfRunnable = Runnable {
        if (!aeAfLocked && manualFocusDist == null) {
            tapFocusHoldActive = false
            updatePreviewRequest()
        }
    }

    private var pendingRawImage: Image? = null
    private var pendingRawResult: TotalCaptureResult? = null

    init {
        discoverMultiLenses()
    }

    private fun discoverMultiLenses() {
        val rearCandidates = mutableListOf<Triple<String, Float, Int>>() // (id, focalLength, maxPixels)
        try {
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    if (frontId == null) frontId = id
                } else if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    val focal = focals?.firstOrNull() ?: 4.0f
                    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val maxSz = map?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }
                    val pixels = if (maxSz != null) maxSz.width * maxSz.height else 0
                    rearCandidates.add(Triple(id, focal, pixels))
                }
            }
        } catch (_: Exception) {}

        if (rearCandidates.isNotEmpty()) {
            // Primary Main camera: ID "0" or highest resolution sensor
            mainBackId = rearCandidates.firstOrNull { it.first == "0" }?.first
                ?: rearCandidates.maxByOrNull { it.third }?.first

            val others = rearCandidates.filter { it.first != mainBackId }
            // Ultra-Wide (0.5x): smallest focal length among secondary rear cameras
            ultraWideBackId = others.filter { it.second < 2.8f }
                .minByOrNull { it.second }?.first
                ?: others.minByOrNull { it.second }?.first

            // Macro (2MP): remaining rear camera with smaller sensor / close focus
            macroBackId = others.filter { it.first != ultraWideBackId }
                .minByOrNull { it.third }?.first
        }
    }

    fun startBackgroundThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("LuminaCamera2BG").also { it.start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    fun stopBackgroundThread() {
        bgHandler?.removeCallbacks(resumeAfRunnable)
        bgThread?.quitSafely()
        try { bgThread?.join() } catch (_: InterruptedException) {}
        bgThread = null
        bgHandler = null
    }

    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture) {
        startBackgroundThread()
        val camId = resolveTargetCameraId() ?: return
        activeCameraId = camId
        val chars = manager.getCameraCharacteristics(camId)
        characteristics = chars
        inspectCapabilities(chars)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        // Optimal 1280x960 (4:3) or 1280x720 (16:9) for buttery smooth 30-60fps on Moto G31 Mali-G52
        val targetW = 1280
        val targetH = if (captureMode == CaptureMode.VIDEO) 720 else 960
        val previewSize = chooseOptimalPreviewSize(map?.getOutputSizes(SurfaceTexture::class.java), targetW, targetH)
        surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
        onPreviewSizeChosen(previewSize.width, previewSize.height)
        previewSurface = Surface(surfaceTexture)

        rawImageReader?.close()
        rawImageReader = null
        if (supportsRaw && captureMode == CaptureMode.PHOTO) {
            val rawSize = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
            if (rawSize != null) {
                rawImageReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        synchronized(this@Camera2Controller) {
                            pendingRawImage?.close()
                            pendingRawImage = img
                            tryWritePendingDng()
                        }
                    }, bgHandler)
                }
            }
        }

        try {
            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createSession()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, bgHandler)
        } catch (e: Exception) {
            onStatusMessage("Camera error: ${e.message}")
        }
    }

    fun selectLensAndZoom(lens: LensType, targetZoom: Float, surfaceTexture: SurfaceTexture) {
        if (lensFacing != CameraCharacteristics.LENS_FACING_BACK) {
            lensFacing = CameraCharacteristics.LENS_FACING_BACK
        }

        when (lens) {
            LensType.ULTRA_WIDE -> {
                // On Android 11+, if logical main camera natively supports <1.0x zoom, use it seamlessly!
                if (activeLensType == LensType.MAIN && minZoomRatio < 0.9f) {
                    zoomRatio = minZoomRatio.coerceAtLeast(0.5f)
                    updatePreviewRequest()
                    onStatusMessage("0.5x Ultra-Wide Active")
                    return
                }
                if (ultraWideBackId != null) {
                    activeLensType = LensType.ULTRA_WIDE
                    zoomRatio = 1f
                    manualFocusDist = null
                    closeCamera()
                    openCamera(surfaceTexture)
                    onStatusMessage("0.5x Ultra-Wide Lens")
                } else {
                    // Fallback: widest zoom possible on Main
                    activeLensType = LensType.MAIN
                    zoomRatio = minZoomRatio
                    updatePreviewRequest()
                    onStatusMessage("Widest Angle (${String.format("%.1fx", minZoomRatio)})")
                }
            }
            LensType.MACRO -> {
                if (macroBackId != null) {
                    activeLensType = LensType.MACRO
                    zoomRatio = 1f
                    manualFocusDist = null
                    closeCamera()
                    openCamera(surfaceTexture)
                    onStatusMessage("Dedicated Macro Lens")
                } else {
                    // Smart Macro fallback on Moto G31 if ROM hides ID 3/4: 2x + Close Focus
                    if (activeLensType != LensType.MAIN) {
                        activeLensType = LensType.MAIN
                        closeCamera()
                        openCamera(surfaceTexture)
                    }
                    zoomRatio = 2.0f
                    manualFocusDist = (minFocusDistance * 0.85f).coerceAtLeast(1f)
                    updatePreviewRequest()
                    onStatusMessage("Smart Macro Mode (Close Focus)")
                }
            }
            LensType.MAIN -> {
                val needReopen = activeLensType != LensType.MAIN
                activeLensType = LensType.MAIN
                manualFocusDist = null
                zoomRatio = targetZoom.coerceIn(1f, maxDigitalZoom)
                if (needReopen) {
                    closeCamera()
                    openCamera(surfaceTexture)
                } else {
                    updatePreviewRequest()
                }
            }
        }
    }

    fun switchCamera(surfaceTexture: SurfaceTexture) {
        closeCamera()
        lensFacing = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        activeLensType = LensType.MAIN
        zoomRatio = 1f
        manualFocusDist = null
        openCamera(surfaceTexture)
    }

    fun reopenForMode(mode: CaptureMode, surfaceTexture: SurfaceTexture) {
        captureMode = mode
        closeCamera()
        openCamera(surfaceTexture)
    }

    fun closeCamera() {
        bgHandler?.removeCallbacks(resumeAfRunnable)
        tapFocusHoldActive = false
        try {
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            rawImageReader?.close()
            rawImageReader = null
            pendingRawImage?.close()
            pendingRawImage = null
        } catch (_: Exception) {}
    }

    private fun resolveTargetCameraId(): String? {
        if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) return frontId ?: mainBackId
        return when (activeLensType) {
            LensType.ULTRA_WIDE -> ultraWideBackId ?: mainBackId
            LensType.MACRO -> macroBackId ?: mainBackId
            LensType.MAIN -> mainBackId
        }
    }

    private fun chooseOptimalPreviewSize(sizes: Array<Size>?, targetW: Int, targetH: Int): Size {
        if (sizes.isNullOrEmpty()) return Size(1280, 960)
        val targetAspect = targetW.toFloat() / targetH.toFloat()
        return sizes
            .filter { it.width <= 1440 && it.height <= 1080 }
            .minByOrNull { sz ->
                val aspectDiff = kotlin.math.abs((sz.width.toFloat() / sz.height.toFloat()) - targetAspect)
                val sizeDiff = kotlin.math.abs(sz.width - targetW) / 1000f
                aspectDiff * 4f + sizeDiff
            } ?: Size(1280, 960)
    }

    private fun inspectCapabilities(chars: CameraCharacteristics) {
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        supportsManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

        val stabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        supportsEis = stabModes.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_ON)

        isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
        exposureTimeRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(125_000L, 1_000_000_000L)
        evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-12, 12)
        minFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10f
        maxDigitalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)?.coerceAtLeast(5f) ?: 8f

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val zRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (zRange != null) {
                minZoomRatio = zRange.lower
                maxDigitalZoom = zRange.upper.coerceAtLeast(5f)
            } else {
                minZoomRatio = 1f
            }
        } else {
            minZoomRatio = 1f
        }
    }

    private fun createSession() {
        val cam = cameraDevice ?: return
        val surf = previewSurface ?: return
        val surfaces = mutableListOf(surf)
        rawImageReader?.surface?.let { surfaces.add(it) }

        val template = if (captureMode == CaptureMode.VIDEO) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
        try {
            previewRequestBuilder = cam.createCaptureRequest(template).apply {
                addTarget(surf)
            }
            @Suppress("DEPRECATION")
            cam.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updatePreviewRequest()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    onStatusMessage("Camera session failed")
                }
            }, bgHandler)
        } catch (e: Exception) {
            onStatusMessage("Session error: ${e.message}")
        }
    }

    fun updatePreviewRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        applyCommonControls(builder)
        try {
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {}
    }

    /**
     * Proper Camera2 Tap-to-Focus with 90° portrait sensor mapping & 3.5s focus hold
     */
    fun triggerTapToFocus(normX: Float, normY: Float) {
        val chars = characteristics ?: return
        val session = captureSession ?: return
        val b = previewRequestBuilder ?: return
        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        // Map portrait screen (normX, normY) to landscape 90° rotated sensor coordinates
        val sensorNormX = normY.coerceIn(0.05f, 0.95f)
        val sensorNormY = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
            (1f - normX).coerceIn(0.05f, 0.95f)
        } else {
            normX.coerceIn(0.05f, 0.95f)
        }

        val cx = (sensorNormX * activeRect.width()).toInt()
        val cy = (sensorNormY * activeRect.height()).toInt()
        val half = (minOf(activeRect.width(), activeRect.height()) * 0.08f).toInt().coerceAtLeast(100)
        val rect = Rect(
            (cx - half).coerceAtLeast(0),
            (cy - half).coerceAtLeast(0),
            (cx + half).coerceAtMost(activeRect.width()),
            (cy + half).coerceAtMost(activeRect.height())
        )
        val region = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1))

        bgHandler?.removeCallbacks(resumeAfRunnable)
        manualFocusDist = null
        tapFocusHoldActive = true

        try {
            // 1. Cancel any active AF first
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(b.build(), null, bgHandler)

            // 2. Apply metering region & trigger Auto Focus
            b.set(CaptureRequest.CONTROL_AF_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(b.build(), null, bgHandler)

            // 3. Keep AF locked on tapped point in repeating request
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(b.build(), null, bgHandler)

            // 4. Resume smooth Continuous AF after 3.5 seconds (unless AE/AF LOCK is ON)
            if (!aeAfLocked) {
                bgHandler?.postDelayed(resumeAfRunnable, 3500L)
            }
        } catch (_: Exception) {}
    }

    fun captureRawOrBracket(bracketingMode: BracketingMode) {
        val cam = cameraDevice ?: return
        val session = captureSession ?: return
        val rawSurface = rawImageReader?.surface ?: return

        try {
            when (bracketingMode) {
                BracketingMode.OFF -> {
                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rawSurface)
                        applyCommonControls(this)
                    }
                    session.capture(req.build(), rawCaptureCallback, bgHandler)
                }
                BracketingMode.EXPOSURE -> {
                    val evOffsets = listOf(-4, 0, 4)
                    val requests = evOffsets.map { offset ->
                        cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(rawSurface)
                            applyCommonControls(this)
                            val clamped = (evSteps + offset).coerceIn(evRange.lower, evRange.upper)
                            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped)
                        }.build()
                    }
                    session.captureBurst(requests, rawCaptureCallback, bgHandler)
                    onStatusMessage("HDR 3-Shot Bracketing captured")
                }
                BracketingMode.FOCUS -> {
                    val maxD = minFocusDistance.coerceAtLeast(1f)
                    val steps = listOf(0.15f * maxD, 0.50f * maxD, 0.85f * maxD)
                    val requests = steps.map { dist ->
                        cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(rawSurface)
                            applyCommonControls(this)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, dist)
                        }.build()
                    }
                    session.captureBurst(requests, rawCaptureCallback, bgHandler)
                    onStatusMessage("Macro 3-Shot Focus Bracketing captured")
                }
            }
        } catch (_: Exception) {}
    }

    private val rawCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            synchronized(this@Camera2Controller) {
                pendingRawResult = result
                tryWritePendingDng()
            }
        }
    }

    private fun tryWritePendingDng() {
        val img = pendingRawImage ?: return
        val res = pendingRawResult ?: return
        val chars = characteristics ?: return

        try {
            val name = "LUMINA_RAW_${System.currentTimeMillis()}.dng"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/LuminaPro")
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                val os: OutputStream? = context.contentResolver.openOutputStream(uri)
                os?.use { out ->
                    DngCreator(chars, res).use { dng -> dng.writeImage(out, img) }
                }
            }
        } catch (_: Exception) {
        } finally {
            img.close()
            pendingRawImage = null
            pendingRawResult = null
        }
    }

    private fun applyCommonControls(b: CaptureRequest.Builder) {
        // Hardware ISP Bypass: disable harsh Android oversharpening
        b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)

        // Electronic Image Stabilization (EIS) for smooth video
        if (captureMode == CaptureMode.VIDEO && eisEnabled && supportsEis) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        } else {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        }

        // Video Torch vs Photo Flash
        if (captureMode == CaptureMode.VIDEO) {
            b.set(
                CaptureRequest.FLASH_MODE,
                if (flashMode == 2) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
        }

        // Manual ISO / Shutter vs Auto Exposure
        if (supportsManualSensor && (manualIso != null || manualShutterNs != null)) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val isoVal = (manualIso ?: 200).coerceIn(isoRange.lower, isoRange.upper)
            val shutterVal = (manualShutterNs ?: 16_666_666L).coerceIn(exposureTimeRangeNs.lower, exposureTimeRangeNs.upper)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, isoVal)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterVal)
        } else {
            val aeMode = if (captureMode == CaptureMode.VIDEO) {
                CaptureRequest.CONTROL_AE_MODE_ON
            } else {
                when (flashMode) {
                    1 -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                    2 -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                    else -> CaptureRequest.CONTROL_AE_MODE_ON
                }
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps.coerceIn(evRange.lower, evRange.upper))
        }

        b.set(CaptureRequest.CONTROL_AE_LOCK, aeAfLocked)

        // Reliable AutoFocus / Manual Focus
        val mf = manualFocusDist
        if (mf != null && minFocusDistance > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, mf.coerceIn(0f, minFocusDistance))
        } else if (!aeAfLocked && !tapFocusHoldActive) {
            val afMode = if (captureMode == CaptureMode.VIDEO) {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            } else {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            b.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        // White Balance
        if (wbManual) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinToRggb(wbKelvin))
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }

        // Optical / Digital Zoom (supports 0.5x to 5x+)
        val clampedZoom = zoomRatio.coerceIn(minZoomRatio, maxDigitalZoom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
        } else {
            val active = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (active != null && clampedZoom >= 1f) {
                val cropW = (active.width() / clampedZoom).toInt()
                val cropH = (active.height() / clampedZoom).toInt()
                val left = (active.width() - cropW) / 2
                val top = (active.height() - cropH) / 2
                b.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
            }
        }
    }

    private fun kelvinToRggb(kelvin: Int): RggbChannelVector {
        val temp = (kelvin.coerceIn(2000, 10000) / 100f)
        val red = if (temp <= 66f) 1.0f else (1.292936f * Math.pow((temp - 60f).toDouble(), -0.1332047592)).toFloat()
        val green = if (temp <= 66f) {
            (0.39008157f * kotlin.math.ln(temp.toDouble()) - 0.63184144f).toFloat()
        } else {
            (1.12989086f * Math.pow((temp - 60f).toDouble(), -0.0755148492)).toFloat()
        }
        val blue = when {
            temp >= 66f -> 1.0f
            temp <= 19f -> 0.5f
            else -> (0.54320679f * kotlin.math.ln((temp - 10f).toDouble()) - 1.19625409f).toFloat()
        }
        return RggbChannelVector(
            (red * 1.8f).coerceIn(0.6f, 3.0f),
            (green * 1.0f).coerceIn(0.6f, 2.0f),
            (green * 1.0f).coerceIn(0.6f, 2.0f),
            (blue * 1.8f).coerceIn(0.6f, 3.0f)
        )
    }
}

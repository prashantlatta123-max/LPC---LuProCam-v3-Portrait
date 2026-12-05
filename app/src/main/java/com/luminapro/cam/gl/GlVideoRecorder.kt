package com.luminapro.cam.gl

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class GlVideoRecorder(private val context: Context) {

    var videoWidth: Int = 720
        private set
    var videoHeight: Int = 1280
        private set

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var tempFile: File? = null

    var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private set
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var hasAudio = false

    private val recording = AtomicBoolean(false)
    private val muxerLock = Any()
    private val videoBufferInfo = MediaCodec.BufferInfo()
    private var audioThread: Thread? = null

    val isRecording: Boolean
        get() = recording.get()

    @SuppressLint("MissingPermission")
    fun start(width: Int, height: Int, recordAudio: Boolean): Boolean {
        if (recording.get()) return false
        // Ensure dimensions are multiples of 16 for MediaTek Helio G85 H.264 encoder
        videoWidth = ((width.coerceIn(480, 1080)) / 16) * 16
        videoHeight = ((height.coerceIn(480, 1920)) / 16) * 16
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false
        hasAudio = false

        return try {
            val filename = "LUMINA_VID_${System.currentTimeMillis()}.mp4"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, filename)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/LuminaPro")
                }
                outputUri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                pfd = outputUri?.let { context.contentResolver.openFileDescriptor(it, "rw") }
                val fd = pfd?.fileDescriptor ?: return false
                muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "LuminaPro")
                if (!dir.exists()) dir.mkdirs()
                val f = File(dir, filename)
                tempFile = f
                outputUri = Uri.fromFile(f)
                muxer = MediaMuxer(f.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            // 1. Setup Hardware H.264 Video Encoder
            val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = createInputSurface()
                start()
            }

            // 2. Setup Optional AAC Audio Encoder
            if (recordAudio) {
                try {
                    val sampleRate = 44100
                    val minBuf = AudioRecord.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    if (minBuf > 0) {
                        val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
                        }
                        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                            configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            start()
                        }
                        audioRecord = AudioRecord(
                            MediaRecorder.AudioSource.CAMCORDER,
                            sampleRate,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            minBuf * 2
                        )
                        if (audioRecord?.state == AudioRecord.STATE_INITIALIZED) {
                            hasAudio = true
                            audioRecord?.startRecording()
                            startAudioLoop(minBuf)
                        } else {
                            releaseAudioOnly()
                        }
                    }
                } catch (_: Exception) {
                    releaseAudioOnly()
                }
            }

            recording.set(true)
            true
        } catch (_: Exception) {
            stop()
            false
        }
    }

    /**
     * Called on GL thread to create the shared EGLWindowSurface for the MediaCodec input Surface
     */
    fun ensureEglSurface(display: EGLDisplay, config: EGLConfig): Boolean {
        if (!recording.get()) return false
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) return true
        val surf = inputSurface ?: return false
        eglDisplay = display
        val attrs = intArrayOf(EGL14.EGL_NONE)
        encoderEglSurface = EGL14.eglCreateWindowSurface(display, config, surf, attrs, 0)
        return encoderEglSurface != EGL14.EGL_NO_SURFACE
    }

    fun submitVideoFrame(timestampNs: Long) {
        if (!recording.get() || encoderEglSurface == EGL14.EGL_NO_SURFACE) return
        EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, timestampNs)
        EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
        drainVideoEncoder(endOfStream = false)
    }

    fun releaseEglSurfaceOnGlThread() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
        }
        encoderEglSurface = EGL14.EGL_NO_SURFACE
    }

    fun stop(): Uri? {
        if (!recording.compareAndSet(true, false)) return outputUri

        try {
            audioThread?.join(500)
        } catch (_: Exception) {}
        audioThread = null
        releaseAudioOnly()

        try {
            videoEncoder?.signalEndOfInputStream()
            drainVideoEncoder(endOfStream = true)
        } catch (_: Exception) {}

        try {
            videoEncoder?.stop()
            videoEncoder?.release()
        } catch (_: Exception) {}
        videoEncoder = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {}
        inputSurface = null

        synchronized(muxerLock) {
            try {
                if (muxerStarted) muxer?.stop()
                muxer?.release()
            } catch (_: Exception) {}
            muxer = null
            muxerStarted = false
        }

        try { pfd?.close() } catch (_: Exception) {}
        pfd = null

        return outputUri
    }

    private fun startAudioLoop(bufSize: Int) {
        audioThread = Thread {
            val pcm = ByteArray(bufSize)
            val info = MediaCodec.BufferInfo()
            while (recording.get()) {
                val rec = audioRecord ?: break
                val enc = audioEncoder ?: break
                val read = rec.read(pcm, 0, pcm.size)
                if (read > 0) {
                    val inIdx = enc.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = enc.getInputBuffer(inIdx)
                        inBuf?.clear()
                        inBuf?.put(pcm, 0, read)
                        enc.queueInputBuffer(inIdx, 0, read, System.nanoTime() / 1000L, 0)
                    }
                }
                drainAudioEncoder(enc, info)
            }
        }.apply { start() }
    }

    private fun drainAudioEncoder(enc: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val outIdx = enc.dequeueOutputBuffer(info, 0)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (!muxerStarted && audioTrackIndex < 0) {
                        audioTrackIndex = muxer?.addTrack(enc.outputFormat) ?: -1
                        tryStartMuxerLocked()
                    }
                }
            } else if (outIdx >= 0) {
                val outBuf = enc.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    synchronized(muxerLock) {
                        if (muxerStarted && audioTrackIndex >= 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer?.writeSampleData(audioTrackIndex, outBuf, info)
                        }
                    }
                }
                enc.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    private fun drainVideoEncoder(endOfStream: Boolean) {
        val enc = videoEncoder ?: return
        while (true) {
            val outIdx = enc.dequeueOutputBuffer(videoBufferInfo, if (endOfStream) 10_000 else 0)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (!muxerStarted && videoTrackIndex < 0) {
                        videoTrackIndex = muxer?.addTrack(enc.outputFormat) ?: -1
                        tryStartMuxerLocked()
                    }
                }
            } else if (outIdx >= 0) {
                val outBuf = enc.getOutputBuffer(outIdx)
                if (outBuf != null && videoBufferInfo.size > 0 && (videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    synchronized(muxerLock) {
                        if (muxerStarted && videoTrackIndex >= 0) {
                            outBuf.position(videoBufferInfo.offset)
                            outBuf.limit(videoBufferInfo.offset + videoBufferInfo.size)
                            muxer?.writeSampleData(videoTrackIndex, outBuf, videoBufferInfo)
                        }
                    }
                }
                enc.releaseOutputBuffer(outIdx, false)
                if ((videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }
    }

    private fun tryStartMuxerLocked() {
        val ready = if (hasAudio) (videoTrackIndex >= 0 && audioTrackIndex >= 0) else (videoTrackIndex >= 0)
        if (ready && !muxerStarted) {
            muxer?.start()
            muxerStarted = true
        }
    }

    private fun releaseAudioOnly() {
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioEncoder?.stop(); audioEncoder?.release() } catch (_: Exception) {}
        audioEncoder = null
        hasAudio = false
    }
}

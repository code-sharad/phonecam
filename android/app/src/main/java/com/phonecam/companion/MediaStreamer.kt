package com.phonecam.companion

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure JVM math helper computing aspect-preserving, rotation-correct OpenGL texture transforms
 * from Camera2 SurfaceTexture buffers into encoder or preview outputs.
 *
 * All matrices are 16-element column-major OpenGL 4x4 matrices.
 * Vertex shader contract:
 *   gl_Position = uMVPMatrix * aPosition;
 *   vTexCoord = (uSTMatrix * (uCropMatrix * aTexCoord)).xy;
 *
 * By keeping uMVPMatrix as Identity and applying display rotation, optional front mirroring,
 * and isotropic pixel-space scaling inside uCropMatrix, every output pixel is strictly 1:1 square
 * regardless of whether SurfaceTexture.getTransformMatrix() swaps axes (e.g., Samsung Camera2).
 */
object MediaTransform {
    enum class ScaleMode {
        /** Center-crop to fill output with no black bars and strictly 1:1 square pixels. */
        COVER,

        /** Center-fit inside output with strictly 1:1 square pixels. */
        FIT,
    }

    data class Result(
        val cropMatrix: FloatArray,
        val mvpMatrix: FloatArray,
        val srcW: Float,
        val srcH: Float,
        val displayRotDeg: Int,
        val isStSwapped: Boolean,
        val scale: Float,
    )

    data class Viewport(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
    )

    fun identity(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )

    fun isAxisSwapped(stMatrix: FloatArray): Boolean =
        abs(stMatrix[1]) > abs(stMatrix[0])

    fun normalizeRotation(deg: Int): Int =
        ((deg % 360) + 360) % 360

    fun compute(
        camW: Int,
        camH: Int,
        stMatrix: FloatArray,
        sensorOrientation: Int,
        requestedRotation: Int,
        isFront: Boolean,
        mirrorFront: Boolean,
        outW: Int,
        outH: Int,
        scaleMode: ScaleMode = ScaleMode.COVER,
    ): Result {
        require(stMatrix.size == 16) { "stMatrix must have 16 elements" }
        require(camW > 0 && camH > 0) { "Camera dimensions must be positive: ${camW}x$camH" }
        require(outW > 0 && outH > 0) { "Output dimensions must be positive: ${outW}x$outH" }
        // sensorOrientation is accepted for callers/diagnostics; SurfaceTexture.getTransformMatrix
        // already encodes whether the HAL pre-rotated the buffer axes.
        val _ignoredSensorOrient = sensorOrientation

        val isSwapped = isAxisSwapped(stMatrix)
        val rawSrcW = hypot((stMatrix[0] * camW).toDouble(), (stMatrix[1] * camH).toDouble()).toFloat()
        val rawSrcH = hypot((stMatrix[4] * camW).toDouble(), (stMatrix[5] * camH).toDouble()).toFloat()
        val srcW = if (rawSrcW > 1e-3f && rawSrcH > 1e-3f) rawSrcW else camW.toFloat()
        val srcH = if (rawSrcW > 1e-3f && rawSrcH > 1e-3f) rawSrcH else camH.toFloat()

        val reqRot = normalizeRotation(requestedRotation)
        // When SurfaceTexture has already rotated the landscape sensor buffer into upright
        // portrait logical (u, v) space (as verified empirically on Samsung Galaxy M56 Camera2):
        //   reqRot == 0   (1920x1080) -> displayRotDeg = 90  (full-frame 16:9 landscape, top-RIGHT / left edge UP)
        //   reqRot == 90  (1080x1920) -> displayRotDeg = 0   (full-frame 9:16 portrait, upright)
        //   reqRot == 180 (1920x1080) -> displayRotDeg = 270 (full-frame 16:9 landscape, top-LEFT / right edge UP)
        //   reqRot == 270 (1080x1920) -> displayRotDeg = 180 (full-frame 9:16 portrait, upside-down)
        // Every rotation uses 100% of the sensor FOV (scale = 1.0, zero crop, zero stretch).
        // When stMatrix does not swap axes (raw landscape logical space), apply reqRot directly.
        val displayRotDeg = if (isSwapped) {
            normalizeRotation(90 - reqRot)
        } else {
            when (reqRot) {
                90 -> 90
                180 -> 180
                270 -> 270
                else -> 0
            }
        }

        val effOutW = if (displayRotDeg == 90 || displayRotDeg == 270) outH.toFloat() else outW.toFloat()
        val effOutH = if (displayRotDeg == 90 || displayRotDeg == 270) outW.toFloat() else outH.toFloat()

        val scale = when (scaleMode) {
            ScaleMode.COVER -> max(effOutW / srcW, effOutH / srcH)
            ScaleMode.FIT -> min(effOutW / srcW, effOutH / srcH)
        }

        val mirrorX = isFront && mirrorFront
        val ax = if (mirrorX) -outW.toFloat() else outW.toFloat()
        val ay = outH.toFloat()
        val invW = 1f / (scale * srcW)
        val invH = 1f / (scale * srcH)

        // Affine map from output UV (ox, oy) in [0,1]^2 -> logical source UV (u, v) in [0,1]^2.
        // Applying R_ccw(displayRotDeg) maps output space backward into source space so the
        // rendered image is rotated clockwise by displayRotDeg.
        val m00: Float
        val m01: Float
        val m10: Float
        val m11: Float
        when (displayRotDeg) {
            90 -> {
                m00 = 0f
                m01 = -ay * invW
                m10 = ax * invH
                m11 = 0f
            }
            180 -> {
                m00 = -ax * invW
                m01 = 0f
                m10 = 0f
                m11 = -ay * invH
            }
            270 -> {
                m00 = 0f
                m01 = ay * invW
                m10 = -ax * invH
                m11 = 0f
            }
            else -> {
                m00 = ax * invW
                m01 = 0f
                m10 = 0f
                m11 = ay * invH
            }
        }
        val tx = 0.5f - 0.5f * (m00 + m01)
        val ty = 0.5f - 0.5f * (m10 + m11)

        val crop = floatArrayOf(
            m00, m10, 0f, 0f,
            m01, m11, 0f, 0f,
            0f, 0f, 1f, 0f,
            tx, ty, 0f, 1f,
        )

        return Result(
            cropMatrix = crop,
            mvpMatrix = identity(),
            srcW = srcW,
            srcH = srcH,
            displayRotDeg = displayRotDeg,
            isStSwapped = isSwapped,
            scale = scale,
        )
    }

    /**
     * Computes a centered OpenGL viewport preserving contentW/contentH inside surfaceW x surfaceH.
     */
    fun computeFitViewport(
        contentW: Int,
        contentH: Int,
        surfaceW: Int,
        surfaceH: Int,
    ): Viewport {
        if (contentW <= 0 || contentH <= 0 || surfaceW <= 0 || surfaceH <= 0) {
            return Viewport(0, 0, max(0, surfaceW), max(0, surfaceH))
        }
        val contentAspect = contentW.toFloat() / contentH.toFloat()
        val surfaceAspect = surfaceW.toFloat() / surfaceH.toFloat()
        val vpW: Int
        val vpH: Int
        if (contentAspect > surfaceAspect) {
            vpW = surfaceW
            vpH = max(1, (surfaceW / contentAspect).roundToInt())
        } else {
            vpH = surfaceH
            vpW = max(1, (surfaceH * contentAspect).roundToInt())
        }
        val vpX = (surfaceW - vpW) / 2
        val vpY = (surfaceH - vpH) / 2
        return Viewport(vpX, vpY, vpW, vpH)
    }

    /**
     * Applies a 4x4 column-major affine matrix to 2D point (x, y, 0, 1).
     */
    fun transformPoint(m: FloatArray, x: Float, y: Float): Pair<Float, Float> {
        val outX = m[0] * x + m[4] * y + m[12]
        val outY = m[1] * x + m[5] * y + m[13]
        return outX to outY
    }

    /**
     * Maps normalized display coordinates (normX left->right, normY top->bottom) into
     * normalized camera buffer UV coordinates [0,1]^2 for tap-to-focus metering.
     */
    fun mapNormalizedPointToBufferUv(
        normX: Float,
        normY: Float,
        cropMatrix: FloatArray,
        stMatrix: FloatArray,
    ): Pair<Float, Float> {
        val ox = normX.coerceIn(0f, 1f)
        val oy = (1f - normY.coerceIn(0f, 1f))
        val (u, v) = transformPoint(cropMatrix, ox, oy)
        val (bufU, bufV) = transformPoint(stMatrix, u, v)
        return bufU.coerceIn(0f, 1f) to bufV.coerceIn(0f, 1f)
    }
}

/**
 * Captures Camera2 video (aspect-preserved and rotated via EGL/GLES2 into H.264 Annex-B)
 * and/or 48 kHz mono microphone audio (AAC-LC wrapped in 7-byte ADTS headers) anchored to
 * a single monotonic clock origin (`SystemClock.elapsedRealtimeNanos()`).
 *
 * Also supports an optional local preview Surface rendered from the same OES texture on
 * the GL thread (zero extra Camera2 stream, zero CPU copy) and live studio camera controls.
 */
class MediaStreamer(
    private val context: Context,
    private val config: StreamConfig,
    private val onFrame: (type: Byte, ptsUs: Long, payload: ByteArray) -> Unit,
    private val onStopped: (reason: String) -> Unit,
    private val onCapabilities: (CameraCapabilities) -> Unit = {},
    initialMirrorFront: Boolean = true,
    initialLookParams: StudioLook.Params = StudioLook.Params(),
    private val externalOutputSurface: Surface? = null,
    private val onExternalFrameSent: (() -> Unit)? = null,
) {
    data class StreamConfig(
        val mode: String,
        val lens: String,
        val rotation: Int,
        val quality: String,
        val bitrateMbps: Int,
        val fps: Int,
        val audio: Boolean,
        val codec: String = "h264",
    )

    data class StartedInfo(
        val width: Int,
        val height: Int,
        val fps: Int,
        val audio: Boolean,
        val audioHz: Int,
        val audioChannels: Int,
        val codec: String = "h264",
    )

    data class CameraCapabilities(
        val minZoom: Float = 1f,
        val maxZoom: Float = 1f,
        val torchSupported: Boolean = false,
        val exposureMin: Int = 0,
        val exposureMax: Int = 0,
        val exposureStep: Float = 1f / 3f,
        val focusSupported: Boolean = false,
    )

    data class StopSummary(
        val videoFrames: Long = 0L,
        val audioFrames: Long = 0L,
        val audioDroppedChunks: Long = 0L,
        val lastVideoPtsUs: Long = -1L,
        val lastAudioPtsUs: Long = -1L,
    )

    class StreamStartException(val code: String, message: String, cause: Throwable? = null) :
        Exception(message, cause)

    private val stopped = AtomicBoolean(false)
    private val draining = AtomicBoolean(false)
    private val mediaEnabled = AtomicBoolean(false)
    private val stopNotified = AtomicBoolean(false)
    private val stopLock = Any()
    private val emittedVideoFrames = AtomicLong(0L)
    private val emittedAudioFrames = AtomicLong(0L)
    private val audioDroppedChunks = AtomicLong(0L)
    private val lastAudioPtsUsRef = AtomicLong(-1L)
    private var pendingRepeatingRequest: Pair<CameraDevice, Surface>? = null
    private var pendingAudioAutoStop: Boolean? = null

    @Volatile
    private var originNs: Long = 0L

    // Video state
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var videoDrainThread: Thread? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraCharacteristics: CameraCharacteristics? = null
    private var cameraInputSurface: Surface? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var videoEncoder: MediaCodec? = null
    private var encoderInputSurface: Surface? = null
    private var activeFpsRange: Range<Int>? = null
    private var sensorOrientation: Int = 0
    private var cameraWidth: Int = 0
    private var cameraHeight: Int = 0
    private var outputWidth: Int = 0
    private var outputHeight: Int = 0

    // Camera2 control state (guarded by controlLock)
    private val controlLock = Any()
    private var zoomRatio: Float = 1f
    private var minZoom: Float = 1f
    private var maxZoom: Float = 1f
    private var torchSupported: Boolean = false
    private var torchEnabled: Boolean = false
    private var exposureEv: Int = 0
    private var exposureMin: Int = 0
    private var exposureMax: Int = 0
    private var aeAfLocked: Boolean = false
    private var activeAfRegions: Array<MeteringRectangle>? = null
    private var activeAeRegions: Array<MeteringRectangle>? = null
    private var manualAfMode: Boolean = false
    private var activeArraySize: Rect? = null
    private var maxAfRegions: Int = 0
    private var maxAeRegions: Int = 0
    private val tuning = CaptureTuning(config.fps)
    private val faceLight = FaceLight()
    @Volatile private var lightTarget: FaceLight.Target? = null
    private var lastLightSample = 0L
    private var lastLightSeen = 0L
    private var faceDetectionMode: Int? = null
    private var supportsContinuousVideoAf: Boolean = false
    private var supportsAutoAf: Boolean = false
    private var supportsAeLock: Boolean = false
    private var supportsAwbLock: Boolean = false

    private val resetFocusRunnable = Runnable {
        if (stopped.get()) return@Runnable
        synchronized(controlLock) {
            if (aeAfLocked) return@Runnable
            manualAfMode = false
            activeAfRegions = null
            activeAeRegions = null
        }
        applyRepeatingRequest()
    }

    // Transform, mirror & Studio Look state
    @Volatile
    private var currentRotation: Int = config.rotation

    @Volatile
    private var mirrorFront: Boolean = initialMirrorFront

    @Volatile
    private var lookParams: StudioLook.Params = initialLookParams.clamped()

    @Volatile
    private var compareBypass: Boolean = false

    @Volatile
    private var transformDirty: Boolean = true
    private var loggedVideoInit: Boolean = false
    private val lastStMatrixSnapshot = FloatArray(16)
    private val lastCropMatrixSnapshot = MediaTransform.identity()
    private val matrixSnapshotLock = Any()

    // EGL state (confined to glThread)
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewSurfaceRef: Surface? = null
    private var previewWidth: Int = 0
    private var previewHeight: Int = 0
    private var oesTextureId: Int = 0
    private var adaptiveColor: AdaptiveColor? = null
    private var uCorrection = -1
    private var uAdaptive = -1
    private var glProgram: Int = 0
    private var uMvpHandle: Int = -1
    private var uStHandle: Int = -1
    private var uCropHandle: Int = -1
    private var uFaceHandle = -1
    private var uFillHandle = -1
    private var uTexelSizeHandle: Int = -1
    private var uLookModeHandle: Int = -1
    private var uLookIntensityHandle: Int = -1
    private var uBrightnessHandle: Int = -1
    private var uWarmthHandle: Int = -1
    private var uVignetteHandle: Int = -1
    private var aPosHandle: Int = -1
    private var aTexHandle: Int = -1
    private val mvpMatrix = MediaTransform.identity()
    private val stMatrix = MediaTransform.identity()
    private val lastTransformStMatrix = FloatArray(16)
    private var hasTransformStMatrix = false
    private val cropMatrix = MediaTransform.identity()
    private var lastSubmittedVideoPtsUs: Long = -1L

    @Volatile
    private var spsPpsAnnexB: ByteArray? = null

    @Volatile
    private var activeVideoCodec: String = "h264"

    @Volatile
    private var lastEmittedVideoPtsUs: Long = -1L

    // Audio state
    private var audioRecord: AudioRecord? = null
    private var audioEncoder: MediaCodec? = null
    private var audioThread: Thread? = null

    fun start(): StartedInfo {
        validateConfig(config)
        originNs = SystemClock.elapsedRealtimeNanos()

        if (config.mode == "test") {
            try {
                startAudioPipeline(autoStopAfterTest = true, deferStart = true)
            } catch (e: StreamStartException) {
                stopInternal(notify = false, reason = "mic_error")
                throw e
            } catch (e: Exception) {
                stopInternal(notify = false, reason = "mic_error")
                throw StreamStartException("mic_unavailable", "Unable to start microphone: ${e.message}", e)
            }
            return StartedInfo(
                width = 0,
                height = 0,
                fps = 0,
                audio = true,
                audioHz = Protocol.AUDIO_SAMPLE_RATE,
                audioChannels = Protocol.AUDIO_CHANNELS,
            )
        }

        val (outW, outH) = try {
            startVideoPipeline()
        } catch (e: StreamStartException) {
            stopInternal(notify = false, reason = "camera_error")
            throw e
        } catch (e: Exception) {
            stopInternal(notify = false, reason = "camera_unavailable")
            throw StreamStartException("camera_unavailable", "Unable to start camera: ${e.message}", e)
        }

        if (config.audio && externalOutputSurface == null) {
            try {
                startAudioPipeline(autoStopAfterTest = false, deferStart = true)
            } catch (e: StreamStartException) {
                stopInternal(notify = false, reason = "mic_error")
                throw e
            } catch (e: Exception) {
                stopInternal(notify = false, reason = "mic_error")
                throw StreamStartException("mic_unavailable", "Unable to start microphone: ${e.message}", e)
            }
        }

        // For external output surfaces (WebRTC), start repeating immediately because
        // libwebrtc owns framing and SDP negotiation precedes media flow.
        if (externalOutputSurface != null) {
            beginStreaming()
        }

        return StartedInfo(
            width = outW,
            height = outH,
            fps = config.fps,
            audio = config.audio,
            audioHz = Protocol.AUDIO_SAMPLE_RATE,
            audioChannels = Protocol.AUDIO_CHANNELS,
            codec = activeVideoCodec,
        )
    }

    /**
     * Releases the media gate and begins camera/audio emission.
     * Calling this only after queueing the control `started` message guarantees
     * zero media packets ever precede the start acknowledgement.
     */
    fun beginStreaming() {
        if (stopped.get() || !mediaEnabled.compareAndSet(false, true)) return
        val repeat = pendingRepeatingRequest
        pendingRepeatingRequest = null
        val session = captureSession
        val cHandler = cameraHandler
        if (repeat != null && session != null && cHandler != null && !stopped.get()) {
            try {
                submitRepeating(session, repeat.first, repeat.second, cHandler)
            } catch (e: Exception) {
                if (!stopped.get()) {
                    Log.e(TAG, "Failed starting repeating capture request", e)
                    stopAsync("camera_error")
                }
            }
        }
        val audioAutoStop = pendingAudioAutoStop
        pendingAudioAutoStop = null
        val record = audioRecord
        val codec = audioEncoder
        if (audioAutoStop != null && record != null && codec != null && !stopped.get()) {
            val audioStartOffsetUs = max(0L, (SystemClock.elapsedRealtimeNanos() - originNs) / 1_000L)
            audioThread = Thread(
                { runAudioLoop(record, codec, audioStartOffsetUs, audioAutoStop) },
                "phonecam-audio",
            ).apply {
                isDaemon = true
                start()
            }
        }
    }

    fun stop() {
        stopInternal(notify = false, reason = "requested", drain = false)
    }

    fun stopAndDrain(timeoutMs: Long = 2_000L): StopSummary {
        stopInternal(notify = false, reason = "requested", drain = true, drainTimeoutMs = timeoutMs)
        return stopSummary()
    }

    fun stopSummary(): StopSummary = StopSummary(
        videoFrames = emittedVideoFrames.get(),
        audioFrames = emittedAudioFrames.get(),
        audioDroppedChunks = audioDroppedChunks.get(),
        lastVideoPtsUs = lastEmittedVideoPtsUs,
        lastAudioPtsUs = lastAudioPtsUsRef.get(),
    )

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int) {
        if (stopped.get() || width <= 0 || height <= 0 || !surface.isValid) {
            return
        }
        val handler = glHandler ?: return
        handler.post {
            if (stopped.get() || eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) {
                return@post
            }
            if (!surface.isValid) {
                return@post
            }
            if (previewSurfaceRef === surface && previewEglSurface != EGL14.EGL_NO_SURFACE) {
                previewWidth = width
                previewHeight = height
                return@post
            }
            destroyPreviewSurfaceLocked()
            val cfg = eglConfig ?: return@post
            try {
                val surfAttribs = intArrayOf(EGL14.EGL_NONE)
                val newSurf = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, surfAttribs, 0)
                if (newSurf != EGL14.EGL_NO_SURFACE) {
                    previewEglSurface = newSurf
                    previewSurfaceRef = surface
                    previewWidth = width
                    previewHeight = height
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to attach preview EGL surface: ${e.message}")
                destroyPreviewSurfaceLocked()
            }
        }
    }

    fun detachPreviewSurface() {
        val handler = glHandler ?: return
        if (Thread.currentThread() == glThread) {
            destroyPreviewSurfaceLocked()
            return
        }
        val latch = CountDownLatch(1)
        val posted = handler.post {
            destroyPreviewSurfaceLocked()
            latch.countDown()
        }
        if (posted) {
            try {
                latch.await(400, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun setZoomRatio(ratio: Float) {
        if (stopped.get()) return
        synchronized(controlLock) {
            zoomRatio = ratio.coerceIn(minZoom, maxZoom)
        }
        cameraHandler?.post { applyRepeatingRequest() }
    }

    fun setTorchEnabled(enabled: Boolean) {
        if (stopped.get()) return
        val allowed = synchronized(controlLock) {
            if (!torchSupported) {
                torchEnabled = false
                false
            } else {
                torchEnabled = enabled
                true
            }
        }
        if (allowed) {
            cameraHandler?.post { applyRepeatingRequest() }
        }
    }

    fun setExposureEv(ev: Int) {
        if (stopped.get()) return
        synchronized(controlLock) {
            exposureEv = ev.coerceIn(exposureMin, exposureMax)
        }
        cameraHandler?.post { applyRepeatingRequest() }
    }

    fun setAeAfLocked(locked: Boolean) {
        if (stopped.get()) return
        val handler = cameraHandler
        if (locked) {
            handler?.removeCallbacks(resetFocusRunnable)
        }
        synchronized(controlLock) {
            aeAfLocked = locked
            if (!locked) {
                manualAfMode = false
                activeAfRegions = null
                activeAeRegions = null
            }
        }
        handler?.post { applyRepeatingRequest() }
    }

    fun setFocusPoint(normX: Float, normY: Float) {
        if (stopped.get()) return
        val handler = cameraHandler ?: return
        handler.post { triggerFocusAt(normX, normY) }
    }

    fun resetFocus() {
        if (stopped.get()) return
        val handler = cameraHandler ?: return
        handler.removeCallbacks(resetFocusRunnable)
        synchronized(controlLock) {
            manualAfMode = false
            activeAfRegions = null
            activeAeRegions = null
        }
        handler.post { applyRepeatingRequest() }
    }

    fun setMirrorFront(enabled: Boolean) {
        mirrorFront = enabled
        transformDirty = true
    }

    /**
     * Applies a 180-degree live GPU rotation when [degrees] shares the active output's
     * orientation parity (0<->180 or 90<->270). Returns false if a stream restart is needed.
     */
    fun setRotation(degrees: Int): Boolean {
        val valid = Protocol.sanitizeRotation(degrees) ?: return false
        if (!Protocol.isSameRotationParity(valid, config.rotation)) return false
        currentRotation = valid
        transformDirty = true
        return true
    }

    fun setLookParams(params: StudioLook.Params) {
        lookParams = params.clamped()
    }

    fun setCompareBypass(bypass: Boolean) {
        compareBypass = bypass
    }

    fun requestKeyframe() {
        val encoder = videoEncoder ?: return
        if (stopped.get()) return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            encoder.setParameters(params)
        } catch (_: Exception) {
        }
    }

    fun setDynamicBitrate(bitrateBps: Int) {
        val encoder = videoEncoder ?: return
        if (stopped.get()) return
        val clamped = bitrateBps.coerceIn(500_000, 32_000_000)
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
            }
            encoder.setParameters(params)
        } catch (_: Exception) {
        }
    }

    private fun stopInternal(
        notify: Boolean,
        reason: String,
        drain: Boolean = false,
        drainTimeoutMs: Long = 2_000L,
    ) {
        if (drain) {
            draining.set(true)
        }
        if (!stopped.compareAndSet(false, true)) {
            if (notify && stopNotified.compareAndSet(false, true)) {
                onStopped(reason)
            }
            return
        }

        synchronized(stopLock) {
            cameraHandler?.removeCallbacks(resetFocusRunnable)
            pendingRepeatingRequest = null
            pendingAudioAutoStop = null

            // 1. Stop camera acquisition first so no more frames hit SurfaceTexture.
            try {
                captureSession?.stopRepeating()
            } catch (_: Exception) {
            }
            try {
                captureSession?.close()
            } catch (_: Exception) {
            }
            captureSession = null

            try {
                cameraDevice?.close()
            } catch (_: Exception) {
            }
            cameraDevice = null

            try {
                cameraInputSurface?.release()
            } catch (_: Exception) {
            }
            cameraInputSurface = null

            // 2. When draining a recording, stop AudioRecord and let both encoders flush EOS
            //    under a bounded deadline before tearing down codecs.
            if (drain) {
                try {
                    audioRecord?.stop()
                } catch (_: Exception) {
                }
                try {
                    videoEncoder?.signalEndOfInputStream()
                } catch (_: Exception) {
                }
                val deadlineMs = SystemClock.elapsedRealtime() + drainTimeoutMs.coerceIn(200L, 5_000L)
                val vDrain = videoDrainThread
                if (vDrain != null && Thread.currentThread() != vDrain) {
                    val waitMs = (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(100L)
                    try {
                        vDrain.join(waitMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
                val aDrain = audioThread
                if (aDrain != null && Thread.currentThread() != aDrain) {
                    val waitMs = (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(100L)
                    try {
                        aDrain.join(waitMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }

            // Tear down EGL + SurfaceTexture on the GL thread that owns the context.
            val handler = glHandler
            if (handler != null && Thread.currentThread() != glThread) {
                val latch = CountDownLatch(1)
                val posted = handler.post {
                    releaseGlLocked()
                    latch.countDown()
                }
                if (posted) {
                    try {
                        latch.await(2, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            } else {
                releaseGlLocked()
            }

            // Stop video drain thread and codec.
            val drainThread = videoDrainThread
            videoDrainThread = null
            if (drainThread != null && Thread.currentThread() != drainThread) {
                try {
                    drainThread.join(1_500)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }

            try {
                videoEncoder?.stop()
            } catch (_: Exception) {
            }
            try {
                videoEncoder?.release()
            } catch (_: Exception) {
            }
            videoEncoder = null

            try {
                encoderInputSurface?.release()
            } catch (_: Exception) {
            }
            encoderInputSurface = null

            glThread?.quitSafely()
            glThread = null
            glHandler = null

            cameraThread?.quitSafely()
            cameraThread = null
            cameraHandler = null

            // Stop audio thread/record/codec.
            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
            val aThread = audioThread
            audioThread = null
            if (aThread != null && Thread.currentThread() != aThread) {
                try {
                    aThread.join(1_500)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            try {
                audioRecord?.release()
            } catch (_: Exception) {
            }
            audioRecord = null

            try {
                audioEncoder?.stop()
            } catch (_: Exception) {
            }
            try {
                audioEncoder?.release()
            } catch (_: Exception) {
            }
            audioEncoder = null
        }

        if (notify && stopNotified.compareAndSet(false, true)) {
            onStopped(reason)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startVideoPipeline(): Pair<Int, Int> {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val targetFacing = if (config.lens == "front") {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val (cameraId, characteristics) = selectCamera(cameraManager, targetFacing)
            ?: throw StreamStartException("camera_unavailable", "Requested ${config.lens} camera not found.")
        cameraCharacteristics = characteristics

        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        activeArraySize = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        maxAfRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (maxAeRegions > 0 && activeArraySize != null &&
            CaptureRequest.CONTROL_AE_REGIONS in characteristics.availableCaptureRequestKeys &&
            CaptureRequest.STATISTICS_FACE_DETECT_MODE in characteristics.availableCaptureRequestKeys
        ) {
            val modes = characteristics[CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES]
            faceDetectionMode = modes?.firstOrNull { it == CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE }
                ?: modes?.firstOrNull { it == CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL }
        }
        val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        supportsContinuousVideoAf = afModes != null && CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes
        supportsAutoAf = afModes != null && CameraCharacteristics.CONTROL_AF_MODE_AUTO in afModes
        supportsAeLock = characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
        supportsAwbLock = characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true

        val zoomRange = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val evRange = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val evStepRational = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val evStep = evStepRational?.toFloat()?.takeIf { it.isFinite() && it > 0f } ?: (1f / 3f)
        val flashAvailable = (config.lens == "back") &&
            (characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true)

        val caps = synchronized(controlLock) {
            minZoom = zoomRange?.lower ?: 1f
            maxZoom = zoomRange?.upper ?: 1f
            zoomRatio = 1f.coerceIn(minZoom, maxZoom)
            torchSupported = flashAvailable
            torchEnabled = false
            exposureMin = evRange?.lower ?: 0
            exposureMax = evRange?.upper ?: 0
            exposureEv = 0.coerceIn(exposureMin, exposureMax)
            aeAfLocked = false
            manualAfMode = false
            activeAfRegions = null
            activeAeRegions = null
            CameraCapabilities(
                minZoom = minZoom,
                maxZoom = maxZoom,
                torchSupported = torchSupported,
                exposureMin = exposureMin,
                exposureMax = exposureMax,
                exposureStep = evStep,
                focusSupported = maxAfRegions > 0 || maxAeRegions > 0,
            )
        }

        val baseW = if (config.quality == "720") 1280 else 1920
        val baseH = if (config.quality == "720") 720 else 1080
        val rotated90or270 = config.rotation == 90 || config.rotation == 270
        val outW = (if (rotated90or270) baseH else baseW) and 1.inv()
        val outH = (if (rotated90or270) baseW else baseH) and 1.inv()
        outputWidth = outW
        outputHeight = outH

        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw StreamStartException("camera_unavailable", "Camera has no stream configuration map.")
        val camSizes = map.getOutputSizes(SurfaceTexture::class.java)
            ?: throw StreamStartException("camera_unavailable", "Camera exposes no SurfaceTexture sizes.")
        val camSize = chooseBestSize(camSizes, baseW, baseH)
        cameraWidth = camSize.width
        cameraHeight = camSize.height
        val fpsRange = chooseFpsRange(
            characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES),
            config.fps,
        )
        activeFpsRange = fpsRange

        // Use caller-provided GPU Surface (e.g. WebRTC SurfaceTextureHelper) when present;
        // otherwise spin up the local H.264 MediaCodec encoder for TCP streaming.
        val encSurface: Surface
        if (externalOutputSurface != null) {
            encSurface = externalOutputSurface
        } else {
            val encoder = configureVideoEncoder(outW, outH)
            videoEncoder = encoder
            val createdSurface = encoder.createInputSurface()
            encoderInputSurface = createdSurface
            encoder.start()
            encSurface = createdSurface

            // Start drain thread immediately so encoder never stalls on initial frames.
            videoDrainThread = Thread({ drainVideoEncoder(encoder) }, "phonecam-vdrain").apply {
                isDaemon = true
                start()
            }
        }

        // Seed initial identity transform; exact cropMatrix is computed on first frame
        // once SurfaceTexture.getTransformMatrix(stMatrix) is available.
        loggedVideoInit = false
        hasTransformStMatrix = false
        transformDirty = true
        val initialTransform = MediaTransform.compute(
            camW = camSize.width,
            camH = camSize.height,
            stMatrix = MediaTransform.identity(),
            sensorOrientation = sensorOrientation,
            requestedRotation = currentRotation,
            isFront = config.lens == "front",
            mirrorFront = mirrorFront,
            outW = outW,
            outH = outH,
            scaleMode = MediaTransform.ScaleMode.COVER,
        )
        System.arraycopy(initialTransform.mvpMatrix, 0, mvpMatrix, 0, 16)
        System.arraycopy(initialTransform.cropMatrix, 0, cropMatrix, 0, 16)

        // Start GL thread and initialize EGL14 + GLES2 + SurfaceTexture.
        val gThread = HandlerThread("phonecam-gl").also { it.start() }
        glThread = gThread
        val gHandler = Handler(gThread.looper)
        glHandler = gHandler

        val glInitLatch = CountDownLatch(1)
        val glInitErr = AtomicReference<Throwable?>(null)
        gHandler.post {
            try {
                initGlAndSurfaceTexture(encSurface, camSize.width, camSize.height, outW, outH)
            } catch (t: Throwable) {
                glInitErr.set(t)
            } finally {
                glInitLatch.countDown()
            }
        }
        if (!glInitLatch.await(5, TimeUnit.SECONDS)) {
            throw StreamStartException("camera_unavailable", "Timed out initializing video encoder surface.")
        }
        glInitErr.get()?.let {
            throw StreamStartException("camera_unavailable", "EGL init failed: ${it.message}", it)
        }
        val st = surfaceTexture
            ?: throw StreamStartException("camera_unavailable", "SurfaceTexture unavailable.")
        val camSurface = Surface(st)
        cameraInputSurface = camSurface

        // Open Camera2 on its dedicated handler thread.
        val cThread = HandlerThread("phonecam-cam").also { it.start() }
        cameraThread = cThread
        val cHandler = Handler(cThread.looper)
        cameraHandler = cHandler

        val openLatch = CountDownLatch(1)
        val openErr = AtomicReference<String?>(null)
        val openedCam = AtomicReference<CameraDevice?>(null)
        cameraManager.openCamera(
            cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (stopped.get()) {
                        camera.close()
                    } else {
                        openedCam.set(camera)
                    }
                    openLatch.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (openLatch.count > 0) {
                        openErr.set("Camera disconnected while opening.")
                        openLatch.countDown()
                    } else if (!stopped.get()) {
                        Log.w(TAG, "Camera disconnected during streaming")
                        stopAsync("camera_error")
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (openLatch.count > 0) {
                        openErr.set("Camera error code $error")
                        openLatch.countDown()
                    } else if (!stopped.get()) {
                        Log.e(TAG, "Camera runtime error: $error")
                        stopAsync("camera_error")
                    }
                }
            },
            cHandler,
        )

        if (!openLatch.await(5, TimeUnit.SECONDS)) {
            throw StreamStartException("camera_unavailable", "Timed out opening camera.")
        }
        openErr.get()?.let { throw StreamStartException("camera_unavailable", it) }
        val device = openedCam.get()
            ?: throw StreamStartException("camera_unavailable", "Camera failed to open.")
        cameraDevice = device

        // Report real camera capabilities right after camera opens.
        onCapabilities(caps)

        // Create Camera2 capture session targeting our SurfaceTexture.
        val cfgLatch = CountDownLatch(1)
        val cfgErr = AtomicReference<String?>(null)
        val cfgSession = AtomicReference<CameraCaptureSession?>(null)
        val executor = Executor { cmd -> cHandler.post(cmd) }
        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(camSurface)),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (stopped.get()) {
                        session.close()
                    } else {
                        cfgSession.set(session)
                    }
                    cfgLatch.countDown()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    cfgErr.set("Camera capture session configuration failed.")
                    cfgLatch.countDown()
                }
            },
        )
        device.createCaptureSession(sessionConfig)

        if (!cfgLatch.await(5, TimeUnit.SECONDS)) {
            throw StreamStartException("camera_unavailable", "Timed out configuring camera session.")
        }
        cfgErr.get()?.let { throw StreamStartException("camera_unavailable", it) }
        val session = cfgSession.get()
            ?: throw StreamStartException("camera_unavailable", "Camera session unavailable.")
        captureSession = session

        pendingRepeatingRequest = device to camSurface
        return outW to outH
    }

    private fun configureVideoEncoder(outW: Int, outH: Int): MediaCodec {
        val baseBitrate = config.bitrateMbps.coerceIn(1, 32) * 1_000_000
        val tryMimeOrder = if (config.codec == "hevc") {
            listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        } else {
            listOf(MediaFormat.MIMETYPE_VIDEO_AVC)
        }

        var lastErr: Exception? = null
        for (mime in tryMimeOrder) {
            val isHevc = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
            val lowLatencyEncoder = try {
                MediaCodec.createEncoderByType(mime)
            } catch (e: Exception) {
                lastErr = e
                continue
            }
            val lowLatencyFormat = MediaFormat.createVideoFormat(mime, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, baseBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time priority
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                setInteger(MediaFormat.KEY_OPERATING_RATE, config.fps)
                if (supportsCbr(lowLatencyEncoder, mime)) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                }
            }
            try {
                lowLatencyEncoder.configure(lowLatencyFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                activeVideoCodec = if (isHevc) "hevc" else "h264"
                Log.i(TAG, "Video encoder configured: codec=$activeVideoCodec mime=$mime lowLatency=true")
                return lowLatencyEncoder
            } catch (e: Exception) {
                lastErr = e
                Log.w(TAG, "Low-latency encoder tuning rejected for $mime, falling back: ${e.message}")
                try {
                    lowLatencyEncoder.release()
                } catch (_: Exception) {
                }
            }

            val fallbackEncoder = try {
                MediaCodec.createEncoderByType(mime)
            } catch (e: Exception) {
                lastErr = e
                continue
            }
            val fallbackFormat = MediaFormat.createVideoFormat(mime, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, baseBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            try {
                fallbackEncoder.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                activeVideoCodec = if (isHevc) "hevc" else "h264"
                Log.i(TAG, "Video encoder configured: codec=$activeVideoCodec mime=$mime lowLatency=false")
                return fallbackEncoder
            } catch (e: Exception) {
                lastErr = e
                try {
                    fallbackEncoder.release()
                } catch (_: Exception) {
                }
            }
        }
        throw StreamStartException("camera_unavailable", "Unable to configure video encoder: ${lastErr?.message}", lastErr)
    }

    private fun supportsCbr(encoder: MediaCodec, mime: String): Boolean = try {
        encoder.codecInfo
            .getCapabilitiesForType(mime)
            .encoderCapabilities
            ?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
    } catch (_: Exception) {
        false
    }

    private fun buildCaptureRequest(
        device: CameraDevice,
        targetSurface: Surface,
        triggerAfStart: Boolean,
    ): CaptureRequest.Builder {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        builder.addTarget(targetSurface)

        cameraCharacteristics?.let { caps ->
            val quality = tuning.profile == CaptureTuning.Profile.QUALITY
            fun applyMode(key: CaptureRequest.Key<Int>, modes: IntArray?, default: Int, preferred: Int = default) {
                val value = if (quality && modes?.contains(preferred) == true) preferred else default
                if (modes?.contains(value) == true && key in caps.availableCaptureRequestKeys.orEmpty()) {
                    builder.set(key, value)
                }
            }
            applyMode(CaptureRequest.CONTROL_AE_MODE, caps[CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES],
                CaptureRequest.CONTROL_AE_MODE_ON)
            applyMode(CaptureRequest.CONTROL_AWB_MODE, caps[CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES],
                CaptureRequest.CONTROL_AWB_MODE_AUTO)
            applyMode(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                caps[CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES],
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
            applyMode(CaptureRequest.NOISE_REDUCTION_MODE, caps[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES],
                CaptureRequest.NOISE_REDUCTION_MODE_FAST, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            applyMode(CaptureRequest.EDGE_MODE, caps[CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES],
                CaptureRequest.EDGE_MODE_FAST, CaptureRequest.EDGE_MODE_OFF)
            applyMode(CaptureRequest.TONEMAP_MODE, caps[CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES],
                CaptureRequest.TONEMAP_MODE_FAST, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
            if (tuning.profile != CaptureTuning.Profile.BASELINE) {
                faceDetectionMode?.let { builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, it) }
            }
            applyMode(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                caps[CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES],
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST)
        }

        activeFpsRange?.let {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
        }

        val zoom: Float
        val torch: Boolean
        val ev: Int
        val locked: Boolean
        val afRegions: Array<MeteringRectangle>?
        val aeRegions: Array<MeteringRectangle>?
        val useManualAf: Boolean
        synchronized(controlLock) {
            zoom = zoomRatio
            torch = torchEnabled && torchSupported
            ev = exposureEv
            locked = aeAfLocked
            afRegions = activeAfRegions
            aeRegions = activeAeRegions
            useManualAf = manualAfMode
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        }
        if (torchSupported) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
            )
        }
        if (exposureMax > exposureMin) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
        }
        if (supportsAeLock) {
            builder.set(CaptureRequest.CONTROL_AE_LOCK, locked)
        }
        if (supportsAwbLock) {
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, locked)
        }

        if (useManualAf && supportsAutoAf) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
        } else if (supportsContinuousVideoAf) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }

        if (afRegions != null && maxAfRegions > 0) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, afRegions)
        }
        if (aeRegions != null && maxAeRegions > 0) {
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, aeRegions)
        } else if (!locked && !useManualAf && afRegions == null) {
            tuning.face?.let { box ->
                val region = MeteringRectangle(Rect(box.left, box.top, box.right, box.bottom), 750)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            }
        }

        if (triggerAfStart && supportsAutoAf) {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        }
        return builder
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
        ) {
            if (stopped.get() || session !== captureSession) return
            val ns = result[CaptureResult.SENSOR_TIMESTAMP] ?: return
            if (tuning.onFrame(ns)) {
                if (tuning.profile == CaptureTuning.Profile.BASELINE) lightTarget = null
                Log.w(TAG, "Camera below ${config.fps} fps target, switching to ${tuning.profile}")
                applyRepeatingRequest()
                return
            }
            if (faceDetectionMode == null || tuning.profile == CaptureTuning.Profile.BASELINE ||
                ns - lastLightSample < 90_000_000L) return
            lastLightSample = ns
            val active = activeArraySize ?: return
            // Camera2 reports face bounds and AE regions in the same sensor coordinate system.
            val face = result[CaptureResult.STATISTICS_FACES]
                ?.filter { it.score >= 50 }
                ?.maxByOrNull { it.bounds.width() * it.bounds.height() }
            val box = face?.let {
                val r = Rect(it.bounds)
                if (!r.intersect(active) || r.isEmpty) null
                else CaptureTuning.Box(r.left, r.top, r.right, r.bottom)
            }
            if (box != null) {
                val crop = result[CaptureResult.SCALER_CROP_REGION] ?: active
                lightTarget = FaceLight.project(box, CaptureTuning.Box(crop.left, crop.top, crop.right, crop.bottom),
                    cameraWidth, cameraHeight)
                lastLightSeen = ns
            } else if (ns - lastLightSeen > 250_000_000L) {
                lightTarget = null
            }
            if (tuning.shouldSample(ns) && tuning.updateFace(ns, box) && synchronized(controlLock) {
                    !aeAfLocked && activeAeRegions == null && activeAfRegions == null && !manualAfMode
                }
            ) applyRepeatingRequest()
        }
    }

    private fun submitRepeating(
        session: CameraCaptureSession, device: CameraDevice, surface: Surface, handler: Handler,
    ) {
        while (true) {
            try {
                val request = buildCaptureRequest(device, surface, triggerAfStart = false).build()
                val callback = captureCallback.takeUnless { tuning.profile == CaptureTuning.Profile.BASELINE }
                session.setRepeatingRequest(request, callback, handler)
                return
            } catch (e: IllegalArgumentException) {
                // Some HALs advertise modes that cannot be combined for a given stream.
                if (tuning.profile == CaptureTuning.Profile.BASELINE) throw e
                tuning.degrade()
                if (tuning.profile == CaptureTuning.Profile.BASELINE) lightTarget = null
                Log.w(TAG, "Camera rejected request, retrying with ${tuning.profile}", e)
            }
        }
    }

    private fun applyRepeatingRequest() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = cameraInputSurface ?: return
        val handler = cameraHandler ?: return
        if (stopped.get()) return
        try {
            submitRepeating(session, device, surface, handler)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update repeating capture request: ${e.message}")
        }
    }

    private fun triggerFocusAt(normX: Float, normY: Float) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = cameraInputSurface ?: return
        val handler = cameraHandler ?: return
        val active = activeArraySize ?: return
        if (stopped.get()) return
        if (maxAfRegions <= 0 && maxAeRegions <= 0) return

        val (bufU, bufV) = synchronized(matrixSnapshotLock) {
            MediaTransform.mapNormalizedPointToBufferUv(
                normX = normX,
                normY = normY,
                cropMatrix = lastCropMatrixSnapshot,
                stMatrix = lastStMatrixSnapshot,
            )
        }

        val cx = active.left + (bufU * active.width()).roundToInt()
        val cy = active.top + (bufV * active.height()).roundToInt()
        val halfBox = max(16, (min(active.width(), active.height()) * 0.06f).roundToInt())
        val left = (cx - halfBox).coerceIn(active.left, active.right - 1)
        val top = (cy - halfBox).coerceIn(active.top, active.bottom - 1)
        val right = (cx + halfBox).coerceIn(left + 1, active.right)
        val bottom = (cy + halfBox).coerceIn(top + 1, active.bottom)
        val rect = MeteringRectangle(
            left,
            top,
            right - left,
            bottom - top,
            MeteringRectangle.METERING_WEIGHT_MAX / 2,
        )
        val regions = arrayOf(rect)

        synchronized(controlLock) {
            activeAfRegions = if (maxAfRegions > 0) regions else null
            activeAeRegions = if (maxAeRegions > 0) regions else null
            manualAfMode = supportsAutoAf
        }

        try {
            // Update repeating request with AF_TRIGGER_IDLE first so AF never stalls repeating captures.
            submitRepeating(session, device, surface, handler)
            if (supportsAutoAf && maxAfRegions > 0) {
                val trigger = buildCaptureRequest(device, surface, triggerAfStart = true).build()
                session.capture(trigger, null, handler)
            }
            handler.removeCallbacks(resetFocusRunnable)
            if (!synchronized(controlLock) { aeAfLocked }) {
                handler.postDelayed(resetFocusRunnable, 4_000L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Tap-to-focus trigger failed: ${e.message}")
        }
    }

    private fun initGlAndSurfaceTexture(
        outputSurface: Surface,
        camW: Int,
        camH: Int,
        outW: Int,
        outH: Int,
    ) {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        eglDisplay = display

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0)) {
            "eglChooseConfig failed"
        }
        val chosenConfig = configs[0] ?: error("No recordable EGLConfig found")
        eglConfig = chosenConfig

        val ctxAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE,
        )
        val ctx = EGL14.eglCreateContext(display, chosenConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglContext = ctx

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        val surf = EGL14.eglCreateWindowSurface(display, chosenConfig, outputSurface, surfAttribs, 0)
        check(surf != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        eglSurface = surf

        check(EGL14.eglMakeCurrent(display, surf, surf, ctx)) { "eglMakeCurrent failed" }

        // Compile shader program.
        val program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        uCorrection = GLES20.glGetUniformLocation(program, "uCorrection")
        uAdaptive = GLES20.glGetUniformLocation(program, "uAdaptive")
        val analysis = AdaptiveColor()
        try {
            analysis.initialize(::linkProgram)
            adaptiveColor = analysis
            Log.i(TAG, "Adaptive color ready")
        } catch (e: IllegalStateException) {
            analysis.release()
            Log.w(TAG, "Adaptive color unavailable, using fixed Balanced curve", e)
        }
        glProgram = program
        uMvpHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
        uStHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
        uCropHandle = GLES20.glGetUniformLocation(program, "uCropMatrix")
        uFaceHandle = GLES20.glGetUniformLocation(program, "uFace")
        uFillHandle = GLES20.glGetUniformLocation(program, "uFill")
        uTexelSizeHandle = GLES20.glGetUniformLocation(program, "uTexelSize")
        uLookModeHandle = GLES20.glGetUniformLocation(program, "uLookMode")
        uLookIntensityHandle = GLES20.glGetUniformLocation(program, "uLookIntensity")
        uBrightnessHandle = GLES20.glGetUniformLocation(program, "uBrightness")
        uWarmthHandle = GLES20.glGetUniformLocation(program, "uWarmth")
        uVignetteHandle = GLES20.glGetUniformLocation(program, "uVignette")
        aPosHandle = GLES20.glGetAttribLocation(program, "aPosition")
        aTexHandle = GLES20.glGetAttribLocation(program, "aTexCoord")

        // Create external OES texture for Camera2 SurfaceTexture.
        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTextureId)
        st.setDefaultBufferSize(camW, camH)
        st.setOnFrameAvailableListener({ tex -> drawVideoFrame(tex, outW, outH) }, glHandler)
        surfaceTexture = st
    }

    private fun updateTransformIfNeededLocked(outW: Int, outH: Int) {
        val stChanged = !hasTransformStMatrix || !matricesAlmostEqual(stMatrix, lastTransformStMatrix)
        if (!stChanged && !transformDirty) {
            return
        }
        val reqRot = currentRotation
        val result = MediaTransform.compute(
            camW = cameraWidth,
            camH = cameraHeight,
            stMatrix = stMatrix,
            sensorOrientation = sensorOrientation,
            requestedRotation = reqRot,
            isFront = config.lens == "front",
            mirrorFront = mirrorFront,
            outW = outW,
            outH = outH,
            scaleMode = MediaTransform.ScaleMode.COVER,
        )
        System.arraycopy(result.mvpMatrix, 0, mvpMatrix, 0, 16)
        System.arraycopy(result.cropMatrix, 0, cropMatrix, 0, 16)
        System.arraycopy(stMatrix, 0, lastTransformStMatrix, 0, 16)
        hasTransformStMatrix = true
        transformDirty = false

        synchronized(matrixSnapshotLock) {
            System.arraycopy(stMatrix, 0, lastStMatrixSnapshot, 0, 16)
            System.arraycopy(cropMatrix, 0, lastCropMatrixSnapshot, 0, 16)
        }
    }

    private fun matricesAlmostEqual(a: FloatArray, b: FloatArray): Boolean {
        for (i in 0 until 16) {
            if (abs(a[i] - b[i]) > 1e-4f) return false
        }
        return true
    }

    private fun drawQuad(bypassLook: Boolean = false) {
        GLES20.glUseProgram(glProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

        GLES20.glUniformMatrix4fv(uMvpHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uStHandle, 1, false, stMatrix, 0)
        GLES20.glUniformMatrix4fv(uCropHandle, 1, false, cropMatrix, 0)

        val effectiveLook = if (bypassLook) StudioLook.Params() else lookParams.clamped()
        val analysis = adaptiveColor
        GLES20.glUniform1i(uAdaptive, if (analysis != null) 1 else 0)
        if (analysis != null) analysis.bind(uCorrection) else GLES20.glUniform1i(uCorrection, 1)
        GLES20.glUniform4f(uFaceHandle, faceLight.x, faceLight.y, faceLight.width, faceLight.height)
        GLES20.glUniform1f(uFillHandle, faceLight.strength)
        if (uTexelSizeHandle >= 0) {
            val tx = if (cameraWidth > 0) 1f / cameraWidth.toFloat() else 1f / 1920f
            val ty = if (cameraHeight > 0) 1f / cameraHeight.toFloat() else 1f / 1080f
            GLES20.glUniform2f(uTexelSizeHandle, tx, ty)
        }
        if (uLookModeHandle >= 0) {
            GLES20.glUniform1i(uLookModeHandle, effectiveLook.preset.modeIndex)
        }
        if (uLookIntensityHandle >= 0) {
            GLES20.glUniform1f(uLookIntensityHandle, effectiveLook.intensity)
        }
        if (uBrightnessHandle >= 0) {
            GLES20.glUniform1f(uBrightnessHandle, effectiveLook.brightness)
        }
        if (uWarmthHandle >= 0) {
            GLES20.glUniform1f(uWarmthHandle, effectiveLook.warmth)
        }
        if (uVignetteHandle >= 0) {
            GLES20.glUniform1f(uVignetteHandle, effectiveLook.vignette)
        }

        QUAD_VERTICES.position(0)
        GLES20.glEnableVertexAttribArray(aPosHandle)
        GLES20.glVertexAttribPointer(aPosHandle, 2, GLES20.GL_FLOAT, false, 0, QUAD_VERTICES)

        QUAD_TEX_COORDS.position(0)
        GLES20.glEnableVertexAttribArray(aTexHandle)
        GLES20.glVertexAttribPointer(aTexHandle, 2, GLES20.GL_FLOAT, false, 0, QUAD_TEX_COORDS)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosHandle)
        GLES20.glDisableVertexAttribArray(aTexHandle)
    }

    private fun drawVideoFrame(tex: SurfaceTexture, outW: Int, outH: Int) {
        if (stopped.get() || eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) {
            return
        }
        try {
            tex.updateTexImage()
            faceLight.advance(lightTarget)
            tex.getTransformMatrix(stMatrix)

            if (!loggedVideoInit) {
                loggedVideoInit = true
                Log.i(
                    TAG,
                    "Video init: lens=${config.lens} sensorOrient=$sensorOrientation cam=${cameraWidth}x${cameraHeight} out=${outW}x${outH} reqRot=$currentRotation st=${stMatrix.joinToString(",")}",
                )
            }

            updateTransformIfNeededLocked(outW, outH)

            if (lookParams.preset == StudioLook.Preset.BALANCED) {
                val torch: Boolean
                val locked: Boolean
                synchronized(controlLock) {
                    torch = torchEnabled
                    locked = aeAfLocked
                }
                adaptiveColor?.update(SystemClock.elapsedRealtimeNanos(), oesTextureId, QUAD_VERTICES,
                    lightTarget, torch, locked)
            }

            // 1. Render to hardware encoder EGLSurface (never apply local Compare bypass to outgoing video).
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawQuad(bypassLook = false)

            val ptsNs = if (externalOutputSurface != null) {
                val nowNs = SystemClock.elapsedRealtimeNanos()
                max(lastSubmittedVideoPtsUs + 1L, nowNs).also { lastSubmittedVideoPtsUs = it }
            } else {
                val elapsedUs = max(0L, (SystemClock.elapsedRealtimeNanos() - originNs) / 1_000L)
                val ptsUs = max(lastSubmittedVideoPtsUs + 1L, elapsedUs)
                lastSubmittedVideoPtsUs = ptsUs
                ptsUs * 1_000L
            }
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            onExternalFrameSent?.invoke()

            // 2. Optionally render the exact same framed texture to the local preview Surface.
            drawPreviewSurfaceLocked(outW, outH)
        } catch (e: Exception) {
            if (!stopped.get()) {
                Log.e(TAG, "Error rendering video frame", e)
                stopAsync("camera_error")
            }
        }
    }

    private fun drawPreviewSurfaceLocked(outW: Int, outH: Int) {
        val pSurf = previewEglSurface
        val pW = previewWidth
        val pH = previewHeight
        if (pSurf == EGL14.EGL_NO_SURFACE || pW <= 0 || pH <= 0) {
            return
        }
        val ref = previewSurfaceRef
        if (ref == null || !ref.isValid) {
            destroyPreviewSurfaceLocked()
            return
        }
        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, pSurf, pSurf, eglContext)) {
                destroyPreviewSurfaceLocked()
                return
            }
            GLES20.glViewport(0, 0, pW, pH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            val vp = MediaTransform.computeFitViewport(outW, outH, pW, pH)
            GLES20.glViewport(vp.x, vp.y, vp.width, vp.height)
            drawQuad(bypassLook = compareBypass)

            if (!EGL14.eglSwapBuffers(eglDisplay, pSurf)) {
                destroyPreviewSurfaceLocked()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Preview surface render error; detaching preview only: ${e.message}")
            destroyPreviewSurfaceLocked()
        } finally {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            }
        }
    }

    private fun destroyPreviewSurfaceLocked() {
        val pSurf = previewEglSurface
        previewEglSurface = EGL14.EGL_NO_SURFACE
        previewSurfaceRef = null
        previewWidth = 0
        previewHeight = 0
        if (pSurf != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                if (eglSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                } else {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
                EGL14.eglDestroySurface(eglDisplay, pSurf)
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseGlLocked() {
        try {
            surfaceTexture?.setOnFrameAvailableListener(null)
            surfaceTexture?.release()
        } catch (_: Exception) {
        }
        surfaceTexture = null

        destroyPreviewSurfaceLocked()

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                adaptiveColor?.release()
                adaptiveColor = null
                if (oesTextureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                    oesTextureId = 0
                }
                if (glProgram != 0) {
                    GLES20.glDeleteProgram(glProgram)
                    glProgram = 0
                }
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    eglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            } catch (_: Exception) {
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglConfig = null
        }
    }

    private fun drainVideoEncoder(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var drainDeadlineMs = 0L
        while (!stopped.get() || draining.get()) {
            if (stopped.get() && draining.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                if (drainDeadlineMs == 0L) {
                    drainDeadlineMs = nowMs + EOS_DRAIN_DEADLINE_MS
                } else if (nowMs >= drainDeadlineMs) {
                    Log.w(TAG, "Video encoder EOS drain timed out")
                    return
                }
            }
            val outIdx = try {
                encoder.dequeueOutputBuffer(info, 10_000L)
            } catch (e: Exception) {
                if (!stopped.get() && !draining.get()) {
                    Log.e(TAG, "Video encoder dequeue failed", e)
                    stopAsync("camera_error")
                }
                return
            }

            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    extractCsd(encoder.outputFormat)?.let { spsPpsAnnexB = it }
                }
                outIdx >= 0 -> {
                    try {
                        val buf = encoder.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            val chunk = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            buf.get(chunk)

                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                spsPpsAnnexB = ensureStartCode(chunk)
                            } else {
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                val payload = if (isKey && !startsWithParameterSets(chunk, activeVideoCodec)) {
                                    val csd = spsPpsAnnexB
                                    if (csd != null && csd.isNotEmpty()) csd + chunk else chunk
                                } else {
                                    chunk
                                }

                                val nowElapsedUs = max(0L, (SystemClock.elapsedRealtimeNanos() - originNs) / 1_000L)
                                val candidate = if (info.presentationTimeUs in 0L..(nowElapsedUs + 5_000_000L)) {
                                    info.presentationTimeUs
                                } else {
                                    nowElapsedUs
                                }
                                val ptsUs = max(lastEmittedVideoPtsUs + 1L, candidate)
                                lastEmittedVideoPtsUs = ptsUs

                                if (mediaEnabled.get() && (!stopped.get() || draining.get())) {
                                    emittedVideoFrames.incrementAndGet()
                                    onFrame(Protocol.MSG_VIDEO, ptsUs, payload)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        if (!stopped.get() && !draining.get()) {
                            Log.e(TAG, "Failed emitting video frame", e)
                            stopAsync("camera_error")
                        }
                        return
                    } finally {
                        try {
                            encoder.releaseOutputBuffer(outIdx, false)
                        } catch (_: Exception) {
                        }
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioPipeline(autoStopAfterTest: Boolean, deferStart: Boolean = false) {
        val minBuf = AudioRecord.getMinBufferSize(
            Protocol.AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            throw StreamStartException("mic_unavailable", "AudioRecord does not support 48 kHz mono PCM16.")
        }
        // Compact ~50 ms buffer to minimize audio latency while preventing underruns.
        val bufSize = max(minBuf, 2_400 * 2)
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            Protocol.AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw StreamStartException("mic_unavailable", "Failed to initialize microphone AudioRecord.")
        }
        audioRecord = record

        val aacFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            Protocol.AUDIO_SAMPLE_RATE,
            Protocol.AUDIO_CHANNELS,
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, Protocol.AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        audioEncoder = codec
        codec.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()

        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw StreamStartException("mic_unavailable", "Microphone failed to start recording.")
        }
        if (deferStart) {
            pendingAudioAutoStop = autoStopAfterTest
            return
        }
        val audioStartOffsetUs = max(0L, (SystemClock.elapsedRealtimeNanos() - originNs) / 1_000L)

        audioThread = Thread(
            { runAudioLoop(record, codec, audioStartOffsetUs, autoStopAfterTest) },
            "phonecam-audio",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun runAudioLoop(
        record: AudioRecord,
        codec: MediaCodec,
        audioStartOffsetUs: Long,
        autoStopAfterTest: Boolean,
    ) {
        val pcmChunk = ByteArray(2_048) // 1024 mono 16-bit samples = 21.33 ms
        val info = MediaCodec.BufferInfo()
        var capturedSamples = 0L
        var audioOriginUs = -1L
        var lastEmittedAudioPtsUs = -1L
        var eosQueued = false
        var eosReceived = false
        var eosDeadlineMs = 0L

        while (!stopped.get() || (draining.get() && !eosReceived)) {
            if (autoStopAfterTest && !stopped.get() &&
                (SystemClock.elapsedRealtimeNanos() - originNs) >= TEST_DURATION_NS
            ) {
                stopAsync("requested")
                return
            }

            if (stopped.get() && draining.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                if (eosDeadlineMs == 0L) {
                    eosDeadlineMs = nowMs + EOS_DRAIN_DEADLINE_MS
                } else if (nowMs >= eosDeadlineMs) {
                    Log.w(TAG, "Audio encoder EOS drain timed out")
                    return
                }
                if (!eosQueued) {
                    val eosIdx = try {
                        codec.dequeueInputBuffer(10_000L)
                    } catch (_: Exception) {
                        return
                    }
                    if (eosIdx >= 0) {
                        val baseUs = if (audioOriginUs >= 0L) audioOriginUs else audioStartOffsetUs
                        val eosPts = baseUs + (capturedSamples * 1_000_000L) / Protocol.AUDIO_SAMPLE_RATE
                        try {
                            codec.queueInputBuffer(eosIdx, 0, 0, eosPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        } catch (_: Exception) {
                            return
                        }
                    }
                }
            } else {
                val bytesRead = try {
                    record.read(pcmChunk, 0, pcmChunk.size)
                } catch (e: Exception) {
                    if (!stopped.get()) {
                        Log.e(TAG, "AudioRecord read failed", e)
                        stopAsync("camera_error")
                    }
                    return
                }

                if (bytesRead > 0) {
                    val chunkSamples = (bytesRead / 2).toLong()
                    // Anchor audio origin on the first real PCM delivery from AudioRecord so
                    // HAL startup latency (hundreds of ms on some phones) never shifts the
                    // entire audio track early against the camera clock.
                    if (audioOriginUs < 0L) {
                        val nowUs = max(0L, (SystemClock.elapsedRealtimeNanos() - originNs) / 1_000L)
                        val chunkDurUs = (chunkSamples * 1_000_000L) / Protocol.AUDIO_SAMPLE_RATE
                        audioOriginUs = max(0L, nowUs - chunkDurUs)
                    }
                    val inputPtsUs = audioOriginUs + (capturedSamples * 1_000_000L) / Protocol.AUDIO_SAMPLE_RATE
                    var inputIdx = -1
                    for (attempt in 0 until 3) {
                        inputIdx = try {
                            codec.dequeueInputBuffer(10_000L)
                        } catch (e: Exception) {
                            if (!stopped.get()) {
                                Log.e(TAG, "Audio encoder dequeueInput failed", e)
                                stopAsync("camera_error")
                            }
                            return
                        }
                        if (inputIdx >= 0 || stopped.get()) break
                    }
                    if (inputIdx >= 0) {
                        val inputBuf = codec.getInputBuffer(inputIdx)
                        if (inputBuf != null) {
                            inputBuf.clear()
                            val toCopy = minOf(bytesRead, inputBuf.remaining())
                            inputBuf.put(pcmChunk, 0, toCopy)
                            capturedSamples += (toCopy / 2).toLong()
                            codec.queueInputBuffer(inputIdx, 0, toCopy, inputPtsUs, 0)
                        } else {
                            capturedSamples += chunkSamples
                            audioDroppedChunks.incrementAndGet()
                            codec.queueInputBuffer(inputIdx, 0, 0, inputPtsUs, 0)
                        }
                    } else {
                        // Preserve the captured sample clock even when a PCM chunk must be dropped.
                        capturedSamples += chunkSamples
                        audioDroppedChunks.incrementAndGet()
                        Log.w(TAG, "Audio encoder backpressure: dropped $chunkSamples PCM samples")
                    }
                } else if (bytesRead < 0 && !stopped.get()) {
                    Log.e(TAG, "AudioRecord returned error $bytesRead")
                    stopAsync("camera_error")
                    return
                }
            }

            while (!stopped.get() || draining.get()) {
                val outIdx = try {
                    codec.dequeueOutputBuffer(info, if (eosQueued) 10_000L else 0L)
                } catch (e: Exception) {
                    if (!stopped.get() && !draining.get()) {
                        Log.e(TAG, "Audio encoder dequeueOutput failed", e)
                        stopAsync("camera_error")
                    }
                    return
                }
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                if (outIdx >= 0) {
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    try {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (outBuf != null && info.size > 0 && !isConfig) {
                            val adts = Protocol.buildAdtsHeader(info.size)
                            val packet = ByteArray(adts.size + info.size)
                            System.arraycopy(adts, 0, packet, 0, adts.size)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(packet, adts.size, info.size)

                            val rawPts = if (info.presentationTimeUs >= 0L) {
                                info.presentationTimeUs
                            } else {
                                val baseUs = if (audioOriginUs >= 0L) audioOriginUs else audioStartOffsetUs
                                baseUs + (capturedSamples * 1_000_000L) / Protocol.AUDIO_SAMPLE_RATE
                            }
                            val ptsUs = max(lastEmittedAudioPtsUs + 1L, rawPts)
                            lastEmittedAudioPtsUs = ptsUs
                            lastAudioPtsUsRef.set(ptsUs)

                            if (mediaEnabled.get() && (!stopped.get() || draining.get())) {
                                emittedAudioFrames.incrementAndGet()
                                onFrame(Protocol.MSG_AUDIO, ptsUs, packet)
                            }
                        }
                    } catch (e: Exception) {
                        if (!stopped.get() && !draining.get()) {
                            Log.e(TAG, "Failed emitting audio frame", e)
                            stopAsync("camera_error")
                        }
                        return
                    } finally {
                        try {
                            codec.releaseOutputBuffer(outIdx, false)
                        } catch (_: Exception) {
                        }
                    }
                    if (isEos) {
                        eosReceived = true
                        return
                    }
                }
            }
        }
    }

    private fun stopAsync(reason: String) {
        if (stopped.get()) return
        Thread({ stopInternal(notify = true, reason = reason) }, "phonecam-stop").apply {
            isDaemon = true
            start()
        }
    }

    private fun linkProgram(vertex: String, fragment: String): Int {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vertex)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragment)
        val program = GLES20.glCreateProgram()
        check(program != 0) { "glCreateProgram failed" }
        GLES20.glAttachShader(program, vShader)
        GLES20.glAttachShader(program, fShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        check(linkStatus[0] == GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            "Shader link failed: $log"
        }
        GLES20.glDeleteShader(vShader)
        GLES20.glDeleteShader(fShader)

        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "glCreateShader failed for type $type" }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            "Shader compile failed: $log"
        }
        return shader
    }

    private fun selectCamera(
        manager: CameraManager,
        desiredFacing: Int,
    ): Pair<String, CameraCharacteristics>? {
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == desiredFacing) {
                return id to chars
            }
        }
        return null
    }

    private fun chooseBestSize(sizes: Array<Size>, targetW: Int, targetH: Int): Size {
        sizes.firstOrNull { it.width == targetW && it.height == targetH }?.let { return it }
        val targetAspect = targetW.toDouble() / targetH.toDouble()
        val targetArea = targetW.toLong() * targetH.toLong()
        return sizes.minByOrNull { size ->
            val aspectDiff = abs(size.width.toDouble() / size.height.toDouble() - targetAspect)
            val areaDiff = abs(size.width.toLong() * size.height.toLong() - targetArea).toDouble() / targetArea.toDouble()
            aspectDiff * 10.0 + areaDiff
        } ?: Size(targetW, targetH)
    }

    private fun chooseFpsRange(ranges: Array<Range<Int>>?, targetFps: Int): Range<Int>? {
        if (ranges.isNullOrEmpty()) return null
        ranges.firstOrNull { it.lower == targetFps && it.upper == targetFps }?.let { return it }
        return ranges
            .filter { it.lower <= targetFps && it.upper >= targetFps }
            .maxByOrNull { it.lower }
            ?: ranges.minByOrNull { abs(it.upper - targetFps) + abs(it.lower - targetFps) }
    }

    private fun extractCsd(format: MediaFormat): ByteArray? {
        val csd0 = format.getByteBuffer("csd-0")?.let { readRemainingCopy(it) }
        val csd1 = format.getByteBuffer("csd-1")?.let { readRemainingCopy(it) }
        return when {
            csd0 != null && csd1 != null -> ensureStartCode(csd0) + ensureStartCode(csd1)
            csd0 != null -> ensureStartCode(csd0)
            csd1 != null -> ensureStartCode(csd1)
            else -> null
        }
    }

    private fun readRemainingCopy(src: ByteBuffer): ByteArray {
        val dup = src.duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }

    private fun ensureStartCode(bytes: ByteArray): ByteArray {
        if (hasStartCode(bytes)) return bytes
        return byteArrayOf(0, 0, 0, 1) + bytes
    }

    private fun hasStartCode(bytes: ByteArray): Boolean =
        (bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 0.toByte() && bytes[3] == 1.toByte()) ||
            (bytes.size >= 3 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 1.toByte())

    private fun startsWithParameterSets(bytes: ByteArray, codec: String): Boolean {
        val nalHeaderIdx = when {
            bytes.size >= 5 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 0.toByte() && bytes[3] == 1.toByte() -> 4
            bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 1.toByte() -> 3
            else -> return false
        }
        return if (codec == "hevc") {
            ((bytes[nalHeaderIdx].toInt() shr 1) and 0x3F) == 32 // HEVC VPS
        } else {
            (bytes[nalHeaderIdx].toInt() and 0x1F) == 7 // H.264 SPS
        }
    }

    private fun validateConfig(cfg: StreamConfig) {
        if (cfg.mode !in setOf("preview", "record", "test")) {
            throw StreamStartException("invalid_request", "Unsupported mode: ${cfg.mode}")
        }
        if (cfg.lens !in setOf("back", "front")) {
            throw StreamStartException("invalid_request", "Unsupported lens: ${cfg.lens}")
        }
        if (cfg.rotation !in setOf(0, 90, 180, 270)) {
            throw StreamStartException("invalid_request", "Unsupported rotation: ${cfg.rotation}")
        }
        if (cfg.quality !in setOf("720", "1080")) {
            throw StreamStartException("invalid_request", "Unsupported quality: ${cfg.quality}")
        }
        if (cfg.bitrateMbps !in 1..32) {
            throw StreamStartException("invalid_request", "Bitrate out of range: ${cfg.bitrateMbps}")
        }
        if (cfg.fps !in 1..60) {
            throw StreamStartException("invalid_request", "FPS out of range: ${cfg.fps}")
        }
    }

    companion object {
        private const val TAG = "MediaStreamer"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val TEST_DURATION_NS = 4_200_000_000L
        private const val EOS_DRAIN_DEADLINE_MS = 1_500L

        internal const val VERTEX_SHADER = """
            uniform mat4 uMVPMatrix;
            uniform mat4 uSTMatrix;
            uniform mat4 uCropMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            varying vec2 vOutTexCoord;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vOutTexCoord = aTexCoord.xy;
                vTexCoord = (uSTMatrix * (uCropMatrix * aTexCoord)).xy;
            }
        """

        internal const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vTexCoord;
            varying vec2 vOutTexCoord;
            uniform samplerExternalOES sTexture;
            uniform vec2 uTexelSize;
            uniform sampler2D uCorrection;
            uniform bool uAdaptive;
            uniform vec4 uFace;
            uniform float uFill;
            uniform int uLookMode;
            uniform float uLookIntensity;
            uniform float uBrightness;
            uniform float uWarmth;
            uniform float uVignette;

            float calcLuma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec3 applyContrast(vec3 c, float amount) {
                vec3 x = clamp(c, 0.0, 1.0);
                vec3 s = x * x * (3.0 - 2.0 * x);
                return mix(x, s, amount);
            }

            vec3 applySaturation(vec3 c, float sat) {
                float l = calcLuma(c);
                return mix(vec3(l), c, sat);
            }

            void main() {
                if ((uLookMode == 0 || uLookIntensity <= 0.001) &&
                    abs(uBrightness) < 0.002 &&
                    abs(uWarmth) < 0.002 &&
                    uVignette < 0.002) {
                    gl_FragColor = texture2D(sTexture, vTexCoord);
                    return;
                }

                vec3 base = texture2D(sTexture, vTexCoord).rgb;
                vec3 styled = base;
                float builtinVignette = 0.0;

                if (uLookMode == 1) {
                    // Avoid re-sharpening sensor noise or boosting warm skin tones.
                    float l = calcLuma(base);
                    styled = base + vec3(0.045 * l * (1.0 - l));
                } else if (uLookMode == 2) {
                    // Soft Skin: skin-tone-weighted 5-tap edge-preserving smoothing
                    vec2 stepUv = uTexelSize * 2.0;
                    vec3 t0 = texture2D(sTexture, vTexCoord + vec2( stepUv.x,  stepUv.y)).rgb;
                    vec3 t1 = texture2D(sTexture, vTexCoord + vec2(-stepUv.x,  stepUv.y)).rgb;
                    vec3 t2 = texture2D(sTexture, vTexCoord + vec2( stepUv.x, -stepUv.y)).rgb;
                    vec3 t3 = texture2D(sTexture, vTexCoord + vec2(-stepUv.x, -stepUv.y)).rgb;

                    vec3 d0 = t0 - base;
                    vec3 d1 = t1 - base;
                    vec3 d2 = t2 - base;
                    vec3 d3 = t3 - base;
                    float invSigmaSq = 1.0 / 0.0065;
                    float w0 = exp(-dot(d0, d0) * invSigmaSq);
                    float w1 = exp(-dot(d1, d1) * invSigmaSq);
                    float w2 = exp(-dot(d2, d2) * invSigmaSq);
                    float w3 = exp(-dot(d3, d3) * invSigmaSq);
                    float wSum = 1.0 + w0 + w1 + w2 + w3;
                    vec3 smoothed = (base + t0 * w0 + t1 * w1 + t2 * w2 + t3 * w3) / wSum;

                    // BT.601 chrominance skin-tone mask with smoothstep feathering
                    float y  = 0.299 * base.r + 0.587 * base.g + 0.114 * base.b;
                    float cb = 0.5 - 0.168736 * base.r - 0.331264 * base.g + 0.5 * base.b;
                    float cr = 0.5 + 0.5 * base.r - 0.418688 * base.g - 0.081312 * base.b;
                    float cbMask = smoothstep(0.27, 0.32, cb) * (1.0 - smoothstep(0.48, 0.54, cb));
                    float crMask = smoothstep(0.49, 0.53, cr) * (1.0 - smoothstep(0.66, 0.72, cr));
                    float lumMask = smoothstep(0.06, 0.16, y) * (1.0 - smoothstep(0.92, 0.99, y));
                    float skinMask = cbMask * crMask * lumMask;

                    styled = mix(base, smoothed, skinMask * 0.85);
                    styled = styled + vec3(0.025, 0.021, 0.017) * skinMask * (1.0 - base * 0.5);
                } else if (uLookMode == 3) {
                    // Warm: golden-hour tone weighted toward mid/highlights, gentle lift & vignette
                    float l = calcLuma(base);
                    float hiWeight = smoothstep(0.08, 0.75, l);
                    vec3 warmGain = mix(vec3(1.0, 1.0, 1.0), vec3(1.05, 1.01, 0.93), 0.35 + 0.65 * hiWeight);
                    styled = base * warmGain;
                    styled = styled + vec3(0.020) * (1.0 - styled) * (1.0 - l);
                    styled = applyContrast(styled, 0.06);
                    styled = applySaturation(styled, 1.08);
                    builtinVignette = 0.14;
                } else if (uLookMode == 4) {
                    // Cinema: teal shadows, warm peach highlights, lifted black toe, filmic S-curve
                    float l = calcLuma(base);
                    float shMask = 1.0 - smoothstep(0.05, 0.55, l);
                    float hiMask = smoothstep(0.45, 0.95, l);
                    styled = applySaturation(base, 0.94);
                    styled = styled + vec3(-0.025, 0.010, 0.035) * shMask;
                    styled = styled + vec3(0.035, 0.015, -0.025) * hiMask;
                    styled = applyContrast(styled, 0.14);
                    styled = styled * 0.978 + vec3(0.022);
                    builtinVignette = 0.24;
                } else if (uLookMode == 6) {
                    vec2 delta = (vTexCoord - uFace.xy) / max(uFace.zw, vec2(0.001));
                    float face = uFill * (1.0 - smoothstep(0.10, 0.90, dot(delta, delta)));
                    vec3 corrected = base;
                    float amount = 0.90;
                    if (uAdaptive) {
                        vec3 scene = texture2D(uCorrection, vec2(0.25, 0.5)).rgb;
                        vec4 subject = texture2D(uCorrection, vec2(0.75, 0.5));
                        vec3 gains = (scene - 0.5) * 0.5 + face * (subject.rgb - 0.5) * 0.5;
                        float protect = 1.0 - smoothstep(0.75, 1.0, calcLuma(base));
                        corrected *= 1.0 + clamp(gains, vec3(-0.20), vec3(0.23)) * protect;
                        // Give dim faces more fill while preserving contrast on lit faces.
                        amount = subject.a * (1.0 + 0.60 * subject.a);
                    }
                    float l = dot(corrected, vec3(0.2126, 0.7152, 0.0722));
                    float lift = 0.48 * l * (1.0 - l) * (1.0 - l);
                    float shoulder = 0.055 * smoothstep(0.58, 1.0, l);
                    float redExcess = corrected.r - max(corrected.g, corrected.b);
                    float chroma = 1.0 - 0.20 * smoothstep(0.04, 0.32, redExcess);
                    float fill = face * amount * l * (1.0 - l) * (1.0 - l);
                    fill *= smoothstep(0.025, 0.14, l);
                    float tone = l + lift - shoulder + fill;
                    styled = vec3(tone) + (corrected - vec3(l)) * chroma * (1.0 + 0.12 * face);
                    float spill = max(0.0, min(corrected.r, corrected.b) - corrected.g);
                    styled += vec3(-0.22, 0.20, -0.22) * spill;
                } else if (uLookMode == 5) {
                    // B&W: balanced luminance, crisp S-curve, subtle warm silver-halide tint
                    float l = calcLuma(base);
                    float g = clamp(mix(l, l * l * (3.0 - 2.0 * l), 0.18), 0.0, 1.0);
                    styled = vec3(g) * vec3(1.01, 1.0, 0.97);
                    builtinVignette = 0.18;
                }

                float intensity = clamp(uLookIntensity, 0.0, 1.0);
                vec3 rgb = mix(base, clamp(styled, 0.0, 1.0), intensity);

                if (abs(uBrightness) >= 0.002) {
                    float b = uBrightness;
                    if (b > 0.0) {
                        rgb = rgb + vec3(b) * (1.0 - rgb * 0.55);
                    } else {
                        rgb = rgb * (1.0 + b * 0.85) + vec3(b * 0.25);
                    }
                }

                if (abs(uWarmth) >= 0.002) {
                    float w = uWarmth;
                    rgb.r = rgb.r + w * 0.45;
                    rgb.g = rgb.g + w * 0.08;
                    rgb.b = rgb.b - w * 0.45;
                }

                float vig = clamp(builtinVignette * intensity + uVignette, 0.0, 0.85);
                if (vig >= 0.002) {
                    vec2 centered = vOutTexCoord - vec2(0.5, 0.5);
                    float dist = dot(centered, centered) * 2.0;
                    float falloff = smoothstep(0.22, 1.05, dist);
                    rgb = rgb * (1.0 - vig * falloff);
                }

                gl_FragColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
            }
        """

        private val QUAD_VERTICES: FloatBuffer = ByteBuffer
            .allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        -1f, -1f, // bottom-left
                        1f, -1f,  // bottom-right
                        -1f, 1f,  // top-left
                        1f, 1f,   // top-right
                    ),
                )
                position(0)
            }

        private val QUAD_TEX_COORDS: FloatBuffer = ByteBuffer
            .allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        0f, 0f,
                        1f, 0f,
                        0f, 1f,
                        1f, 1f,
                    ),
                )
                position(0)
            }
    }
}

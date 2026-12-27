package com.phonecam.companion

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Offline QR scanner using Camera2 YUV_420_888 luminance planes and pure-Java ZXing.
 * Returns the raw JSON payload only after validating it matches a PhoneCam pairing QR.
 */
class QrScanActivity : AppCompatActivity() {
    private lateinit var previewView: TextureView
    private lateinit var statusText: TextView

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewSize: Size = Size(1280, 720)

    private val handled = AtomicBoolean(false)
    private val decoding = AtomicBoolean(false)

    @Volatile
    private var lastAttemptMs: Long = 0L

    private val qrReader = MultiFormatReader().apply {
        val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
            put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
            put(DecodeHintType.TRY_HARDER, true)
        }
        setHints(hints)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        setContentView(R.layout.activity_qr_scan)
        previewView = findViewById(R.id.qrPreview)
        statusText = findViewById(R.id.qrStatusText)
        findViewById<Button>(R.id.btnQrCancel).setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }

        val topBar = findViewById<View>(R.id.qrTopBar)
        val bottomBar = findViewById<View>(R.id.qrBottomBar)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.qrRoot)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val padH = (20 * resources.displayMetrics.density).toInt()
            val padV = (16 * resources.displayMetrics.density).toInt()
            topBar.setPadding(padH, bars.top + padV, padH, padV)
            bottomBar.setPadding(padH, padV, padH, bars.bottom + padV)
            insets
        }

        previewView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                openScannerCamera(width, height)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                applyPreviewTransform(width, height)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                closeScannerCamera()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }

    override fun onResume() {
        super.onResume()
        if (previewView.isAvailable && cameraDevice == null && !handled.get()) {
            openScannerCamera(previewView.width, previewView.height)
        }
    }

    override fun onPause() {
        closeScannerCamera()
        super.onPause()
    }

    @SuppressLint("MissingPermission")
    private fun openScannerCamera(viewW: Int, viewH: Int) {
        if (handled.get() || cameraDevice != null) return
        val thread = HandlerThread("phonecam-qr").also { it.start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler

        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = selectBackCamera(mgr) ?: run {
                statusText.setText(R.string.qr_camera_error)
                return
            }
            val chars = mgr.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val previewChoices = map?.getOutputSizes(SurfaceTexture::class.java)
            val yuvChoices = map?.getOutputSizes(ImageFormat.YUV_420_888)
            previewSize = chooseScanSize(previewChoices, 1280, 720)
            val analysisSize = chooseScanSize(yuvChoices, 1280, 720)

            val texture = previewView.surfaceTexture ?: return
            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            applyPreviewTransform(viewW, viewH)

            val pSurface = Surface(texture)
            previewSurface = pSurface

            val reader = ImageReader.newInstance(
                analysisSize.width,
                analysisSize.height,
                ImageFormat.YUV_420_888,
                2,
            ).apply {
                setOnImageAvailableListener({ ir -> processImage(ir) }, handler)
            }
            imageReader = reader

            mgr.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (handled.get() || isFinishing || isDestroyed) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                        startPreviewSession(camera, pSurface, reader.surface, chars, handler)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        cameraDevice = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        cameraDevice = null
                        runOnUiThread { statusText.setText(R.string.qr_camera_error) }
                    }
                },
                handler,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed opening QR scanner camera", e)
            statusText.setText(R.string.qr_camera_error)
        }
    }

    private fun startPreviewSession(
        camera: CameraDevice,
        pSurface: Surface,
        aSurface: Surface,
        chars: CameraCharacteristics,
        handler: Handler,
    ) {
        try {
            val executor = Executor { cmd -> handler.post(cmd) }
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(pSurface), OutputConfiguration(aSurface)),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (handled.get() || isFinishing || isDestroyed) {
                            session.close()
                            return
                        }
                        captureSession = session
                        try {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(pSurface)
                                addTarget(aSurface)
                                val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                                if (afModes != null && CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes) {
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                }
                            }.build()
                            session.setRepeatingRequest(req, null, handler)
                        } catch (e: Exception) {
                            Log.e(TAG, "QR repeating request failed", e)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runOnUiThread { statusText.setText(R.string.qr_camera_error) }
                    }
                },
            )
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.e(TAG, "QR session config failed", e)
            runOnUiThread { statusText.setText(R.string.qr_camera_error) }
        }
    }

    private fun processImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (handled.get()) return
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastAttemptMs < DECODE_INTERVAL_MS) return
            if (!decoding.compareAndSet(false, true)) return
            lastAttemptMs = nowMs

            try {
                val yData = extractLuminance(image)
                val source = PlanarYUVLuminanceSource(
                    yData,
                    image.width,
                    image.height,
                    0,
                    0,
                    image.width,
                    image.height,
                    false,
                )
                val bitmap = BinaryBitmap(HybridBinarizer(source))
                val result = try {
                    qrReader.decodeWithState(bitmap)
                } catch (_: NotFoundException) {
                    null
                } finally {
                    qrReader.reset()
                }
                val text = result?.text ?: return
                if (PairingManager.parseQrPayload(text) != null) {
                    if (handled.compareAndSet(false, true)) {
                        runOnUiThread {
                            setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_PAYLOAD, text))
                            finish()
                        }
                    }
                } else {
                    runOnUiThread { statusText.setText(R.string.qr_invalid) }
                }
            } finally {
                decoding.set(false)
            }
        } finally {
            image.close()
        }
    }

    private fun extractLuminance(image: Image): ByteArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        val out = ByteArray(w * h)
        if (pixelStride == 1 && rowStride == w && buffer.remaining() >= out.size) {
            buffer.get(out)
            return out
        }
        val rowBuf = ByteArray(rowStride)
        for (row in 0 until h) {
            val pos = row * rowStride
            if (pos >= buffer.limit()) break
            buffer.position(pos)
            val copyLen = minOf(rowStride, buffer.remaining())
            buffer.get(rowBuf, 0, copyLen)
            if (pixelStride == 1) {
                System.arraycopy(rowBuf, 0, out, row * w, minOf(w, copyLen))
            } else {
                for (col in 0 until w) {
                    val srcIdx = col * pixelStride
                    if (srcIdx >= copyLen) break
                    out[row * w + col] = rowBuf[srcIdx]
                }
            }
        }
        return out
    }

    private fun applyPreviewTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0) return
        val viewRatio = viewW.toFloat() / viewH.toFloat()
        // TextureView auto-rotates rear camera preview for portrait; match effective portrait ratio.
        val effectiveW = minOf(previewSize.width, previewSize.height).toFloat()
        val effectiveH = maxOf(previewSize.width, previewSize.height).toFloat()
        val bufRatio = effectiveW / effectiveH
        val scaleX: Float
        val scaleY: Float
        if (bufRatio > viewRatio) {
            scaleX = bufRatio / viewRatio
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewRatio / bufRatio
        }
        val matrix = Matrix().apply {
            setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        }
        previewView.setTransform(matrix)
    }

    private fun closeScannerCamera() {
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
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null

        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    private fun selectBackCamera(mgr: CameraManager): String? {
        for (id in mgr.cameraIdList) {
            val chars = mgr.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return mgr.cameraIdList.firstOrNull()
    }

    private fun chooseScanSize(choices: Array<Size>?, targetW: Int, targetH: Int): Size {
        if (choices.isNullOrEmpty()) return Size(targetW, targetH)
        choices.firstOrNull { it.width == targetW && it.height == targetH }?.let { return it }
        return choices.minByOrNull { size ->
            abs(size.width - targetW) + abs(size.height - targetH)
        } ?: Size(targetW, targetH)
    }

    companion object {
        private const val TAG = "QrScanActivity"
        private const val DECODE_INTERVAL_MS = 120L
        const val EXTRA_QR_PAYLOAD = "qr_payload"
    }
}

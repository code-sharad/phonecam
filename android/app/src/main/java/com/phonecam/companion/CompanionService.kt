package com.phonecam.companion

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

/**
 * Foreground service hosting the PhoneCam mTLS server, NSD advertisement, pairing window,
 * heartbeat watchdog (12 s timeout), bounded async low-latency TLS writer, telemetry,
 * local preview attachment, and live Camera2 studio controls.
 */
class CompanionService : Service() {
    data class ServiceState(
        val running: Boolean = false,
        val port: Int = Protocol.DEFAULT_PORT,
        val statusText: String = "Stopped",
        val connectedLaptopName: String? = null,
        val streaming: Boolean = false,
        val streamInfo: String? = null,
        val streamMode: String? = null,
        val streamLens: String = "back",
        val streamWidth: Int = 0,
        val streamHeight: Int = 0,
        val streamFps: Int = 0,
        val actualFps: Int = 0,
        val bitrateMbps: Int = 0,
        val droppedFrames: Long = 0L,
        val rttMs: Int = -1,
        val streamElapsedSec: Int = 0,
        val batteryPct: Int = -1,
        val batteryTempC: Float = 0f,
        val zoomRatio: Float = 1f,
        val minZoom: Float = 1f,
        val maxZoom: Float = 1f,
        val torchSupported: Boolean = false,
        val torchEnabled: Boolean = false,
        val exposureEv: Int = 0,
        val exposureMin: Int = 0,
        val exposureMax: Int = 0,
        val exposureStep: Float = 1f / 3f,
        val focusSupported: Boolean = false,
        val aeAfLocked: Boolean = false,
        val mirrorFront: Boolean = true,
        val lookParams: StudioLook.Params = StudioLook.Params(),
        val compareBypass: Boolean = false,
        val pairingMode: PairingManager.Mode = PairingManager.Mode.NONE,
        val pairingCode: String? = null,
        val pairingSecondsLeft: Int = 0,
        val pairingTargetName: String? = null,
        val pairedDevices: List<IdentityStore.PairedDevice> = emptyList(),
        val localAddresses: List<NetworkUtils.LocalAddress> = emptyList(),
        val phoneFingerprintPrefix: String = "",
        val lastError: String? = null,
    )

    inner class LocalBinder : Binder() {
        fun getService(): CompanionService = this@CompanionService
    }

    private data class QueuedFrame(
        val type: Byte,
        val ptsUs: Long,
        val payload: ByteArray,
        val enqueuedMs: Long,
    )

    /**
     * Bounded async writer decoupling MediaCodec/AudioRecord threads from TLS socket I/O.
     * Priority order: control/heartbeat -> audio -> video.
     * On video backlog, drops non-keyframes cleanly until the next IDR keyframe and requests
     * an immediate sync frame from the encoder so preview stays low-latency with no artifacts.
     */
    private class AsyncFrameWriter(
        private val delegate: Protocol.FrameWriter,
        private val onNeedKeyframe: () -> Unit,
        private val onFatalIoError: () -> Unit,
    ) {
        private val lock = ReentrantLock()
        private val notEmpty = lock.newCondition()
        private val drained = lock.newCondition()
        private val ctrlQueue = ArrayDeque<QueuedFrame>()
        private val audioQueue = ArrayDeque<QueuedFrame>()
        private val videoQueue = ArrayDeque<QueuedFrame>()
        private val droppedFramesCounter = AtomicLong(0L)
        private val droppedAudioFramesCounter = AtomicLong(0L)
        private val maxQueueAgeWindowMs = AtomicLong(0L)
        private val maxWriteDurationWindowMs = AtomicLong(0L)

        @Volatile
        private var closed = false

        @Volatile
        private var writing = false

        @Volatile
        private var maxVideoFrames = PREVIEW_MAX_VIDEO_FRAMES

        @Volatile
        private var videoCodec: String = "h264"

        @Volatile
        private var maxVideoAgeMs = PREVIEW_MAX_VIDEO_AGE_MS

        private var droppingUntilKeyframe = false

        private var thread: Thread? = null

        val droppedFrames: Long
            get() = droppedFramesCounter.get()

        val droppedAudioFrames: Long
            get() = droppedAudioFramesCounter.get()

        fun start() {
            lock.withLock {
                if (closed || thread != null) return
                thread = Thread(::runLoop, "phonecam-writer").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        fun consumeCongestionSample(): Pair<Long, Long> {
            val age = maxQueueAgeWindowMs.getAndSet(0L)
            val writeMs = maxWriteDurationWindowMs.getAndSet(0L)
            return age to writeMs
        }

        fun setVideoCodec(codec: String) {
            lock.withLock {
                videoCodec = if (codec == "hevc") "hevc" else "h264"
            }
        }

        fun configureStream(mode: String, codec: String = "h264") {
            lock.withLock {
                videoCodec = codec
                videoQueue.clear()
                audioQueue.clear()
                droppingUntilKeyframe = false
                droppedFramesCounter.set(0L)
                droppedAudioFramesCounter.set(0L)
                if (mode == "record") {
                    maxVideoFrames = RECORD_MAX_VIDEO_FRAMES
                    maxVideoAgeMs = RECORD_MAX_VIDEO_AGE_MS
                } else {
                    maxVideoFrames = PREVIEW_MAX_VIDEO_FRAMES
                    maxVideoAgeMs = PREVIEW_MAX_VIDEO_AGE_MS
                }
            }
        }

        /**
         * Waits for queued media frames and any in-flight write to flush onto the TLS stream
         * so a subsequent `stopped` control message is ordered strictly behind final media.
         */
        fun drainMediaQueues(timeoutMs: Long = 2_500L): Boolean {
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(100L, 10_000L))
            lock.withLock {
                if (thread == null) return true
                while (!closed && (audioQueue.isNotEmpty() || videoQueue.isNotEmpty() || writing)) {
                    val remaining = deadlineNanos - System.nanoTime()
                    if (remaining <= 0L) return false
                    try {
                        drained.awaitNanos(remaining)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
                return !closed
            }
        }

        fun clearMediaQueues() {
            lock.withLock {
                videoQueue.clear()
                audioQueue.clear()
                droppingUntilKeyframe = false
            }
        }

        fun enqueueJson(obj: JSONObject) {
            val bytes = obj.toString().toByteArray(Charsets.UTF_8)
            enqueueControl(Protocol.MSG_CTRL, 0L, bytes)
        }

        fun enqueueHeartbeat() {
            enqueueControl(Protocol.MSG_HEARTBEAT, 0L, ByteArray(0))
        }

        private fun enqueueControl(type: Byte, ptsUs: Long, payload: ByteArray) {
            val nowMs = SystemClock.elapsedRealtime()
            lock.withLock {
                if (closed) return
                ctrlQueue.addLast(QueuedFrame(type, ptsUs, payload, nowMs))
                notEmpty.signal()
            }
        }

        fun enqueueFrame(type: Byte, ptsUs: Long, payload: ByteArray) {
            when (type) {
                Protocol.MSG_VIDEO -> enqueueVideo(ptsUs, payload)
                Protocol.MSG_AUDIO -> enqueueAudio(ptsUs, payload)
                else -> enqueueControl(type, ptsUs, payload)
            }
        }

        private fun enqueueAudio(ptsUs: Long, payload: ByteArray) {
            val nowMs = SystemClock.elapsedRealtime()
            lock.withLock {
                if (closed) return
                if (audioQueue.size >= MAX_AUDIO_FRAMES) {
                    audioQueue.pollFirst()
                    droppedAudioFramesCounter.incrementAndGet()
                }
                audioQueue.addLast(QueuedFrame(Protocol.MSG_AUDIO, ptsUs, payload, nowMs))
                notEmpty.signal()
            }
        }

        private fun enqueueVideo(ptsUs: Long, payload: ByteArray) {
            val nowMs = SystemClock.elapsedRealtime()
            val isKey = Protocol.isVideoKeyframe(payload, videoCodec)
            var requestKey = false

            lock.withLock {
                if (closed) return
                if (droppingUntilKeyframe) {
                    if (!isKey) {
                        droppedFramesCounter.incrementAndGet()
                        return
                    }
                    droppingUntilKeyframe = false
                }

                val tooMany = videoQueue.size >= maxVideoFrames
                val tooOld = videoQueue.isNotEmpty() &&
                    maxVideoAgeMs != Long.MAX_VALUE &&
                    (nowMs - videoQueue.first().enqueuedMs) > maxVideoAgeMs

                if (tooMany || tooOld) {
                    val dropped = videoQueue.size.toLong()
                    videoQueue.clear()
                    if (dropped > 0) {
                        droppedFramesCounter.addAndGet(dropped)
                    }
                    if (isKey) {
                        droppingUntilKeyframe = false
                    } else {
                        droppedFramesCounter.incrementAndGet()
                        droppingUntilKeyframe = true
                        requestKey = true
                        return@withLock
                    }
                }

                videoQueue.addLast(QueuedFrame(Protocol.MSG_VIDEO, ptsUs, payload, nowMs))
                notEmpty.signal()
            }

            if (requestKey) {
                onNeedKeyframe()
            }
        }

        fun close() {
            val toInterrupt: Thread?
            lock.withLock {
                if (closed) return
                closed = true
                ctrlQueue.clear()
                audioQueue.clear()
                videoQueue.clear()
                toInterrupt = thread
                notEmpty.signalAll()
                drained.signalAll()
            }
            toInterrupt?.interrupt()
        }

        private fun runLoop() {
            try {
                while (true) {
                    val next = lock.withLock {
                        writing = false
                        if (audioQueue.isEmpty() && videoQueue.isEmpty()) {
                            drained.signalAll()
                        }
                        while (!closed && ctrlQueue.isEmpty() && audioQueue.isEmpty() && videoQueue.isEmpty()) {
                            try {
                                notEmpty.await()
                            } catch (_: InterruptedException) {
                                if (closed) return@withLock null
                            }
                        }
                        if (closed) return@withLock null
                        val picked = ctrlQueue.pollFirst() ?: audioQueue.pollFirst() ?: videoQueue.pollFirst()
                        if (picked != null) writing = true
                        picked
                    } ?: return

                    val startedWriteMs = SystemClock.elapsedRealtime()
                    if (next.type == Protocol.MSG_VIDEO) {
                        val ageMs = (startedWriteMs - next.enqueuedMs).coerceAtLeast(0L)
                        maxQueueAgeWindowMs.accumulateAndGet(ageMs, ::maxOf)
                    }
                    delegate.writeFrame(next.type, next.ptsUs, next.payload)
                    if (next.type == Protocol.MSG_VIDEO) {
                        val durMs = (SystemClock.elapsedRealtime() - startedWriteMs).coerceAtLeast(0L)
                        maxWriteDurationWindowMs.accumulateAndGet(durMs, ::maxOf)
                    }
                }
            } catch (_: IOException) {
                if (!closed) {
                    closed = true
                    onFatalIoError()
                }
            } catch (_: Exception) {
                if (!closed) {
                    closed = true
                    onFatalIoError()
                }
            } finally {
                lock.withLock {
                    writing = false
                    drained.signalAll()
                }
            }
        }

        companion object {
            private const val PREVIEW_MAX_VIDEO_FRAMES = 6
            private const val PREVIEW_MAX_VIDEO_AGE_MS = 180L
            private const val RECORD_MAX_VIDEO_FRAMES = 120
            private const val RECORD_MAX_VIDEO_AGE_MS = Long.MAX_VALUE
            private const val MAX_AUDIO_FRAMES = 120
        }
    }

    private class ClientSession(
        val socket: SSLSocket,
        val peerSha256: String,
        val laptopName: String,
        rawWriter: Protocol.FrameWriter,
    ) {
        @Volatile
        var streamer: MediaStreamer? = null

        @Volatile
        var webrtcStreamer: WebRtcStreamer? = null

        val isStreaming: Boolean
            get() = streamer != null || webrtcStreamer != null

        val activeMediaStreamer: MediaStreamer?
            get() = streamer ?: webrtcStreamer?.mediaStreamer

        @Volatile
        var streamingInfo: String? = null

        @Volatile
        var streamMode: String? = null

        @Volatile
        var streamLens: String = "back"

        @Volatile
        var streamWidth: Int = 0

        @Volatile
        var streamHeight: Int = 0

        @Volatile
        var streamFps: Int = 0

        @Volatile
        var bitrateMbps: Int = 0

        @Volatile
        var targetBitrateBps: Int = 0

        @Volatile
        var currentBitrateBps: Int = 0

        private var lastAbrDrops: Long = 0L
        private var lastAbrHealthySinceMs: Long = 0L
        private var lastStatsSentMs: Long = 0L

        @Volatile
        var streamStartElapsedMs: Long = 0L

        @Volatile
        var rttMs: Int = -1

        @Volatile
        var sessionId: Long = 0L

        private val fpsLock = Any()
        private val videoFrameTimestampsMs = ArrayDeque<Long>()

        val asyncWriter: AsyncFrameWriter = AsyncFrameWriter(
            delegate = rawWriter,
            onNeedKeyframe = { streamer?.requestKeyframe() },
            onFatalIoError = { closeQuietly() },
        )

        fun stepAdaptiveBitrate(nowMs: Long) {
            if (webrtcStreamer != null) return // WebRTC GCC handles per-packet adaptive bitrate.
            val active = streamer ?: return
            val target = targetBitrateBps
            if (target <= 0 || streamMode == "test") return
            val minBps = if (streamWidth >= 1920 || streamHeight >= 1920) 2_000_000 else 1_000_000
            val cur = if (currentBitrateBps > 0) currentBitrateBps else target
            val totalDrops = asyncWriter.droppedFrames
            val dropsDelta = (totalDrops - lastAbrDrops).coerceAtLeast(0L)
            lastAbrDrops = totalDrops
            val (maxAgeMs, maxWriteMs) = asyncWriter.consumeCongestionSample()
            if (dropsDelta > 0L || maxWriteMs > 120L || maxAgeMs > 140L) {
                val next = (cur * 0.70).roundToInt().coerceIn(minBps, target)
                if (next < cur) {
                    currentBitrateBps = next
                    bitrateMbps = ((next + 500_000) / 1_000_000).coerceAtLeast(1)
                    active.setDynamicBitrate(next)
                }
                lastAbrHealthySinceMs = nowMs
            } else if (cur < target && maxAgeMs < 40L && maxWriteMs < 40L) {
                if (lastAbrHealthySinceMs == 0L) {
                    lastAbrHealthySinceMs = nowMs
                } else if (nowMs - lastAbrHealthySinceMs >= 3_000L) {
                    val next = (cur + 500_000).coerceAtMost(target)
                    currentBitrateBps = next
                    bitrateMbps = ((next + 500_000) / 1_000_000).coerceAtLeast(1)
                    active.setDynamicBitrate(next)
                    lastAbrHealthySinceMs = nowMs
                }
            } else {
                lastAbrHealthySinceMs = nowMs
            }
        }

        fun maybeSendStats(nowMs: Long, batteryPct: Int, batteryTempC: Float) {
            if (!isStreaming || nowMs - lastStatsSentMs < 1_000L) return
            lastStatsSentMs = nowMs
            val rtc = webrtcStreamer
            if (rtc != null) {
                rtc.pollStats { rtcStats ->
                    if (!isStreaming || webrtcStreamer !== rtc) return@pollStats
                    if (rtcStats.rttMs >= 0) rttMs = rtcStats.rttMs
                    if (rtcStats.bitrateKbps > 0) {
                        bitrateMbps = ((rtcStats.bitrateKbps + 500) / 1_000).coerceAtLeast(1)
                    }
                    val obj = JSONObject()
                        .put("type", "stats")
                        .put("transport", "webrtc")
                        .put("fps", currentActualFps())
                    if (sessionId > 0L) obj.put("session_id", sessionId)
                    if (batteryPct >= 0) obj.put("battery", batteryPct)
                    if (batteryTempC > 0f) obj.put("temp_c", batteryTempC.toDouble())
                    if (rttMs >= 0) obj.put("rtt_ms", rttMs)
                    asyncWriter.enqueueJson(obj)
                }
                return
            }
            val obj = JSONObject()
                .put("type", "stats")
                .put("transport", "tcp")
                .put("fps", currentActualFps())
                .put("dropped", asyncWriter.droppedFrames)
                .put("dropped_audio", asyncWriter.droppedAudioFrames)
            if (sessionId > 0L) obj.put("session_id", sessionId)
            if (batteryPct >= 0) obj.put("battery", batteryPct)
            if (batteryTempC > 0f) obj.put("temp_c", batteryTempC.toDouble())
            if (rttMs >= 0) obj.put("rtt_ms", rttMs)
            asyncWriter.enqueueJson(obj)
        }

        fun recordVideoFrame() {
            val now = SystemClock.elapsedRealtime()
            synchronized(fpsLock) {
                videoFrameTimestampsMs.addLast(now)
                val cutoff = now - 1_000L
                while (videoFrameTimestampsMs.isNotEmpty() && videoFrameTimestampsMs.first() < cutoff) {
                    videoFrameTimestampsMs.pollFirst()
                }
            }
        }

        fun currentActualFps(): Int {
            if (!isStreaming) return 0
            val cutoff = SystemClock.elapsedRealtime() - 1_000L
            synchronized(fpsLock) {
                while (videoFrameTimestampsMs.isNotEmpty() && videoFrameTimestampsMs.first() < cutoff) {
                    videoFrameTimestampsMs.pollFirst()
                }
                return videoFrameTimestampsMs.size
            }
        }

        fun clearStreamStats() {
            streamingInfo = null
            streamMode = null
            streamWidth = 0
            streamHeight = 0
            streamFps = 0
            bitrateMbps = 0
            streamStartElapsedMs = 0L
            synchronized(fpsLock) {
                videoFrameTimestampsMs.clear()
            }
            asyncWriter.clearMediaQueues()
        }

        fun closeQuietly() {
            val s = streamer
            streamer = null
            val rtc = webrtcStreamer
            webrtcStreamer = null
            clearStreamStats()
            asyncWriter.close()
            rtc?.stop()
            s?.stop()
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "phonecam-lifecycle").apply { isDaemon = true }
    }
    private val running = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val activeSession = AtomicReference<ClientSession?>(null)
    private val sessionIdSeq = AtomicLong(0L)
    private val sessionGeneration = AtomicLong(0L)
    private val pendingHandshakes = AtomicInteger(0)
    private val pendingSockets = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val nsdRegistered = AtomicBoolean(false)

    private lateinit var identityStore: IdentityStore
    private val pairingManager = PairingManager()

    private var serverSocket: SSLServerSocket? = null
    private var acceptThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var listeningPort: Int = Protocol.DEFAULT_PORT
    private var lastError: String? = null
    private var lastNotifiedStatus: String? = null
    @Volatile
    private var cachedAddresses: List<NetworkUtils.LocalAddress> = emptyList()
    private var lastAddressRefreshMs: Long = 0L

    // Pending local preview surface (survives stream restarts & attaches automatically on start)
    private val previewLock = Any()
    private var pendingPreviewSurface: Surface? = null
    private var pendingPreviewWidth: Int = 0
    private var pendingPreviewHeight: Int = 0

    // Live camera control state reflected in ServiceState
    @Volatile
    private var zoomRatio: Float = 1f

    @Volatile
    private var minZoom: Float = 1f

    @Volatile
    private var maxZoom: Float = 1f

    @Volatile
    private var torchSupported: Boolean = false

    @Volatile
    private var torchEnabled: Boolean = false

    @Volatile
    private var exposureEv: Int = 0

    @Volatile
    private var exposureMin: Int = 0

    @Volatile
    private var exposureMax: Int = 0

    @Volatile
    private var exposureStep: Float = 1f / 3f

    @Volatile
    private var focusSupported: Boolean = false

    @Volatile
    private var aeAfLocked: Boolean = false

    @Volatile
    private var mirrorFront: Boolean = true

    @Volatile
    private var currentRotation: Int = 0

    @Volatile
    private var streamBaseRotation: Int = 0

    @Volatile
    private var autoRotate: Boolean = false

    @Volatile
    private var pendingAutoRotation: Int = -1

    private var orientationListener: OrientationEventListener? = null
    private var orientationListening: Boolean = false

    private val orientationApplyRunnable = Runnable {
        val next = pendingAutoRotation
        pendingAutoRotation = -1
        if (next < 0 || !running.get() || !autoRotate) return@Runnable
        val session = activeSession.get() ?: return@Runnable
        if (!session.isStreaming || session.streamMode == "test") return@Runnable
        if (next == currentRotation) return@Runnable
        if (Protocol.isSameRotationParity(next, streamBaseRotation)) {
            setRotation(next, fromRemote = false)
        } else if (session.streamMode == "preview") {
            // Cross-parity change during preview: ask desktop to restart cleanly at new aspect ratio.
            session.asyncWriter.enqueueJson(
                buildCameraStateJson(source = "phone", requestedRotation = next),
            )
        }
    }

    private fun updateOrientationListener() {
        val session = activeSession.get()
        val shouldListen = running.get() && autoRotate && session != null &&
            session.isStreaming && session.streamMode != "test"
        mainHandler.post {
            if (shouldListen && !orientationListening) {
                try {
                    val listener = orientationListener ?: object : OrientationEventListener(applicationContext) {
                        override fun onOrientationChanged(orientation: Int) {
                            if (!autoRotate || !running.get()) return
                            val cur = currentRotation
                            val mapped = Protocol.mapDeviceOrientationToRotation(orientation, cur)
                            if (mapped == cur) {
                                mainHandler.removeCallbacks(orientationApplyRunnable)
                                pendingAutoRotation = -1
                                return
                            }
                            if (mapped != pendingAutoRotation) {
                                pendingAutoRotation = mapped
                                mainHandler.removeCallbacks(orientationApplyRunnable)
                                mainHandler.postDelayed(orientationApplyRunnable, 300L)
                            }
                        }
                    }.also { orientationListener = it }
                    if (listener.canDetectOrientation()) {
                        listener.enable()
                        orientationListening = true
                    }
                } catch (_: Exception) {
                    orientationListening = false
                }
            } else if (!shouldListen && orientationListening) {
                mainHandler.removeCallbacks(orientationApplyRunnable)
                pendingAutoRotation = -1
                try {
                    orientationListener?.disable()
                } catch (_: Exception) {
                }
                orientationListening = false
            }
        }
    }

    @Volatile
    private var lookParams: StudioLook.Params = StudioLook.Params()

    @Volatile
    private var compareBypass: Boolean = false

    // Battery telemetry
    @Volatile
    private var batteryPct: Int = -1

    @Volatile
    private var batteryTempC: Float = 0f

    private val cameraStatePushPending = AtomicBoolean(false)

    private val cameraStatePushRunnable = Runnable {
        cameraStatePushPending.set(false)
        val session = activeSession.get() ?: return@Runnable
        if (session.isStreaming) {
            session.asyncWriter.enqueueJson(buildCameraStateJson(source = "phone"))
        }
    }

    private fun scheduleCameraStatePush() {
        val session = activeSession.get() ?: return
        if (!session.isStreaming) return
        if (cameraStatePushPending.compareAndSet(false, true)) {
            mainHandler.postDelayed(cameraStatePushRunnable, 80L)
        }
    }

    private fun buildCameraStateJson(
        source: String,
        includeType: Boolean = true,
        requestedRotation: Int? = null,
    ): JSONObject =
        Protocol.buildCameraStateJson(
            source = source,
            zoomRatio = zoomRatio,
            minZoom = minZoom,
            maxZoom = maxZoom,
            torchSupported = torchSupported,
            torchEnabled = torchEnabled,
            exposureEv = exposureEv,
            exposureMin = exposureMin,
            exposureMax = exposureMax,
            exposureStep = exposureStep,
            focusSupported = focusSupported,
            aeAfLocked = aeAfLocked,
            mirrorFront = mirrorFront,
            look = lookParams,
            rotation = currentRotation,
            autoRotate = autoRotate,
            requestedRotation = requestedRotation,
            includeType = includeType,
        )

    private val pairingTicker = object : Runnable {
        override fun run() {
            val active = pairingManager.isActive()
            publishState()
            if (active && running.get()) {
                mainHandler.postDelayed(this, 1_000L)
            }
        }
    }

    private val telemetryTicker = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val nowMs = SystemClock.elapsedRealtime()
            val session = activeSession.get()
            val isStreaming = session != null && session.isStreaming
            if (isStreaming) {
                session.stepAdaptiveBitrate(nowMs)
                session.maybeSendStats(nowMs, batteryPct, batteryTempC)
            }
            updateBatterySnapshot()
            if (nowMs - lastAddressRefreshMs >= ADDRESS_REFRESH_INTERVAL_MS || cachedAddresses.isEmpty()) {
                refreshLocalAddresses()
            }
            publishState()
            val delayMs = if (isStreaming) STREAM_TELEMETRY_MS else IDLE_TELEMETRY_MS
            mainHandler.postDelayed(this, delayMs)
        }
    }

    override fun onCreate() {
        super.onCreate()
        identityStore = IdentityStore(applicationContext)
        loadSavedLookParams()
        updateBatterySnapshot()
        createNotificationChannel()
        publishState()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServer()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val requestedPort = intent?.getIntExtra(EXTRA_PORT, Protocol.DEFAULT_PORT)
                    ?: Protocol.DEFAULT_PORT
                if (!running.get()) {
                    startServer(requestedPort)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopServer()
        serviceExec.shutdownNow()
        super.onDestroy()
    }

    fun startCodePairing(): String? {
        if (!running.get()) {
            startServer(listeningPort)
        }
        if (!running.get()) {
            publishState()
            return null
        }
        val (code, _) = pairingManager.startCodePairing()
        schedulePairingTicker()
        publishState()
        return code
    }

    fun cancelPairing() {
        pairingManager.cancel()
        mainHandler.removeCallbacks(pairingTicker)
        publishState()
    }

    fun unpairDevice(deviceId: String) {
        val removed = identityStore.remove(deviceId)
        val current = activeSession.get()
        if (removed != null && current != null && Protocol.constantTimeEquals(current.peerSha256, removed.sha256)) {
            current.closeQuietly()
            activeSession.compareAndSet(current, null)
        }
        publishState()
    }

    fun refreshState() {
        updateBatterySnapshot()
        publishState()
    }

    fun clearError() {
        lastError = null
        publishState()
    }

    // ---- Local preview & studio camera controls ----

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || !surface.isValid) {
            return
        }
        synchronized(previewLock) {
            pendingPreviewSurface = surface
            pendingPreviewWidth = width
            pendingPreviewHeight = height
        }
        activeSession.get()?.activeMediaStreamer?.attachPreviewSurface(surface, width, height)
    }

    fun detachPreviewSurface() {
        synchronized(previewLock) {
            pendingPreviewSurface = null
            pendingPreviewWidth = 0
            pendingPreviewHeight = 0
        }
        activeSession.get()?.activeMediaStreamer?.detachPreviewSurface()
    }

    fun setZoomRatio(ratio: Float, fromRemote: Boolean = false) {
        val clamped = ratio.coerceIn(minZoom, maxZoom)
        zoomRatio = clamped
        activeSession.get()?.activeMediaStreamer?.setZoomRatio(clamped)
        if (!fromRemote) scheduleCameraStatePush()
        publishState()
    }

    fun setTorchEnabled(enabled: Boolean, fromRemote: Boolean = false) {
        val effective = enabled && torchSupported
        torchEnabled = effective
        activeSession.get()?.activeMediaStreamer?.setTorchEnabled(effective)
        if (!fromRemote) scheduleCameraStatePush()
        publishState()
    }

    fun setExposureEv(ev: Int, fromRemote: Boolean = false) {
        val clamped = ev.coerceIn(exposureMin, exposureMax)
        exposureEv = clamped
        activeSession.get()?.activeMediaStreamer?.setExposureEv(clamped)
        if (!fromRemote) scheduleCameraStatePush()
        publishState()
    }

    fun setAeAfLocked(locked: Boolean, fromRemote: Boolean = false) {
        aeAfLocked = locked
        activeSession.get()?.activeMediaStreamer?.setAeAfLocked(locked)
        if (!fromRemote) scheduleCameraStatePush()
        publishState()
    }

    fun setFocusPoint(normX: Float, normY: Float) {
        activeSession.get()?.activeMediaStreamer?.setFocusPoint(
            normX.coerceIn(0f, 1f),
            normY.coerceIn(0f, 1f),
        )
    }

    fun resetFocus() {
        activeSession.get()?.activeMediaStreamer?.resetFocus()
    }

    fun setMirrorFront(enabled: Boolean, fromRemote: Boolean = false) {
        mirrorFront = enabled
        activeSession.get()?.activeMediaStreamer?.setMirrorFront(enabled)
        if (!fromRemote) scheduleCameraStatePush()
        publishState()
    }

    /**
     * Rotates the live GPU output immediately when [degrees] shares orientation parity
     * with the active stream (0<->180 or 90<->270). Returns false if a restart is required.
     */
    fun setRotation(degrees: Int, fromRemote: Boolean = false): Boolean {
        val valid = Protocol.sanitizeRotation(degrees) ?: return false
        val session = activeSession.get()
        val applied = if (session != null && session.isStreaming) {
            val active = session.streamer
            val activeRtc = session.webrtcStreamer
            val ok = active?.setRotation(valid) ?: activeRtc?.setRotation(valid) ?: false
            if (ok) {
                currentRotation = valid
            }
            ok
        } else {
            currentRotation = valid
            streamBaseRotation = valid
            true
        }
        if (applied && !fromRemote) scheduleCameraStatePush()
        if (applied) publishState()
        return applied
    }

    fun setAutoRotate(enabled: Boolean, fromRemote: Boolean = false) {
        autoRotate = enabled
        updateOrientationListener()
        if (!fromRemote) scheduleCameraStatePush()
        publishState()
    }

    fun setLookParams(params: StudioLook.Params, fromRemote: Boolean = false) {
        val clamped = params.clamped()
        lookParams = clamped
        activeSession.get()?.activeMediaStreamer?.setLookParams(clamped)
        persistLookParams(clamped)
        if (!fromRemote) scheduleCameraStatePush()
        publishState()
    }

    fun setCompareBypass(bypass: Boolean) {
        compareBypass = bypass
        activeSession.get()?.activeMediaStreamer?.setCompareBypass(bypass)
        publishState()
    }

    fun requestKeyframe() {
        activeSession.get()?.streamer?.requestKeyframe()
    }

    fun stopServerAsync(stopSelfAfter: Boolean = false) {
        if (!stopping.compareAndSet(false, true)) return
        publishState()
        serviceExec.execute {
            try {
                stopServer()
            } finally {
                stopping.set(false)
                publishState()
                if (stopSelfAfter) {
                    stopSelf()
                }
            }
        }
    }

    fun stopServer() {
        if (!running.compareAndSet(true, false)) {
            pairingManager.cancel()
            mainHandler.removeCallbacks(pairingTicker)
            mainHandler.removeCallbacks(telemetryTicker)
            closePendingSockets()
            publishState()
            return
        }

        pairingManager.cancel()
        mainHandler.removeCallbacks(pairingTicker)
        mainHandler.removeCallbacks(telemetryTicker)
        unregisterNsd()
        closePendingSockets()

        activeSession.getAndSet(null)?.closeQuietly()
        resetCameraCapabilities()
        releaseWakeLock()

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null

        val thread = acceptThread
        acceptThread = null
        if (thread != null && Thread.currentThread() != thread) {
            try {
                thread.join(1_000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        lastNotifiedStatus = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        publishState()
    }

    private fun closePendingSockets() {
        for (pending in pendingSockets) {
            try {
                pending.close()
            } catch (_: Exception) {
            }
        }
        pendingSockets.clear()
    }

    private fun startServer(port: Int) {
        listeningPort = port
        lastError = null

        val fgTypes = computeForegroundTypes()
        if (fgTypes == 0) {
            lastError = getString(R.string.perm_required)
            publishState()
            stopSelf()
            return
        }

        val initialStatus = getString(R.string.status_listening, port)
        val notification = buildNotification(initialStatus)
        try {
            startForeground(NOTIFICATION_ID, notification, fgTypes)
            lastNotifiedStatus = initialStatus
        } catch (e: Exception) {
            Log.e(TAG, "Unable to start foreground service", e)
            lastError = "Unable to start foreground service: ${e.message}"
            publishState()
            stopSelf()
            return
        }

        val socket = try {
            val sslContext = identityStore.buildServerSslContext()
            val ss = sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket
            ss.reuseAddress = true
            ss.enabledProtocols = filterTlsProtocols(ss.supportedProtocols)
            ss.needClientAuth = false
            ss.wantClientAuth = true
            ss.bind(InetSocketAddress(port), 4)
            ss
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bind TLS server on port $port", e)
            lastError = "Failed to bind TLS port $port: ${e.message}"
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            publishState()
            stopSelf()
            return
        }

        serverSocket = socket
        running.set(true)
        refreshLocalAddresses()
        registerNsd(port)
        scheduleTelemetryTicker()

        acceptThread = Thread({ acceptLoop(socket) }, "phonecam-accept").apply {
            isDaemon = true
            start()
        }
        publishState()
    }

    private fun acceptLoop(server: SSLServerSocket) {
        while (running.get() && !server.isClosed) {
            val client = try {
                server.accept() as SSLSocket
            } catch (e: IOException) {
                if (running.get()) {
                    Log.w(TAG, "Server accept loop error", e)
                }
                break
            }
            if (pendingHandshakes.incrementAndGet() > MAX_PENDING_HANDSHAKES) {
                pendingHandshakes.decrementAndGet()
                try {
                    client.close()
                } catch (_: Exception) {
                }
                continue
            }
            pendingSockets.add(client)
            Thread({ handleClient(client) }, "phonecam-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClient(socket: SSLSocket) {
        var session: ClientSession? = null
        var heartbeatExec: ScheduledExecutorService? = null
        var handshakeCounted = true
        try {
            val handshakeDeadlineMs = SystemClock.elapsedRealtime() + HANDSHAKE_DEADLINE_MS
            socket.soTimeout = HANDSHAKE_SO_TIMEOUT_MS
            socket.tcpNoDelay = true
            socket.sendBufferSize = 64 * 1024
            try {
                socket.trafficClass = 0x10 // IPTOS_LOWDELAY
            } catch (_: Exception) {
            }
            socket.enabledProtocols = filterTlsProtocols(socket.supportedProtocols)
            socket.startHandshake()

            val peerCert = try {
                socket.session.peerCertificates.firstOrNull() as? X509Certificate
            } catch (_: SSLPeerUnverifiedException) {
                null
            }

            val rawWriter = Protocol.FrameWriter(socket.outputStream)
            if (peerCert == null) {
                rawWriter.writeJson(Protocol.errorJson("unpaired", "Client certificate required."))
                return
            }

            val peerSha256 = Protocol.sha256Hex(peerCert.encoded)
            val peerPem = IdentityStore.certToPem(peerCert)

            // First control message performs hello or pairing handshake within a total deadline.
            var authenticated = false
            var claimedName = identityStore.getBySha256(peerSha256)?.name ?: "Laptop"

            while (!authenticated && running.get()) {
                val remMs = handshakeDeadlineMs - SystemClock.elapsedRealtime()
                if (remMs <= 0L) {
                    rawWriter.writeJson(Protocol.errorJson("invalid_request", "Handshake timed out."))
                    return
                }
                socket.soTimeout = remMs.coerceIn(500L, HANDSHAKE_SO_TIMEOUT_MS.toLong()).toInt()
                val frame = Protocol.readFrame(socket.inputStream) ?: return
                if (frame.type == Protocol.MSG_HEARTBEAT) continue
                if (frame.type != Protocol.MSG_CTRL) {
                    rawWriter.writeJson(Protocol.errorJson("invalid_request", "Expected control handshake."))
                    return
                }
                val msg = Protocol.parseCtrlJson(frame.payload)
                when (msg.optString("type", "")) {
                    "hello" -> {
                        if (msg.optInt("v", -1) != Protocol.PROTOCOL_VERSION) {
                            rawWriter.writeJson(Protocol.errorJson("invalid_request", "Unsupported protocol version."))
                            return
                        }
                        if (!identityStore.isPaired(peerSha256)) {
                            rawWriter.writeJson(Protocol.errorJson("unpaired", "Laptop is not paired."))
                            return
                        }
                        claimedName = identityStore.getBySha256(peerSha256)?.name
                            ?: PairingManager.sanitizeName(msg.optString("name", "Laptop"))
                        val candidate = ClientSession(socket, peerSha256, claimedName, rawWriter)
                        if (!activeSession.compareAndSet(null, candidate)) {
                            rawWriter.writeJson(Protocol.errorJson("busy", "PhoneCam is busy with another session."))
                            return
                        }
                        candidate.asyncWriter.start()
                        session = candidate
                        authenticated = true
                        candidate.asyncWriter.enqueueJson(buildHelloOk())
                        publishState()
                    }
                    "pair_code" -> {
                        val code = msg.optString("code", "")
                        val result = pairingManager.verifyCode(code)
                        if (result is PairingManager.VerifyResult.Ok) {
                            val rawName = msg.optString("name", "Laptop")
                            val rawId = msg.optString("device_id", peerSha256.take(16))
                            val saved = identityStore.upsert(rawId, rawName, peerPem, peerSha256)
                            claimedName = saved.name
                            mainHandler.removeCallbacks(pairingTicker)
                            val candidate = ClientSession(socket, peerSha256, claimedName, rawWriter)
                            if (activeSession.compareAndSet(null, candidate)) {
                                candidate.asyncWriter.start()
                                session = candidate
                                authenticated = true
                                candidate.asyncWriter.enqueueJson(buildPairOk())
                                publishState()
                            } else {
                                rawWriter.writeJson(buildPairOk())
                                publishState()
                                return
                            }
                        } else {
                            publishState()
                            rawWriter.writeJson(Protocol.errorJson("bad_code", "Pairing code rejected or expired."))
                            return
                        }
                    }
                    else -> {
                        rawWriter.writeJson(Protocol.errorJson("unpaired", "Authenticate or pair first."))
                        return
                    }
                }
            }

            pendingSockets.remove(socket)
            if (handshakeCounted) {
                handshakeCounted = false
                pendingHandshakes.decrementAndGet()
            }
            socket.soTimeout = Protocol.READ_TIMEOUT_MS
            val current = session ?: return
            heartbeatExec = Executors.newSingleThreadScheduledExecutor().also { exec ->
                exec.scheduleAtFixedRate(
                    { current.asyncWriter.enqueueHeartbeat() },
                    Protocol.HEARTBEAT_INTERVAL_MS,
                    Protocol.HEARTBEAT_INTERVAL_MS,
                    TimeUnit.MILLISECONDS,
                )
            }

            while (running.get() && !socket.isClosed) {
                val frame = Protocol.readFrame(socket.inputStream) ?: break
                when (frame.type) {
                    Protocol.MSG_HEARTBEAT -> Unit
                    Protocol.MSG_CTRL -> {
                        val msg = try {
                            Protocol.parseCtrlJson(frame.payload)
                        } catch (_: Exception) {
                            current.asyncWriter.enqueueJson(
                                Protocol.errorJson("invalid_request", "Malformed JSON control message."),
                            )
                            continue
                        }
                        handleControlCommand(current, msg)
                    }
                    else -> {
                        current.asyncWriter.enqueueJson(
                            Protocol.errorJson("invalid_request", "Unexpected frame type from laptop."),
                        )
                    }
                }
            }
        } catch (_: SocketTimeoutException) {
            Log.i(TAG, "Client heartbeat timed out; stopping stream")
        } catch (e: IOException) {
            if (running.get()) {
                Log.i(TAG, "Client disconnected: ${e.message}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unexpected client error", e)
        } finally {
            pendingSockets.remove(socket)
            if (handshakeCounted) {
                pendingHandshakes.decrementAndGet()
            }
            heartbeatExec?.shutdownNow()
            if (session != null) {
                session.closeQuietly()
                if (activeSession.compareAndSet(session, null)) {
                    resetCameraCapabilities()
                    releaseWakeLock()
                }
            } else {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
            publishState()
        }
    }

    private fun handleControlCommand(session: ClientSession, msg: JSONObject) {
        when (msg.optString("type", "")) {
            "hello" -> {
                session.asyncWriter.enqueueJson(buildHelloOk())
            }
            "start" -> {
                if (session.isStreaming) {
                    session.asyncWriter.enqueueJson(Protocol.errorJson("busy", "A stream is already active."))
                    return
                }
                val config = MediaStreamer.StreamConfig(
                    mode = msg.optString("mode", "preview"),
                    lens = msg.optString("lens", "back"),
                    rotation = msg.optInt("rotation", 0),
                    quality = msg.optString("quality", "1080"),
                    bitrateMbps = msg.optInt("bitrate_mbps", 8),
                    fps = msg.optInt("fps", 30),
                    audio = msg.optBoolean("audio", true),
                    codec = if (msg.optString("codec", "h264") == "hevc") "hevc" else "h264",
                )

                val needCamera = config.mode != "test"
                val needMic = config.audio || config.mode == "test"
                if (needCamera && !hasPermission(Manifest.permission.CAMERA)) {
                    session.asyncWriter.enqueueJson(
                        Protocol.errorJson("camera_unavailable", "Camera permission not granted on phone."),
                    )
                    return
                }
                if (needMic && !hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    session.asyncWriter.enqueueJson(
                        Protocol.errorJson("mic_unavailable", "Microphone permission not granted on phone."),
                    )
                    return
                }

                val gen = sessionGeneration.incrementAndGet()
                val sid = sessionIdSeq.incrementAndGet()
                session.sessionId = sid
                session.asyncWriter.configureStream(config.mode, config.codec)
                session.streamMode = config.mode
                session.streamLens = config.lens
                currentRotation = config.rotation
                streamBaseRotation = config.rotation
                if (msg.has("auto_rotate") && !msg.isNull("auto_rotate")) {
                    autoRotate = msg.optBoolean("auto_rotate", autoRotate)
                }
                session.bitrateMbps = config.bitrateMbps
                session.targetBitrateBps = config.bitrateMbps.coerceIn(1, 32) * 1_000_000
                session.currentBitrateBps = session.targetBitrateBps

                val streamerRef = AtomicReference<MediaStreamer?>(null)
                val streamer = MediaStreamer(
                    context = applicationContext,
                    config = config,
                    onFrame = { type, ptsUs, payload ->
                        if (type == Protocol.MSG_VIDEO) {
                            session.recordVideoFrame()
                        }
                        session.asyncWriter.enqueueFrame(type, ptsUs, payload)
                    },
                    onStopped = { reason ->
                        if (sessionGeneration.get() != gen) return@MediaStreamer
                        val summary = streamerRef.get()?.stopSummary()
                        if (session.streamer === streamerRef.get()) {
                            session.streamer = null
                            session.clearStreamStats()
                            resetCameraCapabilities()
                            releaseWakeLock()
                        }
                        val stoppedObj = Protocol.stoppedJson(reason)
                            .put("session_id", sid)
                        if (summary != null) {
                            stoppedObj.put("video_frames", summary.videoFrames)
                                .put("audio_frames", summary.audioFrames)
                                .put("dropped_audio", summary.audioDroppedChunks + session.asyncWriter.droppedAudioFrames)
                                .put("dropped_video", session.asyncWriter.droppedFrames)
                                .put("last_video_pts_us", summary.lastVideoPtsUs)
                                .put("last_audio_pts_us", summary.lastAudioPtsUs)
                        }
                        session.asyncWriter.enqueueJson(stoppedObj)
                        publishState()
                    },
                    onCapabilities = { caps ->
                        if (sessionGeneration.get() != gen) return@MediaStreamer
                        minZoom = caps.minZoom
                        maxZoom = caps.maxZoom
                        zoomRatio = 1f.coerceIn(caps.minZoom, caps.maxZoom)
                        torchSupported = caps.torchSupported
                        torchEnabled = false
                        exposureMin = caps.exposureMin
                        exposureMax = caps.exposureMax
                        exposureStep = caps.exposureStep
                        focusSupported = caps.focusSupported
                        exposureEv = 0.coerceIn(caps.exposureMin, caps.exposureMax)
                        aeAfLocked = false
                        publishState()
                    },
                    initialMirrorFront = mirrorFront,
                    initialLookParams = lookParams,
                )
                streamerRef.set(streamer)
                session.streamer = streamer

                val started = try {
                    streamer.start()
                } catch (e: MediaStreamer.StreamStartException) {
                    session.streamer = null
                    session.sessionId = 0L
                    session.clearStreamStats()
                    resetCameraCapabilities()
                    session.asyncWriter.enqueueJson(
                        Protocol.errorJson(e.code, e.message ?: "Failed to start stream."),
                    )
                    publishState()
                    return
                }

                // Configure queue keyframe detector with the actual negotiated codec (e.g. AVC fallback)
                // BEFORE any media frames are allowed to flow.
                session.asyncWriter.setVideoCodec(started.codec)

                // Auto-attach local preview surface if MainActivity already supplied one.
                if (config.mode != "test") {
                    val (pSurf, pW, pH) = synchronized(previewLock) {
                        Triple(pendingPreviewSurface, pendingPreviewWidth, pendingPreviewHeight)
                    }
                    if (pSurf != null && pSurf.isValid && pW > 0 && pH > 0) {
                        streamer.attachPreviewSurface(pSurf, pW, pH)
                    }
                }

                session.streamWidth = started.width
                session.streamHeight = started.height
                session.streamFps = started.fps
                session.streamStartElapsedMs = SystemClock.elapsedRealtime()
                session.streamingInfo = if (config.mode == "test") {
                    "Mic test • 48 kHz AAC"
                } else {
                    val micLabel = if (started.audio) "Mic ON" else "Mic OFF"
                    "${started.width}x${started.height} @ ${started.fps}fps • $micLabel"
                }

                acquireWakeLock()
                session.asyncWriter.enqueueJson(
                    JSONObject()
                        .put("type", "started")
                        .put("session_id", sid)
                        .put("width", started.width)
                        .put("height", started.height)
                        .put("fps", started.fps)
                        .put("codec", started.codec)
                        .put("audio", started.audio)
                        .put("audio_hz", started.audioHz)
                        .put("audio_channels", started.audioChannels),
                )
                if (config.mode != "test") {
                    session.asyncWriter.enqueueJson(buildCameraStateJson(source = "caps"))
                }
                // Release media gate strictly AFTER `started` and `camera_state` are queued.
                streamer.beginStreaming()
                updateOrientationListener()
                scheduleTelemetryTicker()
                publishState()
            }
            "webrtc_offer" -> {
                if (session.isStreaming) {
                    session.asyncWriter.enqueueJson(Protocol.errorJson("busy", "A stream is already active."))
                    return
                }
                val offerSdp = msg.optString("sdp", "")
                if (offerSdp.isBlank()) {
                    session.asyncWriter.enqueueJson(Protocol.errorJson("invalid_request", "Missing WebRTC SDP offer."))
                    return
                }
                val config = MediaStreamer.StreamConfig(
                    mode = msg.optString("mode", "preview"),
                    lens = msg.optString("lens", "back"),
                    rotation = msg.optInt("rotation", 0),
                    quality = msg.optString("quality", "1080"),
                    bitrateMbps = msg.optInt("bitrate_mbps", 8),
                    fps = msg.optInt("fps", 30),
                    audio = msg.optBoolean("audio", true),
                    codec = if (msg.optString("codec", "h264") == "hevc") "hevc" else "h264",
                )
                if (!hasPermission(Manifest.permission.CAMERA)) {
                    session.asyncWriter.enqueueJson(
                        Protocol.errorJson("camera_unavailable", "Camera permission not granted on phone."),
                    )
                    return
                }
                if (config.audio && !hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    session.asyncWriter.enqueueJson(
                        Protocol.errorJson("mic_unavailable", "Microphone permission not granted on phone."),
                    )
                    return
                }

                val gen = sessionGeneration.incrementAndGet()
                val sid = sessionIdSeq.incrementAndGet()
                session.sessionId = sid
                session.streamMode = config.mode
                session.streamLens = config.lens
                currentRotation = config.rotation
                streamBaseRotation = config.rotation
                if (msg.has("auto_rotate") && !msg.isNull("auto_rotate")) {
                    autoRotate = msg.optBoolean("auto_rotate", autoRotate)
                }
                session.bitrateMbps = config.bitrateMbps
                session.targetBitrateBps = config.bitrateMbps.coerceIn(1, 32) * 1_000_000
                session.currentBitrateBps = session.targetBitrateBps

                val rtcRef = AtomicReference<WebRtcStreamer?>(null)
                val rtc = WebRtcStreamer(
                    context = applicationContext,
                    config = config,
                    onStopped = { reason ->
                        if (sessionGeneration.get() != gen) return@WebRtcStreamer
                        if (session.webrtcStreamer === rtcRef.get()) {
                            session.webrtcStreamer = null
                            session.clearStreamStats()
                            resetCameraCapabilities()
                            releaseWakeLock()
                        }
                        session.asyncWriter.enqueueJson(
                            Protocol.stoppedJson(reason).put("session_id", sid),
                        )
                        publishState()
                    },
                    onCapabilities = { caps ->
                        if (sessionGeneration.get() != gen) return@WebRtcStreamer
                        minZoom = caps.minZoom
                        maxZoom = caps.maxZoom
                        zoomRatio = 1f.coerceIn(caps.minZoom, caps.maxZoom)
                        torchSupported = caps.torchSupported
                        torchEnabled = false
                        exposureMin = caps.exposureMin
                        exposureMax = caps.exposureMax
                        exposureStep = caps.exposureStep
                        focusSupported = caps.focusSupported
                        exposureEv = 0.coerceIn(caps.exposureMin, caps.exposureMax)
                        aeAfLocked = false
                        publishState()
                    },
                    onVideoFrameSent = { session.recordVideoFrame() },
                    initialMirrorFront = mirrorFront,
                    initialLookParams = lookParams,
                )
                rtcRef.set(rtc)
                session.webrtcStreamer = rtc

                val answer = try {
                    rtc.startWithOffer(offerSdp)
                } catch (e: MediaStreamer.StreamStartException) {
                    session.webrtcStreamer = null
                    session.sessionId = 0L
                    session.clearStreamStats()
                    resetCameraCapabilities()
                    session.asyncWriter.enqueueJson(
                        Protocol.errorJson(e.code, e.message ?: "Failed to start WebRTC stream."),
                    )
                    publishState()
                    return
                }

                val (pSurf, pW, pH) = synchronized(previewLock) {
                    Triple(pendingPreviewSurface, pendingPreviewWidth, pendingPreviewHeight)
                }
                if (pSurf != null && pSurf.isValid && pW > 0 && pH > 0) {
                    rtc.attachPreviewSurface(pSurf, pW, pH)
                }

                session.streamWidth = answer.width
                session.streamHeight = answer.height
                session.streamFps = answer.fps
                session.streamStartElapsedMs = SystemClock.elapsedRealtime()
                val micLabel = if (answer.audio) "Mic ON" else "Mic OFF"
                session.streamingInfo = "${answer.width}x${answer.height} @ ${answer.fps}fps • WebRTC • $micLabel"

                acquireWakeLock()
                session.asyncWriter.enqueueJson(
                    JSONObject()
                        .put("type", "webrtc_answer")
                        .put("v", Protocol.PROTOCOL_VERSION)
                        .put("session_id", sid)
                        .put("sdp", answer.sdp)
                        .put("width", answer.width)
                        .put("height", answer.height)
                        .put("fps", answer.fps)
                        .put("audio", answer.audio)
                        .put("audio_hz", answer.audioHz)
                        .put("audio_channels", answer.audioChannels),
                )
                session.asyncWriter.enqueueJson(buildCameraStateJson(source = "caps"))
                updateOrientationListener()
                scheduleTelemetryTicker()
                publishState()
            }
            "stop" -> {
                val active = session.streamer
                val activeRtc = session.webrtcStreamer
                val wasRecord = session.streamMode == "record"
                val sid = session.sessionId
                sessionGeneration.incrementAndGet()
                session.streamer = null
                session.webrtcStreamer = null
                session.sessionId = 0L
                val summary = if (active != null && wasRecord) {
                    active.stopAndDrain(timeoutMs = 2_000L)
                } else {
                    val s = active?.stopSummary()
                    active?.stop()
                    s
                }
                activeRtc?.stop()
                val drained = if (wasRecord && active != null) {
                    session.asyncWriter.drainMediaQueues(timeoutMs = 2_500L)
                } else {
                    true
                }
                val droppedVideo = session.asyncWriter.droppedFrames
                val droppedAudio = session.asyncWriter.droppedAudioFrames
                session.clearStreamStats()
                resetCameraCapabilities()
                releaseWakeLock()
                val stoppedObj = Protocol.stoppedJson("requested")
                if (sid > 0L) stoppedObj.put("session_id", sid)
                stoppedObj.put("drained", drained)
                if (summary != null) {
                    stoppedObj.put("video_frames", summary.videoFrames)
                        .put("audio_frames", summary.audioFrames)
                        .put("dropped_video", droppedVideo)
                        .put("dropped_audio", summary.audioDroppedChunks + droppedAudio)
                        .put("last_video_pts_us", summary.lastVideoPtsUs)
                        .put("last_audio_pts_us", summary.lastAudioPtsUs)
                }
                session.asyncWriter.enqueueJson(stoppedObj)
                publishState()
            }
            "set_zoom" -> {
                val raw = if (msg.has("ratio") && !msg.isNull("ratio")) msg.optDouble("ratio", Double.NaN) else null
                val sanitized = Protocol.sanitizeZoomRatio(raw, minZoom, maxZoom)
                if (sanitized == null) {
                    session.asyncWriter.enqueueJson(Protocol.errorJson("invalid_request", "Invalid zoom ratio."))
                    return
                }
                setZoomRatio(sanitized, fromRemote = true)
                sendControlAck(session, "set_zoom")
            }
            "set_torch" -> {
                setTorchEnabled(msg.optBoolean("enabled", false), fromRemote = true)
                sendControlAck(session, "set_torch")
            }
            "set_exposure" -> {
                val raw = if (msg.has("ev") && !msg.isNull("ev")) {
                    val v = msg.opt("ev")
                    if (v is Number && v !is Double && v !is Float) v.toInt() else null
                } else {
                    null
                }
                val sanitized = Protocol.sanitizeExposureEv(raw, exposureMin, exposureMax)
                if (sanitized == null) {
                    session.asyncWriter.enqueueJson(Protocol.errorJson("invalid_request", "Invalid exposure value."))
                    return
                }
                setExposureEv(sanitized, fromRemote = true)
                sendControlAck(session, "set_exposure")
            }
            "set_focus" -> {
                val reset = msg.optBoolean("reset", false)
                val x = if (msg.has("x") && !msg.isNull("x")) msg.optDouble("x", Double.NaN) else null
                val y = if (msg.has("y") && !msg.isNull("y")) msg.optDouble("y", Double.NaN) else null
                when (val cmd = Protocol.parseFocusCommand(reset, x, y)) {
                    is Protocol.FocusCommand.Reset -> resetFocus()
                    is Protocol.FocusCommand.Point -> setFocusPoint(cmd.x, cmd.y)
                    null -> {
                        session.asyncWriter.enqueueJson(Protocol.errorJson("invalid_request", "Invalid focus point."))
                        return
                    }
                }
                sendControlAck(session, "set_focus")
            }
            "set_mirror" -> {
                setMirrorFront(msg.optBoolean("enabled", mirrorFront), fromRemote = true)
                sendControlAck(session, "set_mirror")
            }
            "set_rotation" -> {
                val raw = if (msg.has("rotation") && !msg.isNull("rotation")) {
                    val v = msg.opt("rotation")
                    if (v is Number && v !is Double && v !is Float) v.toInt() else null
                } else {
                    null
                }
                val valid = Protocol.sanitizeRotation(raw)
                if (valid == null) {
                    session.asyncWriter.enqueueJson(Protocol.errorJson("invalid_request", "Invalid rotation angle."))
                    return
                }
                autoRotate = false
                updateOrientationListener()
                val applied = setRotation(valid, fromRemote = true)
                session.asyncWriter.enqueueJson(
                    JSONObject()
                        .put("type", "control_ok")
                        .put("cmd", "set_rotation")
                        .put("restart_required", !applied)
                        .put("state", buildCameraStateJson(source = "ack", includeType = false)),
                )
            }
            "set_auto_rotate" -> {
                val raw = if (msg.has("enabled") && !msg.isNull("enabled")) msg.opt("enabled") else null
                if (raw !is Boolean) {
                    session.asyncWriter.enqueueJson(Protocol.errorJson("invalid_request", "Invalid auto_rotate flag."))
                    return
                }
                setAutoRotate(raw, fromRemote = true)
                sendControlAck(session, "set_auto_rotate")
            }
            "request_keyframe" -> {
                requestKeyframe()
                sendControlAck(session, "request_keyframe")
            }
            "set_lock" -> {
                setAeAfLocked(msg.optBoolean("locked", false), fromRemote = true)
                sendControlAck(session, "set_lock")
            }
            "set_look" -> {
                val presetRaw = if (msg.has("preset") && !msg.isNull("preset")) msg.optString("preset") else null
                if (presetRaw != null && StudioLook.Preset.entries.none { it.id == presetRaw }) {
                    session.asyncWriter.enqueueJson(Protocol.errorJson("invalid_request", "Invalid Studio Look preset."))
                    return
                }
                val next = StudioLook.parseControlJson(
                    preset = presetRaw,
                    intensity = if (msg.has("intensity") && !msg.isNull("intensity")) msg.optDouble("intensity") else null,
                    brightness = if (msg.has("brightness") && !msg.isNull("brightness")) msg.optDouble("brightness") else null,
                    warmth = if (msg.has("warmth") && !msg.isNull("warmth")) msg.optDouble("warmth") else null,
                    vignette = if (msg.has("vignette") && !msg.isNull("vignette")) msg.optDouble("vignette") else null,
                    fallback = lookParams,
                )
                setLookParams(next, fromRemote = true)
                sendControlAck(session, "set_look")
            }
            "ping" -> {
                session.asyncWriter.enqueueJson(
                    JSONObject()
                        .put("type", "pong")
                        .put("ts", msg.optLong("ts", 0L)),
                )
            }
            "pong" -> {
                val sentTs = msg.optLong("ts", 0L)
                if (sentTs > 0L) {
                    val elapsed = (SystemClock.elapsedRealtime() - sentTs).toInt()
                    if (elapsed in 0..60_000) {
                        session.rttMs = elapsed
                        publishState()
                    }
                }
            }
            else -> {
                session.asyncWriter.enqueueJson(Protocol.errorJson("invalid_request", "Unknown command."))
            }
        }
    }

    private fun sendControlAck(session: ClientSession, cmd: String) {
        session.asyncWriter.enqueueJson(
            JSONObject()
                .put("type", "control_ok")
                .put("cmd", cmd)
                .put("state", buildCameraStateJson(source = "ack", includeType = false)),
        )
    }

    private fun resetCameraCapabilities() {
        mainHandler.removeCallbacks(cameraStatePushRunnable)
        mainHandler.removeCallbacks(orientationApplyRunnable)
        pendingAutoRotation = -1
        cameraStatePushPending.set(false)
        updateOrientationListener()
        minZoom = 1f
        maxZoom = 1f
        zoomRatio = 1f
        torchSupported = false
        torchEnabled = false
        exposureMin = 0
        exposureMax = 0
        exposureEv = 0
        exposureStep = 1f / 3f
        focusSupported = false
        aeAfLocked = false
        compareBypass = false
    }

    private fun loadSavedLookParams() {
        try {
            val prefs = getSharedPreferences(StudioLook.PREF_NAME, Context.MODE_PRIVATE)
            val preset = StudioLook.Preset.fromId(prefs.getString(StudioLook.KEY_PRESET, null))
            val intensity = prefs.getFloat(StudioLook.KEY_INTENSITY, StudioLook.DEFAULT_INTENSITY)
            val brightness = prefs.getFloat(StudioLook.KEY_BRIGHTNESS, 0f)
            val warmth = prefs.getFloat(StudioLook.KEY_WARMTH, 0f)
            val vignette = prefs.getFloat(StudioLook.KEY_VIGNETTE, 0f)
            lookParams = StudioLook.Params(
                preset = preset,
                intensity = intensity,
                brightness = brightness,
                warmth = warmth,
                vignette = vignette,
            ).clamped()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to load saved look params", e)
        }
    }

    private fun persistLookParams(params: StudioLook.Params) {
        try {
            getSharedPreferences(StudioLook.PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(StudioLook.KEY_PRESET, params.preset.id)
                .putFloat(StudioLook.KEY_INTENSITY, params.intensity)
                .putFloat(StudioLook.KEY_BRIGHTNESS, params.brightness)
                .putFloat(StudioLook.KEY_WARMTH, params.warmth)
                .putFloat(StudioLook.KEY_VIGNETTE, params.vignette)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to persist look params", e)
        }
    }

    private fun updateBatterySnapshot() {
        try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                batteryPct = ((level * 100f) / scale).roundToInt().coerceIn(0, 100)
            }
            batteryTempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
        } catch (_: Exception) {
        }
    }

    private fun buildHelloOk(): JSONObject =
        JSONObject()
            .put("type", "hello_ok")
            .put("v", Protocol.PROTOCOL_VERSION)
            .put("device_id", identityStore.deviceIdPrefix)
            .put("name", Build.MODEL ?: "Android")
            .put(
                "capabilities",
                JSONObject()
                    .put("video", JSONArray().put("720").put("1080"))
                    .put("fps", 30)
                    .put("bitrates", JSONArray().put(4).put(8).put(12).put(16).put(24))
                    .put("audio_hz", Protocol.AUDIO_SAMPLE_RATE)
                    .put("rotation_egl", true)
                    .put("studio_controls", true)
                    .put("studio_looks", true)
                    .put("webrtc", true)
                    .put("hevc", true),
            )

    private fun buildPairOk(): JSONObject =
        JSONObject()
            .put("type", "pair_ok")
            .put("v", Protocol.PROTOCOL_VERSION)
            .put("device_id", identityStore.deviceIdPrefix)
            .put("name", Build.MODEL ?: "Android")
            .put("phone_fp", identityStore.deviceSha256)

    private fun schedulePairingTicker() {
        mainHandler.removeCallbacks(pairingTicker)
        mainHandler.postDelayed(pairingTicker, 1_000L)
    }

    private fun refreshLocalAddresses() {
        lastAddressRefreshMs = SystemClock.elapsedRealtime()
        cachedAddresses = try {
            NetworkUtils.listLocalIpv4Addresses()
        } catch (_: Exception) {
            cachedAddresses
        }
    }

    private fun scheduleTelemetryTicker() {
        mainHandler.removeCallbacks(telemetryTicker)
        val isStreaming = activeSession.get()?.isStreaming == true
        mainHandler.postDelayed(telemetryTicker, if (isStreaming) STREAM_TELEMETRY_MS else IDLE_TELEMETRY_MS)
    }

    private fun publishState() {
        val isRunning = running.get()
        val isStopping = stopping.get()
        val session = activeSession.get()
        val streaming = session?.isStreaming == true
        val statusText = when {
            isStopping -> "Stopping…"
            !isRunning -> getString(R.string.status_stopped)
            streaming -> getString(R.string.status_streaming, session?.laptopName ?: "Laptop")
            session != null -> getString(R.string.status_connected, session.laptopName)
            else -> getString(R.string.status_listening, listeningPort)
        }
        val elapsedSec = if (streaming && session.streamStartElapsedMs > 0L) {
            ((SystemClock.elapsedRealtime() - session.streamStartElapsedMs) / 1_000L).toInt().coerceAtLeast(0)
        } else {
            0
        }
        val mode = pairingManager.currentMode()
        val state = ServiceState(
            running = isRunning,
            port = listeningPort,
            statusText = statusText,
            connectedLaptopName = session?.laptopName,
            streaming = streaming,
            streamInfo = session?.streamingInfo,
            streamMode = if (streaming) session?.streamMode else null,
            streamLens = if (streaming) session?.streamLens ?: "back" else "back",
            streamWidth = if (streaming) session?.streamWidth ?: 0 else 0,
            streamHeight = if (streaming) session?.streamHeight ?: 0 else 0,
            streamFps = if (streaming) session?.streamFps ?: 0 else 0,
            actualFps = if (streaming) session?.currentActualFps() ?: 0 else 0,
            bitrateMbps = if (streaming) session?.bitrateMbps ?: 0 else 0,
            droppedFrames = session?.asyncWriter?.droppedFrames ?: 0L,
            rttMs = session?.rttMs ?: -1,
            streamElapsedSec = elapsedSec,
            batteryPct = batteryPct,
            batteryTempC = batteryTempC,
            zoomRatio = zoomRatio,
            minZoom = minZoom,
            maxZoom = maxZoom,
            torchSupported = torchSupported,
            torchEnabled = torchEnabled,
            exposureEv = exposureEv,
            exposureMin = exposureMin,
            exposureMax = exposureMax,
            exposureStep = exposureStep,
            focusSupported = focusSupported,
            aeAfLocked = aeAfLocked,
            mirrorFront = mirrorFront,
            lookParams = lookParams,
            compareBypass = compareBypass,
            pairingMode = mode,
            pairingCode = pairingManager.currentCodeForDisplay(),
            pairingSecondsLeft = pairingManager.remainingSeconds(),
            pairingTargetName = null,
            pairedDevices = if (::identityStore.isInitialized) identityStore.list() else emptyList(),
            localAddresses = cachedAddresses.ifEmpty { NetworkUtils.listLocalIpv4Addresses().also { cachedAddresses = it } },
            phoneFingerprintPrefix = if (::identityStore.isInitialized) identityStore.deviceIdPrefix else "",
            lastError = lastError,
        )
        currentState = state

        if (isRunning && statusText != lastNotifiedStatus) {
            lastNotifiedStatus = statusText
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification(statusText))
            } catch (_: Exception) {
            }
        }

        mainHandler.post {
            for (listener in listeners) {
                listener(state)
            }
        }
    }

    private fun computeForegroundTypes(): Int {
        var types = 0
        if (hasPermission(Manifest.permission.CAMERA)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return types
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun filterTlsProtocols(supported: Array<String>): Array<String> {
        val preferred = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
        return if (preferred.isNotEmpty()) preferred.toTypedArray() else supported
    }

    private fun registerNsd(port: Int) {
        try {
            val mgr = getSystemService(Context.NSD_SERVICE) as NsdManager
            val modelSlug = (Build.MODEL ?: "Android").replace(Regex("[^A-Za-z0-9-]"), "").take(20)
            val serviceInfo = NsdServiceInfo().apply {
                serviceName = "PhoneCam-${if (modelSlug.isEmpty()) "Android" else modelSlug}"
                serviceType = NSD_SERVICE_TYPE
                setPort(port)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    nsdRegistered.set(true)
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    nsdRegistered.set(false)
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) {
                    nsdRegistered.set(false)
                }

                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    nsdRegistered.set(false)
                }
            }
            nsdManager = mgr
            nsdListener = listener
            mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "NSD registration unavailable (normal on some Hotspot builds)", e)
        }
    }

    private fun unregisterNsd() {
        val mgr = nsdManager
        val listener = nsdListener
        nsdManager = null
        nsdListener = null
        if (mgr != null && listener != null && nsdRegistered.getAndSet(false)) {
            try {
                mgr.unregisterService(listener)
            } catch (_: Exception) {
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneCamCompanion::Stream").apply {
                setReferenceCounted(false)
                acquire(MAX_WAKELOCK_MS)
            }
            wakeLock = wl
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire wake lock", e)
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock
        wakeLock = null
        if (wl != null) {
            try {
                if (wl.isHeld) wl.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val stopIntent = Intent(this, CompanionService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.notif_stop), stopPending)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val TAG = "CompanionService"
        private const val CHANNEL_ID = "phonecam_companion"
        private const val NOTIFICATION_ID = 42100
        private const val NSD_SERVICE_TYPE = "_phonecam._tcp."
        private const val MAX_PENDING_HANDSHAKES = 8
        private const val HANDSHAKE_DEADLINE_MS = 10_000L
        private const val HANDSHAKE_SO_TIMEOUT_MS = 4_000
        private const val STREAM_TELEMETRY_MS = 500L
        private const val IDLE_TELEMETRY_MS = 2_000L
        private const val ADDRESS_REFRESH_INTERVAL_MS = 5_000L
        private const val MAX_WAKELOCK_MS = 4 * 60 * 60 * 1_000L // 4 hours safety timeout

        const val ACTION_START = "com.phonecam.companion.action.START"
        const val ACTION_STOP = "com.phonecam.companion.action.STOP"
        const val EXTRA_PORT = "port"

        @Volatile
        var currentState: ServiceState = ServiceState()
            private set

        private val listeners = CopyOnWriteArraySet<(ServiceState) -> Unit>()

        fun addListener(listener: (ServiceState) -> Unit) {
            listeners.add(listener)
            listener(currentState)
        }

        fun removeListener(listener: (ServiceState) -> Unit) {
            listeners.remove(listener)
        }
    }
}

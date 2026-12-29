package com.phonecam.companion

import android.content.Context
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * WebRTC media transport feeding MediaStreamer's GPU-rendered EGL output (full-FOV rotation,
 * front mirroring, Studio Looks shader, and shared local viewfinder) straight into libwebrtc's
 * hardware H.264 encoder with zero CPU copy.
 *
 * SDP signaling travels exclusively inside the existing SHA-256-pinned mTLS TCP socket, so no
 * STUN/TURN servers are used and DTLS-SRTP is cryptographically bound to the paired peer.
 */
class WebRtcStreamer(
    private val context: Context,
    private val config: MediaStreamer.StreamConfig,
    private val onStopped: (reason: String) -> Unit,
    private val onCapabilities: (MediaStreamer.CameraCapabilities) -> Unit,
    private val onVideoFrameSent: () -> Unit,
    private val initialMirrorFront: Boolean,
    private val initialLookParams: StudioLook.Params,
) {
    data class AnswerResult(
        val sdp: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val audio: Boolean,
        val audioHz: Int,
        val audioChannels: Int,
    )

    data class WebRtcStats(
        val rttMs: Int = -1,
        val bitrateKbps: Int = -1,
    )

    private val stopped = AtomicBoolean(false)
    private val stopNotified = AtomicBoolean(false)
    private val teardownLock = Any()

    private var eglBase: EglBase? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var webrtcInputSurface: Surface? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null

    @Volatile
    var mediaStreamer: MediaStreamer? = null
        private set

    private val connected = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    private val rate = LiveBitrate(config.bitrateMbps.coerceIn(1, 32) * 1_000_000, config.quality == "1080")
    private var lastPackets = -1L
    private var lastDelay = -1.0
    private var lastBytesSent: Long = -1L
    private var lastStatsTimeMs: Long = 0L

    fun startWithOffer(offerSdp: String, gatherTimeoutMs: Long = 2_000L): AnswerResult {
        ensureFactoryInitialized(context.applicationContext)

        val baseW = if (config.quality == "720") 1280 else 1920
        val baseH = if (config.quality == "720") 720 else 1080
        val rotated = config.rotation == 90 || config.rotation == 270
        val outW = (if (rotated) baseH else baseW) and 1.inv()
        val outH = (if (rotated) baseW else baseH) and 1.inv()

        try {
            val egl = EglBase.create()
            eglBase = egl

            val encoderFactory = DefaultVideoEncoderFactory(
                egl.eglBaseContext,
                /* enableIntelVp8Encoder = */ false,
                /* enableH264HighProfile = */ true,
            )
            val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)

            val adm = if (config.audio) {
                JavaAudioDeviceModule.builder(context.applicationContext)
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setSampleRate(Protocol.AUDIO_SAMPLE_RATE)
                    .setUseHardwareAcousticEchoCanceler(false)
                    .setUseHardwareNoiseSuppressor(false)
                    .createAudioDeviceModule()
            } else {
                null
            }
            audioDeviceModule = adm

            val pcFactoryBuilder = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(encoderFactory)
                .setVideoDecoderFactory(decoderFactory)
            if (adm != null) {
                pcFactoryBuilder.setAudioDeviceModule(adm)
            }
            val pcFactory = pcFactoryBuilder.createPeerConnectionFactory()
            factory = pcFactory

            val sth = SurfaceTextureHelper.create("PhoneCamWebRtcCap", egl.eglBaseContext)
                ?: throw MediaStreamer.StreamStartException("camera_unavailable", "Unable to create WebRTC SurfaceTextureHelper.")
            surfaceTextureHelper = sth
            sth.setTextureSize(outW, outH)
            val inputSurface = Surface(sth.surfaceTexture)
            webrtcInputSurface = inputSurface

            val vSource = pcFactory.createVideoSource(/* isScreencast = */ false)
            videoSource = vSource
            vSource.adaptOutputFormat(outW, outH, config.fps)
            val vTrack = pcFactory.createVideoTrack("phonecam-video", vSource)
            vTrack.setEnabled(true)
            videoTrack = vTrack

            sth.startListening { frame ->
                if (!stopped.get()) {
                    vSource.capturerObserver.onFrameCaptured(frame)
                }
            }

            if (config.audio) {
                val audioConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
                    mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "false"))
                    mandatory.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "false"))
                }
                val aSource = pcFactory.createAudioSource(audioConstraints)
                audioSource = aSource
                val aTrack = pcFactory.createAudioTrack("phonecam-audio", aSource)
                aTrack.setEnabled(true)
                audioTrack = aTrack
            }

            val gatherDone = CountDownLatch(1)
            val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }

            val pc = pcFactory.createPeerConnection(
                rtcConfig,
                object : PeerConnection.Observer {
                    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                        Log.i(TAG, "ICE state -> $state")
                        connected.set(state == PeerConnection.IceConnectionState.CONNECTED ||
                            state == PeerConnection.IceConnectionState.COMPLETED)
                        if (!stopped.get() && state == PeerConnection.IceConnectionState.FAILED) {
                            stopAsync("camera_error")
                        }
                    }

                    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                        if (state == PeerConnection.IceGatheringState.COMPLETE) {
                            gatherDone.countDown()
                        }
                    }

                    override fun onIceCandidate(candidate: IceCandidate) = Unit
                    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
                    override fun onAddStream(stream: MediaStream) = Unit
                    override fun onRemoveStream(stream: MediaStream) = Unit
                    override fun onDataChannel(channel: DataChannel) = Unit
                    override fun onRenegotiationNeeded() = Unit
                    override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
                },
            ) ?: throw MediaStreamer.StreamStartException("camera_unavailable", "Failed to create PeerConnection.")
            peerConnection = pc

            // Start Camera2 + GLSL Studio Looks pipeline writing directly into SurfaceTextureHelper.
            val streamer = MediaStreamer(
                context = context,
                config = config,
                onFrame = { _, _, _ -> },
                onStopped = { reason -> stopAsync(reason) },
                onCapabilities = onCapabilities,
                initialMirrorFront = initialMirrorFront,
                initialLookParams = initialLookParams,
                externalOutputSurface = inputSurface,
                onExternalFrameSent = onVideoFrameSent,
            )
            mediaStreamer = streamer
            val started = streamer.start()

            // Apply remote offer, attach local tracks, create and gather SDP answer.
            awaitSdp { obs ->
                pc.setRemoteDescription(obs, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
            }

            val streamIds = listOf("phonecam")
            videoSender = pc.addTrack(vTrack, streamIds)
            audioTrack?.let { pc.addTrack(it, streamIds) }

            val answerConstraints = MediaConstraints()
            val answerRef = AtomicReference<SessionDescription?>(null)
            val createErr = AtomicReference<String?>(null)
            val createLatch = CountDownLatch(1)
            pc.createAnswer(
                object : SdpObserver {
                    override fun onCreateSuccess(desc: SessionDescription) {
                        answerRef.set(desc)
                        createLatch.countDown()
                    }

                    override fun onSetSuccess() = Unit
                    override fun onCreateFailure(error: String) {
                        createErr.set(error)
                        createLatch.countDown()
                    }

                    override fun onSetFailure(error: String) = Unit
                },
                answerConstraints,
            )
            if (!createLatch.await(5, TimeUnit.SECONDS)) {
                throw MediaStreamer.StreamStartException("invalid_request", "Timed out creating WebRTC answer.")
            }
            createErr.get()?.let {
                throw MediaStreamer.StreamStartException("invalid_request", "WebRTC answer failed: $it")
            }
            val answerDesc = answerRef.get()
                ?: throw MediaStreamer.StreamStartException("invalid_request", "Missing WebRTC SDP answer.")

            awaitSdp { obs ->
                pc.setLocalDescription(obs, answerDesc)
            }
            configureVideoSenderParameters()

            // Wait briefly for IPv4 host candidates (typically <50 ms on Hotspot/LAN).
            gatherDone.await(gatherTimeoutMs, TimeUnit.MILLISECONDS)
            val finalSdp = pc.localDescription?.description
                ?: throw MediaStreamer.StreamStartException("invalid_request", "WebRTC local description missing.")

            Log.i(TAG, "WebRTC answer ready (${started.width}x${started.height}@${started.fps} audio=${config.audio})")
            return AnswerResult(
                sdp = finalSdp,
                width = started.width,
                height = started.height,
                fps = started.fps,
                audio = config.audio,
                audioHz = Protocol.AUDIO_SAMPLE_RATE,
                audioChannels = Protocol.AUDIO_CHANNELS,
            )
        } catch (e: MediaStreamer.StreamStartException) {
            stopInternal(notify = false, reason = "camera_error")
            throw e
        } catch (e: Exception) {
            stopInternal(notify = false, reason = "camera_error")
            throw MediaStreamer.StreamStartException("camera_unavailable", "WebRTC start failed: ${e.message}", e)
        }
    }

    private fun configureVideoSenderParameters(initial: Boolean = true) {
        val sender = videoSender ?: return
        try {
            val maxBps = rate.ceiling
            val minBps = rate.floor
            val params = sender.parameters
            // Never silently downscale 1080p into 480x270 (which also traps GCC in ALR at ~500 kbps).
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            for (enc in params.encodings) {
                enc.maxBitrateBps = maxBps
                enc.minBitrateBps = minBps
                enc.maxFramerate = config.fps
                enc.scaleResolutionDownBy = 1.0
                enc.bitratePriority = 4.0
            }
            val applied = sender.setParameters(params)
            val start = if (initial) minOf(maxBps, 3_000_000) else null
            val ok = peerConnection?.setBitrate(minBps, start, maxBps) ?: false
            Log.i(TAG, "Video floor=$minBps start=$start ceiling=$maxBps sender=$applied pc=$ok")
        } catch (e: Exception) {
            Log.w(TAG, "Unable to set RtpSender parameters: ${e.message}")
        }
    }

    fun pollStats(onResult: (WebRtcStats) -> Unit) {
        val pc = peerConnection ?: return
        if (stopped.get()) return
        try {
            pc.getStats { report ->
                var candRttMs = -1
                var mediaRttMs = -1
                var bytesSent = -1L
                val tsMs = SystemClock.elapsedRealtime()
                var packets = -1L
                var delay = -1.0
                var loss = 0.0
                for (stat in report.statsMap.values) {
                    when (stat.type) {
                        "candidate-pair" -> {
                            val state = stat.members["state"] as? String
                            val nominated = stat.members["nominated"] as? Boolean
                            if (state == "succeeded" && nominated == true) {
                                val rttSec = (stat.members["currentRoundTripTime"] as? Number)?.toDouble()
                                if (rttSec != null && rttSec >= 0.0 && rttSec < 60.0) {
                                    candRttMs = (rttSec * 1_000.0).toInt()
                                }
                            }
                        }
                        "remote-inbound-rtp" -> {
                            if (stat.members["kind"] == "video") {
                                loss = (stat.members["fractionLost"] as? Number)?.toDouble() ?: 0.0
                                val rtt = (stat.members["roundTripTime"] as? Number)?.toDouble()
                                if (rtt != null && rtt in 0.0..60.0) mediaRttMs = (rtt * 1000).toInt()
                            }
                        }
                        "outbound-rtp" -> {
                            val kind = (stat.members["kind"] ?: stat.members["mediaType"]) as? String
                            if (kind == "video") {
                                val sent = (stat.members["bytesSent"] as? Number)?.toLong()
                                if (sent != null && sent >= 0L) {
                                    bytesSent = sent
                                    packets = (stat.members["packetsSent"] as? Number)?.toLong() ?: -1L
                                    delay = (stat.members["totalPacketSendDelay"] as? Number)?.toDouble() ?: -1.0
                                }
                            }
                        }
                    }
                }
                val rttMs = if (mediaRttMs >= 0) mediaRttMs else candRttMs
                var bitrateKbps = -1
                if (bytesSent >= 0L) {
                    if (lastBytesSent >= 0L && tsMs > lastStatsTimeMs && bytesSent >= lastBytesSent) {
                        val deltaBits = (bytesSent - lastBytesSent) * 8.0
                        val deltaSec = (tsMs - lastStatsTimeMs) / 1_000.0
                        if (deltaSec > 0.05) {
                            bitrateKbps = (deltaBits / deltaSec / 1_000.0).toInt()
                        }
                    }
                    lastBytesSent = bytesSent
                    lastStatsTimeMs = tsMs
                }
                val queueMs = if (lastPackets >= 0 && packets > lastPackets && lastDelay >= 0 && delay >= lastDelay) {
                    ((delay - lastDelay) * 1000 / (packets - lastPackets)).toInt()
                } else -1
                lastPackets = packets
                lastDelay = delay
                main.post {
                    if (stopped.get() || peerConnection !== pc) return@post
                    if (connected.get()) {
                        val floorChanged = rate.sample(rttMs, queueMs, loss, bitrateKbps)
                        if (floorChanged || queueMs >= 40 || loss >= 0.01 || rttMs >= 160 || candRttMs >= 160) {
                            Log.d(
                                TAG,
                                "Link mediaRtt=$mediaRttMs candRtt=$candRttMs queue=$queueMs loss=$loss sent=$bitrateKbps kbps floor=${rate.floor}",
                            )
                        }
                        if (floorChanged) {
                            configureVideoSenderParameters(initial = false)
                        }
                    }
                    onResult(WebRtcStats(rttMs = rttMs, bitrateKbps = bitrateKbps))
                }
            }
        } catch (_: Exception) {
        }
    }

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int) {
        mediaStreamer?.attachPreviewSurface(surface, width, height)
    }

    fun detachPreviewSurface() {
        mediaStreamer?.detachPreviewSurface()
    }

    fun setZoomRatio(ratio: Float) = mediaStreamer?.setZoomRatio(ratio)
    fun setTorchEnabled(enabled: Boolean) = mediaStreamer?.setTorchEnabled(enabled)
    fun setExposureEv(ev: Int) = mediaStreamer?.setExposureEv(ev)
    fun setAeAfLocked(locked: Boolean) = mediaStreamer?.setAeAfLocked(locked)
    fun setFocusPoint(normX: Float, normY: Float) = mediaStreamer?.setFocusPoint(normX, normY)
    fun resetFocus() = mediaStreamer?.resetFocus()
    fun setMirrorFront(enabled: Boolean) = mediaStreamer?.setMirrorFront(enabled)
    fun setRotation(degrees: Int): Boolean = mediaStreamer?.setRotation(degrees) ?: false
    fun setLookParams(params: StudioLook.Params) = mediaStreamer?.setLookParams(params)
    fun setCompareBypass(bypass: Boolean) = mediaStreamer?.setCompareBypass(bypass)

    fun stop() {
        stopInternal(notify = false, reason = "requested")
    }

    private fun stopAsync(reason: String) {
        if (stopped.get()) return
        Thread({ stopInternal(notify = true, reason = reason) }, "phonecam-rtc-stop").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopInternal(notify: Boolean, reason: String) {
        if (!stopped.compareAndSet(false, true)) {
            if (notify && stopNotified.compareAndSet(false, true)) {
                onStopped(reason)
            }
            return
        }

        synchronized(teardownLock) {
            // Reverse creation order prevents native libwebrtc/EGL crashes.
            val ms = mediaStreamer
            mediaStreamer = null
            try {
                ms?.stop()
            } catch (_: Exception) {
            }

            try {
                surfaceTextureHelper?.stopListening()
            } catch (_: Exception) {
            }

            try {
                webrtcInputSurface?.release()
            } catch (_: Exception) {
            }
            webrtcInputSurface = null

            try {
                peerConnection?.close()
            } catch (_: Exception) {
            }
            try {
                peerConnection?.dispose()
            } catch (_: Exception) {
            }
            peerConnection = null
            videoSender = null

            try {
                videoTrack?.dispose()
            } catch (_: Exception) {
            }
            videoTrack = null

            try {
                audioTrack?.dispose()
            } catch (_: Exception) {
            }
            audioTrack = null

            try {
                videoSource?.dispose()
            } catch (_: Exception) {
            }
            videoSource = null

            try {
                audioSource?.dispose()
            } catch (_: Exception) {
            }
            audioSource = null

            try {
                surfaceTextureHelper?.dispose()
            } catch (_: Exception) {
            }
            surfaceTextureHelper = null

            try {
                factory?.dispose()
            } catch (_: Exception) {
            }
            factory = null

            try {
                audioDeviceModule?.release()
            } catch (_: Exception) {
            }
            audioDeviceModule = null

            try {
                eglBase?.release()
            } catch (_: Exception) {
            }
            eglBase = null
        }

        if (notify && stopNotified.compareAndSet(false, true)) {
            onStopped(reason)
        }
    }

    private fun awaitSdp(action: (SdpObserver) -> Unit) {
        val err = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        action(
            object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription) = Unit
                override fun onSetSuccess() {
                    latch.countDown()
                }

                override fun onCreateFailure(error: String) {
                    err.set(error)
                    latch.countDown()
                }

                override fun onSetFailure(error: String) {
                    err.set(error)
                    latch.countDown()
                }
            },
        )
        if (!latch.await(5, TimeUnit.SECONDS)) {
            throw MediaStreamer.StreamStartException("invalid_request", "Timed out setting WebRTC SDP.")
        }
        err.get()?.let {
            throw MediaStreamer.StreamStartException("invalid_request", "WebRTC SDP error: $it")
        }
    }

    companion object {
        private const val TAG = "WebRtcStreamer"
        private val factoryInitialized = AtomicBoolean(false)

        private fun ensureFactoryInitialized(appContext: Context) {
            if (factoryInitialized.compareAndSet(false, true)) {
                val initOptions = PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
                PeerConnectionFactory.initialize(initOptions)
            }
        }
    }
}

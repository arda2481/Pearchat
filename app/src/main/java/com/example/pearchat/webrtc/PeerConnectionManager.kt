package com.example.pearchat.webrtc

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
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
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Android WebRTC (io.getstream:stream-webrtc-android) baglanti ve medya hatti yoneticisi:
 * - Opus yuksek bit hizi (32-64 kbps), DTX (sessizlikte paket tasarrufu) ve FEC (ileri hata duzeltme)
 * - VP9 (SVC) / donanim hizlandirmali H.264 onceligi, 24 FPS net yuz detayi ve Simulcast katmanlari
 * - Dogrudan P2P (STUN) + basarisiz olursa sorunsuz TURN relay gecisi
 * - Agresif kademeli bant genisligi adaptasyonu (HIGH -> MEDIUM -> LOW -> AUDIO_ONLY ve kademeli geri cikis)
 * - DinamikJitter Buffer ayari
 * - Guclu AEC / NS / AGC ses isleme
 */
class PeerConnectionManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val audioConfig: AudioQualityConfig = AudioQualityConfig(),
    private val videoConfig: VideoQualityConfig = VideoQualityConfig(),
    private val adaptiveConfig: NetworkAdaptiveConfig = NetworkAdaptiveConfig(),
    private val securityConfig: MediaSecurityConfig = MediaSecurityConfig(),
    private val turnServers: List<TurnServerConfig> = WebRtcConfig.DEFAULT_TURN_SERVERS,
    private val onLocalIceCandidate: (IceCandidate) -> Unit,
    private val onAutoDowngradeToAudioOnly: () -> Unit,
    private val onConnectionStateChanged: (PeerConnection.PeerConnectionState) -> Unit
) {
    private val rootEglBase: EglBase = EglBase.create()
    val eglBaseContext: EglBase.Context get() = rootEglBase.eglBaseContext

    private val peerConnectionFactory: PeerConnectionFactory
    private var peerConnection: PeerConnection? = null

    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var audioSender: RtpSender? = null
    private var videoCapturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoSender: RtpSender? = null

    private val _localVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val localVideoTrack: StateFlow<VideoTrack?> = _localVideoTrack.asStateFlow()

    private val _remoteVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteVideoTrack: StateFlow<VideoTrack?> = _remoteVideoTrack.asStateFlow()

    private val _currentMediaMode = MutableStateFlow(MediaMode.VIDEO)
    val currentMediaMode: StateFlow<MediaMode> = _currentMediaMode.asStateFlow()

    private val _qualityTier = MutableStateFlow(VideoQualityTier.HIGH)
    val qualityTier: StateFlow<VideoQualityTier> = _qualityTier.asStateFlow()

    private val _isMediaEncrypted = MutableStateFlow(false)
    val isMediaEncrypted: StateFlow<Boolean> = _isMediaEncrypted.asStateFlow()

    @Volatile
    private var remoteDtlsFingerprint: String? = null

    private val pendingRemoteCandidates = CopyOnWriteArrayList<IceCandidate>()
    @Volatile
    private var isRemoteDescriptionSet = false

    private var statsMonitorJob: Job? = null
    private var consecutiveStepDownSamples = 0
    private var consecutiveSevereSamples = 0
    private var consecutiveHealthySamples = 0
    private var lastPacketsReceived = 0L
    private var lastPacketsLost = 0L

    init {
        ensureFactoryInitialized(context.applicationContext)
        val useHwAec = audioConfig.echoCancellation &&
            JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()
        val useHwNs = audioConfig.noiseSuppression &&
            JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()
        val audioModule = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(useHwAec)
            .setUseHardwareNoiseSuppressor(useHwNs)
            .createAudioDeviceModule()

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioModule)
            .setVideoEncoderFactory(
                DefaultVideoEncoderFactory(rootEglBase.eglBaseContext, true, true)
            )
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(rootEglBase.eglBaseContext))
            .createPeerConnectionFactory()
        audioModule.release()
    }

    fun startSession(videoEnabled: Boolean) {
        closeSession()
        isRemoteDescriptionSet = false
        pendingRemoteCandidates.clear()
        consecutiveStepDownSamples = 0
        consecutiveSevereSamples = 0
        consecutiveHealthySamples = 0
        lastPacketsReceived = 0L
        lastPacketsLost = 0L
        _currentMediaMode.value = if (videoEnabled) MediaMode.VIDEO else MediaMode.AUDIO_ONLY
        _qualityTier.value = if (videoEnabled) VideoQualityTier.HIGH else VideoQualityTier.AUDIO_ONLY
        _isMediaEncrypted.value = false
        remoteDtlsFingerprint = null

        val rtcConfig = PeerConnection.RTCConfiguration(
            WebRtcConfig.buildIceServers(turnServers = turnServers)
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            iceCandidatePoolSize = 2
            audioJitterBufferMaxPackets = 120
            audioJitterBufferFastAccelerate = true
            iceCheckIntervalStrongConnectivityMs = 2_500
            iceCheckIntervalWeakConnectivityMs = 5_000
        }

        val pc = peerConnectionFactory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                onLocalIceCandidate(candidate)
            }

            override fun onTrack(transceiver: RtpTransceiver) {
                val track = transceiver.receiver.track()
                if (track is VideoTrack) {
                    _remoteVideoTrack.value = track
                }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                onConnectionStateChanged(newState)
                if (newState == PeerConnection.PeerConnectionState.CONNECTED) {
                    if (!securityConfig.requireDtlsFingerprint || remoteDtlsFingerprint != null) {
                        _isMediaEncrypted.value = true
                    }
                    startAdaptiveStatsMonitor()
                } else if (
                    newState == PeerConnection.PeerConnectionState.DISCONNECTED ||
                    newState == PeerConnection.PeerConnectionState.FAILED ||
                    newState == PeerConnection.PeerConnectionState.CLOSED
                ) {
                    _isMediaEncrypted.value = false
                    stopAdaptiveStatsMonitor()
                }
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
        }) ?: error("RTCPeerConnection olusturulamadi.")

        peerConnection = pc
        attachLocalAudioTrack(pc)
        if (videoEnabled) {
            attachLocalVideoTrack(pc)
        }
    }

    private fun attachLocalAudioTrack(pc: PeerConnection) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", audioConfig.echoCancellation.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", audioConfig.noiseSuppression.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", audioConfig.autoGainControl.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", audioConfig.highpassFilter.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", audioConfig.noiseSuppression.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googExperimentalAutoGainControl", audioConfig.autoGainControl.toString()))
        }
        val source = peerConnectionFactory.createAudioSource(constraints)
        val track = peerConnectionFactory.createAudioTrack("pearchat-audio-0", source)
        track.setEnabled(true)
        audioSource = source
        localAudioTrack = track

        val sender = pc.addTrack(track, listOf("pearchat-stream"))
        audioSender = sender
        applyAudioSenderBitrate(sender, audioConfig.opusMaxBitrateBps)
    }

    private fun attachLocalVideoTrack(pc: PeerConnection) {
        val enumerator = Camera2Enumerator(context)
        val cameraName = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
            ?: enumerator.deviceNames.firstOrNull()
            ?: return

        val capturer = enumerator.createCapturer(cameraName, null) ?: return
        val textureHelper = SurfaceTextureHelper.create("PearVideoCapture", rootEglBase.eglBaseContext)
        val source = peerConnectionFactory.createVideoSource(capturer.isScreencast)
        capturer.initialize(textureHelper, context, source.capturerObserver)

        // 24 FPS ve net yuz detayi icin dengeli baslangic formati
        runCatching {
            capturer.startCapture(videoConfig.captureWidth, videoConfig.captureHeight, videoConfig.captureFps)
        }.onFailure {
            runCatching { capturer.startCapture(640, 480, 24) }
        }

        val track = peerConnectionFactory.createVideoTrack("pearchat-video-0", source)
        track.setEnabled(true)

        videoCapturer = capturer
        surfaceTextureHelper = textureHelper
        videoSource = source
        _localVideoTrack.value = track

        val sender = if (videoConfig.enableSimulcast) {
            runCatching {
                val encodings = buildSimulcastEncodings()
                val init = RtpTransceiver.RtpTransceiverInit(
                    RtpTransceiver.RtpTransceiverDirection.SEND_RECV,
                    listOf("pearchat-stream"),
                    encodings
                )
                pc.addTransceiver(track, init).sender
            }.getOrElse {
                pc.addTrack(track, listOf("pearchat-stream"))
            }
        } else {
            pc.addTrack(track, listOf("pearchat-stream"))
        }

        videoSender = sender
        applyVideoQualityTier(VideoQualityTier.HIGH, adjustCaptureFormat = false)
    }

    private fun buildSimulcastEncodings(): List<RtpParameters.Encoding> {
        val low = RtpParameters.Encoding("q", true, 4.0).apply {
            maxBitrateBps = videoConfig.lowMaxBitrateBps
            minBitrateBps = 80_000
            maxFramerate = 15
        }
        val mid = RtpParameters.Encoding("h", true, 2.0).apply {
            maxBitrateBps = videoConfig.mediumMaxBitrateBps
            minBitrateBps = 180_000
            maxFramerate = videoConfig.captureFps
        }
        val high = RtpParameters.Encoding("f", true, 1.0).apply {
            maxBitrateBps = videoConfig.highMaxBitrateBps
            minBitrateBps = 350_000
            maxFramerate = videoConfig.captureFps
            scalabilityMode = videoConfig.vp9ScalabilityMode
        }
        return listOf(low, mid, high)
    }

    suspend fun createOffer(): SessionDescription {
        val pc = requireNotNull(peerConnection) { "PeerConnection aktif degil." }
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", (_currentMediaMode.value == MediaMode.VIDEO).toString()))
            if (securityConfig.enforceDtlsSrtp) {
                optional.add(MediaConstraints.KeyValuePair("DtlsSrtpKeyAgreement", "true"))
            }
        }
        val offer = suspendCreateOffer(pc, constraints)
        val tuned = SessionDescription(offer.type, tuneSdp(offer.description))
        suspendSetLocalDescription(pc, tuned)
        return tuned
    }

    suspend fun handleRemoteOfferAndCreateAnswer(remoteSdp: String): SessionDescription {
        val pc = requireNotNull(peerConnection) { "PeerConnection aktif degil." }
        remoteDtlsFingerprint = validateRemoteDtlsFingerprint(remoteSdp)
        val offerDesc = SessionDescription(SessionDescription.Type.OFFER, remoteSdp)
        suspendSetRemoteDescription(pc, offerDesc)
        markRemoteDescriptionReadyAndFlushCandidates(pc)

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", (_currentMediaMode.value == MediaMode.VIDEO).toString()))
            if (securityConfig.enforceDtlsSrtp) {
                optional.add(MediaConstraints.KeyValuePair("DtlsSrtpKeyAgreement", "true"))
            }
        }
        val answer = suspendCreateAnswer(pc, constraints)
        val tuned = SessionDescription(answer.type, tuneSdp(answer.description))
        suspendSetLocalDescription(pc, tuned)
        return tuned
    }

    suspend fun handleRemoteAnswer(remoteSdp: String) {
        val pc = requireNotNull(peerConnection) { "PeerConnection aktif degil." }
        remoteDtlsFingerprint = validateRemoteDtlsFingerprint(remoteSdp)
        val answerDesc = SessionDescription(SessionDescription.Type.ANSWER, remoteSdp)
        suspendSetRemoteDescription(pc, answerDesc)
        markRemoteDescriptionReadyAndFlushCandidates(pc)
    }

    private fun validateRemoteDtlsFingerprint(sdp: String): String? {
        val fp = extractDtlsFingerprint(sdp)
        if (securityConfig.requireDtlsFingerprint && fp == null) {
            throw SecurityException("DTLS-SRTP parmak izi doğrulanamadı; şifresiz bağlantı reddedildi.")
        }
        return fp
    }

    fun addRemoteIceCandidate(candidate: IceCandidate) {
        val pc = peerConnection
        if (pc == null || !isRemoteDescriptionSet) {
            pendingRemoteCandidates.add(candidate)
            return
        }
        pc.addIceCandidate(candidate)
    }

    private fun markRemoteDescriptionReadyAndFlushCandidates(pc: PeerConnection) {
        isRemoteDescriptionSet = true
        val queued = pendingRemoteCandidates.toList()
        pendingRemoteCandidates.clear()
        queued.forEach { pc.addIceCandidate(it) }
    }

    fun setMicrophoneMuted(muted: Boolean) {
        localAudioTrack?.setEnabled(!muted)
    }

    fun setVideoEnabled(enabled: Boolean) {
        _localVideoTrack.value?.setEnabled(enabled)
        _currentMediaMode.value = if (enabled) MediaMode.VIDEO else MediaMode.AUDIO_ONLY
        if (enabled) {
            _qualityTier.value = VideoQualityTier.HIGH
        } else {
            _qualityTier.value = VideoQualityTier.AUDIO_ONLY
        }
    }

    fun downgradeToAudioOnly() {
        if (_currentMediaMode.value == MediaMode.AUDIO_ONLY) return
        _localVideoTrack.value?.setEnabled(false)
        runCatching { videoCapturer?.stopCapture() }
        _currentMediaMode.value = MediaMode.AUDIO_ONLY
        _qualityTier.value = VideoQualityTier.AUDIO_ONLY
        applyAudioSenderBitrate(audioSender, audioConfig.opusDegradedBitrateBps)
    }

    private fun startAdaptiveStatsMonitor() {
        stopAdaptiveStatsMonitor()

        statsMonitorJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(adaptiveConfig.statsPollIntervalMs)
                val pc = peerConnection ?: break
                pc.getStats { report ->
                    var rttMs = 0.0
                    var jitterSec = 0.0
                    var totalRecv = 0L
                    var totalLost = 0L

                    for (stat in report.statsMap.values) {
                        when (stat.type) {
                            "candidate-pair" -> {
                                val state = stat.members["state"] as? String
                                val nominated = stat.members["nominated"] as? Boolean
                                val rttSec = (stat.members["currentRoundTripTime"] as? Number)?.toDouble()
                                if (state == "succeeded" && (nominated == null || nominated) && rttSec != null) {
                                    rttMs = rttSec * 1000.0
                                }
                            }
                            "inbound-rtp" -> {
                                totalRecv += (stat.members["packetsReceived"] as? Number)?.toLong() ?: 0L
                                totalLost += (stat.members["packetsLost"] as? Number)?.toLong() ?: 0L
                                val j = (stat.members["jitter"] as? Number)?.toDouble() ?: 0.0
                                if (j > jitterSec) jitterSec = j
                            }
                        }
                    }

                    val deltaRecv = (totalRecv - lastPacketsReceived).coerceAtLeast(0L)
                    val deltaLost = (totalLost - lastPacketsLost).coerceAtLeast(0L)
                    lastPacketsReceived = totalRecv
                    lastPacketsLost = totalLost

                    val totalDelta = deltaRecv + deltaLost
                    val lossRatio = if (totalDelta > 0L) deltaLost.toDouble() / totalDelta.toDouble() else 0.0

                    // 1. Dinamik Uyarlanabilir Jitter Buffer guncellemesi
                    updateDynamicJitterBuffer(pc, jitterSec)

                    // 2. Sadece ses modundaysak yalnizca ses bit hizini optimize et
                    if (_currentMediaMode.value != MediaMode.VIDEO) {
                        val audioBitrate = if (lossRatio > adaptiveConfig.mildPacketLossRatio || rttMs > adaptiveConfig.mildRttMs) {
                            audioConfig.opusDegradedBitrateBps
                        } else {
                            audioConfig.opusMaxBitrateBps
                        }
                        applyAudioSenderBitrate(audioSender, audioBitrate)
                        return@getStats
                    }

                    // 3. Agresif video bant genisligi adaptasyonu (hizli dusus, kademeli yukselis)
                    val isSevere = rttMs > adaptiveConfig.severeRttMs ||
                        lossRatio > adaptiveConfig.severePacketLossRatio
                    val isPoor = rttMs > adaptiveConfig.poorRttMs ||
                        lossRatio > adaptiveConfig.poorPacketLossRatio
                    val isMild = rttMs > adaptiveConfig.mildRttMs ||
                        lossRatio > adaptiveConfig.mildPacketLossRatio
                    val isVeryHealthy = rttMs in 1.0..180.0 && lossRatio < 0.015

                    if (isSevere) {
                        consecutiveSevereSamples += 1
                        consecutiveStepDownSamples += 1
                        consecutiveHealthySamples = 0
                    } else if (isPoor || isMild) {
                        consecutiveSevereSamples = 0
                        consecutiveStepDownSamples += 1
                        consecutiveHealthySamples = 0
                    } else {
                        consecutiveSevereSamples = 0
                        consecutiveStepDownSamples = 0
                        if (isVeryHealthy || totalDelta > 0L) {
                            consecutiveHealthySamples += 1
                        }
                    }

                    val currentTier = _qualityTier.value
                    when {
                        consecutiveSevereSamples >= adaptiveConfig.consecutiveSevereSamplesForAudioOnly -> {
                            downgradeToAudioOnly()
                            onAutoDowngradeToAudioOnly()
                        }
                        isPoor && consecutiveStepDownSamples >= adaptiveConfig.consecutiveSamplesForStepDown &&
                            currentTier != VideoQualityTier.LOW -> {
                            applyVideoQualityTier(VideoQualityTier.LOW, adjustCaptureFormat = true)
                            applyAudioSenderBitrate(audioSender, audioConfig.opusDegradedBitrateBps)
                            consecutiveStepDownSamples = 0
                        }
                        isMild && consecutiveStepDownSamples >= adaptiveConfig.consecutiveSamplesForStepDown &&
                            currentTier == VideoQualityTier.HIGH -> {
                            applyVideoQualityTier(VideoQualityTier.MEDIUM, adjustCaptureFormat = true)
                            consecutiveStepDownSamples = 0
                        }
                        consecutiveHealthySamples >= adaptiveConfig.consecutiveHealthySamplesForStepUp -> {
                            consecutiveHealthySamples = 0
                            when (currentTier) {
                                VideoQualityTier.LOW -> {
                                    applyVideoQualityTier(VideoQualityTier.MEDIUM, adjustCaptureFormat = true)
                                    applyAudioSenderBitrate(audioSender, audioConfig.opusTargetBitrateBps)
                                }
                                VideoQualityTier.MEDIUM -> {
                                    applyVideoQualityTier(VideoQualityTier.HIGH, adjustCaptureFormat = true)
                                    applyAudioSenderBitrate(audioSender, audioConfig.opusMaxBitrateBps)
                                }
                                else -> {
                                    applyAudioSenderBitrate(audioSender, audioConfig.opusMaxBitrateBps)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun updateDynamicJitterBuffer(pc: PeerConnection, jitterSec: Double) {
        // Gozlemlenen jitter'a gore hedef tampon: 40ms - 220ms arasi dinamik denge
        val targetMs = (40.0 + (jitterSec * 1000.0 * 2.5))
            .toInt()
            .coerceIn(adaptiveConfig.minJitterBufferMs, adaptiveConfig.maxJitterBufferMs)
        val delaySeconds = targetMs / 1000.0

        runCatching {
            pc.receivers.forEach { receiver ->
                receiver.javaClass.methods
                    .firstOrNull {
                        it.name == "setJitterBufferMinimumDelay" && it.parameterCount == 1
                    }
                    ?.invoke(receiver, delaySeconds)
            }
        }
    }

    private fun applyVideoQualityTier(tier: VideoQualityTier, adjustCaptureFormat: Boolean) {
        _qualityTier.value = tier
        val sender = videoSender

        when (tier) {
            VideoQualityTier.HIGH -> {
                if (adjustCaptureFormat) {
                    runCatching {
                        videoCapturer?.changeCaptureFormat(
                            videoConfig.captureWidth,
                            videoConfig.captureHeight,
                            videoConfig.captureFps
                        )
                    }
                }
                updateVideoSenderParameters(
                    sender = sender,
                    maxBitrateBps = videoConfig.highMaxBitrateBps,
                    maxFramerate = videoConfig.captureFps,
                    activeLayerIds = setOf("q", "h", "f"),
                    degradationPreference = RtpParameters.DegradationPreference.BALANCED
                )
            }
            VideoQualityTier.MEDIUM -> {
                if (adjustCaptureFormat) {
                    runCatching { videoCapturer?.changeCaptureFormat(640, 360, 24) }
                }
                updateVideoSenderParameters(
                    sender = sender,
                    maxBitrateBps = videoConfig.mediumMaxBitrateBps,
                    maxFramerate = 24,
                    activeLayerIds = setOf("q", "h"),
                    degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                )
            }
            VideoQualityTier.LOW -> {
                if (adjustCaptureFormat) {
                    runCatching { videoCapturer?.changeCaptureFormat(480, 270, 18) }
                }
                updateVideoSenderParameters(
                    sender = sender,
                    maxBitrateBps = videoConfig.lowMaxBitrateBps,
                    maxFramerate = 18,
                    activeLayerIds = setOf("q"),
                    degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                )
            }
            VideoQualityTier.AUDIO_ONLY -> Unit
        }
    }

    private fun updateVideoSenderParameters(
        sender: RtpSender?,
        maxBitrateBps: Int,
        maxFramerate: Int,
        activeLayerIds: Set<String>,
        degradationPreference: RtpParameters.DegradationPreference
    ) {
        val rtpSender = sender ?: return
        runCatching {
            val params = rtpSender.parameters
            params.degradationPreference = degradationPreference
            if (params.encodings.size > 1) {
                params.encodings.forEach { enc ->
                    val rid = enc.rid
                    if (rid != null) {
                        enc.active = activeLayerIds.contains(rid)
                    }
                    when (rid) {
                        "q" -> {
                            enc.maxBitrateBps = minOf(maxBitrateBps, videoConfig.lowMaxBitrateBps)
                            enc.maxFramerate = minOf(maxFramerate, 18)
                        }
                        "h" -> {
                            enc.maxBitrateBps = minOf(maxBitrateBps, videoConfig.mediumMaxBitrateBps)
                            enc.maxFramerate = maxFramerate
                        }
                        else -> {
                            enc.maxBitrateBps = maxBitrateBps
                            enc.maxFramerate = maxFramerate
                        }
                    }
                }
            } else if (params.encodings.isNotEmpty()) {
                params.encodings.first().apply {
                    this.maxBitrateBps = maxBitrateBps
                    this.maxFramerate = maxFramerate
                }
            }
            rtpSender.parameters = params
        }
    }

    private fun applyAudioSenderBitrate(sender: RtpSender?, targetBitrateBps: Int) {
        val rtpSender = sender ?: return
        runCatching {
            val params = rtpSender.parameters
            params.encodings.forEach { enc ->
                enc.maxBitrateBps = targetBitrateBps
                enc.minBitrateBps = audioConfig.opusMinBitrateBps
            }
            rtpSender.parameters = params
        }
    }

    private fun stopAdaptiveStatsMonitor() {
        statsMonitorJob?.cancel()
        statsMonitorJob = null
    }

    fun closeSession() {
        stopAdaptiveStatsMonitor()
        isRemoteDescriptionSet = false
        pendingRemoteCandidates.clear()

        runCatching { videoCapturer?.stopCapture() }
        videoCapturer?.dispose()
        videoCapturer = null

        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null

        _localVideoTrack.value?.dispose()
        _localVideoTrack.value = null
        _remoteVideoTrack.value = null
        _isMediaEncrypted.value = false
        remoteDtlsFingerprint = null
        videoSender = null
        audioSender = null

        videoSource?.dispose()
        videoSource = null

        localAudioTrack?.dispose()
        localAudioTrack = null
        audioSource?.dispose()
        audioSource = null

        peerConnection?.close()
        peerConnection?.dispose()
        peerConnection = null
    }

    fun release() {
        closeSession()
        peerConnectionFactory.dispose()
        rootEglBase.release()
    }

    private fun tuneSdp(rawSdp: String): String {
        var tuned = rawSdp
        if (audioConfig.preferOpus) {
            tuned = configureOpusInSdp(tuned, audioConfig)
        }
        tuned = preferVideoCodecsInSdp(tuned, videoConfig.preferredCodecs)
        return tuned
    }

    private suspend fun suspendCreateOffer(pc: PeerConnection, constraints: MediaConstraints): SessionDescription =
        suspendCancellableCoroutine { cont ->
            pc.createOffer(object : SimpleSdpObserver() {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    if (cont.isActive) cont.resume(sdp)
                }

                override fun onCreateFailure(error: String?) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "Offer olusturulamadi"))
                }
            }, constraints)
        }

    private suspend fun suspendCreateAnswer(pc: PeerConnection, constraints: MediaConstraints): SessionDescription =
        suspendCancellableCoroutine { cont ->
            pc.createAnswer(object : SimpleSdpObserver() {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    if (cont.isActive) cont.resume(sdp)
                }

                override fun onCreateFailure(error: String?) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "Answer olusturulamadi"))
                }
            }, constraints)
        }

    private suspend fun suspendSetLocalDescription(pc: PeerConnection, sdp: SessionDescription) =
        suspendCancellableCoroutine<Unit> { cont ->
            pc.setLocalDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onSetFailure(error: String?) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "Local SDP hatasi"))
                }
            }, sdp)
        }

    private suspend fun suspendSetRemoteDescription(pc: PeerConnection, sdp: SessionDescription) =
        suspendCancellableCoroutine<Unit> { cont ->
            pc.setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onSetFailure(error: String?) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "Remote SDP hatasi"))
                }
            }, sdp)
        }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    companion object {
        @Volatile
        private var initialized = false

        fun ensureFactoryInitialized(appContext: Context) {
            if (initialized) return
            synchronized(this) {
                if (initialized) return
                val options = PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
                PeerConnectionFactory.initialize(options)
                initialized = true
            }
        }

        /**
         * SDP icindeki DTLS sertifika parmak izini (sha-256 / sha-512) cikarir.
         */
        fun extractDtlsFingerprint(sdp: String): String? {
            val line = sdp.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("a=fingerprint:") }
                ?: return null
            val value = line.removePrefix("a=fingerprint:").trim()
            val parts = value.split(" ", limit = 2)
            if (parts.size != 2) return null
            val algo = parts[0].lowercase()
            val digest = parts[1].trim()
            if ((algo == "sha-256" || algo == "sha-512") && digest.length >= 32) {
                return "$algo:$digest"
            }
            return null
        }

        /**
         * SDP icindeki m=audio satirinda Opus'u basa alir ve
         * maxaveragebitrate (64 kbps), DTX (usedtx=1), FEC (useinbandfec=1) parametrelerini uygular.
         */
        fun configureOpusInSdp(sdp: String, audioConfig: AudioQualityConfig = AudioQualityConfig()): String {
            val lines = sdp.split("\r\n").toMutableList()
            val opusPayload = lines
                .firstOrNull { it.startsWith("a=rtpmap:") && it.contains("opus/48000", ignoreCase = true) }
                ?.substringAfter("a=rtpmap:")
                ?.substringBefore(" ")
                ?: return sdp

            val audioIndex = lines.indexOfFirst { it.startsWith("m=audio ") }
            if (audioIndex != -1) {
                val parts = lines[audioIndex].split(" ").toMutableList()
                if (parts.size > 3 && parts.contains(opusPayload)) {
                    val reordered = parts.take(3).toMutableList()
                    reordered.add(opusPayload)
                    reordered.addAll(parts.drop(3).filter { it != opusPayload })
                    lines[audioIndex] = reordered.joinToString(" ")
                }
            }

            val fmtpPrefix = "a=fmtp:$opusPayload "
            val fmtpIndex = lines.indexOfFirst { it.startsWith(fmtpPrefix) }
            val desiredParams = linkedMapOf(
                "minptime" to "10",
                "useinbandfec" to if (audioConfig.enableFec) "1" else "0",
                "usedtx" to if (audioConfig.enableDtx) "1" else "0",
                "cbr" to if (audioConfig.cbr) "1" else "0",
                "maxaveragebitrate" to audioConfig.opusMaxBitrateBps.toString(),
                "sprop-maxcapturerate" to "48000"
            )

            if (fmtpIndex != -1) {
                val existing = lines[fmtpIndex].substringAfter(fmtpPrefix)
                val paramMap = linkedMapOf<String, String>()
                existing.split(";").forEach { token ->
                    val kv = token.trim().split("=", limit = 2)
                    if (kv.size == 2 && kv[0].isNotBlank()) {
                        paramMap[kv[0]] = kv[1]
                    }
                }
                paramMap.putAll(desiredParams)
                lines[fmtpIndex] = fmtpPrefix + paramMap.entries.joinToString(";") { "${it.key}=${it.value}" }
            } else {
                val insertAt = lines.indexOfFirst { it.startsWith("a=rtpmap:$opusPayload ") }
                val newFmtp = fmtpPrefix + desiredParams.entries.joinToString(";") { "${it.key}=${it.value}" }
                if (insertAt != -1) {
                    lines.add(insertAt + 1, newFmtp)
                }
            }

            return lines.joinToString("\r\n")
        }

        /**
         * SDP icindeki m=video satirinda VP9 -> H.264 -> VP8 sirasini uygular (ilgili RTX eslemeleriyle).
         */
        fun preferVideoCodecsInSdp(sdp: String, preferredOrder: List<String>): String {
            val lines = sdp.split("\r\n").toMutableList()
            val videoIndex = lines.indexOfFirst { it.startsWith("m=video ") }
            if (videoIndex == -1) return sdp

            val codecPayloads = mutableMapOf<String, MutableList<String>>()
            val rtxByApt = mutableMapOf<String, String>()

            lines.forEach { line ->
                if (line.startsWith("a=rtpmap:")) {
                    val pt = line.substringAfter("a=rtpmap:").substringBefore(" ")
                    val codecName = line.substringAfter(" ").substringBefore("/").uppercase()
                    codecPayloads.getOrPut(codecName) { mutableListOf() }.add(pt)
                } else if (line.startsWith("a=fmtp:") && line.contains("apt=")) {
                    val rtxPt = line.substringAfter("a=fmtp:").substringBefore(" ")
                    val aptPt = line.substringAfter("apt=").substringBefore(";").trim()
                    rtxByApt[aptPt] = rtxPt
                }
            }

            val parts = lines[videoIndex].split(" ").toMutableList()
            if (parts.size <= 3) return sdp

            val header = parts.take(3)
            val allPts = parts.drop(3)
            val prioritizedPts = mutableListOf<String>()

            preferredOrder.forEach { codec ->
                val pts = codecPayloads[codec.uppercase()].orEmpty()
                pts.forEach { pt ->
                    if (allPts.contains(pt) && !prioritizedPts.contains(pt)) {
                        prioritizedPts.add(pt)
                        val rtx = rtxByApt[pt]
                        if (rtx != null && allPts.contains(rtx) && !prioritizedPts.contains(rtx)) {
                            prioritizedPts.add(rtx)
                        }
                    }
                }
            }

            val remaining = allPts.filter { !prioritizedPts.contains(it) }
            lines[videoIndex] = (header + prioritizedPts + remaining).joinToString(" ")
            return lines.joinToString("\r\n")
        }
    }
}

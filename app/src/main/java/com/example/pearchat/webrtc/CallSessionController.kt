package com.example.pearchat.webrtc

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.VideoTrack
import java.util.UUID

enum class CallLifecycleState {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    CONNECTING,
    ACTIVE,
    ENDED
}

data class CallSessionState(
    val callId: String? = null,
    val peerPublicKeyHex: String? = null,
    val lifecycle: CallLifecycleState = CallLifecycleState.IDLE,
    val mediaMode: MediaMode = MediaMode.VIDEO,
    val remoteMediaMode: MediaMode = MediaMode.VIDEO,
    val qualityTier: VideoQualityTier = VideoQualityTier.HIGH,
    val isMediaEncrypted: Boolean = true,
    val isMuted: Boolean = false,
    val endReason: String? = null
)

/**
 * Faz 2 WebRTC Cagri Oturum Denetleyicisi:
 * - PeerConnectionManager ile Hyperswarm BareSignalingBridge arasindaki akisi yonetir
 * - 40 saniye zil zaman asimi (timeout) uygular
 * - Kotu baglantida goruntuden otomatik 'audio-only' moduna gecer
 */
class CallSessionController(
    context: Context,
    private val scope: CoroutineScope,
    private val signaling: SignalingTransport,
    private val adaptiveConfig: NetworkAdaptiveConfig = NetworkAdaptiveConfig()
) {
    private val _sessionState = MutableStateFlow(CallSessionState())
    val sessionState: StateFlow<CallSessionState> = _sessionState.asStateFlow()

    private var pendingIncomingOfferSdp: String? = null
    private var ringTimeoutJob: Job? = null

    private val peerManager = PeerConnectionManager(
        context = context,
        scope = scope,
        adaptiveConfig = adaptiveConfig,
        onLocalIceCandidate = { candidate ->
            val current = _sessionState.value
            val peer = current.peerPublicKeyHex ?: return@PeerConnectionManager
            val callId = current.callId ?: return@PeerConnectionManager
            scope.launch {
                signaling.sendIceCandidate(
                    peerPublicKeyHex = peer,
                    callId = callId,
                    candidate = candidate.sdp,
                    sdpMid = candidate.sdpMid ?: "",
                    sdpMLineIndex = candidate.sdpMLineIndex
                )
            }
        },
        onAutoDowngradeToAudioOnly = {
            val current = _sessionState.value
            val peer = current.peerPublicKeyHex ?: return@PeerConnectionManager
            val callId = current.callId ?: return@PeerConnectionManager
            _sessionState.value = current.copy(mediaMode = MediaMode.AUDIO_ONLY)
            scope.launch {
                signaling.sendMediaMode(peer, callId, MediaMode.AUDIO_ONLY)
            }
        },
        onConnectionStateChanged = { state ->
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    cancelRingTimeout()
                    _sessionState.value = _sessionState.value.copy(lifecycle = CallLifecycleState.ACTIVE)
                }
                PeerConnection.PeerConnectionState.FAILED -> {
                    scope.launch { hangup("connection-failed") }
                }
                else -> Unit
            }
        }
    )

    val eglBaseContext: EglBase.Context get() = peerManager.eglBaseContext
    val localVideoTrack: StateFlow<VideoTrack?> get() = peerManager.localVideoTrack
    val remoteVideoTrack: StateFlow<VideoTrack?> get() = peerManager.remoteVideoTrack

    init {
        scope.launch {
            signaling.events.collect { event -> handleSignalingEvent(event) }
        }
        scope.launch {
            peerManager.qualityTier.collect { tier ->
                val current = _sessionState.value
                if (current.lifecycle != CallLifecycleState.IDLE &&
                    current.lifecycle != CallLifecycleState.ENDED &&
                    current.qualityTier != tier
                ) {
                    _sessionState.value = current.copy(qualityTier = tier)
                }
            }
        }
        scope.launch {
            peerManager.isMediaEncrypted.collect { encrypted ->
                val current = _sessionState.value
                if (current.lifecycle == CallLifecycleState.ACTIVE &&
                    current.isMediaEncrypted != encrypted
                ) {
                    _sessionState.value = current.copy(isMediaEncrypted = encrypted)
                }
            }
        }
    }

    suspend fun startOutgoingCall(peerPublicKeyHex: String, videoEnabled: Boolean) {
        if (_sessionState.value.lifecycle != CallLifecycleState.IDLE &&
            _sessionState.value.lifecycle != CallLifecycleState.ENDED
        ) {
            return
        }

        val callId = UUID.randomUUID().toString()
        val mode = if (videoEnabled) MediaMode.VIDEO else MediaMode.AUDIO_ONLY

        _sessionState.value = CallSessionState(
            callId = callId,
            peerPublicKeyHex = peerPublicKeyHex,
            lifecycle = CallLifecycleState.OUTGOING_RINGING,
            mediaMode = mode,
            remoteMediaMode = mode
        )
        startRingTimeout(callId, peerPublicKeyHex)

        peerManager.startSession(videoEnabled = videoEnabled)
        val offer = peerManager.createOffer()
        signaling.sendCallOffer(peerPublicKeyHex, callId, offer.description, videoEnabled)
    }

    suspend fun acceptIncomingCall() {
        val current = _sessionState.value
        val callId = current.callId ?: return
        val peer = current.peerPublicKeyHex ?: return
        val offerSdp = pendingIncomingOfferSdp ?: return

        cancelRingTimeout()
        _sessionState.value = current.copy(lifecycle = CallLifecycleState.CONNECTING)

        val videoEnabled = current.mediaMode == MediaMode.VIDEO
        peerManager.startSession(videoEnabled = videoEnabled)
        val answer = peerManager.handleRemoteOfferAndCreateAnswer(offerSdp)
        pendingIncomingOfferSdp = null

        signaling.sendCallAnswer(peer, callId, answer.description, videoEnabled)
    }

    suspend fun rejectIncomingCall(reason: String = "declined") {
        val current = _sessionState.value
        val callId = current.callId ?: return
        val peer = current.peerPublicKeyHex ?: return
        cleanupCall(reason)
        signaling.sendCallReject(peer, callId, reason)
    }

    suspend fun hangup(reason: String = "ended") {
        val current = _sessionState.value
        val callId = current.callId
        val peer = current.peerPublicKeyHex
        cleanupCall(reason)
        if (callId != null && peer != null) {
            signaling.sendCallHangup(peer, callId, reason)
        }
    }

    fun toggleMute(): Boolean {
        val nextMuted = !_sessionState.value.isMuted
        peerManager.setMicrophoneMuted(nextMuted)
        _sessionState.value = _sessionState.value.copy(isMuted = nextMuted)
        return nextMuted
    }

    suspend fun switchToAudioOnly() {
        val current = _sessionState.value
        val callId = current.callId ?: return
        val peer = current.peerPublicKeyHex ?: return
        peerManager.downgradeToAudioOnly()
        _sessionState.value = current.copy(mediaMode = MediaMode.AUDIO_ONLY)
        signaling.sendMediaMode(peer, callId, MediaMode.AUDIO_ONLY)
    }

    private suspend fun handleSignalingEvent(event: SignalingEvent) {
        when (event) {
            is SignalingEvent.CallOffer -> {
                if (_sessionState.value.lifecycle != CallLifecycleState.IDLE &&
                    _sessionState.value.lifecycle != CallLifecycleState.ENDED
                ) {
                    signaling.sendCallReject(event.peerPublicKeyHex, event.callId, "busy")
                    return
                }
                pendingIncomingOfferSdp = event.sdp
                val mode = if (event.videoEnabled) MediaMode.VIDEO else MediaMode.AUDIO_ONLY
                _sessionState.value = CallSessionState(
                    callId = event.callId,
                    peerPublicKeyHex = event.peerPublicKeyHex,
                    lifecycle = CallLifecycleState.INCOMING_RINGING,
                    mediaMode = mode,
                    remoteMediaMode = mode
                )
                startRingTimeout(event.callId, event.peerPublicKeyHex)
            }
            is SignalingEvent.CallAnswer -> {
                if (_sessionState.value.callId != event.callId) return
                cancelRingTimeout()
                _sessionState.value = _sessionState.value.copy(lifecycle = CallLifecycleState.CONNECTING)
                runCatching {
                    peerManager.handleRemoteAnswer(event.sdp)
                }.onFailure {
                    hangup("security-failed")
                }
            }
            is SignalingEvent.IceCandidateReceived -> {
                if (_sessionState.value.callId != event.callId) return
                peerManager.addRemoteIceCandidate(
                    IceCandidate(event.sdpMid, event.sdpMLineIndex, event.candidate)
                )
            }
            is SignalingEvent.CallHangup -> {
                if (_sessionState.value.callId == event.callId) {
                    cleanupCall(event.reason)
                }
            }
            is SignalingEvent.CallReject -> {
                if (_sessionState.value.callId == event.callId) {
                    cleanupCall(event.reason)
                }
            }
            is SignalingEvent.MediaModeChanged -> {
                if (_sessionState.value.callId == event.callId) {
                    _sessionState.value = _sessionState.value.copy(remoteMediaMode = event.mode)
                }
            }
            is SignalingEvent.CallTimeout -> {
                if (_sessionState.value.callId == event.callId) {
                    cleanupCall("timeout")
                }
            }
        }
    }

    private fun startRingTimeout(callId: String, peerPublicKeyHex: String) {
        cancelRingTimeout()
        ringTimeoutJob = scope.launch {
            delay(adaptiveConfig.ringTimeoutMs)
            val current = _sessionState.value
            if (current.callId == callId &&
                (current.lifecycle == CallLifecycleState.OUTGOING_RINGING ||
                    current.lifecycle == CallLifecycleState.INCOMING_RINGING)
            ) {
                cleanupCall("timeout")
                signaling.sendCallHangup(peerPublicKeyHex, callId, "timeout")
            }
        }
    }

    private fun cancelRingTimeout() {
        ringTimeoutJob?.cancel()
        ringTimeoutJob = null
    }

    private fun cleanupCall(reason: String) {
        cancelRingTimeout()
        pendingIncomingOfferSdp = null
        peerManager.closeSession()
        _sessionState.value = CallSessionState(
            lifecycle = CallLifecycleState.ENDED,
            endReason = reason
        )
    }

    fun release() {
        cancelRingTimeout()
        peerManager.release()
    }
}

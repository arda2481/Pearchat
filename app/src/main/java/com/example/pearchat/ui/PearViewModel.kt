package com.example.pearchat.ui

import android.app.Application
import android.content.Context
import android.media.AudioManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.pearchat.data.BareWorkletHost
import com.example.pearchat.data.PearWorkletBridge
import com.example.pearchat.model.ConnectionHealth
import com.example.pearchat.model.PearContact
import com.example.pearchat.model.PearMessage
import com.example.pearchat.webrtc.CallLifecycleState
import com.example.pearchat.webrtc.CallSessionController
import com.example.pearchat.webrtc.CallSessionState
import com.example.pearchat.webrtc.MediaMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.webrtc.EglBase
import org.webrtc.VideoTrack

data class PearUiState(
    val isOnboarded: Boolean = false,
    val displayName: String = "",
    val contacts: List<PearContact> = emptyList(),
    val selectedContact: PearContact? = null,
    val selectedMessages: List<PearMessage> = emptyList(),
    val activeInviteCode: String? = null,
    val showPairingSheet: Boolean = false,
    val pairingError: String? = null,
    val connectionHealth: ConnectionHealth = ConnectionHealth.CONNECTED,
    val callSession: CallSessionState = CallSessionState(),
    val callStartedWithVideo: Boolean = false,
    val activeCallContactName: String = "",
    val isSpeakerOn: Boolean = true,
    val callNoticeMessage: String? = null
)

class PearViewModel(application: Application) : AndroidViewModel(application) {

    private val workletBridge = PearWorkletBridge(application.applicationContext, viewModelScope)
    private val workletHost = BareWorkletHost(application.applicationContext, workletBridge)
    private val callController = CallSessionController(
        context = application.applicationContext,
        scope = viewModelScope,
        signaling = workletBridge.signalingTransport
    )
    private val audioManager =
        application.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val selectedContactKey = MutableStateFlow<String?>(null)
    private val showPairingSheet = MutableStateFlow(false)
    private val pairingError = MutableStateFlow<String?>(null)
    private val callStartedWithVideo = MutableStateFlow(false)
    private val isSpeakerOn = MutableStateFlow(true)
    private val callNoticeMessage = MutableStateFlow<String?>(null)

    private var noticeClearJob: Job? = null

    val eglBaseContext: EglBase.Context get() = callController.eglBaseContext
    val localVideoTrack: StateFlow<VideoTrack?> get() = callController.localVideoTrack
    val remoteVideoTrack: StateFlow<VideoTrack?> get() = callController.remoteVideoTrack

    private data class CallUiExtras(
        val selectedKey: String?,
        val pairingOpen: Boolean,
        val pairingErr: String?,
        val startedWithVideo: Boolean,
        val speakerOn: Boolean,
        val notice: String?
    )

    private val extrasFlow = combine(
        selectedContactKey,
        showPairingSheet,
        pairingError,
        callStartedWithVideo
    ) { key, pairingOpen, pairingErr, startedVideo ->
        CallUiExtras(key, pairingOpen, pairingErr, startedVideo, true, null)
    }.combine(isSpeakerOn) { acc, speaker ->
        acc.copy(speakerOn = speaker)
    }.combine(callNoticeMessage) { acc, notice ->
        acc.copy(notice = notice)
    }

    val uiState: StateFlow<PearUiState> = combine(
        workletBridge.snapshot,
        callController.sessionState,
        extrasFlow
    ) { snap, call, extras ->
        val selectedContact = snap.contacts.firstOrNull { it.publicKeyHex == extras.selectedKey }
        val selectedMessages = extras.selectedKey?.let { snap.messagesByPeer[it].orEmpty() }.orEmpty()
        val activeCallContact = snap.contacts.firstOrNull { it.publicKeyHex == call.peerPublicKeyHex }

        val effectiveHealth = when {
            call.lifecycle == CallLifecycleState.ACTIVE &&
                extras.startedWithVideo &&
                (call.mediaMode == MediaMode.AUDIO_ONLY || call.remoteMediaMode == MediaMode.AUDIO_ONLY) ->
                ConnectionHealth.POOR_AUDIO_ONLY
            call.lifecycle == CallLifecycleState.CONNECTING -> ConnectionHealth.CONNECTING
            else -> snap.connectionHealth
        }

        PearUiState(
            isOnboarded = snap.displayName.isNotBlank(),
            displayName = snap.displayName,
            contacts = snap.contacts,
            selectedContact = selectedContact,
            selectedMessages = selectedMessages,
            activeInviteCode = snap.activeInviteCode,
            showPairingSheet = extras.pairingOpen,
            pairingError = extras.pairingErr,
            connectionHealth = effectiveHealth,
            callSession = call,
            callStartedWithVideo = extras.startedWithVideo,
            activeCallContactName = activeCallContact?.displayName ?: "Aile Üyesi",
            isSpeakerOn = extras.speakerOn,
            callNoticeMessage = extras.notice ?: snap.statusBannerMessage
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = PearUiState()
    )

    init {
        viewModelScope.launch {
            workletHost.startIfNeeded()
        }

        viewModelScope.launch {
            var previousLifecycle = CallLifecycleState.IDLE
            callController.sessionState.collect { state ->
                if (state.lifecycle == CallLifecycleState.INCOMING_RINGING &&
                    previousLifecycle != CallLifecycleState.INCOMING_RINGING
                ) {
                    callStartedWithVideo.value = state.mediaMode == MediaMode.VIDEO
                }

                if (state.lifecycle == CallLifecycleState.ACTIVE ||
                    state.lifecycle == CallLifecycleState.OUTGOING_RINGING ||
                    state.lifecycle == CallLifecycleState.CONNECTING
                ) {
                    configureAudioForCall(speakerOn = isSpeakerOn.value)
                }

                if (state.lifecycle == CallLifecycleState.ENDED &&
                    previousLifecycle != CallLifecycleState.ENDED &&
                    previousLifecycle != CallLifecycleState.IDLE
                ) {
                    restoreAudioMode()
                    val reasonText = when (state.endReason) {
                        "timeout" -> "Aramaya cevap verilmedi"
                        "declined" -> "Arama reddedildi"
                        "busy" -> "Karşı taraf şu an meşgul"
                        "security-failed" -> "Güvenli bağlantı doğrulanamadı"
                        "connection-failed" -> "Bağlantı kurulamadı, tekrar deneyin"
                        else -> "Arama sona erdi"
                    }
                    showBriefNotice(reasonText)
                }

                previousLifecycle = state.lifecycle
            }
        }
    }

    fun onAppForeground() {
        viewModelScope.launch {
            workletHost.onForeground()
        }
    }

    fun onAppBackground() {
        val lifecycle = callController.sessionState.value.lifecycle
        val hasActiveCall = lifecycle == CallLifecycleState.INCOMING_RINGING ||
            lifecycle == CallLifecycleState.OUTGOING_RINGING ||
            lifecycle == CallLifecycleState.CONNECTING ||
            lifecycle == CallLifecycleState.ACTIVE

        viewModelScope.launch {
            workletHost.onBackground(hasActiveCall = hasActiveCall)
        }
    }

    fun reconnectP2p() {
        viewModelScope.launch {
            showBriefNotice("Bağlantı yenileniyor...")
            val result = workletHost.reconnect()
            if (result == BareWorkletHost.StartStatus.STARTED) {
                showBriefNotice("P2P bağlantısı yeniden kuruldu")
            }
        }
    }

    fun completeOnboarding(name: String) {
        workletBridge.setDisplayName(name)
    }

    fun openPairingSheet() {
        pairingError.value = null
        showPairingSheet.value = true
    }

    fun closePairingSheet() {
        pairingError.value = null
        showPairingSheet.value = false
    }

    fun generateInviteCode() {
        pairingError.value = null
        viewModelScope.launch {
            workletBridge.createInvite().onFailure { err ->
                pairingError.value = err.message ?: "Davet kodu oluşturulamadı."
            }
        }
    }

    fun cancelInviteCode() {
        workletBridge.cancelInvite()
    }

    fun submitInviteCode(code: String, optionalContactName: String) {
        pairingError.value = null
        viewModelScope.launch {
            val result = workletBridge.acceptInvite(code, optionalContactName)
            result.onSuccess {
                showPairingSheet.value = false
                showBriefNotice("${it.displayName} kişilere eklendi")
            }.onFailure { err ->
                pairingError.value = err.message ?: "Davet kodu geçersiz."
            }
        }
    }

    fun openChat(peerPublicKeyHex: String) {
        selectedContactKey.value = peerPublicKeyHex
    }

    fun closeChat() {
        selectedContactKey.value = null
    }

    fun sendMessage(text: String) {
        val peerKey = selectedContactKey.value ?: return
        workletBridge.sendMessage(peerKey, text)
    }

    fun startCall(peerPublicKeyHex: String, videoEnabled: Boolean) {
        callStartedWithVideo.value = videoEnabled
        isSpeakerOn.value = videoEnabled
        viewModelScope.launch {
            runCatching {
                callController.startOutgoingCall(peerPublicKeyHex, videoEnabled)
            }.onFailure {
                restoreAudioMode()
                showBriefNotice("Arama başlatılamadı. Lütfen izinleri kontrol edin.")
            }
        }
    }

    fun acceptIncomingCall() {
        val currentVideo = callController.sessionState.value.mediaMode == MediaMode.VIDEO
        callStartedWithVideo.value = currentVideo
        isSpeakerOn.value = currentVideo
        viewModelScope.launch {
            runCatching {
                callController.acceptIncomingCall()
            }.onFailure {
                restoreAudioMode()
                showBriefNotice("Arama yanıtlanamadı.")
            }
        }
    }

    fun rejectIncomingCall() {
        viewModelScope.launch {
            callController.rejectIncomingCall("declined")
            restoreAudioMode()
        }
    }

    fun hangupCall() {
        viewModelScope.launch {
            callController.hangup("ended")
            restoreAudioMode()
        }
    }

    fun toggleMute() {
        callController.toggleMute()
    }

    fun toggleSpeaker() {
        val next = !isSpeakerOn.value
        isSpeakerOn.value = next
        configureAudioForCall(speakerOn = next)
    }

    fun switchToAudioOnly() {
        viewModelScope.launch {
            callController.switchToAudioOnly()
        }
    }

    private fun showBriefNotice(message: String) {
        noticeClearJob?.cancel()
        callNoticeMessage.value = message
        noticeClearJob = viewModelScope.launch {
            delay(3_200)
            callNoticeMessage.value = null
        }
    }

    @Suppress("DEPRECATION")
    private fun configureAudioForCall(speakerOn: Boolean) {
        runCatching {
            audioManager?.apply {
                mode = AudioManager.MODE_IN_COMMUNICATION
                isSpeakerphoneOn = speakerOn
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreAudioMode() {
        runCatching {
            audioManager?.apply {
                isSpeakerphoneOn = false
                mode = AudioManager.MODE_NORMAL
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        restoreAudioMode()
        callController.release()
        kotlinx.coroutines.CoroutineScope(NonCancellable).launch {
            workletHost.shutdown()
        }
    }
}

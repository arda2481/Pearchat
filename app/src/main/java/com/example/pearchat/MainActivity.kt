package com.example.pearchat

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.pearchat.ui.PearViewModel
import com.example.pearchat.ui.components.rememberCallPermissionRequester
import com.example.pearchat.ui.screens.ActiveCallScreen
import com.example.pearchat.ui.screens.HomeScreen
import com.example.pearchat.ui.screens.IncomingCallScreen
import com.example.pearchat.ui.screens.OnboardingScreen
import com.example.pearchat.ui.screens.PairingModal
import com.example.pearchat.ui.screens.SimpleChatScreen
import com.example.pearchat.ui.theme.PearChatTheme
import com.example.pearchat.webrtc.CallLifecycleState
import com.example.pearchat.webrtc.MediaMode

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PearChatTheme {
                PearChatApp()
            }
        }
    }
}

@Composable
private fun PearChatApp(
    viewModel: PearViewModel = viewModel()
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onAppForeground()
                Lifecycle.Event.ON_STOP -> viewModel.onAppBackground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val localVideoTrack by viewModel.localVideoTrack.collectAsStateWithLifecycle()
    val remoteVideoTrack by viewModel.remoteVideoTrack.collectAsStateWithLifecycle()
    val permissionRequester = rememberCallPermissionRequester()

    Box(modifier = Modifier.fillMaxSize()) {
        if (!uiState.isOnboarded) {
            OnboardingScreen(
                onCompleteName = { name ->
                    viewModel.completeOnboarding(name)
                }
            )
        } else {
            val selectedContact = uiState.selectedContact
            AnimatedContent(
                targetState = selectedContact,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "main_chat_transition"
            ) { contact ->
                if (contact != null) {
                    SimpleChatScreen(
                        contact = contact,
                        messages = uiState.selectedMessages,
                        onSendMessage = { text -> viewModel.sendMessage(text) },
                        onStartVideoCall = {
                            permissionRequester.runWithPermissions(requireVideo = true) {
                                viewModel.startCall(contact.publicKeyHex, videoEnabled = true)
                            }
                        },
                        onStartAudioCall = {
                            permissionRequester.runWithPermissions(requireVideo = false) {
                                viewModel.startCall(contact.publicKeyHex, videoEnabled = false)
                            }
                        },
                        onBack = { viewModel.closeChat() }
                    )
                } else {
                    HomeScreen(
                        displayName = uiState.displayName,
                        contacts = uiState.contacts,
                        connectionHealth = uiState.connectionHealth,
                        noticeMessage = uiState.callNoticeMessage,
                        onAddPersonClick = { viewModel.openPairingSheet() },
                        onReconnectClick = { viewModel.reconnectP2p() },
                        onOpenChat = { c -> viewModel.openChat(c.publicKeyHex) },
                        onStartVideoCall = { c ->
                            permissionRequester.runWithPermissions(requireVideo = true) {
                                viewModel.startCall(c.publicKeyHex, videoEnabled = true)
                            }
                        },
                        onStartAudioCall = { c ->
                            permissionRequester.runWithPermissions(requireVideo = false) {
                                viewModel.startCall(c.publicKeyHex, videoEnabled = false)
                            }
                        }
                    )
                }
            }

            if (uiState.showPairingSheet) {
                PairingModal(
                    activeInviteCode = uiState.activeInviteCode,
                    pairingError = uiState.pairingError,
                    onGenerateCode = { viewModel.generateInviteCode() },
                    onCancelCode = { viewModel.cancelInviteCode() },
                    onSubmitCode = { code, name -> viewModel.submitInviteCode(code, name) },
                    onDismiss = { viewModel.closePairingSheet() }
                )
            }
        }

        // Gelen ve Aktif Arama Katmanlari
        when (uiState.callSession.lifecycle) {
            CallLifecycleState.INCOMING_RINGING -> {
                val isVideo = uiState.callSession.mediaMode == MediaMode.VIDEO
                IncomingCallScreen(
                    callerName = uiState.activeCallContactName,
                    isVideoCall = isVideo,
                    onAccept = {
                        permissionRequester.runWithPermissions(requireVideo = isVideo) {
                            viewModel.acceptIncomingCall()
                        }
                    },
                    onReject = { viewModel.rejectIncomingCall() }
                )
            }

            CallLifecycleState.OUTGOING_RINGING,
            CallLifecycleState.CONNECTING,
            CallLifecycleState.ACTIVE -> {
                ActiveCallScreen(
                    contactName = uiState.activeCallContactName,
                    callState = uiState.callSession,
                    startedWithVideo = uiState.callStartedWithVideo,
                    isSpeakerOn = uiState.isSpeakerOn,
                    localVideoTrack = localVideoTrack,
                    remoteVideoTrack = remoteVideoTrack,
                    eglBaseContext = viewModel.eglBaseContext,
                    onToggleMute = { viewModel.toggleMute() },
                    onToggleSpeaker = { viewModel.toggleSpeaker() },
                    onSwitchToAudioOnly = { viewModel.switchToAudioOnly() },
                    onHangup = { viewModel.hangupCall() }
                )
            }

            CallLifecycleState.IDLE,
            CallLifecycleState.ENDED -> Unit
        }
    }
}

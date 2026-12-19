package com.example.pearchat.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.pearchat.ui.components.WebRtcVideoRenderer
import com.example.pearchat.ui.theme.CallDarkBackdrop
import com.example.pearchat.ui.theme.CallDarkSurface
import com.example.pearchat.ui.theme.PearCallRed
import com.example.pearchat.ui.theme.PearDarkGreen
import com.example.pearchat.ui.theme.PearWarningAmber
import com.example.pearchat.ui.theme.PearWarningBg
import com.example.pearchat.webrtc.CallLifecycleState
import com.example.pearchat.webrtc.CallSessionState
import com.example.pearchat.webrtc.MediaMode
import kotlinx.coroutines.delay
import org.webrtc.EglBase
import org.webrtc.VideoTrack
import java.util.Locale

@Composable
fun ActiveCallScreen(
    contactName: String,
    callState: CallSessionState,
    startedWithVideo: Boolean,
    isSpeakerOn: Boolean,
    localVideoTrack: VideoTrack?,
    remoteVideoTrack: VideoTrack?,
    eglBaseContext: EglBase.Context,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onSwitchToAudioOnly: () -> Unit,
    onHangup: () -> Unit
) {
    // Yanlışlıkla geri tuşuna basıp görüşmeyi kesmeyi engelle (Bitir butonu açıkça kullanılır)
    BackHandler(enabled = true) {}

    var elapsedSeconds by remember(callState.callId) { mutableIntStateOf(0) }
    LaunchedEffect(callState.lifecycle, callState.callId) {
        if (callState.lifecycle == CallLifecycleState.ACTIVE) {
            while (true) {
                delay(1_000)
                elapsedSeconds += 1
            }
        }
    }

    val isAnyAudioOnly =
        callState.mediaMode == MediaMode.AUDIO_ONLY || callState.remoteMediaMode == MediaMode.AUDIO_ONLY
    val showRemoteVideo =
        !isAnyAudioOnly && remoteVideoTrack != null
    val showLocalPip =
        callState.mediaMode == MediaMode.VIDEO && !isAnyAudioOnly && localVideoTrack != null

    val statusSubtitle = when (callState.lifecycle) {
        CallLifecycleState.OUTGOING_RINGING -> "Çalıyor..."
        CallLifecycleState.CONNECTING -> "Bağlanıyor..."
        CallLifecycleState.ACTIVE -> String.format(Locale.US, "%02d:%02d", elapsedSeconds / 60, elapsedSeconds % 60)
        else -> "Görüşme hazırlanıyor..."
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(PearDarkGreen.copy(alpha = 0.85f), CallDarkBackdrop)
                )
            )
    ) {
        // 1. Tam ekran uzak video veya ses modu arayuzu
        if (showRemoteVideo) {
            WebRtcVideoRenderer(
                videoTrack = remoteVideoTrack,
                eglBaseContext = eglBaseContext,
                isMirror = false,
                isOverlay = false,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(124.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = contactName.take(1).uppercase(Locale.getDefault()),
                        fontSize = 48.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }

                Spacer(Modifier.height(18.dp))

                Text(
                    text = contactName,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )

                Spacer(Modifier.height(6.dp))

                Text(
                    text = statusSubtitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White.copy(alpha = 0.86f)
                )

                if (startedWithVideo && isAnyAudioOnly) {
                    Spacer(Modifier.height(16.dp))
                    Surface(
                        color = PearWarningBg,
                        shape = RoundedCornerShape(50),
                        modifier = Modifier.testTag("audio_only_downgrade_banner")
                    ) {
                        Text(
                            text = "Zayıf Bağlantı — Ses Modunda",
                            color = PearWarningAmber,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                } else if (!isAnyAudioOnly && remoteVideoTrack == null) {
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = "Karşı tarafın görüntüsü bekleniyor...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.72f)
                    )
                }
            }
        }

        // 2. Ust durum basligi ve ag adaptasyonu bildirimi
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent)
                    )
                )
                .statusBarsPadding()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (showRemoteVideo) {
                Text(
                    text = contactName,
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White
                )
                Text(
                    text = statusSubtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.88f)
                )
            }

            if (callState.isMediaEncrypted) {
                Surface(
                    color = Color.White.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.testTag("call_e2ee_badge")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = "Uçtan uca şifreli",
                            tint = Color.White.copy(alpha = 0.92f),
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "Uçtan uca şifreli",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.92f)
                        )
                    }
                }
            }

            val isQualityReduced = !isAnyAudioOnly &&
                (callState.qualityTier == com.example.pearchat.webrtc.VideoQualityTier.MEDIUM ||
                    callState.qualityTier == com.example.pearchat.webrtc.VideoQualityTier.LOW)
            if (isQualityReduced) {
                Surface(
                    color = PearWarningBg,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.testTag("quality_reduced_banner")
                ) {
                    Text(
                        text = "Bağlantı zayıf, görüntü kalitesi düşürüldü",
                        color = PearWarningAmber,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
        }

        // 3. Kendi kamera onizlememiz (PiP) - sadece video aktifken baglanir
        if (showLocalPip) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 14.dp, end = 16.dp)
                    .size(width = 112.dp, height = 156.dp)
                    .border(2.dp, Color.White.copy(alpha = 0.65f), RoundedCornerShape(18.dp))
                    .clip(RoundedCornerShape(18.dp))
            ) {
                WebRtcVideoRenderer(
                    videoTrack = localVideoTrack,
                    eglBaseContext = eglBaseContext,
                    isMirror = true,
                    isOverlay = true,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // 4. Alt kontrol paneli (Buyuk, net Turkce etiketli dugmeler)
        Surface(
            color = CallDarkSurface.copy(alpha = 0.92f),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 18.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Top
            ) {
                CallControlButton(
                    icon = if (callState.isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                    label = if (callState.isMuted) "Sesi Aç" else "Mikrofon",
                    containerColor = if (callState.isMuted) Color.White else Color.White.copy(alpha = 0.16f),
                    iconTint = if (callState.isMuted) CallDarkBackdrop else Color.White,
                    testTag = "call_mute_button",
                    onClick = onToggleMute
                )

                CallControlButton(
                    icon = if (isSpeakerOn) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                    label = if (isSpeakerOn) "Hoparlör" else "Kulaklık",
                    containerColor = if (isSpeakerOn) Color.White else Color.White.copy(alpha = 0.16f),
                    iconTint = if (isSpeakerOn) CallDarkBackdrop else Color.White,
                    testTag = "call_speaker_button",
                    onClick = onToggleSpeaker
                )

                if (callState.mediaMode == MediaMode.VIDEO) {
                    CallControlButton(
                        icon = Icons.Default.VideocamOff,
                        label = "Sadece Ses",
                        containerColor = Color.White.copy(alpha = 0.16f),
                        iconTint = Color.White,
                        testTag = "call_audio_only_button",
                        onClick = onSwitchToAudioOnly
                    )
                }

                CallControlButton(
                    icon = Icons.Default.CallEnd,
                    label = "Bitir",
                    containerColor = PearCallRed,
                    iconTint = Color.White,
                    testTag = "call_hangup_button",
                    onClick = onHangup
                )
            }
        }
    }
}

@Composable
private fun CallControlButton(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    iconTint: Color,
    testTag: String,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = containerColor,
            modifier = Modifier
                .size(62.dp)
                .testTag(testTag)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = iconTint,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
        Text(
            text = label,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

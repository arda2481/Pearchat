package com.example.pearchat.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.pearchat.model.ConnectionHealth
import com.example.pearchat.model.PearContact
import com.example.pearchat.ui.theme.PearAudioBlue
import com.example.pearchat.ui.theme.PearBackgroundLight
import com.example.pearchat.ui.theme.PearDarkGreen
import com.example.pearchat.ui.theme.PearSurfaceLight
import com.example.pearchat.ui.theme.PearSurfaceVariantLight
import com.example.pearchat.ui.theme.PearTextPrimary
import com.example.pearchat.ui.theme.PearTextSecondary
import com.example.pearchat.ui.theme.PearVibrantGreen
import com.example.pearchat.ui.theme.PearWarningAmber
import com.example.pearchat.ui.theme.PearWarningBg
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HomeScreen(
    displayName: String,
    contacts: List<PearContact>,
    connectionHealth: ConnectionHealth,
    noticeMessage: String?,
    onAddPersonClick: () -> Unit,
    onReconnectClick: () -> Unit,
    onOpenChat: (PearContact) -> Unit,
    onStartVideoCall: (PearContact) -> Unit,
    onStartAudioCall: (PearContact) -> Unit
) {
    Scaffold(
        containerColor = PearBackgroundLight,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            HomeTopBar(
                displayName = displayName,
                connectionHealth = connectionHealth,
                onAddPersonClick = onAddPersonClick,
                onReconnectClick = onReconnectClick
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp)
            ) {
                if (!noticeMessage.isNullOrBlank()) {
                    Surface(
                        color = PearSurfaceVariantLight,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = noticeMessage,
                            color = PearDarkGreen,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                        )
                    }
                }

                if (contacts.isEmpty()) {
                    EmptyContactsState(
                        onAddPersonClick = onAddPersonClick,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp)
                    )
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(contacts, key = { it.publicKeyHex }) { contact ->
                            ContactBigCard(
                                contact = contact,
                                onOpenChat = { onOpenChat(contact) },
                                onStartVideoCall = { onStartVideoCall(contact) },
                                onStartAudioCall = { onStartAudioCall(contact) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeTopBar(
    displayName: String,
    connectionHealth: ConnectionHealth,
    onAddPersonClick: () -> Unit,
    onReconnectClick: () -> Unit
) {
    Surface(
        color = PearDarkGreen,
        shadowElevation = 4.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "PearChat",
                        style = MaterialTheme.typography.titleLarge,
                        color = Color.White
                    )
                    if (displayName.isNotBlank()) {
                        Text(
                            text = "Merhaba, $displayName",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White.copy(alpha = 0.88f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Button(
                    onClick = onAddPersonClick,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = PearDarkGreen
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("add_person_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.PersonAdd,
                        contentDescription = "Kişi Ekle",
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Kişi Ekle", fontWeight = FontWeight.Bold)
                }
            }

            ConnectionStatusPill(
                health = connectionHealth,
                onClick = if (connectionHealth == ConnectionHealth.DISCONNECTED_ERROR) onReconnectClick else null
            )
        }
    }
}

@Composable
fun ConnectionStatusPill(
    health: ConnectionHealth,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    val (label, dotColor, containerColor, textColor) = when (health) {
        ConnectionHealth.CONNECTED -> Quad(
            "Bağlı",
            Color(0xFF4ADE80),
            Color.White.copy(alpha = 0.14f),
            Color.White
        )
        ConnectionHealth.CONNECTING -> Quad(
            "Bağlanıyor...",
            Color(0xFFFACC15),
            Color.White.copy(alpha = 0.14f),
            Color.White
        )
        ConnectionHealth.POOR_AUDIO_ONLY -> Quad(
            "Zayıf Bağlantı — Ses Modunda",
            PearWarningAmber,
            PearWarningBg,
            PearWarningAmber
        )
        ConnectionHealth.DISCONNECTED_ERROR -> Quad(
            "Bağlantı Kesildi — Yenilemek İçin Dokunun",
            PearWarningAmber,
            PearWarningBg,
            PearWarningAmber
        )
    }

    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor,
        modifier = modifier.let { base ->
            if (onClick != null) {
                base
                    .clip(RoundedCornerShape(50))
                    .clickable(onClick = onClick)
                    .testTag("reconnect_status_pill")
            } else {
                base
            }
        }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = textColor,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@Composable
private fun EmptyContactsState(
    onAddPersonClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(92.dp)
                .clip(CircleShape)
                .background(PearSurfaceVariantLight),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.PersonAdd,
                contentDescription = null,
                tint = PearDarkGreen,
                modifier = Modifier.size(44.dp)
            )
        }

        Spacer(Modifier.height(20.dp))

        Text(
            text = "Henüz Ekli Kişi Yok",
            style = MaterialTheme.typography.headlineMedium,
            color = PearTextPrimary,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(10.dp))

        Text(
            text = "Ailenizden birini eklemek için tek seferlik davet kodu oluşturun ya da size gönderilen kodu girin.",
            style = MaterialTheme.typography.bodyLarge,
            color = PearTextSecondary,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(24.dp))

        Button(
            onClick = onAddPersonClick,
            shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.buttonColors(containerColor = PearDarkGreen),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 320.dp)
                .height(56.dp)
                .testTag("empty_add_person_button")
        ) {
            Icon(Icons.Default.PersonAdd, contentDescription = null)
            Spacer(Modifier.width(10.dp))
            Text("İlk Kişiyi Ekle", fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun ContactBigCard(
    contact: PearContact,
    onOpenChat: () -> Unit,
    onStartVideoCall: () -> Unit,
    onStartAudioCall: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = PearSurfaceLight),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("contact_card_${contact.displayName}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(onClick = onOpenChat)
                    .padding(4.dp)
                    .testTag("open_chat_${contact.displayName}"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(58.dp)
                        .clip(CircleShape)
                        .background(PearSurfaceVariantLight),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = contact.displayName.take(1).uppercase(Locale.getDefault()),
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = PearDarkGreen
                    )
                }

                Spacer(Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = contact.displayName,
                            style = MaterialTheme.typography.titleLarge,
                            color = PearTextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (contact.lastMessageTime > 0L) {
                            Text(
                                text = formatShortTime(contact.lastMessageTime),
                                style = MaterialTheme.typography.labelSmall,
                                color = PearTextSecondary
                            )
                        }
                    }

                    Spacer(Modifier.height(4.dp))

                    Text(
                        text = contact.lastMessage.ifBlank {
                            if (contact.isOnline) "Çevrimiçi — Mesaj yazmak için dokunun" else "Çevrimdışı"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = PearTextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.width(8.dp))

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Chat,
                    contentDescription = "Sohbeti Aç",
                    tint = PearDarkGreen,
                    modifier = Modifier.size(26.dp)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onStartVideoCall,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PearVibrantGreen,
                        contentColor = Color.White
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .testTag("video_call_button_${contact.displayName}")
                ) {
                    Icon(
                        imageVector = Icons.Default.Videocam,
                        contentDescription = "Görüntülü Ara",
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Görüntülü Ara",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        maxLines = 1
                    )
                }

                Button(
                    onClick = onStartAudioCall,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PearAudioBlue,
                        contentColor = Color.White
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .testTag("audio_call_button_${contact.displayName}")
                ) {
                    Icon(
                        imageVector = Icons.Default.Call,
                        contentDescription = "Sesli Ara",
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Sesli Ara",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

private fun formatShortTime(timestamp: Long): String {
    return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestamp))
}

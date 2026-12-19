package com.example.pearchat.model

import java.util.UUID

data class PearContact(
    val publicKeyHex: String,
    val displayName: String,
    val isOnline: Boolean = true,
    val isE2eeReady: Boolean = true,
    val lastMessage: String = "",
    val lastMessageTime: Long = 0L
)

data class PearMessage(
    val id: String = UUID.randomUUID().toString(),
    val peerPublicKeyHex: String,
    val text: String,
    val isOutgoing: Boolean,
    val isUnreadable: Boolean = false,
    val timestamp: Long = System.currentTimeMillis()
)

enum class ConnectionHealth {
    CONNECTED,
    CONNECTING,
    POOR_AUDIO_ONLY,
    DISCONNECTED_ERROR
}

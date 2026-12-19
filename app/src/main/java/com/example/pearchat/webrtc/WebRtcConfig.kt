package com.example.pearchat.webrtc

import org.webrtc.PeerConnection

/**
 * WebRTC ICE (STUN + opsiyonel TURN), codec kalitesi ve agresif ag adaptasyonu yapilandirmasi.
 */
enum class VideoQualityTier {
    HIGH,
    MEDIUM,
    LOW,
    AUDIO_ONLY
}

data class TurnServerConfig(
    val urls: List<String>,
    val username: String = "",
    val credential: String = ""
)

data class MediaSecurityConfig(
    val enforceDtlsSrtp: Boolean = true,
    val requireDtlsFingerprint: Boolean = true
)

data class AudioQualityConfig(
    val echoCancellation: Boolean = true,
    val noiseSuppression: Boolean = true,
    val autoGainControl: Boolean = true,
    val highpassFilter: Boolean = true,
    val preferOpus: Boolean = true,
    val opusMinBitrateBps: Int = 24_000,
    val opusTargetBitrateBps: Int = 48_000,
    val opusMaxBitrateBps: Int = 64_000,
    val opusDegradedBitrateBps: Int = 32_000,
    val enableDtx: Boolean = true,
    val enableFec: Boolean = true,
    val cbr: Boolean = false
)

data class VideoQualityConfig(
    val preferredCodecs: List<String> = listOf("VP9", "H264", "VP8"),
    val captureWidth: Int = 960,
    val captureHeight: Int = 540,
    val captureFps: Int = 24,
    val enableSimulcast: Boolean = true,
    val vp9ScalabilityMode: String = "L2T2_KEY",
    val highMaxBitrateBps: Int = 1_100_000,
    val mediumMaxBitrateBps: Int = 480_000,
    val lowMaxBitrateBps: Int = 220_000
)

data class NetworkAdaptiveConfig(
    val statsPollIntervalMs: Long = 1_500L,
    val mildRttMs: Double = 240.0,
    val mildPacketLossRatio: Double = 0.03,
    val poorRttMs: Double = 360.0,
    val poorPacketLossRatio: Double = 0.06,
    val severeRttMs: Double = 500.0,
    val severePacketLossRatio: Double = 0.10,
    val consecutiveSamplesForStepDown: Int = 2,
    val consecutiveSevereSamplesForAudioOnly: Int = 3,
    val consecutiveHealthySamplesForStepUp: Int = 4,
    val minJitterBufferMs: Int = 40,
    val maxJitterBufferMs: Int = 220,
    val ringTimeoutMs: Long = 40_000L
)

object WebRtcConfig {
    val DEFAULT_STUN_SERVERS: List<String> = listOf(
        "stun:stun.l.google.com:19302",
        "stun:stun1.l.google.com:19302"
    )

    @Volatile
    var DEFAULT_TURN_SERVERS: List<TurnServerConfig> = emptyList()
        private set

    fun configureTurnServers(servers: List<TurnServerConfig>) {
        DEFAULT_TURN_SERVERS = servers.toList()
    }

    fun buildIceServers(
        stunServers: List<String> = DEFAULT_STUN_SERVERS,
        turnServers: List<TurnServerConfig> = DEFAULT_TURN_SERVERS
    ): List<PeerConnection.IceServer> {
        val servers = mutableListOf<PeerConnection.IceServer>()

        stunServers.forEach { stunUrl ->
            servers += PeerConnection.IceServer.builder(stunUrl)
                .createIceServer()
        }

        turnServers.forEach { turn ->
            if (turn.urls.isEmpty()) return@forEach
            val builder = PeerConnection.IceServer.builder(turn.urls)
            if (turn.username.isNotBlank()) {
                builder.setUsername(turn.username)
            }
            if (turn.credential.isNotBlank()) {
                builder.setPassword(turn.credential)
            }
            servers += builder.createIceServer()
        }

        return servers
    }
}

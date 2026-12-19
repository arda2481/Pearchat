package com.example.pearchat.webrtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets

enum class MediaMode(val wireValue: String) {
    VIDEO("video"),
    AUDIO_ONLY("audio-only");

    companion object {
        fun fromWire(value: String?): MediaMode =
            if (value == AUDIO_ONLY.wireValue) AUDIO_ONLY else VIDEO
    }
}

sealed interface SignalingEvent {
    data class CallOffer(
        val callId: String,
        val peerPublicKeyHex: String,
        val sdp: String,
        val videoEnabled: Boolean
    ) : SignalingEvent

    data class CallAnswer(
        val callId: String,
        val peerPublicKeyHex: String,
        val sdp: String,
        val videoEnabled: Boolean
    ) : SignalingEvent

    data class IceCandidateReceived(
        val callId: String,
        val peerPublicKeyHex: String,
        val candidate: String,
        val sdpMid: String,
        val sdpMLineIndex: Int
    ) : SignalingEvent

    data class CallHangup(
        val callId: String,
        val peerPublicKeyHex: String,
        val reason: String
    ) : SignalingEvent

    data class CallReject(
        val callId: String,
        val peerPublicKeyHex: String,
        val reason: String
    ) : SignalingEvent

    data class MediaModeChanged(
        val callId: String,
        val peerPublicKeyHex: String,
        val mode: MediaMode
    ) : SignalingEvent

    data class CallTimeout(
        val callId: String,
        val peerPublicKeyHex: String
    ) : SignalingEvent
}

/**
 * Bare Worklet (Hyperswarm/Protomux) ile Android WebRTC katmani arasindaki soyut sinyal koprusu.
 */
interface SignalingTransport {
    val events: Flow<SignalingEvent>

    suspend fun sendCallOffer(peerPublicKeyHex: String, callId: String, sdp: String, videoEnabled: Boolean)
    suspend fun sendCallAnswer(peerPublicKeyHex: String, callId: String, sdp: String, videoEnabled: Boolean)
    suspend fun sendIceCandidate(peerPublicKeyHex: String, callId: String, candidate: String, sdpMid: String, sdpMLineIndex: Int)
    suspend fun sendCallHangup(peerPublicKeyHex: String, callId: String, reason: String = "ended")
    suspend fun sendCallReject(peerPublicKeyHex: String, callId: String, reason: String = "declined")
    suspend fun sendMediaMode(peerPublicKeyHex: String, callId: String, mode: MediaMode)
}

/**
 * BareKit IPC akislari (InputStream/OutputStream) uzerinden `bare-worklet/src/worklet/rpc.js`
 * ile birebir NDJSON protokoluyle konusan somut transport implementasyonu.
 */
class BareIpcSignalingTransport(
    ipcInput: InputStream?,
    @Volatile private var ipcOutput: OutputStream?,
    scope: CoroutineScope
) : SignalingTransport {

    constructor(scope: CoroutineScope) : this(ipcInput = null, ipcOutput = null, scope = scope)

    private val _events = MutableSharedFlow<SignalingEvent>(extraBufferCapacity = 64)
    override val events: Flow<SignalingEvent> = _events.asSharedFlow()

    private var requestCounter = 0L

    init {
        if (ipcInput != null) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val reader = BufferedReader(InputStreamReader(ipcInput, StandardCharsets.UTF_8))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        parseIncomingLine(line)
                    }
                }
            }
        }
    }

    fun attachOutput(output: OutputStream?) {
        ipcOutput = output
    }

    suspend fun dispatchEventFrame(eventName: String, data: JSONObject) {
        val callId = data.optString("callId")
        val peerHex = data.optString("peerPublicKeyHex")

        val mapped: SignalingEvent? = when (eventName) {
            "CALL_OFFER" -> SignalingEvent.CallOffer(
                callId = callId,
                peerPublicKeyHex = peerHex,
                sdp = data.optString("sdp"),
                videoEnabled = data.optBoolean("videoEnabled", true)
            )
            "CALL_ANSWER" -> SignalingEvent.CallAnswer(
                callId = callId,
                peerPublicKeyHex = peerHex,
                sdp = data.optString("sdp"),
                videoEnabled = data.optBoolean("videoEnabled", true)
            )
            "ICE_CANDIDATE" -> SignalingEvent.IceCandidateReceived(
                callId = callId,
                peerPublicKeyHex = peerHex,
                candidate = data.optString("candidate"),
                sdpMid = data.optString("sdpMid"),
                sdpMLineIndex = data.optInt("sdpMLineIndex", 0)
            )
            "CALL_HANGUP" -> SignalingEvent.CallHangup(
                callId = callId,
                peerPublicKeyHex = peerHex,
                reason = data.optString("reason", "ended")
            )
            "CALL_REJECT" -> SignalingEvent.CallReject(
                callId = callId,
                peerPublicKeyHex = peerHex,
                reason = data.optString("reason", "declined")
            )
            "MEDIA_MODE" -> SignalingEvent.MediaModeChanged(
                callId = callId,
                peerPublicKeyHex = peerHex,
                mode = MediaMode.fromWire(data.optString("mode"))
            )
            "CALL_TIMEOUT" -> SignalingEvent.CallTimeout(
                callId = callId,
                peerPublicKeyHex = peerHex
            )
            else -> null
        }

        if (mapped != null) {
            _events.emit(mapped)
        }
    }

    private suspend fun parseIncomingLine(line: String) {
        val json = runCatching { JSONObject(line) }.getOrNull() ?: return
        if (json.optString("type") != "EVENT") return

        val eventName = json.optString("event")
        val data = json.optJSONObject("data") ?: return
        dispatchEventFrame(eventName, data)
    }

    private fun writeRpc(method: String, params: JSONObject) {
        val out = ipcOutput ?: return
        val id = synchronized(this) { ++requestCounter }
        val frame = JSONObject().apply {
            put("id", id)
            put("method", method)
            put("params", params)
        }
        val bytes = (frame.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
        runCatching {
            synchronized(out) {
                out.write(bytes)
                out.flush()
            }
        }
    }

    override suspend fun sendCallOffer(peerPublicKeyHex: String, callId: String, sdp: String, videoEnabled: Boolean) {
        writeRpc("callOffer", JSONObject().apply {
            put("peerPublicKeyHex", peerPublicKeyHex)
            put("callId", callId)
            put("sdp", sdp)
            put("videoEnabled", videoEnabled)
        })
    }

    override suspend fun sendCallAnswer(peerPublicKeyHex: String, callId: String, sdp: String, videoEnabled: Boolean) {
        writeRpc("callAnswer", JSONObject().apply {
            put("peerPublicKeyHex", peerPublicKeyHex)
            put("callId", callId)
            put("sdp", sdp)
            put("videoEnabled", videoEnabled)
        })
    }

    override suspend fun sendIceCandidate(peerPublicKeyHex: String, callId: String, candidate: String, sdpMid: String, sdpMLineIndex: Int) {
        writeRpc("sendIceCandidate", JSONObject().apply {
            put("peerPublicKeyHex", peerPublicKeyHex)
            put("callId", callId)
            put("candidate", candidate)
            put("sdpMid", sdpMid)
            put("sdpMLineIndex", sdpMLineIndex)
        })
    }

    override suspend fun sendCallHangup(peerPublicKeyHex: String, callId: String, reason: String) {
        writeRpc("callHangup", JSONObject().apply {
            put("peerPublicKeyHex", peerPublicKeyHex)
            put("callId", callId)
            put("reason", reason)
        })
    }

    override suspend fun sendCallReject(peerPublicKeyHex: String, callId: String, reason: String) {
        writeRpc("callReject", JSONObject().apply {
            put("peerPublicKeyHex", peerPublicKeyHex)
            put("callId", callId)
            put("reason", reason)
        })
    }

    override suspend fun sendMediaMode(peerPublicKeyHex: String, callId: String, mode: MediaMode) {
        writeRpc("setMediaMode", JSONObject().apply {
            put("peerPublicKeyHex", peerPublicKeyHex)
            put("callId", callId)
            put("mode", mode.wireValue)
        })
    }
}

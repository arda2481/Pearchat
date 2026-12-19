package com.example.pearchat.data

import android.content.Context
import android.content.SharedPreferences
import com.example.pearchat.model.ConnectionHealth
import com.example.pearchat.model.PearContact
import com.example.pearchat.model.PearMessage
import com.example.pearchat.webrtc.BareIpcSignalingTransport
import com.example.pearchat.webrtc.SignalingTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class WorkletSnapshot(
    val displayName: String = "",
    val contacts: List<PearContact> = emptyList(),
    val messagesByPeer: Map<String, List<PearMessage>> = emptyMap(),
    val activeInviteCode: String? = null,
    val connectionHealth: ConnectionHealth = ConnectionHealth.CONNECTED,
    val isNativeWorkletAttached: Boolean = false,
    val statusBannerMessage: String? = null
)

/**
 * Bare Worklet (Hyperswarm + Corestore) RPC & WebRTC Sinyal Koprusu.
 * - Tek bir NDJSON okuyucu uzerinden hem P2P mesaj/eslesme RPC yanıtlarini hem de
 *   WebRTC sinyallesme olaylarini (CALL_OFFER, CALL_ANSWER, ICE_CANDIDATE, vb.) dagitir.
 * - Calisma sirasinda olusan IPC, JSON veya Hyperswarm hatalarini yakalayip kullaniciya
 *   sade Turkce durum mesaji gosterir; uygulamayi asla cokertmez.
 */
class PearWorkletBridge(
    context: Context,
    private val scope: CoroutineScope
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _snapshot = MutableStateFlow(loadInitialSnapshot())
    val snapshot: StateFlow<WorkletSnapshot> = _snapshot.asStateFlow()

    private val ipcSignalingTransport = BareIpcSignalingTransport(scope)
    val signalingTransport: SignalingTransport get() = ipcSignalingTransport

    private val pendingRpcCalls = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private var ipcReaderJob: Job? = null
    @Volatile
    private var ipcInput: InputStream? = null
    @Volatile
    private var ipcOutput: OutputStream? = null
    private var inviteExpiryJob: Job? = null
    private var rpcIdCounter = 0L

    /**
     * BareKit Worklet baslatildiginda native IPC akislarini baglar.
     */
    fun attachBareIpc(input: InputStream, output: OutputStream) {
        detachStreamsOnly()
        ipcInput = input
        ipcOutput = output
        ipcSignalingTransport.attachOutput(output)

        _snapshot.update {
            it.copy(
                isNativeWorkletAttached = true,
                connectionHealth = ConnectionHealth.CONNECTING,
                statusBannerMessage = null
            )
        }

        ipcReaderJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
                while (isActive) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    handleIncomingNdjsonLine(line)
                }
            }.onFailure {
                if (isActive) {
                    reportWorkletIssue("P2P bağlantısı kesildi. Yeniden bağlanabilirsiniz.")
                }
            }
            if (isActive) {
                ipcSignalingTransport.attachOutput(null)
                _snapshot.update {
                    it.copy(
                        isNativeWorkletAttached = false,
                        connectionHealth = ConnectionHealth.DISCONNECTED_ERROR
                    )
                }
            }
        }

        scope.launch {
            syncStateFromWorklet()
            val savedName = _snapshot.value.displayName
            if (savedName.isNotBlank()) {
                callRpc("setProfile", JSONObject().apply { put("displayName", savedName) })
            }
        }
    }

    fun markLocalFallbackMode() {
        _snapshot.update {
            it.copy(
                isNativeWorkletAttached = false,
                connectionHealth = ConnectionHealth.CONNECTED,
                statusBannerMessage = null
            )
        }
    }

    fun reportWorkletIssue(friendlyMessage: String) {
        _snapshot.update {
            it.copy(
                connectionHealth = ConnectionHealth.DISCONNECTED_ERROR,
                statusBannerMessage = friendlyMessage
            )
        }
    }

    suspend fun syncStateFromWorklet() {
        if (!_snapshot.value.isNativeWorkletAttached) return
        val result = callRpc("getState", JSONObject()) ?: return
        val profileObj = result.optJSONObject("profile")
        val remoteName = profileObj?.optString("displayName").orEmpty().trim()
        val contactsArr = result.optJSONArray("contacts")
        val onlineArr = result.optJSONArray("onlinePeers")
        val onlineSet = buildSet {
            if (onlineArr != null) {
                for (i in 0 until onlineArr.length()) {
                    add(onlineArr.optString(i))
                }
            }
        }

        if (contactsArr != null) {
            val remoteContacts = buildList {
                for (i in 0 until contactsArr.length()) {
                    val c = contactsArr.optJSONObject(i) ?: continue
                    val pubKey = c.optString("publicKeyHex")
                    val name = c.optString("displayName").ifBlank { "Aile Üyesi" }
                    if (pubKey.isNotBlank()) {
                        add(
                            PearContact(
                                publicKeyHex = pubKey,
                                displayName = name,
                                isOnline = onlineSet.contains(pubKey),
                                isE2eeReady = c.optBoolean("e2eeReady", true),
                                lastMessage = "",
                                lastMessageTime = c.optLong("pairedAt", 0L)
                            )
                        )
                    }
                }
            }

            _snapshot.update { current ->
                val mergedContacts = mergeContacts(current.contacts, remoteContacts)
                persistContacts(mergedContacts)
                val resolvedName = current.displayName.ifBlank { remoteName }
                if (resolvedName.isNotBlank()) {
                    prefs.edit().putString(KEY_DISPLAY_NAME, resolvedName).apply()
                }
                current.copy(
                    displayName = resolvedName,
                    contacts = mergedContacts,
                    connectionHealth = ConnectionHealth.CONNECTED,
                    statusBannerMessage = null
                )
            }
        } else {
            _snapshot.update {
                it.copy(connectionHealth = ConnectionHealth.CONNECTED, statusBannerMessage = null)
            }
        }
    }

    suspend fun sendShutdownAndDetach() {
        if (_snapshot.value.isNativeWorkletAttached) {
            withTimeoutOrNull(1_500) {
                callRpc("shutdown", JSONObject())
            }
        }
        detachStreamsOnly()
        _snapshot.update {
            it.copy(isNativeWorkletAttached = false)
        }
    }

    private fun detachStreamsOnly() {
        ipcReaderJob?.cancel()
        ipcReaderJob = null
        ipcSignalingTransport.attachOutput(null)
        pendingRpcCalls.values.forEach { it.cancel() }
        pendingRpcCalls.clear()
        runCatching { ipcInput?.close() }
        runCatching { ipcOutput?.close() }
        ipcInput = null
        ipcOutput = null
    }

    fun setDisplayName(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        prefs.edit().putString(KEY_DISPLAY_NAME, clean).apply()
        _snapshot.update { it.copy(displayName = clean) }
        if (_snapshot.value.isNativeWorkletAttached) {
            scope.launch {
                callRpc("setProfile", JSONObject().apply { put("displayName", clean) })
            }
        }
    }

    suspend fun createInvite(): Result<String> {
        if (_snapshot.value.isNativeWorkletAttached) {
            val rpcRes = callRpc("createInvite", JSONObject())
            val remoteCode = rpcRes?.optString("code").orEmpty()
            if (remoteCode.isNotBlank()) {
                scheduleInviteExpiry(remoteCode)
                return Result.success(remoteCode)
            }
            return Result.failure(
                IllegalStateException("Davet kodu şu an oluşturulamadı. Lütfen tekrar deneyin.")
            )
        }

        val code = generateEightCharCode()
        scheduleInviteExpiry(code)
        return Result.success(code)
    }

    private fun scheduleInviteExpiry(code: String) {
        _snapshot.update { it.copy(activeInviteCode = code) }
        inviteExpiryJob?.cancel()
        inviteExpiryJob = scope.launch {
            delay(INVITE_TTL_MS)
            _snapshot.update { state ->
                if (state.activeInviteCode == code) state.copy(activeInviteCode = null) else state
            }
        }
    }

    fun cancelInvite() {
        inviteExpiryJob?.cancel()
        inviteExpiryJob = null
        _snapshot.update { it.copy(activeInviteCode = null) }
        if (_snapshot.value.isNativeWorkletAttached) {
            scope.launch { callRpc("cancelInvite", JSONObject()) }
        }
    }

    suspend fun acceptInvite(rawCode: String, optionalContactName: String = ""): Result<PearContact> {
        val normalized = normalizeCode(rawCode)
        if (normalized.length != 8) {
            return Result.failure(IllegalArgumentException("Lütfen 8 haneli davet kodunu eksiksiz girin."))
        }
        val formatted = "${normalized.substring(0, 4)}-${normalized.substring(4, 8)}"

        if (_snapshot.value.isNativeWorkletAttached) {
            val rpcRes = callRpc(
                method = "acceptInvite",
                params = JSONObject().apply { put("code", formatted) },
                timeoutMs = 20_000
            )
            if (rpcRes == null || rpcRes.has("__rpc_error__")) {
                return Result.failure(
                    IllegalStateException("Bu davet koduna ulaşılamadı. Karşı tarafın ekranı açık mı kontrol edin.")
                )
            }
        }

        val derivedPeerKey = sha256Hex("pearchat-invite-$normalized")
        val existing = _snapshot.value.contacts.firstOrNull { it.publicKeyHex == derivedPeerKey }
        if (existing != null) {
            return Result.success(existing)
        }

        val resolvedName = optionalContactName.trim().ifEmpty {
            "Aile Üyesi (${normalized.takeLast(4)})"
        }

        val contact = PearContact(
            publicKeyHex = derivedPeerKey,
            displayName = resolvedName,
            isOnline = true,
            lastMessage = "Bağlantı kuruldu",
            lastMessageTime = System.currentTimeMillis()
        )

        _snapshot.update { current ->
            val updatedContacts = listOf(contact) + current.contacts
            persistContacts(updatedContacts)
            current.copy(contacts = updatedContacts)
        }
        return Result.success(contact)
    }

    fun sendMessage(peerPublicKeyHex: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        if (_snapshot.value.isNativeWorkletAttached) {
            scope.launch {
                val res = callRpc("sendMessage", JSONObject().apply {
                    put("peerPublicKeyHex", peerPublicKeyHex)
                    put("text", clean)
                })
                if (res == null || res.has("__rpc_error__")) {
                    val errMsg = res?.optString("__rpc_error__").orEmpty()
                    val friendly = if (errMsg.contains("anahtar", ignoreCase = true) ||
                        errMsg.contains("eşleş", ignoreCase = true)
                    ) {
                        "Bu kişiyle yeni eşleşme gerekiyor."
                    } else {
                        "Mesaj şu an gönderilemedi, bağlantı bekleniyor."
                    }
                    _snapshot.update { it.copy(statusBannerMessage = friendly) }
                }
            }
        }

        val msg = PearMessage(
            peerPublicKeyHex = peerPublicKeyHex,
            text = clean,
            isOutgoing = true,
            timestamp = System.currentTimeMillis()
        )
        appendMessageToState(msg)
    }

    fun updateConnectionHealth(health: ConnectionHealth) {
        _snapshot.update { it.copy(connectionHealth = health) }
    }

    private suspend fun handleIncomingNdjsonLine(line: String) {
        val json = runCatching { JSONObject(line) }.getOrNull() ?: return

        // 1. RPC Yaniti
        if (json.has("id") && !json.has("method")) {
            val id = json.optLong("id", -1L)
            val deferred = pendingRpcCalls.remove(id)
            if (deferred != null) {
                if (json.has("error")) {
                    deferred.complete(JSONObject().apply {
                        put("__rpc_error__", json.optString("error", "Bilinmeyen hata"))
                    })
                } else {
                    val resObj = json.optJSONObject("result") ?: JSONObject()
                    deferred.complete(resObj)
                }
            }
            return
        }

        // 2. Asenkron Worklet Olayi
        if (json.optString("type") != "EVENT") return
        val eventName = json.optString("event")
        val data = json.optJSONObject("data") ?: JSONObject()

        when (eventName) {
            "WORKLET_READY" -> {
                _snapshot.update {
                    it.copy(
                        isNativeWorkletAttached = true,
                        connectionHealth = ConnectionHealth.CONNECTED,
                        statusBannerMessage = null
                    )
                }
                scope.launch { syncStateFromWorklet() }
            }

            "PEER_PAIRED" -> {
                val pubKey = data.optString("peerPublicKeyHex").ifBlank { data.optString("publicKeyHex") }
                val name = data.optString("displayName").ifBlank { "Aile Üyesi" }
                if (pubKey.isNotBlank()) {
                    val contact = PearContact(
                        publicKeyHex = pubKey,
                        displayName = name,
                        isOnline = true,
                        isE2eeReady = data.optBoolean("e2eeReady", true),
                        lastMessage = "Uçtan uca şifreli sohbet hazır",
                        lastMessageTime = data.optLong("pairedAt", System.currentTimeMillis())
                    )
                    _snapshot.update { current ->
                        val merged = mergeContacts(current.contacts, listOf(contact))
                        persistContacts(merged)
                        current.copy(
                            contacts = merged,
                            activeInviteCode = null,
                            statusBannerMessage = "$name rehberinize eklendi"
                        )
                    }
                }
            }

            "MESSAGE_RECEIVED" -> {
                val peerKey = data.optString("peerPublicKeyHex").ifBlank { data.optString("senderPublicKeyHex") }
                val text = data.optString("text")
                val unreadable = data.optBoolean("unreadable", false) ||
                    data.optString("e2eeStatus") == "missing-key"
                if (peerKey.isNotBlank() && (text.isNotBlank() || unreadable)) {
                    val safeText = if (unreadable && text.isBlank()) {
                        "Bu eski mesajın anahtarı bu cihazda yok. Devam etmek için yeniden eşleşin."
                    } else {
                        text
                    }
                    val msg = PearMessage(
                        id = data.optString("id", UUID.randomUUID().toString()),
                        peerPublicKeyHex = peerKey,
                        text = safeText,
                        isOutgoing = data.optBoolean("isOutgoing", false),
                        isUnreadable = unreadable,
                        timestamp = data.optLong("timestamp", System.currentTimeMillis())
                    )
                    appendMessageToState(msg)
                }
            }

            "PEER_STATUS_CHANGED" -> {
                val peerKey = data.optString("peerPublicKeyHex")
                val online = data.optBoolean("online", false)
                if (peerKey.isNotBlank()) {
                    _snapshot.update { current ->
                        val updated = current.contacts.map { c ->
                            if (c.publicKeyHex == peerKey) c.copy(isOnline = online) else c
                        }
                        current.copy(contacts = updated)
                    }
                }
            }

            "PAIRING_ERROR" -> {
                _snapshot.update {
                    it.copy(statusBannerMessage = "Davet kodu eşleştirilemedi. Lütfen kodu kontrol edin.")
                }
            }

            "FATAL_ERROR", "ERROR" -> {
                reportWorkletIssue("P2P bağlantısında geçici bir sorun oluştu. Yeniden bağlanabilirsiniz.")
            }

            "CALL_OFFER",
            "CALL_ANSWER",
            "ICE_CANDIDATE",
            "CALL_HANGUP",
            "CALL_REJECT",
            "MEDIA_MODE",
            "CALL_TIMEOUT" -> {
                ipcSignalingTransport.dispatchEventFrame(eventName, data)
            }
        }
    }

    private suspend fun callRpc(
        method: String,
        params: JSONObject,
        timeoutMs: Long = 10_000L
    ): JSONObject? {
        val out = ipcOutput ?: return null
        val id = synchronized(this) { ++rpcIdCounter }
        val deferred = CompletableDeferred<JSONObject>()
        pendingRpcCalls[id] = deferred

        val writeResult = runCatching {
            val frame = JSONObject().apply {
                put("id", id)
                put("method", method)
                put("params", params)
            }
            val bytes = (frame.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
            synchronized(out) {
                out.write(bytes)
                out.flush()
            }
        }

        if (writeResult.isFailure) {
            pendingRpcCalls.remove(id)
            reportWorkletIssue("P2P iletişim kanalına yazılamadı. Yeniden bağlanmayı deneyin.")
            return null
        }

        val response = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (response == null) {
            pendingRpcCalls.remove(id)
        }
        return response
    }

    private fun appendMessageToState(msg: PearMessage) {
        _snapshot.update { current ->
            val currentList = current.messagesByPeer[msg.peerPublicKeyHex].orEmpty()
            if (currentList.any { it.id == msg.id }) return@update current

            val updatedMap = current.messagesByPeer.toMutableMap().apply {
                put(msg.peerPublicKeyHex, currentList + msg)
            }
            val updatedContacts = current.contacts.map { contact ->
                if (contact.publicKeyHex == msg.peerPublicKeyHex) {
                    contact.copy(lastMessage = msg.text, lastMessageTime = msg.timestamp)
                } else {
                    contact
                }
            }.sortedByDescending { it.lastMessageTime }

            persistContacts(updatedContacts)
            persistMessages(updatedMap)
            current.copy(
                contacts = updatedContacts,
                messagesByPeer = updatedMap
            )
        }
    }

    private fun mergeContacts(
        local: List<PearContact>,
        incoming: List<PearContact>
    ): List<PearContact> {
        val byKey = LinkedHashMap<String, PearContact>()
        local.forEach { byKey[it.publicKeyHex] = it }
        incoming.forEach { remote ->
            val prev = byKey[remote.publicKeyHex]
            byKey[remote.publicKeyHex] = if (prev != null) {
                prev.copy(
                    displayName = remote.displayName.ifBlank { prev.displayName },
                    isOnline = remote.isOnline,
                    lastMessage = prev.lastMessage.ifBlank { remote.lastMessage },
                    lastMessageTime = maxOf(prev.lastMessageTime, remote.lastMessageTime)
                )
            } else {
                remote
            }
        }
        return byKey.values.sortedByDescending { it.lastMessageTime }
    }

    private fun loadInitialSnapshot(): WorkletSnapshot {
        val displayName = prefs.getString(KEY_DISPLAY_NAME, "") ?: ""
        val contacts = loadContacts()
        val messages = loadMessages()
        return WorkletSnapshot(
            displayName = displayName,
            contacts = contacts,
            messagesByPeer = messages,
            connectionHealth = ConnectionHealth.CONNECTED
        )
    }

    private fun loadContacts(): List<PearContact> {
        val raw = prefs.getString(KEY_CONTACTS_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        PearContact(
                            publicKeyHex = obj.getString("publicKeyHex"),
                            displayName = obj.getString("displayName"),
                            isOnline = obj.optBoolean("isOnline", true),
                            isE2eeReady = obj.optBoolean("isE2eeReady", true),
                            lastMessage = obj.optString("lastMessage", ""),
                            lastMessageTime = obj.optLong("lastMessageTime", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistContacts(contacts: List<PearContact>) {
        val arr = JSONArray()
        contacts.forEach { contact ->
            arr.put(JSONObject().apply {
                put("publicKeyHex", contact.publicKeyHex)
                put("displayName", contact.displayName)
                put("isOnline", contact.isOnline)
                put("isE2eeReady", contact.isE2eeReady)
                put("lastMessage", contact.lastMessage)
                put("lastMessageTime", contact.lastMessageTime)
            })
        }
        prefs.edit().putString(KEY_CONTACTS_JSON, arr.toString()).apply()
    }

    private fun loadMessages(): Map<String, List<PearMessage>> {
        val raw = prefs.getString(KEY_MESSAGES_JSON, null) ?: return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val result = mutableMapOf<String, List<PearMessage>>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val peerKey = keys.next()
                val arr = root.getJSONArray(peerKey)
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        add(
                            PearMessage(
                                id = obj.optString("id", UUID.randomUUID().toString()),
                                peerPublicKeyHex = peerKey,
                                text = obj.getString("text"),
                                isOutgoing = obj.getBoolean("isOutgoing"),
                                isUnreadable = obj.optBoolean("isUnreadable", false),
                                timestamp = obj.optLong("timestamp", 0L)
                            )
                        )
                    }
                }
                result[peerKey] = list
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun persistMessages(map: Map<String, List<PearMessage>>) {
        val root = JSONObject()
        map.forEach { (peerKey, list) ->
            val arr = JSONArray()
            list.forEach { msg ->
                arr.put(JSONObject().apply {
                    put("id", msg.id)
                    put("text", msg.text)
                    put("isOutgoing", msg.isOutgoing)
                    put("isUnreadable", msg.isUnreadable)
                    put("timestamp", msg.timestamp)
                })
            }
            root.put(peerKey, arr)
        }
        prefs.edit().putString(KEY_MESSAGES_JSON, root.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "pearchat_local_corestore_v1"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_CONTACTS_JSON = "contacts_json"
        private const val KEY_MESSAGES_JSON = "messages_json"
        private const val INVITE_TTL_MS = 10 * 60 * 1000L
        private const val CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

        private val secureRandom = SecureRandom()

        fun normalizeCode(raw: String): String =
            raw.uppercase().filter { it.isLetterOrDigit() }

        private fun generateEightCharCode(): String {
            val chars = CharArray(8) {
                CODE_ALPHABET[secureRandom.nextInt(CODE_ALPHABET.length)]
            }
            val raw = String(chars)
            return "${raw.substring(0, 4)}-${raw.substring(4, 8)}"
        }

        private fun sha256Hex(input: String): String {
            val bytes = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(StandardCharsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

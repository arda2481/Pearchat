const { sealEnvelope, openEnvelope } = require('./e2ee')

const CALL_RING_TIMEOUT_MS = 40000 // 40 saniye icinde acilmayan cagriyi temizle

/**
 * Hyperswarm / Protomux uzerinden Uctan Uca Sifreli (XChaCha20-Poly1305) WebRTC arama sinyali yoneticisi.
 * - Yalnizca kayitli ve E2EE anahtari dogrulanmis kisilerden gelen sinyaller kabul edilir.
 * - Sahte/eslesmemis kaynaktan gelen veya MAC etiketi bozuk paketler sessizce reddedilir.
 * - Tekrar (replay) saldirilarina karsi sira numarasi (seq) kontrolu uygulanir.
 * - ICE/SDP sifreleme maliyeti mikrosaniye duzeyindedir ve arama gecikmesi yaratmaz.
 */
class SignalingManager {
  constructor({ storage, swarmManager, onSignalEvent }) {
    this.storage = storage
    this.swarmManager = swarmManager
    this.onSignalEvent = onSignalEvent
    this.seqCounter = 0
    this.activeCall = null // { callId, peerPublicKeyHex, state, timeoutHandle }
    this.lastRemoteSeq = new Map() // remotePublicKeyHex -> number
  }

  _nextSeq() {
    this.seqCounter += 1
    return this.seqCounter
  }

  _assertTrustedContact(peerPublicKeyHex) {
    if (!this.storage.isContact(peerPublicKeyHex)) {
      throw new Error('Yalnızca rehberinizdeki kayıtlı kişilerle arama yapılabilir.')
    }
    const keys = this.storage.getContactKeys(peerPublicKeyHex)
    if (!keys || !keys.signalKeyHex) {
      throw new Error('Bu kişiyle şifreli anahtar bulunamadı. Lütfen yeniden eşleşin.')
    }
    return keys
  }

  _buildSignalAad(signalType, senderKeyHex, receiverKeyHex, callId, seq) {
    return `pearchat:sig:v1:${signalType}:${senderKeyHex}:${receiverKeyHex}:${callId}:${seq}`
  }

  _sealSignal(peerPublicKeyHex, signalType, callId, innerPayload) {
    const keys = this._assertTrustedContact(peerPublicKeyHex)
    const myKeyHex = this.storage.getPublicProfile().publicKeyHex
    const seq = this._nextSeq()
    const aad = this._buildSignalAad(signalType, myKeyHex, peerPublicKeyHex, callId, seq)
    const sealed = sealEnvelope(keys.signalKeyHex, aad, {
      ...innerPayload,
      callId,
      seq,
      senderPublicKeyHex: myKeyHex,
      timestamp: Date.now()
    })
    return {
      v: sealed.v,
      alg: sealed.alg,
      callId,
      seq,
      senderPublicKeyHex: myKeyHex,
      nonceHex: sealed.nonceHex,
      ciphertextHex: sealed.ciphertextHex,
      tagHex: sealed.tagHex
    }
  }

  _verifyAndOpenSignal(remotePublicKeyHex, signalType, envelope) {
    if (!this.storage.isContact(remotePublicKeyHex)) {
      return { ok: false, reason: 'unpaired' }
    }
    const keys = this.storage.getContactKeys(remotePublicKeyHex)
    if (!keys || !keys.signalKeyHex) {
      return { ok: false, reason: 'missing-key' }
    }
    if (!envelope || !envelope.callId || typeof envelope.seq !== 'number') {
      return { ok: false, reason: 'malformed' }
    }
    if (envelope.senderPublicKeyHex !== remotePublicKeyHex) {
      return { ok: false, reason: 'sender-mismatch' }
    }

    const lastSeq = this.lastRemoteSeq.get(remotePublicKeyHex) || 0
    if (envelope.seq <= lastSeq) {
      return { ok: false, reason: 'replay-detected' }
    }

    const myKeyHex = this.storage.getPublicProfile().publicKeyHex
    const aad = this._buildSignalAad(
      signalType,
      remotePublicKeyHex,
      myKeyHex,
      envelope.callId,
      envelope.seq
    )
    const decrypted = openEnvelope(keys.signalKeyHex, aad, envelope)
    if (!decrypted || decrypted.senderPublicKeyHex !== remotePublicKeyHex) {
      return { ok: false, reason: 'auth-failed' }
    }

    this.lastRemoteSeq.set(remotePublicKeyHex, envelope.seq)
    return { ok: true, payload: decrypted }
  }

  _startRingTimeout(callId, peerPublicKeyHex) {
    this._clearRingTimeout()
    const timeoutHandle = setTimeout(() => {
      if (!this.activeCall || this.activeCall.callId !== callId) return
      this._clearActiveCall()
      try {
        const envelope = this._sealSignal(peerPublicKeyHex, 'call-hangup', callId, {
          reason: 'timeout'
        })
        this.swarmManager.sendCallSignal(peerPublicKeyHex, 'call-hangup', envelope)
      } catch {
        // Anahtar veya baglanti yoksa sessizce kapat
      }
      if (this.onSignalEvent) {
        this.onSignalEvent('CALL_TIMEOUT', {
          callId,
          peerPublicKeyHex,
          reason: 'timeout'
        })
      }
    }, CALL_RING_TIMEOUT_MS)

    if (this.activeCall && this.activeCall.callId === callId) {
      this.activeCall.timeoutHandle = timeoutHandle
    }
  }

  _clearRingTimeout() {
    if (this.activeCall && this.activeCall.timeoutHandle) {
      clearTimeout(this.activeCall.timeoutHandle)
      this.activeCall.timeoutHandle = null
    }
  }

  _clearActiveCall() {
    this._clearRingTimeout()
    this.activeCall = null
  }

  // --- Giden Sinyaller (UI -> Bare Worklet -> E2EE -> Hyperswarm) ---

  async sendCallOffer({ peerPublicKeyHex, callId, sdp, videoEnabled }) {
    this._assertTrustedContact(peerPublicKeyHex)
    if (this.activeCall && this.activeCall.callId !== callId) {
      throw new Error('Halihazırda aktif bir arama var.')
    }

    this.activeCall = {
      callId,
      peerPublicKeyHex,
      state: 'OUTGOING_RINGING',
      timeoutHandle: null
    }
    this._startRingTimeout(callId, peerPublicKeyHex)

    await this.swarmManager.ensureJoinedDmTopic(peerPublicKeyHex)
    const envelope = this._sealSignal(peerPublicKeyHex, 'call-offer', callId, {
      sdp,
      videoEnabled: Boolean(videoEnabled)
    })
    this.swarmManager.sendCallSignal(peerPublicKeyHex, 'call-offer', envelope)

    return { sent: true, callId }
  }

  async sendCallAnswer({ peerPublicKeyHex, callId, sdp, videoEnabled }) {
    this._assertTrustedContact(peerPublicKeyHex)
    if (this.activeCall && this.activeCall.callId === callId) {
      this._clearRingTimeout()
      this.activeCall.state = 'ACTIVE'
    }

    const envelope = this._sealSignal(peerPublicKeyHex, 'call-answer', callId, {
      sdp,
      videoEnabled: Boolean(videoEnabled)
    })
    this.swarmManager.sendCallSignal(peerPublicKeyHex, 'call-answer', envelope)

    return { sent: true, callId }
  }

  async sendIceCandidate({ peerPublicKeyHex, callId, candidate, sdpMid, sdpMLineIndex }) {
    const envelope = this._sealSignal(peerPublicKeyHex, 'ice-candidate', callId, {
      candidate,
      sdpMid: sdpMid || '',
      sdpMLineIndex: Number(sdpMLineIndex || 0)
    })
    this.swarmManager.sendCallSignal(peerPublicKeyHex, 'ice-candidate', envelope)
    return { sent: true }
  }

  async sendCallHangup({ peerPublicKeyHex, callId, reason = 'ended' }) {
    this._assertTrustedContact(peerPublicKeyHex)
    if (this.activeCall && this.activeCall.callId === callId) {
      this._clearActiveCall()
    }
    const envelope = this._sealSignal(peerPublicKeyHex, 'call-hangup', callId, { reason })
    this.swarmManager.sendCallSignal(peerPublicKeyHex, 'call-hangup', envelope)
    return { sent: true, callId }
  }

  async sendCallReject({ peerPublicKeyHex, callId, reason = 'declined' }) {
    this._assertTrustedContact(peerPublicKeyHex)
    if (this.activeCall && this.activeCall.callId === callId) {
      this._clearActiveCall()
    }
    const envelope = this._sealSignal(peerPublicKeyHex, 'call-reject', callId, { reason })
    this.swarmManager.sendCallSignal(peerPublicKeyHex, 'call-reject', envelope)
    return { sent: true, callId }
  }

  async sendMediaMode({ peerPublicKeyHex, callId, mode }) {
    const safeMode = mode === 'audio-only' ? 'audio-only' : 'video'
    const envelope = this._sealSignal(peerPublicKeyHex, 'media-mode', callId, { mode: safeMode })
    this.swarmManager.sendCallSignal(peerPublicKeyHex, 'media-mode', envelope)
    return { sent: true, mode: safeMode }
  }

  // --- Gelen Sinyaller (Hyperswarm -> E2EE Dogrulama -> UI) ---

  handleCallOffer(remotePublicKeyHex, rawEnvelope) {
    const verified = this._verifyAndOpenSignal(remotePublicKeyHex, 'call-offer', rawEnvelope)
    if (!verified.ok) {
      // Eslesmemis veya dogrulanamamis kaynaktan gelen daveti reddet
      return
    }
    const payload = verified.payload

    if (this.activeCall && this.activeCall.callId !== payload.callId) {
      try {
        const busyEnv = this._sealSignal(remotePublicKeyHex, 'call-reject', payload.callId, {
          reason: 'busy'
        })
        this.swarmManager.sendCallSignal(remotePublicKeyHex, 'call-reject', busyEnv)
      } catch {
        // Yoksay
      }
      return
    }

    this.activeCall = {
      callId: payload.callId,
      peerPublicKeyHex: remotePublicKeyHex,
      state: 'INCOMING_RINGING',
      timeoutHandle: null
    }
    this._startRingTimeout(payload.callId, remotePublicKeyHex)

    if (this.onSignalEvent) {
      this.onSignalEvent('CALL_OFFER', {
        peerPublicKeyHex: remotePublicKeyHex,
        ...payload
      })
    }
  }

  handleCallAnswer(remotePublicKeyHex, rawEnvelope) {
    const verified = this._verifyAndOpenSignal(remotePublicKeyHex, 'call-answer', rawEnvelope)
    if (!verified.ok) return
    const payload = verified.payload

    if (this.activeCall && this.activeCall.callId === payload.callId) {
      this._clearRingTimeout()
      this.activeCall.state = 'ACTIVE'
    }
    if (this.onSignalEvent) {
      this.onSignalEvent('CALL_ANSWER', {
        peerPublicKeyHex: remotePublicKeyHex,
        ...payload
      })
    }
  }

  handleIceCandidate(remotePublicKeyHex, rawEnvelope) {
    const verified = this._verifyAndOpenSignal(remotePublicKeyHex, 'ice-candidate', rawEnvelope)
    if (!verified.ok) return
    const payload = verified.payload

    if (this.onSignalEvent) {
      this.onSignalEvent('ICE_CANDIDATE', {
        peerPublicKeyHex: remotePublicKeyHex,
        ...payload
      })
    }
  }

  handleCallHangup(remotePublicKeyHex, rawEnvelope) {
    const verified = this._verifyAndOpenSignal(remotePublicKeyHex, 'call-hangup', rawEnvelope)
    if (!verified.ok) return
    const payload = verified.payload

    if (this.activeCall && this.activeCall.callId === payload.callId) {
      this._clearActiveCall()
    }
    if (this.onSignalEvent) {
      this.onSignalEvent('CALL_HANGUP', {
        peerPublicKeyHex: remotePublicKeyHex,
        ...payload
      })
    }
  }

  handleCallReject(remotePublicKeyHex, rawEnvelope) {
    const verified = this._verifyAndOpenSignal(remotePublicKeyHex, 'call-reject', rawEnvelope)
    if (!verified.ok) return
    const payload = verified.payload

    if (this.activeCall && this.activeCall.callId === payload.callId) {
      this._clearActiveCall()
    }
    if (this.onSignalEvent) {
      this.onSignalEvent('CALL_REJECT', {
        peerPublicKeyHex: remotePublicKeyHex,
        ...payload
      })
    }
  }

  handleMediaMode(remotePublicKeyHex, rawEnvelope) {
    const verified = this._verifyAndOpenSignal(remotePublicKeyHex, 'media-mode', rawEnvelope)
    if (!verified.ok) return
    const payload = verified.payload

    if (this.onSignalEvent) {
      this.onSignalEvent('MEDIA_MODE', {
        peerPublicKeyHex: remotePublicKeyHex,
        ...payload
      })
    }
  }

  dispose() {
    this._clearActiveCall()
    this.lastRemoteSeq.clear()
  }
}

module.exports = { SignalingManager, CALL_RING_TIMEOUT_MS }

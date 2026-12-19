const c = require('compact-encoding')

const PROTOCOL_NAME = 'pearchat/v1'
const MAX_SDP_CHUNK_SIZE = 16384 // 16 KB: Buyuk SDP veya sifreli zarf paketlerini guvenle parcalamak icin

/**
 * Hyperswarm'in Noise-sifreli akisi uzerinde calisan Protomux alt protokolu.
 * Faz 1 (eslesme + canli uyari) ve Faz 2/E2EE (sifreli WebRTC SDP/ICE/media-mode zarflari)
 * mesajlarini kayipsiz ve sirali sekilde tasir.
 */
function attachPeerChannel(mux, remotePublicKeyHex, handlers) {
  let pairHelloMsg = null
  let pairAckMsg = null
  let livePingMsg = null

  // Faz 2 WebRTC Sinyal Mesajlari (Uygulama katmaninda E2EE zarfli)
  let callOfferMsg = null
  let callAnswerMsg = null
  let iceCandidateMsg = null
  let callHangupMsg = null
  let callRejectMsg = null
  let mediaModeMsg = null

  // Buyuk SDP veya sifreli ciphertextHex paketleri icin parca birlestirme tamponu
  const sdpReassembly = new Map()

  const channel = mux.createChannel({
    protocol: PROTOCOL_NAME,
    onopen() {
      if (handlers.onOpen) handlers.onOpen(remotePublicKeyHex)
    },
    onclose() {
      sdpReassembly.clear()
      if (handlers.onClose) handlers.onClose(remotePublicKeyHex)
    }
  })

  if (!channel) return null

  function handleChunkedSignal(kind, payload, callback) {
    if (!callback || !payload) return
    const total = Number(payload.totalChunks || 1)
    if (total <= 1) {
      callback(remotePublicKeyHex, payload)
      return
    }

    const key = `${kind}:${payload.callId}:${payload.seq}`
    let entry = sdpReassembly.get(key)
    if (!entry) {
      entry = { parts: new Array(total), received: 0, total, field: payload.chunkField || 'sdp' }
      sdpReassembly.set(key, entry)
    }

    const idx = Number(payload.chunkIndex || 0)
    const fieldName = entry.field
    const chunkValue = fieldName === 'ciphertextHex' ? payload.ciphertextHex : payload.sdp
    if (idx >= 0 && idx < total && entry.parts[idx] === undefined) {
      entry.parts[idx] = String(chunkValue || '')
      entry.received += 1
    }

    if (entry.received === entry.total) {
      sdpReassembly.delete(key)
      const assembled = {
        ...payload,
        chunkIndex: undefined,
        totalChunks: undefined,
        chunkField: undefined
      }
      assembled[fieldName] = entry.parts.join('')
      callback(remotePublicKeyHex, assembled)
    }
  }

  function sendChunkedSignal(msgSlot, payload) {
    const fieldName = payload.ciphertextHex ? 'ciphertextHex' : 'sdp'
    const fullText = String(payload[fieldName] || '')
    if (fullText.length <= MAX_SDP_CHUNK_SIZE) {
      msgSlot.send({ ...payload, chunkIndex: 0, totalChunks: 1 })
      return
    }

    const totalChunks = Math.ceil(fullText.length / MAX_SDP_CHUNK_SIZE)
    for (let i = 0; i < totalChunks; i++) {
      const slice = fullText.slice(i * MAX_SDP_CHUNK_SIZE, (i + 1) * MAX_SDP_CHUNK_SIZE)
      const chunkPayload = {
        ...payload,
        chunkField: fieldName,
        chunkIndex: i,
        totalChunks
      }
      chunkPayload[fieldName] = slice
      msgSlot.send(chunkPayload)
    }
  }

  // Slot 0: Davet kodu dogrulamasi ve kimlik/X25519/Hypercore anahtari paylasimi
  pairHelloMsg = channel.addMessage({
    encoding: c.json,
    onmessage(payload) {
      if (handlers.onPairHello) {
        handlers.onPairHello(remotePublicKeyHex, payload, (ack) => pairAckMsg.send(ack))
      }
    }
  })

  // Slot 1: Eslesme onayi ve karsilikli anahtar donusu
  pairAckMsg = channel.addMessage({
    encoding: c.json,
    onmessage(payload) {
      if (handlers.onPairAck) {
        handlers.onPairAck(remotePublicKeyHex, payload)
      }
    }
  })

  // Slot 2: Anlik sifreli mesaj uyari sinyali
  livePingMsg = channel.addMessage({
    encoding: c.json,
    onmessage(payload) {
      if (handlers.onLivePing) {
        handlers.onLivePing(remotePublicKeyHex, payload)
      }
    }
  })

  // Slot 3: Sifreli WebRTC SDP Offer
  callOfferMsg = channel.addMessage({
    encoding: c.json,
    onmessage(payload) {
      handleChunkedSignal('call-offer', payload, handlers.onCallOffer)
    }
  })

  // Slot 4: Sifreli WebRTC SDP Answer
  callAnswerMsg = channel.addMessage({
    encoding: c.json,
    onmessage(payload) {
      handleChunkedSignal('call-answer', payload, handlers.onCallAnswer)
    }
  })

  // Slot 5: Sifreli WebRTC ICE Candidate
  iceCandidateMsg = channel.addMessage({
    encoding: c.json,
    onmessage(payload) {
      if (handlers.onIceCandidate) {
        handlers.onIceCandidate(remotePublicKeyHex, payload)
      }
    }
  })

  // Slot 6: Sifreli cagri sonlandirma / zaman asimi (call-hangup)
  callHangupMsg = channel.addMessage({
    encoding: c.json,
    onmessage(payload) {
      if (handlers.onCallHangup) {
        handlers.onCallHangup(remotePublicKeyHex, payload)
      }
    }
  })

  // Slot 7: Sifreli cagri reddetme / mesgul (call-reject)
  callRejectMsg = channel.addMessage({
    encoding: c.json,
    onmessage(payload) {
      if (handlers.onCallReject) {
        handlers.onCallReject(remotePublicKeyHex, payload)
      }
    }
  })

  // Slot 8: Sifreli medya modu degisimi ('video' | 'audio-only')
  mediaModeMsg = channel.addMessage({
    encoding: c.json,
    onmessage(payload) {
      if (handlers.onMediaMode) {
        handlers.onMediaMode(remotePublicKeyHex, payload)
      }
    }
  })

  channel.open()

  return {
    channel,
    sendPairHello: (payload) => pairHelloMsg.send(payload),
    sendPairAck: (payload) => pairAckMsg.send(payload),
    sendLivePing: (payload) => livePingMsg.send(payload),
    sendCallSignal: (type, payload) => {
      switch (type) {
        case 'call-offer':
          sendChunkedSignal(callOfferMsg, payload)
          break
        case 'call-answer':
          sendChunkedSignal(callAnswerMsg, payload)
          break
        case 'ice-candidate':
          iceCandidateMsg.send(payload)
          break
        case 'call-hangup':
          callHangupMsg.send(payload)
          break
        case 'call-reject':
          callRejectMsg.send(payload)
          break
        case 'media-mode':
          mediaModeMsg.send(payload)
          break
        default:
          throw new Error(`Desteklenmeyen sinyal tipi: ${type}`)
      }
    }
  }
}

module.exports = { PROTOCOL_NAME, MAX_SDP_CHUNK_SIZE, attachPeerChannel }

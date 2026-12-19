const Hyperswarm = require('hyperswarm')
const Protomux = require('protomux')
const crypto = require('hypercore-crypto')
const b4a = require('b4a')
const { attachPeerChannel } = require('./protocol')
const { sealEnvelope, openEnvelope } = require('./e2ee')

const MAX_PENDING_SIGNALS_PER_PEER = 256

/**
 * Hyperswarm + HyperDHT uzerinden merkeziyetsiz es bulma, NAT delme (hole punching),
 * Noise uctan uca sifreli soket yonetimi, Corestore esitleme ve sirali WebRTC sinyal kuyrugu.
 */
class SwarmManager {
  constructor({ storage }) {
    this.storage = storage
    this.swarm = null
    this.pairingManager = null
    this.signalingManager = null
    this.peerChannels = new Map()    // remotePublicKeyHex -> channelApi
    this.pendingSignals = new Map()  // remotePublicKeyHex -> Array<{ type, payload }>
    this.joinedTopics = new Map()    // topicHex -> Discovery
    this.onPeerStatusCallback = null
    this.onPairingErrorCallback = null
  }

  setPairingManager(pairingManager) {
    this.pairingManager = pairingManager
  }

  setSignalingManager(signalingManager) {
    this.signalingManager = signalingManager
  }

  onPeerStatus(cb) {
    this.onPeerStatusCallback = cb
  }

  onPairingError(cb) {
    this.onPairingErrorCallback = cb
  }

  async start() {
    const keyPair = this.storage.getSwarmKeyPair()
    this.swarm = new Hyperswarm({ keyPair })

    this.swarm.on('connection', (socket, peerInfo) => {
      this._handleConnection(socket, peerInfo)
    })

    for (const contact of this.storage.listContacts()) {
      await this.ensureJoinedDmTopic(contact.peerPublicKeyHex)
    }
  }

  _handleConnection(socket, peerInfo) {
    const remoteKeyHex = b4a.toString(peerInfo.publicKey, 'hex')
    const mux = Protomux.from(socket)

    this.storage.store.replicate(mux)

    const channelApi = attachPeerChannel(mux, remoteKeyHex, {
      onOpen: async (peerHex) => {
        this.peerChannels.set(peerHex, channelApi)
        this._flushPendingSignals(peerHex, channelApi)

        if (this.storage.isContact(peerHex) && this.onPeerStatusCallback) {
          this.onPeerStatusCallback({ peerPublicKeyHex: peerHex, online: true })
        }

        if (this.pairingManager) {
          await this.pairingManager.onChannelOpened(peerHex, channelApi)
        }
      },
      onClose: (peerHex) => {
        if (this.peerChannels.get(peerHex) === channelApi) {
          this.peerChannels.delete(peerHex)
        }
        if (this.storage.isContact(peerHex) && this.onPeerStatusCallback) {
          this.onPeerStatusCallback({ peerPublicKeyHex: peerHex, online: false })
        }
      },
      onPairHello: async (peerHex, payload, sendAck) => {
        if (this.pairingManager) {
          await this.pairingManager.handlePairHello(peerHex, payload, sendAck)
        }
      },
      onPairAck: async (peerHex, payload) => {
        if (!this.pairingManager) return
        try {
          await this.pairingManager.handlePairAck(peerHex, payload)
        } catch (err) {
          if (this.onPairingErrorCallback) {
            this.onPairingErrorCallback({ message: err.message })
          }
        }
      },
      onLivePing: (peerHex, payload) => {
        const keys = this.storage.getContactKeys(peerHex)
        if (!keys || !keys.signalKeyHex) return
        const myKeyHex = this.storage.getPublicProfile().publicKeyHex
        openEnvelope(keys.signalKeyHex, `pearchat:ping:v1:${peerHex}:${myKeyHex}`, payload)
      },
      // Faz 2: WebRTC Sinyal Callback'leri
      onCallOffer: (peerHex, payload) => {
        if (this.signalingManager) this.signalingManager.handleCallOffer(peerHex, payload)
      },
      onCallAnswer: (peerHex, payload) => {
        if (this.signalingManager) this.signalingManager.handleCallAnswer(peerHex, payload)
      },
      onIceCandidate: (peerHex, payload) => {
        if (this.signalingManager) this.signalingManager.handleIceCandidate(peerHex, payload)
      },
      onCallHangup: (peerHex, payload) => {
        if (this.signalingManager) this.signalingManager.handleCallHangup(peerHex, payload)
      },
      onCallReject: (peerHex, payload) => {
        if (this.signalingManager) this.signalingManager.handleCallReject(peerHex, payload)
      },
      onMediaMode: (peerHex, payload) => {
        if (this.signalingManager) this.signalingManager.handleMediaMode(peerHex, payload)
      }
    })

    socket.on('error', () => {
      // Baglanti kesintileri Hyperswarm tarafindan otomatik yeniden denenir
    })
  }

  _flushPendingSignals(peerHex, channelApi) {
    const queue = this.pendingSignals.get(peerHex)
    if (!queue || queue.length === 0) return
    this.pendingSignals.delete(peerHex)
    for (const item of queue) {
      channelApi.sendCallSignal(item.type, item.payload)
    }
  }

  /**
   * Kanal hazirsa dogrudan gonderir; henuz aciliyorsa FIFO kuyruga alir
   * (pes pese gelen ICE candidate paketlerinin kaybolmasini onler).
   */
  sendCallSignal(peerPublicKeyHex, type, payload) {
    const ch = this.peerChannels.get(peerPublicKeyHex)
    if (ch) {
      ch.sendCallSignal(type, payload)
      return
    }

    let queue = this.pendingSignals.get(peerPublicKeyHex)
    if (!queue) {
      queue = []
      this.pendingSignals.set(peerPublicKeyHex, queue)
    }
    if (queue.length >= MAX_PENDING_SIGNALS_PER_PEER) {
      queue.shift()
    }
    queue.push({ type, payload })
  }

  computeDmTopic(peerPublicKeyHex) {
    const myKey = b4a.from(this.storage.getPublicProfile().publicKeyHex, 'hex')
    const peerKey = b4a.from(peerPublicKeyHex, 'hex')
    const ordered = b4a.compare(myKey, peerKey) <= 0
      ? [myKey, peerKey]
      : [peerKey, myKey]

    return crypto.discoveryKey(b4a.concat([b4a.from('pearchat:dm:v1:'), ordered[0], ordered[1]]))
  }

  joinTopic(topic, opts = { server: true, client: true }) {
    const topicHex = b4a.toString(topic, 'hex')
    if (this.joinedTopics.has(topicHex)) {
      return this.joinedTopics.get(topicHex)
    }
    const discovery = this.swarm.join(topic, opts)
    this.joinedTopics.set(topicHex, discovery)
    return discovery
  }

  async leaveTopic(topic) {
    const topicHex = b4a.toString(topic, 'hex')
    const discovery = this.joinedTopics.get(topicHex)
    if (discovery) {
      this.joinedTopics.delete(topicHex)
      await discovery.destroy()
    }
    await this.swarm.leave(topic)
  }

  async ensureJoinedDmTopic(peerPublicKeyHex) {
    const topic = this.computeDmTopic(peerPublicKeyHex)
    const discovery = this.joinTopic(topic, { server: true, client: true })
    await discovery.flushed()
  }

  notifyPeer(peerPublicKeyHex, msgId) {
    const ch = this.peerChannels.get(peerPublicKeyHex)
    const keys = this.storage.getContactKeys(peerPublicKeyHex)
    if (ch && keys && keys.signalKeyHex) {
      const myKeyHex = this.storage.getPublicProfile().publicKeyHex
      const sealed = sealEnvelope(
        keys.signalKeyHex,
        `pearchat:ping:v1:${myKeyHex}:${peerPublicKeyHex}`,
        { type: 'TEXT_NOTIFY', msgId, timestamp: Date.now() }
      )
      ch.sendLivePing(sealed)
    }
  }

  getOnlinePeerKeys() {
    return Array.from(this.peerChannels.keys()).filter((k) => this.storage.isContact(k))
  }

  async close() {
    this.pendingSignals.clear()
    for (const discovery of this.joinedTopics.values()) {
      await discovery.destroy()
    }
    this.joinedTopics.clear()
    if (this.swarm) {
      await this.swarm.destroy()
    }
  }
}

module.exports = { SwarmManager }

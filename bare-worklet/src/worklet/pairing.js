const crypto = require('hypercore-crypto')
const b4a = require('b4a')
const {
  signPairingProof,
  verifyPairingProof,
  deriveContactSessionKeys
} = require('./e2ee')

const INVITE_TTL_MS = 10 * 60 * 1000 // 10 dakika gecerli tek kullanimlik kod

/**
 * Tek seferlik davet kodu uzerinden uctan uca kimlik dogrulamali (Ed25519 + X25519 ECDH)
 * P2P eslesme yoneticisi.
 */
class PairingManager {
  constructor({ storage, swarmManager, onPaired }) {
    this.storage = storage
    this.swarmManager = swarmManager
    this.onPaired = onPaired
    this.activeInvite = null // { code, topic, topicHex, authTokenHex, expiresAt, role, discovery }
  }

  static normalizeCode(raw) {
    return String(raw || '').replace(/[^0-9A-Za-z]/g, '').toUpperCase()
  }

  static generateHumanCode() {
    // 8 haneli kolay okunur kod (orn: 4829-1735)
    const bytes = crypto.randomBytes(4)
    const num = bytes.readUInt32BE(0) % 100000000
    const padded = String(num).padStart(8, '0')
    return `${padded.slice(0, 4)}-${padded.slice(4, 8)}`
  }

  static deriveKeys(rawCode) {
    const normalized = PairingManager.normalizeCode(rawCode)
    if (normalized.length < 6) {
      throw new Error('Davet kodu en az 6 karakter olmalıdır.')
    }
    const topic = crypto.discoveryKey(b4a.from(`pearchat:pair-topic:v1:${normalized}`))
    const authToken = crypto.data(b4a.from(`pearchat:pair-auth:v1:${normalized}`))
    return {
      normalized,
      topic,
      topicHex: b4a.toString(topic, 'hex'),
      authTokenHex: b4a.toString(authToken, 'hex')
    }
  }

  async createInvite() {
    await this.cancelInvite()
    const code = PairingManager.generateHumanCode()
    const { topic, topicHex, authTokenHex } = PairingManager.deriveKeys(code)
    const expiresAt = Date.now() + INVITE_TTL_MS

    const discovery = this.swarmManager.joinTopic(topic, { server: true, client: false })
    await discovery.flushed()

    this.activeInvite = {
      code,
      topic,
      topicHex,
      authTokenHex,
      expiresAt,
      role: 'inviter',
      discovery
    }

    return { code, expiresAt }
  }

  async acceptInvite(rawCode) {
    await this.cancelInvite()
    const { topic, topicHex, authTokenHex } = PairingManager.deriveKeys(rawCode)
    const expiresAt = Date.now() + INVITE_TTL_MS

    const discovery = this.swarmManager.joinTopic(topic, { server: false, client: true })
    await discovery.flushed()

    this.activeInvite = {
      code: rawCode,
      topic,
      topicHex,
      authTokenHex,
      expiresAt,
      role: 'invitee',
      discovery
    }

    return { status: 'SEARCHING', expiresAt }
  }

  async cancelInvite() {
    if (!this.activeInvite) return
    const { topic } = this.activeInvite
    this.activeInvite = null
    await this.swarmManager.leaveTopic(topic)
  }

  async onChannelOpened(remotePublicKeyHex, channelApi) {
    if (!this.activeInvite) return
    if (Date.now() > this.activeInvite.expiresAt) {
      await this.cancelInvite()
      return
    }

    if (this.activeInvite.role === 'invitee') {
      const profile = this.storage.getPublicProfile()
      const e2ee = this.storage.getE2eeIdentity()
      const swarmKeyPair = this.storage.getSwarmKeyPair()
      const outboxKeyHex = await this.storage.getOrCreateOutboxKeyHex(remotePublicKeyHex)
      const pairingSigHex = signPairingProof(swarmKeyPair.secretKey, {
        authTokenHex: this.activeInvite.authTokenHex,
        e2eePublicKeyHex: e2ee.e2eePublicKeyHex,
        outboxKeyHex
      })

      channelApi.sendPairHello({
        authTokenHex: this.activeInvite.authTokenHex,
        displayName: profile.displayName || 'Kişi',
        publicKeyHex: profile.publicKeyHex,
        e2eePublicKeyHex: e2ee.e2eePublicKeyHex,
        outboxKeyHex,
        pairingSigHex
      })
    }
  }

  async handlePairHello(remotePublicKeyHex, payload, sendPairAck) {
    if (!this.activeInvite || this.activeInvite.role !== 'inviter') {
      sendPairAck({ accepted: false, reason: 'Aktif davet bulunamadı.' })
      return
    }
    if (Date.now() > this.activeInvite.expiresAt) {
      await this.cancelInvite()
      sendPairAck({ accepted: false, reason: 'Davet kodunun süresi doldu.' })
      return
    }

    const expected = b4a.from(this.activeInvite.authTokenHex, 'hex')
    const received = b4a.from(String(payload.authTokenHex || ''), 'hex')
    if (expected.length !== received.length || !b4a.equals(expected, received)) {
      sendPairAck({ accepted: false, reason: 'Geçersiz davet kodu.' })
      return
    }

    const proofValid = verifyPairingProof(remotePublicKeyHex, payload.pairingSigHex, {
      authTokenHex: this.activeInvite.authTokenHex,
      e2eePublicKeyHex: payload.e2eePublicKeyHex,
      outboxKeyHex: payload.outboxKeyHex
    })
    if (!proofValid) {
      sendPairAck({ accepted: false, reason: 'Kimlik doğrulaması başarısız.' })
      return
    }

    const dmTopic = this.swarmManager.computeDmTopic(remotePublicKeyHex)
    const dmTopicHex = b4a.toString(dmTopic, 'hex')
    const myProfile = this.storage.getPublicProfile()
    const myE2ee = this.storage.getE2eeIdentity()
    const mySwarmKeyPair = this.storage.getSwarmKeyPair()

    const sessionKeys = deriveContactSessionKeys({
      myX25519SecretKeyHex: myE2ee.e2eeSecretKeyHex,
      peerX25519PublicKeyHex: payload.e2eePublicKeyHex,
      myPublicKeyHex: myProfile.publicKeyHex,
      peerPublicKeyHex: remotePublicKeyHex,
      authTokenHex: this.activeInvite.authTokenHex,
      dmTopicHex
    })

    const contact = await this.storage.upsertContact({
      peerPublicKeyHex: remotePublicKeyHex,
      displayName: payload.displayName,
      inboxCoreKeyHex: payload.outboxKeyHex,
      dmTopicHex,
      peerE2eePublicKeyHex: payload.e2eePublicKeyHex,
      ...sessionKeys
    })

    const ackSigHex = signPairingProof(mySwarmKeyPair.secretKey, {
      authTokenHex: this.activeInvite.authTokenHex,
      e2eePublicKeyHex: myE2ee.e2eePublicKeyHex,
      outboxKeyHex: contact.outboxCoreKeyHex
    })

    sendPairAck({
      accepted: true,
      displayName: myProfile.displayName || 'Kişi',
      publicKeyHex: myProfile.publicKeyHex,
      e2eePublicKeyHex: myE2ee.e2eePublicKeyHex,
      outboxKeyHex: contact.outboxCoreKeyHex,
      pairingSigHex: ackSigHex
    })

    // Tek seferlik davet kanalini hemen kapat, kalici DM topic'ine gec
    await this.cancelInvite()
    await this.swarmManager.ensureJoinedDmTopic(remotePublicKeyHex)

    if (this.onPaired) {
      this.onPaired({
        peerPublicKeyHex: contact.peerPublicKeyHex,
        displayName: contact.displayName,
        e2eeReady: true
      })
    }
  }

  async handlePairAck(remotePublicKeyHex, payload) {
    if (!this.activeInvite || this.activeInvite.role !== 'invitee') return
    if (!payload.accepted) {
      await this.cancelInvite()
      throw new Error(payload.reason || 'Eşleşme reddedildi.')
    }

    const proofValid = verifyPairingProof(remotePublicKeyHex, payload.pairingSigHex, {
      authTokenHex: this.activeInvite.authTokenHex,
      e2eePublicKeyHex: payload.e2eePublicKeyHex,
      outboxKeyHex: payload.outboxKeyHex
    })
    if (!proofValid) {
      await this.cancelInvite()
      throw new Error('Karşı tarafın kimlik doğrulaması başarısız oldu.')
    }

    const dmTopic = this.swarmManager.computeDmTopic(remotePublicKeyHex)
    const dmTopicHex = b4a.toString(dmTopic, 'hex')
    const myProfile = this.storage.getPublicProfile()
    const myE2ee = this.storage.getE2eeIdentity()

    const sessionKeys = deriveContactSessionKeys({
      myX25519SecretKeyHex: myE2ee.e2eeSecretKeyHex,
      peerX25519PublicKeyHex: payload.e2eePublicKeyHex,
      myPublicKeyHex: myProfile.publicKeyHex,
      peerPublicKeyHex: remotePublicKeyHex,
      authTokenHex: this.activeInvite.authTokenHex,
      dmTopicHex
    })

    const contact = await this.storage.upsertContact({
      peerPublicKeyHex: remotePublicKeyHex,
      displayName: payload.displayName,
      inboxCoreKeyHex: payload.outboxKeyHex,
      dmTopicHex,
      peerE2eePublicKeyHex: payload.e2eePublicKeyHex,
      ...sessionKeys
    })

    await this.cancelInvite()
    await this.swarmManager.ensureJoinedDmTopic(remotePublicKeyHex)

    if (this.onPaired) {
      this.onPaired({
        peerPublicKeyHex: contact.peerPublicKeyHex,
        displayName: contact.displayName,
        e2eeReady: true
      })
    }
  }
}

module.exports = { PairingManager }

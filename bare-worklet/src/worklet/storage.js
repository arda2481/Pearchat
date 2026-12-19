const Corestore = require('corestore')
const crypto = require('hypercore-crypto')
const b4a = require('b4a')
const path = require('bare-path')
const {
  deriveIdentityX25519KeyPair,
  sealEnvelope,
  openEnvelope
} = require('./e2ee')

const UNREADABLE_KEY_MESSAGE =
  'Bu eski mesajın anahtarı bu cihazda yok. Devam etmek için yeniden eşleşin.'

/**
 * Local-first (yerel-oncelikli) Corestore & Hypercore yonetim katmani (Uctan Uca Sifreli):
 * - profileCore: Kalici kimlik (Ed25519 swarm seed + X25519 E2EE anahtar cifti + gorunen ad)
 * - contactsCore: Kayitli kisiler, Hypercore eslesmeleri ve kisiye ozel E2EE oturum anahtarlari
 * - outbox-<peerHex>: Yalnizca sifreli zarflar (nonceHex, ciphertextHex, tagHex) yazar
 * - inbox-<peerHex>: Karsi tarafin sifreli zarflarini otomatik esitler ve yerel anahtarla cozer
 */
class PearStorage {
  constructor(storageDir) {
    this.storageDir = storageDir
    this.store = null
    this.profileCore = null
    this.contactsCore = null

    this.profile = null
    this.contacts = new Map() // peerKeyHex -> ContactRecord
    this.outboxes = new Map() // peerKeyHex -> Hypercore
    this.inboxes = new Map()  // peerKeyHex -> Hypercore
    this.onMessageCallback = null
  }

  async init() {
    this.store = new Corestore(path.resolve(this.storageDir))
    await this.store.ready()

    this.profileCore = this.store.get({ name: 'pearchat-profile', valueEncoding: 'json' })
    this.contactsCore = this.store.get({ name: 'pearchat-contacts', valueEncoding: 'json' })
    await Promise.all([this.profileCore.ready(), this.contactsCore.ready()])

    await this._loadOrCreateProfile()
    await this._loadContacts()
  }

  onMessage(cb) {
    this.onMessageCallback = cb
  }

  async _loadOrCreateProfile() {
    if (this.profileCore.length > 0) {
      const existing = await this.profileCore.get(this.profileCore.length - 1)
      if (!existing.e2eePublicKeyHex || !existing.e2eeSecretKeyHex) {
        const e2eeKeys = deriveIdentityX25519KeyPair(existing.seedHex)
        this.profile = {
          ...existing,
          e2eePublicKeyHex: e2eeKeys.publicKeyHex,
          e2eeSecretKeyHex: e2eeKeys.secretKeyHex
        }
        await this.profileCore.append(this.profile)
      } else {
        this.profile = existing
      }
      return
    }

    const seed = crypto.randomBytes(32)
    const seedHex = b4a.toString(seed, 'hex')
    const keyPair = crypto.keyPair(seed)
    const e2eeKeys = deriveIdentityX25519KeyPair(seedHex)
    this.profile = {
      displayName: '',
      seedHex,
      publicKeyHex: b4a.toString(keyPair.publicKey, 'hex'),
      e2eePublicKeyHex: e2eeKeys.publicKeyHex,
      e2eeSecretKeyHex: e2eeKeys.secretKeyHex,
      createdAt: Date.now()
    }
    await this.profileCore.append(this.profile)
  }

  getSwarmKeyPair() {
    const seed = b4a.from(this.profile.seedHex, 'hex')
    return crypto.keyPair(seed)
  }

  getE2eeIdentity() {
    return {
      e2eePublicKeyHex: this.profile.e2eePublicKeyHex,
      e2eeSecretKeyHex: this.profile.e2eeSecretKeyHex
    }
  }

  async setDisplayName(displayName) {
    const cleanName = String(displayName || '').trim()
    if (!cleanName) throw new Error('Görünen ad boş olamaz.')
    this.profile = {
      ...this.profile,
      displayName: cleanName,
      updatedAt: Date.now()
    }
    await this.profileCore.append(this.profile)
    return this.getPublicProfile()
  }

  getPublicProfile() {
    return {
      displayName: this.profile.displayName,
      publicKeyHex: this.profile.publicKeyHex,
      e2eePublicKeyHex: this.profile.e2eePublicKeyHex,
      createdAt: this.profile.createdAt
    }
  }

  async _loadContacts() {
    for (let i = 0; i < this.contactsCore.length; i++) {
      const entry = await this.contactsCore.get(i)
      if (!entry || !entry.peerPublicKeyHex) continue
      this.contacts.set(entry.peerPublicKeyHex, entry)
    }

    for (const contact of this.contacts.values()) {
      await this._openChatCores(contact)
    }
  }

  async getOrCreateOutboxKeyHex(peerPublicKeyHex) {
    const outbox = await this._getOutboxCore(peerPublicKeyHex)
    return b4a.toString(outbox.key, 'hex')
  }

  async _getOutboxCore(peerPublicKeyHex) {
    if (this.outboxes.has(peerPublicKeyHex)) {
      return this.outboxes.get(peerPublicKeyHex)
    }
    const core = this.store.get({
      name: `outbox-${peerPublicKeyHex}`,
      valueEncoding: 'json'
    })
    await core.ready()
    this.outboxes.set(peerPublicKeyHex, core)
    return core
  }

  _buildMessageAad(peerPublicKeyHex, msgId) {
    const myKey = this.profile.publicKeyHex
    const ordered = myKey <= peerPublicKeyHex
      ? `${myKey}:${peerPublicKeyHex}`
      : `${peerPublicKeyHex}:${myKey}`
    return `pearchat:msg:v1:${ordered}:${msgId}`
  }

  _decryptStoredRecord(contact, record, seq, incoming) {
    if (!record) return null

    // Sifreli zarf cozumleme
    if (record.ciphertextHex && record.nonceHex && record.tagHex) {
      const aad = this._buildMessageAad(contact.peerPublicKeyHex, record.id || '')
      const plain = openEnvelope(contact.messageKeyHex, aad, record)
      if (!plain || typeof plain.text !== 'string') {
        return {
          id: record.id || `unreadable-${seq}`,
          senderPublicKeyHex: record.senderPublicKeyHex || contact.peerPublicKeyHex,
          text: UNREADABLE_KEY_MESSAGE,
          unreadable: true,
          e2eeStatus: 'missing-key',
          timestamp: record.timestamp || Date.now(),
          seq,
          incoming,
          peerPublicKeyHex: contact.peerPublicKeyHex
        }
      }

      return {
        id: plain.id || record.id,
        senderPublicKeyHex: plain.senderPublicKeyHex || record.senderPublicKeyHex,
        text: plain.text,
        unreadable: false,
        e2eeStatus: 'verified',
        timestamp: plain.timestamp || record.timestamp || Date.now(),
        seq,
        incoming,
        peerPublicKeyHex: contact.peerPublicKeyHex
      }
    }

    // E2EE oncesi eski kayit varsa okunur koru
    return {
      ...record,
      unreadable: false,
      e2eeStatus: 'legacy',
      seq,
      incoming,
      peerPublicKeyHex: contact.peerPublicKeyHex
    }
  }

  async _openChatCores(contact) {
    await this._getOutboxCore(contact.peerPublicKeyHex)

    if (!this.inboxes.has(contact.peerPublicKeyHex) && contact.inboxCoreKeyHex) {
      const inbox = this.store.get({
        key: b4a.from(contact.inboxCoreKeyHex, 'hex'),
        valueEncoding: 'json'
      })
      await inbox.ready()

      // Esitlenen yeni sifreli bloklari dinle ve anahtarla coz
      let lastKnownLength = inbox.length
      inbox.on('append', async () => {
        const latestContact = this.contacts.get(contact.peerPublicKeyHex) || contact
        const newLength = inbox.length
        for (let seq = lastKnownLength; seq < newLength; seq++) {
          const raw = await inbox.get(seq)
          const decrypted = this._decryptStoredRecord(latestContact, raw, seq, true)
          if (decrypted && this.onMessageCallback) {
            this.onMessageCallback(decrypted)
          }
        }
        lastKnownLength = newLength
      })

      this.inboxes.set(contact.peerPublicKeyHex, inbox)
    }
  }

  async upsertContact({
    peerPublicKeyHex,
    displayName,
    inboxCoreKeyHex,
    dmTopicHex,
    peerE2eePublicKeyHex = null,
    sharedSecretHex = null,
    messageKeyHex = null,
    signalKeyHex = null,
    fingerprintHex = null,
    keyVersion = 1
  }) {
    const outboxKeyHex = await this.getOrCreateOutboxKeyHex(peerPublicKeyHex)
    const record = {
      peerPublicKeyHex,
      displayName: String(displayName || 'Kişi').trim(),
      inboxCoreKeyHex,
      outboxCoreKeyHex: outboxKeyHex,
      dmTopicHex,
      peerE2eePublicKeyHex,
      sharedSecretHex,
      messageKeyHex,
      signalKeyHex,
      fingerprintHex,
      keyVersion,
      addedAt: Date.now()
    }

    await this.contactsCore.append(record)
    this.contacts.set(peerPublicKeyHex, record)
    await this._openChatCores(record)
    return record
  }

  isContact(peerPublicKeyHex) {
    return this.contacts.has(peerPublicKeyHex)
  }

  getContactKeys(peerPublicKeyHex) {
    const c = this.contacts.get(peerPublicKeyHex)
    if (!c) return null
    return {
      peerE2eePublicKeyHex: c.peerE2eePublicKeyHex || null,
      messageKeyHex: c.messageKeyHex || null,
      signalKeyHex: c.signalKeyHex || null,
      fingerprintHex: c.fingerprintHex || null,
      keyVersion: c.keyVersion || 1
    }
  }

  listContacts() {
    return Array.from(this.contacts.values()).map((c) => ({
      peerPublicKeyHex: c.peerPublicKeyHex,
      displayName: c.displayName,
      addedAt: c.addedAt,
      e2eeReady: Boolean(c.messageKeyHex && c.signalKeyHex)
    }))
  }

  async appendOutgoingMessage(peerPublicKeyHex, text) {
    const contact = this.contacts.get(peerPublicKeyHex)
    if (!contact) {
      throw new Error('Yalnızca eşleşmiş kişilere mesaj gönderilebilir.')
    }
    if (!contact.messageKeyHex) {
      throw new Error('Bu kişiyle şifreli anahtar bulunamadı. Lütfen yeniden eşleşin.')
    }

    const cleanText = String(text || '').trim()
    if (!cleanText) throw new Error('Boş mesaj gönderilemez.')

    const outbox = await this._getOutboxCore(peerPublicKeyHex)
    const msgId = b4a.toString(crypto.randomBytes(12), 'hex')
    const timestamp = Date.now()
    const plaintextPayload = {
      id: msgId,
      senderPublicKeyHex: this.profile.publicKeyHex,
      text: cleanText,
      timestamp
    }

    const aad = this._buildMessageAad(peerPublicKeyHex, msgId)
    const sealed = sealEnvelope(contact.messageKeyHex, aad, plaintextPayload)

    // Hypercore uzerine yalnizca sifreli paket yazilir (duz metin asla saklanmaz/replikasyonlanmaz)
    const storedRecord = {
      v: sealed.v,
      alg: sealed.alg,
      id: msgId,
      senderPublicKeyHex: this.profile.publicKeyHex,
      nonceHex: sealed.nonceHex,
      ciphertextHex: sealed.ciphertextHex,
      tagHex: sealed.tagHex,
      timestamp
    }

    const { length } = await outbox.append(storedRecord)
    return {
      ...plaintextPayload,
      unreadable: false,
      e2eeStatus: 'verified',
      seq: length - 1,
      incoming: false,
      peerPublicKeyHex
    }
  }

  async getMessages(peerPublicKeyHex, limit = 100) {
    const contact = this.contacts.get(peerPublicKeyHex) || { peerPublicKeyHex }
    const outbox = await this._getOutboxCore(peerPublicKeyHex)
    const inbox = this.inboxes.get(peerPublicKeyHex)
    const all = []

    const outStart = Math.max(0, outbox.length - limit)
    for (let i = outStart; i < outbox.length; i++) {
      const item = await outbox.get(i)
      const decrypted = this._decryptStoredRecord(contact, item, i, false)
      if (decrypted) all.push(decrypted)
    }

    if (inbox) {
      const inStart = Math.max(0, inbox.length - limit)
      for (let i = inStart; i < inbox.length; i++) {
        const item = await inbox.get(i)
        const decrypted = this._decryptStoredRecord(contact, item, i, true)
        if (decrypted) all.push(decrypted)
      }
    }

    all.sort((a, b) => a.timestamp - b.timestamp)
    return all.slice(-limit)
  }

  async close() {
    if (this.store) {
      await this.store.close()
    }
  }
}

module.exports = { PearStorage, UNREADABLE_KEY_MESSAGE }

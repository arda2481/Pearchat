const sodium = require('sodium-universal')
const crypto = require('hypercore-crypto')
const b4a = require('b4a')

const KEY_BYTES = sodium.crypto_aead_xchacha20poly1305_ietf_KEYBYTES // 32
const NONCE_BYTES = sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES // 24
const TAG_BYTES = sodium.crypto_aead_xchacha20poly1305_ietf_ABYTES // 16
const SCALAR_BYTES = sodium.crypto_scalarmult_SCALARBYTES // 32
const POINT_BYTES = sodium.crypto_scalarmult_BYTES // 32
const SIG_BYTES = sodium.crypto_sign_BYTES // 64

/**
 * Uygulama katmani Uctan Uca Sifreleme (E2EE) yardimcilari:
 * - X25519 ECDH + domain-ayrimli BLAKE2b (hypercore-crypto) ile ortak anahtar turetimi
 * - Ed25519 kimlik imzasiyla eslesme & sahte paket onleme
 * - XChaCha20-Poly1305 AEAD ile mesaj ve WebRTC sinyal sifreleme
 */

function deriveIdentityX25519KeyPair(swarmSeedHex) {
  const secretKey = crypto.data(
    b4a.from(`pearchat:e2ee:x25519-sk:v1:${swarmSeedHex}`, 'utf8')
  ).subarray(0, SCALAR_BYTES)
  const publicKey = b4a.alloc(POINT_BYTES)
  sodium.crypto_scalarmult_base(publicKey, secretKey)
  return {
    publicKeyHex: b4a.toString(publicKey, 'hex'),
    secretKeyHex: b4a.toString(secretKey, 'hex')
  }
}

function signPairingProof(swarmSecretKey, { authTokenHex, e2eePublicKeyHex, outboxKeyHex }) {
  const msg = b4a.from(
    `pearchat:pair-proof:v1:${authTokenHex}:${e2eePublicKeyHex}:${outboxKeyHex}`,
    'utf8'
  )
  const sig = b4a.alloc(SIG_BYTES)
  sodium.crypto_sign_detached(sig, msg, swarmSecretKey)
  return b4a.toString(sig, 'hex')
}

function verifyPairingProof(peerPublicKeyHex, signatureHex, { authTokenHex, e2eePublicKeyHex, outboxKeyHex }) {
  if (!peerPublicKeyHex || !signatureHex || !e2eePublicKeyHex || !outboxKeyHex) return false
  const peerPk = b4a.from(peerPublicKeyHex, 'hex')
  const sig = b4a.from(signatureHex, 'hex')
  if (peerPk.length !== 32 || sig.length !== SIG_BYTES) return false
  const msg = b4a.from(
    `pearchat:pair-proof:v1:${authTokenHex}:${e2eePublicKeyHex}:${outboxKeyHex}`,
    'utf8'
  )
  return sodium.crypto_sign_verify_detached(sig, msg, peerPk)
}

function deriveContactSessionKeys({
  myX25519SecretKeyHex,
  peerX25519PublicKeyHex,
  myPublicKeyHex,
  peerPublicKeyHex,
  authTokenHex,
  dmTopicHex
}) {
  const mySk = b4a.from(myX25519SecretKeyHex, 'hex')
  const peerPk = b4a.from(peerX25519PublicKeyHex, 'hex')
  if (mySk.length !== SCALAR_BYTES || peerPk.length !== POINT_BYTES) {
    throw new Error('Geçersiz E2EE anahtar uzunluğu.')
  }

  const dhSecret = b4a.alloc(POINT_BYTES)
  sodium.crypto_scalarmult(dhSecret, mySk, peerPk)

  const orderedIds = myPublicKeyHex <= peerPublicKeyHex
    ? `${myPublicKeyHex}:${peerPublicKeyHex}`
    : `${peerPublicKeyHex}:${myPublicKeyHex}`

  const masterSecret = b4a.alloc(KEY_BYTES)
  sodium.crypto_generichash(
    masterSecret,
    b4a.concat([
      dhSecret,
      b4a.from(`|pearchat:e2ee-master:v1|${orderedIds}|${authTokenHex}|${dmTopicHex}`, 'utf8')
    ])
  )

  const messageKey = b4a.alloc(KEY_BYTES)
  sodium.crypto_generichash(messageKey, b4a.from('pearchat:msg-key:v1', 'utf8'), masterSecret)

  const signalKey = b4a.alloc(KEY_BYTES)
  sodium.crypto_generichash(signalKey, b4a.from('pearchat:sig-key:v1', 'utf8'), masterSecret)

  const fingerprintBuf = b4a.alloc(16)
  sodium.crypto_generichash(fingerprintBuf, b4a.from('pearchat:safety-fp:v1', 'utf8'), masterSecret)

  return {
    keyVersion: 1,
    sharedSecretHex: b4a.toString(masterSecret, 'hex'),
    messageKeyHex: b4a.toString(messageKey, 'hex'),
    signalKeyHex: b4a.toString(signalKey, 'hex'),
    fingerprintHex: b4a.toString(fingerprintBuf, 'hex')
  }
}

function sealEnvelope(keyHex, aadString, plaintextObject) {
  const key = b4a.from(keyHex, 'hex')
  if (key.length !== KEY_BYTES) {
    throw new Error('Geçersiz şifreleme anahtarı.')
  }

  const nonce = crypto.randomBytes(NONCE_BYTES)
  const plaintext = b4a.from(JSON.stringify(plaintextObject), 'utf8')
  const aad = b4a.from(aadString, 'utf8')
  const combined = b4a.alloc(plaintext.length + TAG_BYTES)

  const written = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
    combined,
    plaintext,
    aad,
    null,
    nonce,
    key
  )

  const cipherLen = written - TAG_BYTES
  return {
    v: 1,
    alg: 'xchacha20-poly1305',
    nonceHex: b4a.toString(nonce, 'hex'),
    ciphertextHex: b4a.toString(combined.subarray(0, cipherLen), 'hex'),
    tagHex: b4a.toString(combined.subarray(cipherLen, written), 'hex')
  }
}

function openEnvelope(keyHex, aadString, envelope) {
  if (!keyHex || !envelope || !envelope.nonceHex || !envelope.ciphertextHex || !envelope.tagHex) {
    return null
  }
  const key = b4a.from(keyHex, 'hex')
  const nonce = b4a.from(envelope.nonceHex, 'hex')
  const cipher = b4a.from(envelope.ciphertextHex, 'hex')
  const tag = b4a.from(envelope.tagHex, 'hex')
  if (key.length !== KEY_BYTES || nonce.length !== NONCE_BYTES || tag.length !== TAG_BYTES) {
    return null
  }

  const combined = b4a.concat([cipher, tag])
  const out = b4a.alloc(cipher.length)
  const aad = b4a.from(aadString, 'utf8')

  try {
    const plainLen = sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(
      out,
      null,
      combined,
      aad,
      nonce,
      key
    )
    const jsonStr = b4a.toString(out.subarray(0, plainLen), 'utf8')
    return JSON.parse(jsonStr)
  } catch {
    return null
  }
}

module.exports = {
  deriveIdentityX25519KeyPair,
  signPairingProof,
  verifyPairingProof,
  deriveContactSessionKeys,
  sealEnvelope,
  openEnvelope
}

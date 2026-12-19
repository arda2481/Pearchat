const b4a = require('b4a')
const { RpcBridge, CALL_RPC_METHODS } = require('./rpc')
const { PearStorage } = require('./storage')
const { SwarmManager } = require('./swarm')
const { PairingManager } = require('./pairing')
const { SignalingManager } = require('./signaling')

/**
 * Bare Worklet Giris Noktasi (UI'dan izole arka plan ag is parcacigi).
 * Faz 1 (Corestore + Hyperswarm eslesme/mesajlasma) + Faz 2 (WebRTC sinyallesme).
 */
async function bootstrap() {
  const storageDir = (typeof Bare !== 'undefined' && Bare.argv && Bare.argv[0])
    ? Bare.argv[0]
    : './pearchat-data'

  const rpc = new RpcBridge()
  const storage = new PearStorage(storageDir)
  await storage.init()

  const swarmManager = new SwarmManager({ storage })
  const pairingManager = new PairingManager({
    storage,
    swarmManager,
    onPaired: (contact) => {
      rpc.emit('PEER_PAIRED', contact)
    }
  })
  const signalingManager = new SignalingManager({
    storage,
    swarmManager,
    onSignalEvent: (eventName, data) => {
      rpc.emitCallEvent(eventName, data)
    }
  })

  swarmManager.setPairingManager(pairingManager)
  swarmManager.setSignalingManager(signalingManager)

  storage.onMessage((msg) => {
    rpc.emit('MESSAGE_RECEIVED', msg)
  })

  swarmManager.onPeerStatus((status) => {
    rpc.emit('PEER_STATUS_CHANGED', status)
  })

  swarmManager.onPairingError((err) => {
    rpc.emit('PAIRING_ERROR', err)
  })

  await swarmManager.start()

  // --- Faz 1: Eslesme & Mesajlasma RPC Metodlari ---

  rpc.register('setProfile', async ({ displayName }) => {
    return storage.setDisplayName(displayName)
  })

  rpc.register('getState', async () => {
    return {
      profile: storage.getPublicProfile(),
      contacts: storage.listContacts(),
      onlinePeers: swarmManager.getOnlinePeerKeys()
    }
  })

  rpc.register('createInvite', async () => {
    return pairingManager.createInvite()
  })

  rpc.register('acceptInvite', async ({ code }) => {
    return pairingManager.acceptInvite(code)
  })

  rpc.register('cancelInvite', async () => {
    await pairingManager.cancelInvite()
    return { cancelled: true }
  })

  rpc.register('sendMessage', async ({ peerPublicKeyHex, text }) => {
    const saved = await storage.appendOutgoingMessage(peerPublicKeyHex, text)
    swarmManager.notifyPeer(peerPublicKeyHex, saved.id)
    return saved
  })

  rpc.register('getMessages', async ({ peerPublicKeyHex, limit }) => {
    return storage.getMessages(peerPublicKeyHex, limit || 100)
  })

  // --- Faz 2: WebRTC Sinyallesme RPC Metodlari ---

  rpc.register(CALL_RPC_METHODS.CALL_OFFER, async (params) => {
    return signalingManager.sendCallOffer(params)
  })

  rpc.register(CALL_RPC_METHODS.CALL_ANSWER, async (params) => {
    return signalingManager.sendCallAnswer(params)
  })

  rpc.register(CALL_RPC_METHODS.ICE_CANDIDATE, async (params) => {
    return signalingManager.sendIceCandidate(params)
  })

  rpc.register(CALL_RPC_METHODS.CALL_HANGUP, async (params) => {
    return signalingManager.sendCallHangup(params)
  })

  rpc.register(CALL_RPC_METHODS.CALL_REJECT, async (params) => {
    return signalingManager.sendCallReject(params)
  })

  rpc.register(CALL_RPC_METHODS.SET_MEDIA_MODE, async (params) => {
    return signalingManager.sendMediaMode(params)
  })

  rpc.register('shutdown', async () => {
    signalingManager.dispose()
    await pairingManager.cancelInvite()
    await swarmManager.close()
    await storage.close()
    return { closed: true }
  })

  rpc.emit('WORKLET_READY', {
    profile: storage.getPublicProfile(),
    contacts: storage.listContacts()
  })
}

bootstrap().catch((err) => {
  if (typeof Bare !== 'undefined' && Bare.IPC) {
    Bare.IPC.write(b4a.from(JSON.stringify({
      type: 'EVENT',
      event: 'FATAL_ERROR',
      data: { message: err.message }
    }) + '\n'))
  } else {
    console.error('Worklet baslatma hatasi:', err)
  }
})

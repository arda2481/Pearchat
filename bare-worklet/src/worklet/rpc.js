const b4a = require('b4a')

const CALL_RPC_METHODS = {
  CALL_OFFER: 'callOffer',
  CALL_ANSWER: 'callAnswer',
  ICE_CANDIDATE: 'sendIceCandidate',
  CALL_HANGUP: 'callHangup',
  CALL_REJECT: 'callReject',
  SET_MEDIA_MODE: 'setMediaMode'
}

const CALL_RPC_EVENTS = {
  CALL_OFFER: 'CALL_OFFER',
  CALL_ANSWER: 'CALL_ANSWER',
  ICE_CANDIDATE: 'ICE_CANDIDATE',
  CALL_HANGUP: 'CALL_HANGUP',
  CALL_REJECT: 'CALL_REJECT',
  MEDIA_MODE: 'MEDIA_MODE',
  CALL_TIMEOUT: 'CALL_TIMEOUT'
}

/**
 * Bare.IPC (veya CLI testi icin stdio) uzerinden satir-sinirli (NDJSON)
 * cift yonlu asenkron RPC koprusu.
 */
class RpcBridge {
  constructor(ipcStream) {
    this.stream = ipcStream || (typeof Bare !== 'undefined' && Bare.IPC ? Bare.IPC : null)
    this.handlers = new Map()
    this.buffer = ''

    if (this.stream) {
      this.stream.on('data', (chunk) => this._onData(chunk))
      this.stream.on('error', (err) => {
        this.emit('ERROR', { message: err.message })
      })
    }
  }

  register(method, handler) {
    this.handlers.set(method, handler)
  }

  emit(event, data = {}) {
    this._write({ type: 'EVENT', event, data })
  }

  emitCallEvent(event, data = {}) {
    this.emit(event, data)
  }

  _write(payload) {
    if (!this.stream) return
    const line = JSON.stringify(payload) + '\n'
    this.stream.write(b4a.from(line, 'utf8'))
  }

  _onData(chunk) {
    this.buffer += b4a.toString(chunk, 'utf8')
    let newlineIndex
    while ((newlineIndex = this.buffer.indexOf('\n')) !== -1) {
      const line = this.buffer.slice(0, newlineIndex).trim()
      this.buffer = this.buffer.slice(newlineIndex + 1)
      if (!line) continue
      this._handleLine(line)
    }
  }

  async _handleLine(line) {
    let msg
    try {
      msg = JSON.parse(line)
    } catch (err) {
      this.emit('ERROR', { message: 'Gecersiz JSON RPC mesaji: ' + err.message })
      return
    }

    const { id, method, params } = msg
    if (!method) return

    const handler = this.handlers.get(method)
    if (!handler) {
      if (id !== undefined) {
        this._write({ id, error: `Bilinmeyen RPC metodu: ${method}` })
      }
      return
    }

    try {
      const result = await handler(params || {})
      if (id !== undefined) {
        this._write({ id, result })
      }
    } catch (err) {
      if (id !== undefined) {
        this._write({ id, error: err && err.message ? err.message : String(err) })
      }
    }
  }
}

module.exports = { RpcBridge, CALL_RPC_METHODS, CALL_RPC_EVENTS }

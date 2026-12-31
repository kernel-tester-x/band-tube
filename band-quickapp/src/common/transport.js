import interconnect from '@system.interconnect'
import file from '@system.file'
import vibrator from '@system.vibrator'
import { decodeBase64 } from './base64'

const DEFAULT_DEMO_FEED = [
  { id: 'demo_1', title: 'Mi Band 10 24 FPS Visualizer', channel: 'BandTube Offline', duration: '0:15', demo: true },
  { id: 'demo_2', title: 'Capsule AMOLED Preview', channel: 'Offline Demo', duration: '0:15', demo: true }
]

class BandTubeTransport {
  constructor() {
    this.conn = null
    this.connected = false
    this.listeners = []
    this.feed = DEFAULT_DEMO_FEED.slice()
    this.nowPlaying = {
      id: 'demo_1',
      title: 'Mi Band 10 Demo Clip',
      channel: 'BandTube Offline',
      playing: true,
      currentTime: 0,
      duration: 15,
      demo: true
    }
    this.frameUri = '/common/img/demo_0.jpg'
    this.frameToggle = 0
    this.rxFrameId = null
    this.rxTotal = 0
    this.rxChunks = []
    this.rxCount = 0
  }

  init() {
    if (this.conn) return
    try {
      this.conn = interconnect.instance()
      this.conn.onopen = () => {
        this.connected = true
        this.emit('state')
        this.sendCmd('HELLO')
      }
      this.conn.onclose = () => {
        this.connected = false
        this.emit('state')
      }
      this.conn.onerror = () => {
        this.connected = false
        this.emit('state')
      }
      this.conn.onmessage = (evt) => {
        if (evt && evt.data) {
          this.handleMessage(evt.data)
        }
      }
      this.conn.getReadyState({
        success: (res) => {
          this.connected = res && res.status === 1
          this.emit('state')
          if (this.connected) this.sendCmd('HELLO')
        },
        fail: () => {}
      })
    } catch (e) {
      this.connected = false
    }
  }

  destroy() {
    this.listeners = []
  }

  subscribe(fn) {
    if (this.listeners.indexOf(fn) === -1) this.listeners.push(fn)
    return () => {
      const idx = this.listeners.indexOf(fn)
      if (idx >= 0) this.listeners.splice(idx, 1)
    }
  }

  emit(type, payload) {
    for (let i = 0; i < this.listeners.length; i++) {
      try { this.listeners[i](type, payload) } catch (e) {}
    }
  }

  haptic() {
    try { vibrator.vibrate({ mode: 'short' }) } catch (e) {}
  }

  sendCmd(cmd, arg) {
    if (!this.conn) return false
    try {
      const msg = arg !== undefined && arg !== null ? `${cmd}|${arg}` : cmd
      this.conn.send({ data: msg, success: () => {}, fail: () => {} })
      return true
    } catch (e) {
      return false
    }
  }

  handleMessage(raw) {
    const str = typeof raw === 'string' ? raw : JSON.stringify(raw)
    if (!this.connected) {
      this.connected = true
      this.emit('state')
    }

    if (str === 'HAPTIC') {
      this.haptic()
      return
    }

    if (str.startsWith('FS|')) {
      const parts = str.split('|')
      this.rxFrameId = parts[1]
      this.rxTotal = parseInt(parts[2], 10) || 0
      this.rxChunks = new Array(this.rxTotal)
      this.rxCount = 0
      return
    }
    if (str.startsWith('FD|')) {
      const p1 = str.indexOf('|')
      const p2 = str.indexOf('|', p1 + 1)
      const p3 = str.indexOf('|', p2 + 1)
      if (p3 > 0) {
        const fid = str.slice(p1 + 1, p2)
        const idx = parseInt(str.slice(p2 + 1, p3), 10)
        if (fid === this.rxFrameId && idx >= 0 && idx < this.rxTotal) {
          if (this.rxChunks[idx] === undefined) this.rxCount++
          this.rxChunks[idx] = str.slice(p3 + 1)
        }
      }
      return
    }
    if (str.startsWith('FE|')) {
      const fid = str.slice(3)
      if (fid === this.rxFrameId && this.rxCount === this.rxTotal && this.rxTotal > 0) {
        const fullB64 = this.rxChunks.join('')
        this.writeFrame(fid, fullB64)
      } else {
        this.sendCmd('FA', fid)
      }
      return
    }

    if (str.startsWith('{')) {
      try {
        const obj = JSON.parse(str)
        if (obj.t === 'feed' && Array.isArray(obj.items)) {
          this.feed = obj.items.length > 0 ? obj.items : DEFAULT_DEMO_FEED.slice()
          this.emit('feed')
        } else if (obj.t === 'now') {
          this.nowPlaying = {
            id: obj.id || '',
            title: obj.title || 'YouTube Video',
            channel: obj.ch || 'YouTube',
            playing: !!obj.play,
            currentTime: obj.cur || 0,
            duration: obj.dur || 0,
            demo: false
          }
          this.emit('now')
        }
      } catch (e) {}
    }
  }

  writeFrame(fid, b64) {
    try {
      const bytes = decodeBase64(b64)
      this.frameToggle = 1 - this.frameToggle
      const uri = this.frameToggle === 0 ? 'internal://files/f0.jpg' : 'internal://files/f1.jpg'
      file.writeArrayBuffer({
        uri,
        buffer: bytes,
        success: () => {
          this.frameUri = uri
          this.emit('frame', uri)
          this.sendCmd('FA', fid)
        },
        fail: () => {
          this.sendCmd('FA', fid)
        }
      })
    } catch (e) {
      this.sendCmd('FA', fid)
    }
  }
}

export default new BandTubeTransport()

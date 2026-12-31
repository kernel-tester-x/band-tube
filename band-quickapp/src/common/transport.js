import interconnect from '@system.interconnect'
import file from '@system.file'
import vibrator from '@system.vibrator'
import { decodeBase64 } from './base64'

const DEFAULT_DEMO_FEED = [
  {
    id: 'demo_1',
    title: 'Connect BandTube on phone for live YouTube',
    channel: 'Offline Preview',
    duration: '0:15',
    thumb: '/common/img/thumb_placeholder.jpg',
    demo: true
  }
]

class BandTubeTransport {
  constructor() {
    this.conn = null
    this.connected = false
    this.listeners = []
    this.feed = DEFAULT_DEMO_FEED.slice()
    this.nowPlaying = {
      id: '',
      title: 'Loading YouTube...',
      channel: 'YouTube',
      playing: false,
      currentTime: 0,
      duration: 0,
      demo: false
    }
    this.frameUri = '/common/img/thumb_placeholder.jpg'
    this.frameToggle = 0
    this.rxFrameId = null
    this.rxTarget = 'frame'
    this.rxThumbIdx = -1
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

    // Live video frame chunks: FS|id|total, FD|id|idx|b64, FE|id
    // Home thumbnail chunks:   TS|thumbIdx|total, TD|thumbIdx|idx|b64, TE|thumbIdx
    if (str.startsWith('FS|') || str.startsWith('TS|')) {
      const parts = str.split('|')
      this.rxTarget = str.startsWith('TS|') ? 'thumb' : 'frame'
      this.rxFrameId = parts[1]
      this.rxThumbIdx = this.rxTarget === 'thumb' ? (parseInt(parts[1], 10) || 0) : -1
      this.rxTotal = parseInt(parts[2], 10) || 0
      this.rxChunks = new Array(this.rxTotal)
      this.rxCount = 0
      return
    }
    if (str.startsWith('FD|') || str.startsWith('TD|')) {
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
    if (str.startsWith('FE|') || str.startsWith('TE|')) {
      const fid = str.slice(3)
      const isThumb = str.startsWith('TE|')
      if (fid === this.rxFrameId && this.rxCount === this.rxTotal && this.rxTotal > 0) {
        const fullB64 = this.rxChunks.join('')
        if (isThumb) {
          this.writeThumb(this.rxThumbIdx, fullB64)
        } else {
          this.writeFrame(fid, fullB64)
        }
      } else {
        this.sendCmd(isThumb ? 'TA' : 'FA', fid)
      }
      return
    }

    if (str.startsWith('{')) {
      try {
        const obj = JSON.parse(str)
        if (obj.t === 'feed' && Array.isArray(obj.items)) {
          if (obj.items.length > 0) {
            this.feed = obj.items.map((it, idx) => ({
              id: it.id || '',
              title: it.title || 'YouTube Video',
              channel: it.channel || 'YouTube',
              duration: it.duration || '',
              thumb: (this.feed[idx] && this.feed[idx].id === it.id && this.feed[idx].thumb)
                ? this.feed[idx].thumb
                : '/common/img/thumb_placeholder.jpg',
              demo: false
            }))
          } else {
            this.feed = DEFAULT_DEMO_FEED.slice()
          }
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

  writeThumb(idx, b64) {
    try {
      const bytes = decodeBase64(b64)
      const stamp = Date.now() % 1000
      const uri = `internal://files/th_${idx}_${stamp}.jpg`
      file.writeArrayBuffer({
        uri,
        buffer: bytes,
        success: () => {
          if (this.feed[idx]) {
            this.feed[idx].thumb = uri
            this.emit('feed')
          }
          this.sendCmd('TA', String(idx))
        },
        fail: () => {
          this.sendCmd('TA', String(idx))
        }
      })
    } catch (e) {
      this.sendCmd('TA', String(idx))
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

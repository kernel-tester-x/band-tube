import interconnect from '@system.interconnect'
import file from '@system.file'
import vibrator from '@system.vibrator'
import { decodeBase64 } from './base64'

const DEFAULT_DEMO_FEED = [
  {
    id: 'demo_1',
    title: 'Open BandTube on phone for live YouTube',
    channel: 'Waiting for phone...',
    duration: '',
    thumb: '/common/img/thumb_placeholder.jpg',
    demo: true
  }
]

const RING_SLOTS = 8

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
      playing: true,
      currentTime: 0,
      duration: 0,
      demo: false
    }
    this.details = {
      desc: '',
      views: '',
      likes: 'Like',
      comments: []
    }
    this.shortState = {
      title: 'Loading Shorts...',
      ch: '@YouTubeShorts',
      likes: 'Like',
      liked: false,
      disliked: false,
      subbed: false,
      play: true
    }
    this.frameUri = '/common/img/thumb_placeholder.jpg'
    this.frameSlot = 0
    this.thumbToggle = {}
    this.frameRx = { id: null, total: 0, chunks: [], count: 0 }
    this.thumbRx = { idx: -1, total: 0, chunks: [], count: 0 }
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
          this.connected = !!(res && res.status === 1)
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
      const payload = arg !== undefined && arg !== null ? { c: cmd, a: String(arg) } : { c: cmd }
      this.conn.send({ data: payload, success: () => {}, fail: () => {} })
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

    // Stream v2 single-message video frame: V|<fid>|<b64>
    if (str.startsWith('V|')) {
      const p2 = str.indexOf('|', 2)
      if (p2 > 2) {
        this.writeFrame(str.slice(2, p2), str.slice(p2 + 1))
      }
      return
    }

    // Stream v2 single-message thumbnail: T|<idx>|<b64>
    if (str.startsWith('T|')) {
      const p2 = str.indexOf('|', 2)
      if (p2 > 2) {
        const idx = parseInt(str.slice(2, p2), 10)
        if (!isNaN(idx)) this.writeThumb(idx, str.slice(p2 + 1))
      }
      return
    }

    // Legacy chunked frame fallback
    if (str.startsWith('FS|')) {
      const parts = str.split('|')
      const total = parseInt(parts[2], 10) || 0
      this.frameRx = { id: parts[1], total, chunks: new Array(total), count: 0 }
      return
    }
    if (str.startsWith('FD|')) {
      const p1 = str.indexOf('|')
      const p2 = str.indexOf('|', p1 + 1)
      const p3 = str.indexOf('|', p2 + 1)
      if (p3 > 0) {
        const fid = str.slice(p1 + 1, p2)
        const idx = parseInt(str.slice(p2 + 1, p3), 10)
        if (fid === this.frameRx.id && idx >= 0 && idx < this.frameRx.total) {
          if (this.frameRx.chunks[idx] === undefined) this.frameRx.count++
          this.frameRx.chunks[idx] = str.slice(p3 + 1)
        }
      }
      return
    }
    if (str.startsWith('FE|')) {
      const fid = str.slice(3)
      if (fid === this.frameRx.id && this.frameRx.count === this.frameRx.total && this.frameRx.total > 0) {
        this.writeFrame(fid, this.frameRx.chunks.join(''))
      } else {
        this.sendCmd('FA', fid)
      }
      return
    }

    // Legacy chunked thumbnail fallback
    if (str.startsWith('TS|')) {
      const parts = str.split('|')
      const idx = parseInt(parts[1], 10) || 0
      const total = parseInt(parts[2], 10) || 0
      this.thumbRx = { idx, total, chunks: new Array(total), count: 0 }
      return
    }
    if (str.startsWith('TD|')) {
      const p1 = str.indexOf('|')
      const p2 = str.indexOf('|', p1 + 1)
      const p3 = str.indexOf('|', p2 + 1)
      if (p3 > 0) {
        const tidx = parseInt(str.slice(p1 + 1, p2), 10)
        const cidx = parseInt(str.slice(p2 + 1, p3), 10)
        if (tidx === this.thumbRx.idx && cidx >= 0 && cidx < this.thumbRx.total) {
          if (this.thumbRx.chunks[cidx] === undefined) this.thumbRx.count++
          this.thumbRx.chunks[cidx] = str.slice(p3 + 1)
        }
      }
      return
    }
    if (str.startsWith('TE|')) {
      const tidx = parseInt(str.slice(3), 10)
      if (tidx === this.thumbRx.idx && this.thumbRx.count === this.thumbRx.total && this.thumbRx.total > 0) {
        this.writeThumb(tidx, this.thumbRx.chunks.join(''))
      } else {
        this.sendCmd('TA', String(tidx))
      }
      return
    }

    if (str.startsWith('{')) {
      try {
        const obj = JSON.parse(str)
        if (obj.t === 'feed' && Array.isArray(obj.items)) {
          if (obj.items.length > 0) {
            const oldById = {}
            for (let i = 0; i < this.feed.length; i++) {
              if (this.feed[i] && this.feed[i].id) oldById[this.feed[i].id] = this.feed[i].thumb
            }
            this.feed = obj.items.map((it) => ({
              id: it.id || '',
              title: it.title || 'YouTube Video',
              channel: it.channel || 'YouTube',
              duration: it.duration || '',
              thumb: (it.id && oldById[it.id] && oldById[it.id].indexOf('internal://') === 0)
                ? oldById[it.id]
                : '/common/img/thumb_placeholder.jpg',
              demo: false
            }))
          } else {
            this.feed = DEFAULT_DEMO_FEED.slice()
          }
          this.emit('feed')
        } else if (obj.t === 'now') {
          this.nowPlaying = {
            id: obj.id || this.nowPlaying.id || '',
            title: obj.title || this.nowPlaying.title || 'YouTube Video',
            channel: obj.ch || this.nowPlaying.channel || 'YouTube',
            playing: !!obj.play,
            currentTime: obj.cur || 0,
            duration: obj.dur || 0,
            demo: false
          }
          this.emit('now')
        } else if (obj.t === 'details') {
          this.details = {
            desc: obj.desc || '',
            views: obj.views || '',
            likes: obj.likes || 'Like',
            comments: Array.isArray(obj.comments) ? obj.comments : []
          }
          this.emit('details')
        } else if (obj.t === 'short') {
          this.shortState = {
            title: obj.title || 'YouTube Shorts',
            ch: obj.ch || '@YouTubeShorts',
            likes: obj.likes || 'Like',
            liked: !!obj.liked,
            disliked: false,
            subbed: !!obj.subbed,
            play: obj.play !== false
          }
          this.emit('short')
        }
      } catch (e) {}
    }
  }

  writeThumb(idx, b64) {
    try {
      const bytes = decodeBase64(b64)
      const slot = this.thumbToggle[idx] ? 0 : 1
      this.thumbToggle[idx] = slot
      const uri = `internal://files/th_${idx}_${slot}.jpg`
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
      this.frameSlot = (this.frameSlot + 1) % RING_SLOTS
      const uri = `internal://files/vf_${this.frameSlot}.jpg`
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

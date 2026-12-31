const CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'
const LUT = new Uint8Array(128)
for (let i = 0; i < CHARS.length; i++) {
  LUT[CHARS.charCodeAt(i)] = i
}

export function decodeBase64(b64) {
  let len = b64.length
  let pad = 0
  if (len >= 2 && b64.charCodeAt(len - 1) === 61) pad++
  if (len >= 2 && b64.charCodeAt(len - 2) === 61) pad++
  const outLen = ((len * 3) >> 2) - pad
  const bytes = new Uint8Array(outLen)
  let p = 0
  for (let i = 0; i < len; i += 4) {
    const a = LUT[b64.charCodeAt(i)]
    const b = LUT[b64.charCodeAt(i + 1)]
    const c = LUT[b64.charCodeAt(i + 2)]
    const d = LUT[b64.charCodeAt(i + 3)]
    const n = (a << 18) | (b << 12) | (c << 6) | d
    if (p < outLen) bytes[p++] = (n >> 16) & 255
    if (p < outLen) bytes[p++] = (n >> 8) & 255
    if (p < outLen) bytes[p++] = n & 255
  }
  return bytes
}
